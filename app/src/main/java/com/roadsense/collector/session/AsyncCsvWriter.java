package com.roadsense.collector.session;

import android.util.Log;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 在背景執行緒寫 CSV，感測器 / 相機的 callback 不會被磁碟 I/O 卡住。
 */
public class AsyncCsvWriter implements Closeable {
    private static final String TAG = "AsyncCsvWriter";
    private static final int FLUSH_EVERY_LINES = 200;

    private final ExecutorService executor;
    private final BufferedWriter writer;
    private final AtomicLong rows = new AtomicLong(0);
    private int linesSinceFlush = 0; // 只在 executor 執行緒存取
    private volatile boolean closed = false;

    public AsyncCsvWriter(File file, String header) throws IOException {
        executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "csv-" + file.getName()));
        writer = new BufferedWriter(new FileWriter(file), 64 * 1024);
        submit(header, false);
    }

    /** 已寫入的資料列數（不含標題）。 */
    public long getRowCount() {
        return rows.get();
    }

    public void writeLine(String line) {
        submit(line, true);
    }

    private void submit(String line, boolean countRow) {
        if (closed) return;
        try {
            executor.execute(() -> {
                try {
                    writer.write(line);
                    writer.newLine();
                    if (countRow) rows.incrementAndGet();
                    // 定期 flush，APP 意外被殺時最多只掉幾百列。
                    if (++linesSinceFlush >= FLUSH_EVERY_LINES) {
                        writer.flush();
                        linesSinceFlush = 0;
                    }
                } catch (IOException e) {
                    Log.e(TAG, "write failed", e);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // close() 與 writeLine() 同時發生，忽略即可。
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        executor.execute(() -> {
            try {
                writer.flush();
                writer.close();
            } catch (IOException e) {
                Log.e(TAG, "close failed", e);
            }
        });
        executor.shutdown();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
