package com.roadsense.collector.camera;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageProxy;

import com.roadsense.collector.RecordingConfig;
import com.roadsense.collector.session.RecordingSession;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把相機影格編成 H.264 MP4（無聲音），並寫 frames.csv。
 * 自己編碼而不用現成錄影元件，是為了知道每一格的相機時間戳對應到影片的第幾秒。
 *
 * encode() 只能在同一個執行緒呼叫；輸出在自己的 HandlerThread 處理。
 */
final class VideoEncoder {
    private static final String TAG = "VideoEncoder";
    private static final long INPUT_WAIT_MS = 10;

    /** 編碼器輸入的 U/V 排列方式。 */
    private static final int CHROMA_UNKNOWN = 0;
    private static final int CHROMA_UV = 1;
    private static final int CHROMA_VU = 2;
    private static final int CHROMA_SEPARATE = 3;

    private static final class Frame {
        final long ptsUs;
        final boolean queued;
        final long frameIdx;
        final long camTs;
        final long recvNs;

        Frame(long ptsUs, boolean queued, long frameIdx, long camTs, long recvNs) {
            this.ptsUs = ptsUs;
            this.queued = queued;
            this.frameIdx = frameIdx;
            this.camTs = camTs;
            this.recvNs = recvNs;
        }
    }

    private final RecordingSession session;
    private final int width;
    private final int height;
    private final int rotation;
    private final MediaCodec codec;
    private final HandlerThread thread = new HandlerThread("video-encoder");

    private final LinkedBlockingQueue<Integer> freeInputs = new LinkedBlockingQueue<>();
    /** 依拍攝順序排列、還沒寫進 frames.csv 的影格。 */
    private final Queue<Frame> pending = new ConcurrentLinkedQueue<>();
    private final CountDownLatch done = new CountDownLatch(1);
    private final AtomicInteger encoded = new AtomicInteger(0);
    private final AtomicInteger dropped = new AtomicInteger(0);
    private volatile long durationUs = 0;
    private volatile String error;

    // 只在呼叫 encode() 的執行緒存取
    private long firstCamTs = -1;
    private long lastPtsUs = -1;
    private byte[] rowBuffer = new byte[0];
    private byte[] rowBuffer2 = new byte[0];
    private byte[] outBuffer = new byte[0];
    private int chromaOrder = CHROMA_UNKNOWN;

    // 只在編碼器執行緒存取
    private MediaFormat outputFormat;
    private MediaMuxer muxer;
    private int track;
    private int segment = 0;
    private String segmentName = "";
    private long segmentStartUs = 0;

