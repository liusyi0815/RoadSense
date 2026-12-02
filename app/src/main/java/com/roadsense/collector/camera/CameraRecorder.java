package com.roadsense.collector.camera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;

import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.google.common.util.concurrent.ListenableFuture;
import com.roadsense.collector.RecordingConfig;
import com.roadsense.collector.session.RecordingSession;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 後鏡頭預覽 + ImageAnalysis。
 * - 每一格：計算 FPS；錄製中寫入 frames.csv。
 * - 每 IMAGE_SAVE_INTERVAL_MS：抽一格存成 JPEG。
 */
@OptIn(markerClass = ExperimentalCamera2Interop.class)
public class CameraRecorder {
    private static final String TAG = "CameraRecorder";

    /** 即時統計（不可變）。 */
    public static final class Stats {
        public final float fps;
        public final int savedImages;
        public final int droppedImages;
        public final String frameSize;
        public final String error;

        public Stats(float fps, int savedImages, int droppedImages, String frameSize, String error) {
            this.fps = fps;
            this.savedImages = savedImages;
            this.droppedImages = droppedImages;
            this.frameSize = frameSize;
            this.error = error;
        }
    }

    /** 每次錄製的計數器，換 session 時整個換掉，避免跨執行緒重設欄位的競態。 */
    private static final class SessionState {
        final RecordingSession session;
        long frameIdx = 0L;
        long lastSaveNs = 0L;
        long lastFpsRowNs = 0L;
        final AtomicInteger saved = new AtomicInteger(0);
        final AtomicInteger dropped = new AtomicInteger(0);

        SessionState(RecordingSession session) {
            this.session = session;
        }
    }

