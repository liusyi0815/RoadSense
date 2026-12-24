package com.roadsense.collector;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.lifecycle.ViewModelProvider;

import com.roadsense.collector.camera.CameraRecorder;
import com.roadsense.collector.location.GpsRecorder;
import com.roadsense.collector.sensor.ImuRecorder;

import java.util.Locale;
import java.util.Map;

public class MainActivity extends ComponentActivity {

    private static final String[] REQUIRED_PERMISSIONS = {
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
    };

    private static final int COLOR_OK = 0xFF81C784;
    private static final int COLOR_WARN = 0xFFFFB74D;

    private RecordingViewModel viewModel;

    private PreviewView preview;
    private TextView statsView;
    private LinearLayout controls;
    private TextView timer;
    private Button recordButton;
    private TextView messageView;
    private LinearLayout permissionPanel;

    private boolean cameraBound = false;

    // 最新的即時狀態，任何一個改變就重畫數值面板
    private CameraRecorder.Stats cameraStats;
    private ImuRecorder.Stats imuStats;
    private GpsRecorder.Stats gpsStats;
    private RecordingViewModel.RecordingState recState;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), this::onPermissionResult);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 規則：APP 開著時螢幕常亮（手機固定在車上）。
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        preview = findViewById(R.id.preview);
        statsView = findViewById(R.id.stats);
        controls = findViewById(R.id.controls);
        timer = findViewById(R.id.timer);
        recordButton = findViewById(R.id.recordButton);
        messageView = findViewById(R.id.message);
        permissionPanel = findViewById(R.id.permissionPanel);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);

        // targetSdk 35+ 強制全螢幕繪製：避開瀏海 / 系統列
        View root = findViewById(R.id.root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        viewModel = new ViewModelProvider(this).get(RecordingViewModel.class);

        recordButton.setOnClickListener(v -> viewModel.toggleRecording());
        findViewById(R.id.permissionButton).setOnClickListener(v -> permissionLauncher.launch(REQUIRED_PERMISSIONS));

        viewModel.getCameraStats().observe(this, s -> { cameraStats = s; renderStats(); });
        viewModel.getImuStats().observe(this, s -> { imuStats = s; renderStats(); });
        viewModel.getGpsStats().observe(this, s -> { gpsStats = s; renderStats(); });
        viewModel.getState().observe(this, s -> { recState = s; renderRecording(); renderStats(); });

        if (allGranted()) {
            showCamera();
        } else {
            permissionLauncher.launch(REQUIRED_PERMISSIONS);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        viewModel.startMonitoring();
    }

    @Override
    protected void onStop() {
        viewModel.stopMonitoring();
        super.onStop();
    }

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean allGranted() {
        for (String p : REQUIRED_PERMISSIONS) if (!isGranted(p)) return false;
        return true;
    }

    private void onPermissionResult(Map<String, Boolean> result) {
        viewModel.onLocationPermissionChanged();
        if (isGranted(Manifest.permission.CAMERA)) showCamera();
    }

    private void showCamera() {
        permissionPanel.setVisibility(View.GONE);
        preview.setVisibility(View.VISIBLE);
        statsView.setVisibility(View.VISIBLE);
        controls.setVisibility(View.VISIBLE);
        if (!cameraBound) {
            cameraBound = true;
            viewModel.getCamera().bind(this, preview);
        }
    }

    private void renderStats() {
        if (cameraStats == null || imuStats == null || gpsStats == null || recState == null) return;
        CameraRecorder.Stats c = cameraStats;
        ImuRecorder.Stats i = imuStats;
        GpsRecorder.Stats g = gpsStats;

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "FPS       %.0f / %d%n", c.fps, RecordingConfig.TARGET_FPS));
        sb.append("解析度    ").append(c.frameSize.isEmpty() ? "—" : c.frameSize).append('\n');
        sb.append(String.format(Locale.US, "震動 RMS  %.3f m/s²%n", i.vibrationRms));
        sb.append("加速度    ").append(i.accHz).append(" Hz · 角速度 ")
                .append(i.hasGyro ? i.gyroHz + " Hz" : "無").append('\n');
        sb.append("羅盤      ").append(headingText(i.headingDeg)).append('\n');
        sb.append("GPS       ").append(gpsText(g)).append('\n');
        sb.append(String.format(Locale.US, "影片      %.0f 秒", c.videoSec));
        if (c.droppedFrames > 0) sb.append("（略過 ").append(c.droppedFrames).append(" 格）");
        sb.append('\n');
        sb.append("剩餘空間  ").append(recState.freeMb).append(" MB");
        if (c.error != null) sb.append('\n').append(c.error);
        statsView.setText(sb.toString());

        // FPS 達目標 80% 且 GPS 已定位 → 綠色；否則整塊變橘色提醒
        boolean ok = c.fps >= RecordingConfig.TARGET_FPS * 0.8f && g.hasFix;
        statsView.setTextColor(ok ? COLOR_OK : COLOR_WARN);
    }

    private static String headingText(Float deg) {
        if (deg == null) return "無";
        String[] names = {"北", "東北", "東", "東南", "南", "西南", "西", "西北"};
        return String.format(Locale.US, "%.0f° %s", deg, names[Math.round(deg / 45f) % 8]);
    }

    private static String gpsText(GpsRecorder.Stats g) {
        if (!g.permissionGranted) return "未授權";
        if (!g.providerEnabled) return "未開啟";
        if (!g.hasFix) return "定位中…";
        return String.format(Locale.US, "%.1f km/h · ±%.0f m",
                g.speedKmh != null ? g.speedKmh : 0f,
                g.accuracyM != null ? g.accuracyM : 0f);
    }

    private void renderRecording() {
        RecordingViewModel.RecordingState r = recState;
        recordButton.setEnabled(!r.busy);
        recordButton.setText(r.recording ? "停止" : "開始");
        recordButton.setBackgroundResource(r.recording ? R.drawable.bg_record_stop : R.drawable.bg_record_start);

        if (r.recording) {
            long s = r.elapsedSec;
            timer.setText(String.format(Locale.US, "● REC %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60));
            timer.setVisibility(View.VISIBLE);
        } else {
            timer.setVisibility(View.GONE);
        }

        String msg = r.message != null ? r.message : (r.sessionId != null ? "Session " + r.sessionId : null);
        if (msg != null) {
            messageView.setText(msg);
            messageView.setVisibility(View.VISIBLE);
        } else {
            messageView.setVisibility(View.GONE);
        }
    }
}
