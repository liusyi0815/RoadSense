package com.roadsense.collector;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.roadsense.collector.camera.CameraRecorder;
import com.roadsense.collector.location.GpsRecorder;
import com.roadsense.collector.sensor.ImuRecorder;
import com.roadsense.collector.session.RecordingSession;

import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 錄製控制：開始/停止、儲存空間檢查、把三個 recorder 綁到同一個 session。
 * 除了標示的地方，所有方法都在主執行緒呼叫。
 */
public class RecordingViewModel extends AndroidViewModel {
    private static final String TAG = "RecordingViewModel";

    /** 錄製狀態（不可變）。 */
    public static final class RecordingState {
        public final boolean recording;
        public final boolean busy;
        public final String sessionId;
        public final long elapsedSec;
        public final long freeMb;
        public final String message;

        public RecordingState(boolean recording, boolean busy, String sessionId,
                              long elapsedSec, long freeMb, String message) {
            this.recording = recording;
            this.busy = busy;
            this.sessionId = sessionId;
            this.elapsedSec = elapsedSec;
            this.freeMb = freeMb;
            this.message = message;
        }

        RecordingState withBusy(boolean b) {
            return new RecordingState(recording, b, sessionId, elapsedSec, freeMb, message);
        }

        RecordingState withFree(long mb) {
            return new RecordingState(recording, busy, sessionId, elapsedSec, mb, message);
        }

        RecordingState withMessage(String m) {
            return new RecordingState(recording, busy, sessionId, elapsedSec, freeMb, m);
        }
    }

    private final CameraRecorder camera;
    private final ImuRecorder imu;
    private final GpsRecorder gps;

    private final MutableLiveData<RecordingState> state;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "session-io"));
    private final Handler main = new Handler(Looper.getMainLooper());

    private RecordingSession session;
    private boolean starting = false;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            RecordingSession s = session;
            if (s == null) return;
            long free = freeMb();
            RecordingState cur = current();
            state.setValue(new RecordingState(true, cur.busy, s.id,
                    (System.currentTimeMillis() - s.startWallMs) / 1000, free, cur.message));
            if (free < RecordingConfig.MIN_FREE_MB_WHILE_RECORDING) {
                stopRecording("剩餘空間低於 " + RecordingConfig.MIN_FREE_MB_WHILE_RECORDING + " MB，已自動停止");
                return;
            }
            main.postDelayed(this, 1_000);
        }
    };

    public RecordingViewModel(@NonNull Application app) {
        super(app);
        camera = new CameraRecorder(app);
        imu = new ImuRecorder(app);
        gps = new GpsRecorder(app);
        state = new MutableLiveData<>(new RecordingState(false, false, null, 0, freeMb(), null));
    }

    public CameraRecorder getCamera() {
        return camera;
    }

    public LiveData<RecordingState> getState() {
        return state;
    }

    public LiveData<CameraRecorder.Stats> getCameraStats() {
        return camera.getStats();
    }

    public LiveData<ImuRecorder.Stats> getImuStats() {
        return imu.getStats();
    }

    public LiveData<GpsRecorder.Stats> getGpsStats() {
        return gps.getStats();
    }

    private RecordingState current() {
        return state.getValue();
    }

    /** Activity onStart：開始即時監看（不寫檔）。 */
    public void startMonitoring() {
        imu.start();
        gps.start();
        state.setValue(current().withFree(freeMb()));
    }

    /** Activity onStop：規則 = 離開 APP 自動停止錄製。 */
    public void stopMonitoring() {
        if (session != null || starting) stopRecording("APP 進入背景，已自動停止");
        imu.stop();
        gps.stop();
    }

    /** 位置權限剛被允許時重新啟動 GPS。 */
    public void onLocationPermissionChanged() {
        gps.stop();
        gps.start();
    }

    public void toggleRecording() {
        if (current().busy) return;
        if (session != null) stopRecording(null);
        else startRecording();
    }

    private void startRecording() {
        long free = freeMb();
        if (free < RecordingConfig.MIN_FREE_MB_TO_START) {
            state.setValue(current().withFree(free).withMessage(
                    "剩餘空間 " + free + " MB，不足 " + RecordingConfig.MIN_FREE_MB_TO_START + " MB，無法開始"));
            return;
        }
        starting = true;
        state.setValue(current().withBusy(true).withMessage(null));
        io.execute(() -> {
            RecordingSession s;
            try {
                s = RecordingSession.create(getApplication());
                s.writeMeta(metaSections(camera.describe()), null);
            } catch (Exception e) {
                Log.e(TAG, "create session failed", e);
                main.post(() -> {
                    starting = false;
                    state.setValue(current().withBusy(false).withMessage("無法建立資料夾：" + e.getMessage()));
                });
                return;
            }
            main.post(() -> onSessionCreated(s, free));
        });
    }

    private void onSessionCreated(RecordingSession s, long free) {
        if (!starting) {
            // 建立期間 APP 已進入背景：直接丟棄這個 session。
            io.execute(s::closeWriters);
            return;
        }
        starting = false;
        session = s;
        imu.setSession(s);
        gps.setSession(s);
        camera.attach(s);
        GpsRecorder.Stats g = gps.currentStats();
        String warning = (g == null || !g.permissionGranted || !g.providerEnabled)
                ? "警告：GPS 未啟用，本次不會有位置資料" : null;
        state.setValue(new RecordingState(true, false, s.id, 0, free, warning));
        main.postDelayed(ticker, 1_000);
    }

    private void stopRecording(String reason) {
        if (starting) {
            starting = false;
            state.setValue(current().withBusy(false).withMessage(reason));
            return;
        }
        RecordingSession s = session;
        if (s == null) return;
        session = null;
        main.removeCallbacks(ticker);
        imu.setSession(null);
        gps.setSession(null);
        state.setValue(current().withBusy(true));
        io.execute(() -> {
            double videoSec = 0;
            String videoError = null;
            try {
                JSONObject camInfo = camera.detach();
                videoSec = camInfo.optDouble("video_duration_s", 0);
                videoError = camInfo.has("video_error") ? camInfo.optString("video_error") : null;
                s.closeWriters();
                s.writeMeta(metaSections(camInfo), System.currentTimeMillis());
            } catch (Exception e) {
                Log.e(TAG, "finish session failed", e);
            }
            String msg = reason != null ? reason
                    : String.format(Locale.US, "已儲存 %s（影片 %.0f 秒）", s.id, videoSec);
            if (videoError != null) msg += "\n警告：" + videoError;
            else if (videoSec <= 0) msg += "\n警告：沒有錄到影片";
            String finalMsg = msg;
            long free = freeMb();
            main.post(() -> state.setValue(new RecordingState(false, false, s.id, 0, free, finalMsg)));
        });
    }

    private Map<String, JSONObject> metaSections(JSONObject cameraInfo) {
        Map<String, JSONObject> m = new HashMap<>();
        m.put("camera", cameraInfo);
        m.put("imu", imu.describe());
        return m;
    }

    private long freeMb() {
        File dir = RecordingSession.sessionsRoot(getApplication());
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new StatFs(dir.getPath()).getAvailableBytes() / (1024 * 1024);
    }

    @Override
    protected void onCleared() {
        stopMonitoring();
        io.shutdown();
    }
}