    private final Context context;
    private final ExecutorService analysisExecutor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "cam-analysis"));
    private final ExecutorService saveExecutor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "cam-save"));
    private final AtomicInteger pendingSaves = new AtomicInteger(0);
    private final MutableLiveData<Stats> stats = new MutableLiveData<>(new Stats(0f, 0, 0, "", null));

    private volatile SessionState state;

    // FPS 計算（只在 analysis 執行緒存取）
    private final ArrayDeque<Long> recvTimes = new ArrayDeque<>();
    private long lastStatsPublishNs = 0L;

    private volatile String timestampSource = "UNKNOWN";
    private volatile Range<Integer> fpsRange;
    private volatile String frameSize = "";
    private volatile String error;

    public CameraRecorder(Context context) {
        this.context = context.getApplicationContext();
    }

    public LiveData<Stats> getStats() {
        return stats;
    }

    public void attach(RecordingSession session) {
        state = new SessionState(session);
    }

    /** 停止寫入，等待尚未寫完的 JPEG（最多 3 秒），回傳這次錄製的相機資訊。請在背景執行緒呼叫。 */
    public JSONObject detach() {
        SessionState st = state;
        state = null;
        long deadline = SystemClock.elapsedRealtime() + 3_000;
        while (pendingSaves.get() > 0 && SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return describe(st);
    }

    public void bind(LifecycleOwner owner, PreviewView previewView) {
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(context);
        future.addListener(() -> {
            try {
                bindInternal(future.get(), owner, previewView);
            } catch (Exception e) {
                Log.e(TAG, "bind failed", e);
                error = "相機啟動失敗：" + e.getMessage();
                publishStats(0, null);
            }
        }, ContextCompat.getMainExecutor(context));
    }

    private void bindInternal(ProcessCameraProvider provider, LifecycleOwner owner, PreviewView previewView) {
        CameraSelector selector = CameraSelector.DEFAULT_BACK_CAMERA;
        List<CameraInfo> infos = selector.filter(provider.getAvailableCameraInfos());
        if (infos.isEmpty()) throw new IllegalStateException("找不到後鏡頭");
        CameraInfo info = infos.get(0);
        fpsRange = chooseFpsRange(info);
        Integer src = Camera2CameraInfo.from(info)
                .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        timestampSource = (src != null && src == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                ? "REALTIME" : "UNKNOWN";

        ResolutionSelector resolution = new ResolutionSelector.Builder()
                .setResolutionStrategy(new ResolutionStrategy(
                        // APP 鎖直向：CameraX 以「旋轉後」的方向比對解析度，所以寬高對調（720x1280）。
                        new Size(RecordingConfig.ANALYSIS_HEIGHT, RecordingConfig.ANALYSIS_WIDTH),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build();

        Preview.Builder previewBuilder = new Preview.Builder().setResolutionSelector(resolution);
        ImageAnalysis.Builder analysisBuilder = new ImageAnalysis.Builder()
                .setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888);
        Range<Integer> range = fpsRange;
        if (range != null) {
            new Camera2Interop.Extender<>(previewBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
            new Camera2Interop.Extender<>(analysisBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
        }

        Preview preview = previewBuilder.build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());
        ImageAnalysis analysis = analysisBuilder.build();
        analysis.setAnalyzer(analysisExecutor, this::analyze);

        provider.unbindAll();
        provider.bindToLifecycle(owner, selector, preview, analysis);
        error = null;
    }

    /** 挑包含 TARGET_FPS 且下限最高的範圍（例如 [30,30] 優於 [15,30]），讓幀率盡量固定。 */
    private static Range<Integer> chooseFpsRange(CameraInfo info) {
        Range<Integer>[] ranges = Camera2CameraInfo.from(info)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        int target = RecordingConfig.TARGET_FPS;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.contains(target) && (best == null || r.getLower() > best.getLower())) best = r;
        }
        if (best != null) return best;
        for (Range<Integer> r : ranges) {
            if (best == null || r.getUpper() > best.getUpper()) best = r;
        }
        return best;
    }

    private void analyze(ImageProxy image) {
        long recvNs = SystemClock.elapsedRealtimeNanos();
        long camTs = image.getImageInfo().getTimestamp();
        int fps = updateFps(recvNs);
        if (frameSize.isEmpty()) frameSize = image.getWidth() + "x" + image.getHeight();

        SessionState st = state;
        if (st != null) {
            long idx = st.frameIdx++;
            String savedName = "";
            long intervalNs = RecordingConfig.IMAGE_SAVE_INTERVAL_MS * 1_000_000L;
            if (recvNs - st.lastSaveNs >= intervalNs) {
                st.lastSaveNs = recvNs;
                if (pendingSaves.get() >= RecordingConfig.MAX_PENDING_IMAGE_SAVES) {
                    st.dropped.incrementAndGet();
                } else {
                    String name = String.format(Locale.US, "%08d_%d.jpg", idx, camTs);
                    savedName = "images/" + name;
                    Bitmap bitmap = image.toBitmap();
                    int rotation = image.getImageInfo().getRotationDegrees();
                    pendingSaves.incrementAndGet();
                    saveExecutor.execute(() -> {
                        try {
                            saveJpeg(bitmap, rotation, new File(st.session.imagesDir, name));
                            st.saved.incrementAndGet();
                        } catch (Exception e) {
                            Log.e(TAG, "save failed", e);
                        } finally {
                            pendingSaves.decrementAndGet();
                        }
                    });
                }
            }
            st.session.frames.writeLine(idx + "," + camTs + "," + recvNs + ","
                    + image.getWidth() + "," + image.getHeight() + "," + savedName);
            if (recvNs - st.lastFpsRowNs >= RecordingConfig.STATS_WINDOW_MS * 1_000_000L) {
                st.lastFpsRowNs = recvNs;
                st.session.fps.writeLine(recvNs + "," + fps);
            }
        }
        image.close();

        if (recvNs - lastStatsPublishNs >= 250_000_000L) {
            lastStatsPublishNs = recvNs;
            publishStats(fps, st);
        }
    }

    private void publishStats(float fps, SessionState st) {
        stats.postValue(new Stats(
                fps,
                st != null ? st.saved.get() : 0,
                st != null ? st.dropped.get() : 0,
                frameSize,
                error));
    }

    /** 回傳過去 STATS_WINDOW_MS 內收到的影格數換算成每秒。 */
    private int updateFps(long nowNs) {
        recvTimes.addLast(nowNs);
        long windowNs = RecordingConfig.STATS_WINDOW_MS * 1_000_000L;
        while (!recvTimes.isEmpty() && nowNs - recvTimes.peekFirst() > windowNs) recvTimes.removeFirst();
        return (int) (recvTimes.size() * 1000L / RecordingConfig.STATS_WINDOW_MS);
    }

    private static void saveJpeg(Bitmap bitmap, int rotationDegrees, File file) throws IOException {
        Bitmap out = bitmap;
        if (rotationDegrees != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotationDegrees);
            out = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), m, true);
            bitmap.recycle();
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            out.compress(Bitmap.CompressFormat.JPEG, RecordingConfig.JPEG_QUALITY, fos);
        } finally {
            out.recycle();
        }
    }

    public JSONObject describe() {
        return describe(state);
    }

    private JSONObject describe(SessionState st) {
        JSONObject o = new JSONObject();
        try {
            o.put("lens", "back");
            o.put("timestamp_source", timestampSource);
            Range<Integer> range = fpsRange;
            o.put("ae_fps_range", range != null ? range.toString() : JSONObject.NULL);
            o.put("analysis_size", frameSize);
            if (st != null) {
                o.put("images_saved", st.saved.get());
                o.put("images_dropped", st.dropped.get());
            }
        } catch (JSONException ignored) {
        }
        return o;
    }
}
