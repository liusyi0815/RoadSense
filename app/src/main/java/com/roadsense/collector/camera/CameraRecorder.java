package com.roadsense.collector.camera;

import android.content.Context;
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

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 後鏡頭預覽 + ImageAnalysis。
 * - 每一格：計算 FPS；錄製中寫入 frames.csv。
 * - 錄製中每一格都交給 VideoEncoder 編成影片。
 */
@OptIn(markerClass = ExperimentalCamera2Interop.class)
public class CameraRecorder {
    private static final String TAG = "CameraRecorder";
    private static final long ENCODER_RETRY_NS = 1_000_000_000L;

    /** 即時統計（不可變）。 */
    public static final class Stats {
        public final float fps;
        /** 已錄進影片的秒數與略過的影格數。 */
        public final double videoSec;
        public final int droppedFrames;
        public final String frameSize;
        public final String error;

        public Stats(float fps, double videoSec, int droppedFrames, String frameSize, String error) {
            this.fps = fps;
            this.videoSec = videoSec;
            this.droppedFrames = droppedFrames;
            this.frameSize = frameSize;
            this.error = error;
        }
    }

    /** 每次錄製的計數器，換 session 時整個換掉，避免跨執行緒重設欄位的競態。 */
    private static final class SessionState {
        final RecordingSession session;
        long frameIdx = 0L;
        long lastFpsRowNs = 0L;
        /** 收到第一格、知道實際尺寸後才建立。 */
        volatile VideoEncoder encoder;
        volatile String startError;
        long lastEncoderTryNs = 0L;

        SessionState(RecordingSession session) {
            this.session = session;
        }

        String error() {
            VideoEncoder enc = encoder;
            return startError != null ? startError : (enc != null ? enc.getError() : null);
        }
    }

    private final Context context;
    private final ExecutorService analysisExecutor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "cam-analysis"));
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

    /** 停止錄影並等影片檔寫完，回傳這次錄製的相機資訊。請在背景執行緒呼叫。 */
    public JSONObject detach() {
        SessionState st = state;
        state = null;
        if (st != null) {
            try {
                // 等正在處理的那一格做完，之後不會再有 encode()
                analysisExecutor.submit(() -> { }).get();
            } catch (ExecutionException e) {
                Log.e(TAG, "drain failed", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (st.encoder != null) st.encoder.finish();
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
                        // 以感光元件的方向（橫向）指定，不是轉正後的方向；寫反的話手機會挑到更大的尺寸。
                        new Size(RecordingConfig.VIDEO_WIDTH, RecordingConfig.VIDEO_HEIGHT),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build();

        Preview.Builder previewBuilder = new Preview.Builder().setResolutionSelector(resolution);
        ImageAnalysis.Builder analysisBuilder = new ImageAnalysis.Builder()
                .setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888);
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
            // 編碼器偶爾會因系統忙碌而啟動失敗，每秒重試，不要讓整段錄影都沒有影片
            if (st.encoder == null && recvNs - st.lastEncoderTryNs >= ENCODER_RETRY_NS) {
                st.lastEncoderTryNs = recvNs;
                try {
                    st.encoder = new VideoEncoder(st.session, image.getWidth(), image.getHeight(),
                            image.getImageInfo().getRotationDegrees());
                    st.startError = null;
                } catch (Exception e) {
                    Log.e(TAG, "encoder start failed", e);
                    st.startError = "無法開始錄影：" + e.getMessage();
                }
            }
            if (st.encoder != null) {
                st.encoder.encode(image, idx, camTs, recvNs);
            } else {
                st.session.frames.writeLine(VideoEncoder.csvRow(st.session, idx, camTs, recvNs,
                        image.getWidth(), image.getHeight(), "", ""));
            }
            if (recvNs - st.lastFpsRowNs >= RecordingConfig.STATS_WINDOW_MS * 1_000_000L) {
                st.lastFpsRowNs = recvNs;
                st.session.fps.writeLine(st.session.time(recvNs) + "," + fps + "," + recvNs);
            }
        }
        image.close();

        if (recvNs - lastStatsPublishNs >= 250_000_000L) {
            lastStatsPublishNs = recvNs;
            publishStats(fps, st);
        }
    }

    private void publishStats(float fps, SessionState st) {
        VideoEncoder enc = st != null ? st.encoder : null;
        stats.postValue(new Stats(
                fps,
                enc != null ? enc.getDurationSec() : 0,
                enc != null ? enc.getDroppedFrames() : 0,
                frameSize,
                error != null ? error : (st != null ? st.error() : null)));
    }

    /** 回傳過去 STATS_WINDOW_MS 內收到的影格數換算成每秒。 */
    private int updateFps(long nowNs) {
        recvTimes.addLast(nowNs);
        long windowNs = RecordingConfig.STATS_WINDOW_MS * 1_000_000L;
        while (!recvTimes.isEmpty() && nowNs - recvTimes.peekFirst() > windowNs) recvTimes.removeFirst();
        return (int) (recvTimes.size() * 1000L / RecordingConfig.STATS_WINDOW_MS);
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
            o.put("video_size", frameSize);
            if (st != null) {
                VideoEncoder enc = st.encoder;
                o.put("video_frames", enc != null ? enc.getEncodedFrames() : 0);
                o.put("video_frames_dropped", enc != null ? enc.getDroppedFrames() : 0);
                o.put("video_duration_s", enc != null ? enc.getDurationSec() : 0);
                String err = st.error();
                if (err != null) o.put("video_error", err);
            }
        } catch (JSONException ignored) {
        }
        return o;
    }
}