    VideoEncoder(RecordingSession session, int width, int height, int rotation) throws IOException {
        this.session = session;
        this.width = width;
        this.height = height;
        this.rotation = rotation;

        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, RecordingConfig.VIDEO_BIT_RATE);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, RecordingConfig.TARGET_FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        // 相機的 YUV_420_888 是 BT.601 full range，標明後播放顏色才正確
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        // 不用 B-frame：輸出順序 = 拍攝順序
        if (Build.VERSION.SDK_INT >= 29) f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        thread.start();
        try {
            codec.setCallback(new Callback(), new Handler(thread.getLooper()));
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            thread.quitSafely();
            throw e;
        }
    }

    int getEncodedFrames() {
        return encoded.get();
    }

    int getDroppedFrames() {
        return dropped.get();
    }

    double getDurationSec() {
        return durationUs / 1e6;
    }

    String getError() {
        return error;
    }

    /** 送一格進編碼器；編碼器來不及時略過該格（frames.csv 仍會有時間戳，影片欄位留空）。 */
    void encode(ImageProxy image, long frameIdx, long camTs, long recvNs) {
        if (firstCamTs < 0) firstCamTs = camTs;
        long ptsUs = (camTs - firstCamTs) / 1000;
        Integer index = null;
        if (error == null && ptsUs > lastPtsUs
                && image.getWidth() == width && image.getHeight() == height) {
            try {
                index = freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (index == null) {
            pending.add(new Frame(ptsUs, false, frameIdx, camTs, recvNs));
            return;
        }
        lastPtsUs = ptsUs;
        try {
            int size = codec.getInputBuffer(index).capacity();
            Image input = codec.getInputImage(index);
            if (input == null) throw new IllegalStateException("編碼器不支援 YUV 輸入");
            ImageProxy.PlaneProxy[] src = image.getPlanes();
            Image.Plane[] dst = input.getPlanes();
            copyPlane(src[0], dst[0], width, height);
            if (chromaOrder == CHROMA_UNKNOWN) chromaOrder = detectChromaOrder(dst[1], dst[2]);
            if (chromaOrder == CHROMA_UV) {
                copyInterleaved(src[1], src[2], dst[1], dst[2], width / 2, height / 2);
            } else if (chromaOrder == CHROMA_VU) {
                copyInterleaved(src[2], src[1], dst[2], dst[1], width / 2, height / 2);
            } else {
                copyPlane(src[1], dst[1], width / 2, height / 2);
                copyPlane(src[2], dst[2], width / 2, height / 2);
            }
            pending.add(new Frame(ptsUs, true, frameIdx, camTs, recvNs));
            codec.queueInputBuffer(index, 0, size, ptsUs, 0);
        } catch (RuntimeException e) {
            fail("影片編碼失敗", e);
        }
    }

    /** frames.csv 的一列；沒有錄進影片時 file 和 timeS 留空。 */
    static String csvRow(RecordingSession session, long frameIdx, long camTs, long recvNs,
                         int width, int height, String file, String timeS) {
        return session.time(camTs) + "," + frameIdx + "," + width + "," + height + ","
                + file + "," + timeS + "," + camTs + "," + recvNs;
    }

    private void writeRow(Frame f, String file, String timeS) {
        session.frames.writeLine(csvRow(session, f.frameIdx, f.camTs, f.recvNs, width, height, file, timeS));
    }

    /** 寫一個測試值，看 U、V 是不是交錯放在同一塊記憶體（之後會被真正的畫面覆蓋）。 */
    private static int detectChromaOrder(Image.Plane u, Image.Plane v) {
        if (u.getPixelStride() != 2 || v.getPixelStride() != 2 || u.getRowStride() != v.getRowStride()) {
            return CHROMA_SEPARATE;
        }
        if (sharesNextByte(u.getBuffer(), v.getBuffer())) return CHROMA_UV;
        if (sharesNextByte(v.getBuffer(), u.getBuffer())) return CHROMA_VU;
        return CHROMA_SEPARATE;
    }

    private static boolean sharesNextByte(ByteBuffer first, ByteBuffer second) {
        int f = first.position() + 1;
        int s = second.position();
        first.put(f, (byte) 0x55);
        if (second.get(s) != (byte) 0x55) return false;
        first.put(f, (byte) 0x2A);
        return second.get(s) == (byte) 0x2A;
    }

    /**
     * 把兩個色度平面合成交錯的一列再整列寫入。
     * 不能逐點呼叫 ByteBuffer.put()：實機上一格要一百多毫秒，會掉到約 6 fps。
     */
    private void copyInterleaved(ImageProxy.PlaneProxy srcA, ImageProxy.PlaneProxy srcB,
                                 Image.Plane dstA, Image.Plane dstB, int w, int h) {
        ByteBuffer inA = srcA.getBuffer().duplicate();
        ByteBuffer inB = srcB.getBuffer().duplicate();
        ByteBuffer outA = dstA.getBuffer();
        ByteBuffer outB = dstB.getBuffer();
        int stepA = srcA.getPixelStride();
        int stepB = srcB.getPixelStride();
        int bytesA = (w - 1) * stepA + 1;
        int bytesB = (w - 1) * stepB + 1;
        if (rowBuffer.length < bytesA) rowBuffer = new byte[bytesA];
        if (rowBuffer2.length < bytesB) rowBuffer2 = new byte[bytesB];
        if (outBuffer.length < w * 2) outBuffer = new byte[w * 2];
        byte[] a = rowBuffer;
        byte[] b = rowBuffer2;
        byte[] o = outBuffer;
        int baseInA = inA.position();
        int baseInB = inB.position();
        int baseOutA = outA.position();
        int baseOutB = outB.position();
        for (int y = 0; y < h; y++) {
            inA.position(baseInA + y * srcA.getRowStride());
            inA.get(a, 0, bytesA);
            inB.position(baseInB + y * srcB.getRowStride());
            inB.get(b, 0, bytesB);
            for (int x = 0, i = 0, k = 0, n = 0; x < w; x++, i += stepA, k += stepB, n += 2) {
                o[n] = a[i];
                o[n + 1] = b[k];
            }
            // 最後一個 byte 可能超出 A 平面的範圍，由 B 平面寫入
            outA.position(baseOutA + y * dstA.getRowStride());
            outA.put(o, 0, w * 2 - 1);
            outB.put(baseOutB + y * dstB.getRowStride() + (w - 1) * 2, o[w * 2 - 1]);
        }
    }

    private void copyPlane(ImageProxy.PlaneProxy src, Image.Plane dst, int w, int h) {
        ByteBuffer in = src.getBuffer().duplicate();
        ByteBuffer out = dst.getBuffer();
        int inStep = src.getPixelStride();
        int outStep = dst.getPixelStride();
        int rowBytes = (w - 1) * inStep + 1;
        if (rowBuffer.length < rowBytes) rowBuffer = new byte[rowBytes];
        byte[] row = rowBuffer;
        int inBase = in.position();
        int outBase = out.position();
        for (int y = 0; y < h; y++) {
            in.position(inBase + y * src.getRowStride());
            in.get(row, 0, rowBytes);
            int o = outBase + y * dst.getRowStride();
            if (inStep == 1 && outStep == 1) {
                out.position(o);
                out.put(row, 0, w);
            } else {
                // U/V 可能交錯放在同一塊記憶體，只能逐點寫，不能整列覆蓋
                for (int x = 0, i = 0; x < w; x++, i += inStep, o += outStep) out.put(o, row[i]);
            }
        }
    }

    /** 結束編碼、關閉影片檔。必須在最後一次 encode() 完成之後呼叫，會等到檔案寫完。 */
    void finish() {
        try {
            if (error == null) {
                Integer index = freeInputs.poll(2, TimeUnit.SECONDS);
                if (index != null) {
                    codec.queueInputBuffer(index, 0, 0, lastPtsUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    if (!done.await(5, TimeUnit.SECONDS)) error = "影片結尾寫入逾時";
                } else {
                    error = "編碼器沒有回應";
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            fail("影片結束失敗", e);
        }
        // 在編碼器執行緒收尾，避免和 callback 同時碰 muxer
        CountDownLatch closed = new CountDownLatch(1);
        new Handler(thread.getLooper()).post(() -> {
            try {
                closeSegment();
                Frame f;
                while ((f = pending.poll()) != null) writeDropped(f);
                codec.release();
            } catch (RuntimeException e) {
                Log.e(TAG, "release failed", e);
            } finally {
                closed.countDown();
            }
        });
        try {
            closed.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread.quitSafely();
    }

    private void fail(String what, Exception e) {
        Log.e(TAG, what, e);
        if (error == null) error = what + "：" + e.getMessage();
    }

    private void writeDropped(Frame f) {
        dropped.incrementAndGet();
        writeRow(f, "", "");
    }

    private void closeSegment() {
        MediaMuxer m = muxer;
        muxer = null;
        if (m == null) return;
        try {
            m.stop();
        } catch (RuntimeException e) {
            fail("影片檔關閉失敗", e);
        } finally {
            m.release();
        }
    }

    private void openSegment(long startUs) throws IOException {
        closeSegment();
        segmentName = String.format(Locale.US, "video_%03d.mp4", segment++);
        MediaMuxer m = new MediaMuxer(new File(session.dir, segmentName).getPath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        m.setOrientationHint(rotation);
        track = m.addTrack(outputFormat);
        m.start();
        muxer = m;
        segmentStartUs = startUs;
    }

    private void writeSample(ByteBuffer data, MediaCodec.BufferInfo info) throws IOException {
        long pts = info.presentationTimeUs;
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (muxer == null || (key && pts - segmentStartUs >= RecordingConfig.VIDEO_SEGMENT_MS * 1000L)) {
            openSegment(pts);
        }
        long inFileUs = pts - segmentStartUs;
        MediaCodec.BufferInfo out = new MediaCodec.BufferInfo();
        out.set(info.offset, info.size, inFileUs, info.flags);
        muxer.writeSampleData(track, data, out);

        Frame f;
        while ((f = pending.peek()) != null && f.ptsUs <= pts) {
            pending.poll();
            if (f.queued && f.ptsUs == pts) {
                writeRow(f, segmentName, String.format(Locale.US, "%.6f", inFileUs / 1e6));
                encoded.incrementAndGet();
            } else {
                writeDropped(f);
            }
        }
        durationUs = pts;
    }

    private final class Callback extends MediaCodec.Callback {
        @Override
        public void onInputBufferAvailable(@NonNull MediaCodec c, int index) {
            freeInputs.add(index);
        }

        @Override
        public void onOutputBufferAvailable(@NonNull MediaCodec c, int index, @NonNull MediaCodec.BufferInfo info) {
            try {
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (!config && info.size > 0 && error == null) writeSample(c.getOutputBuffer(index), info);
                c.releaseOutputBuffer(index, false);
            } catch (IOException | RuntimeException e) {
                fail("影片寫入失敗", e);
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done.countDown();
        }

        @Override
        public void onOutputFormatChanged(@NonNull MediaCodec c, @NonNull MediaFormat format) {
            outputFormat = format;
        }

        @Override
        public void onError(@NonNull MediaCodec c, @NonNull MediaCodec.CodecException e) {
            fail("影片編碼器錯誤", e);
            done.countDown();
        }
    }
}
