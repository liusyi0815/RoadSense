package com.roadsense.collector.session;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import com.roadsense.collector.BuildConfig;
import com.roadsense.collector.RecordingConfig;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 一次錄製 = 一個資料夾。time 欄位給人看，對齊計算用 t_ns；t_ns 都是 SystemClock.elapsedRealtimeNanos() 時基。
 * 檔案格式見 docs/SPEC.md 第 3 節。
 */
public class RecordingSession {
    /** 年-月-日, 時:分:秒:毫秒，使用手機的時區。DateTimeFormatter 可以跨執行緒共用。 */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd, HH:mm:ss:SSS", Locale.US);

    public final String id;
    public final File dir;

    public final long startWallMs = System.currentTimeMillis();
    public final long startElapsedNs = SystemClock.elapsedRealtimeNanos();

    public final AsyncCsvWriter frames;
    public final AsyncCsvWriter fps;
    public final AsyncCsvWriter acc;
    public final AsyncCsvWriter gyro;
    public final AsyncCsvWriter compass;
    public final AsyncCsvWriter gps;

    private RecordingSession(String id, File dir) throws IOException {
        this.id = id;
        this.dir = dir;
        frames = new AsyncCsvWriter(new File(dir, "frames.csv"), "time,frame_idx,width,height,video_file,video_time_s,cam_ts_ns,recv_ns");
        fps = new AsyncCsvWriter(new File(dir, "fps.csv"), "time,fps,t_ns");
        acc = new AsyncCsvWriter(new File(dir, "acc.csv"), "time,ax,ay,az,t_ns");
        gyro = new AsyncCsvWriter(new File(dir, "gyro.csv"), "time,gx,gy,gz,t_ns");
        compass = new AsyncCsvWriter(new File(dir, "compass.csv"), "time,heading_deg,mx,my,mz,accuracy,t_ns");
        gps = new AsyncCsvWriter(new File(dir, "gps.csv"), "time,lat,lon,alt_m,speed_mps,bearing_deg,h_acc_m,utc_ms,t_ns");
    }

    /**
     * 把 t_ns 換成 CSV 的 time 欄位。以按下「開始」時的手機時鐘為準再往後推算，
     * 所以錄影中途系統校時也不會讓時間跳動。格式裡有逗號，因此要加引號。
     */
    public String time(long elapsedNs) {
        return '"' + formatWall(startWallMs + Math.floorDiv(elapsedNs - startElapsedNs, 1_000_000L)) + '"';
    }

    private static String formatWall(long wallMs) {
        return TIME_FORMAT.format(Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()));
    }

    public static File sessionsRoot(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        return new File(base, "sessions");
    }

    public static RecordingSession create(Context context) throws IOException {
        String id = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File dir = new File(sessionsRoot(context), id);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("無法建立資料夾 " + dir);
        return new RecordingSession(id, dir);
    }

    /** 寫入 meta.json；開始時寫一次（endWallMs = null）、結束時再覆寫一次（含統計）。 */
    public void writeMeta(Map<String, JSONObject> sections, Long endWallMs) throws IOException {
        try {
            JSONObject root = new JSONObject();
            root.put("session_id", id);
            root.put("app_version", BuildConfig.VERSION_NAME);
            root.put("start_time", formatWall(startWallMs));
            root.put("start_wall_ms", startWallMs);
            root.put("start_wall_iso", isoUtc(startWallMs));
            root.put("start_elapsed_ns", startElapsedNs);
            if (endWallMs != null) {
                root.put("end_time", formatWall(endWallMs));
                root.put("end_wall_ms", endWallMs);
                root.put("end_wall_iso", isoUtc(endWallMs));
                root.put("duration_s", (endWallMs - startWallMs) / 1000.0);
            }
            root.put("time_zone", ZoneId.systemDefault().getId());
            root.put("time_base", "SystemClock.elapsedRealtimeNanos");

            JSONObject device = new JSONObject();
            device.put("manufacturer", Build.MANUFACTURER);
            device.put("model", Build.MODEL);
            device.put("android_sdk", Build.VERSION.SDK_INT);
            device.put("android_release", Build.VERSION.RELEASE);
            root.put("device", device);

            JSONObject config = new JSONObject();
            config.put("target_fps", RecordingConfig.TARGET_FPS);
            config.put("video_size_requested", RecordingConfig.VIDEO_WIDTH + "x" + RecordingConfig.VIDEO_HEIGHT);
            config.put("video_bit_rate", RecordingConfig.VIDEO_BIT_RATE);
            config.put("video_segment_ms", RecordingConfig.VIDEO_SEGMENT_MS);
            config.put("imu_sampling_period_us", RecordingConfig.IMU_SAMPLING_PERIOD_US);
            config.put("compass_sampling_period_us", RecordingConfig.COMPASS_SAMPLING_PERIOD_US);
            config.put("gps_interval_ms", RecordingConfig.GPS_INTERVAL_MS);
            root.put("config", config);

            JSONObject rows = new JSONObject();
            rows.put("frames", frames.getRowCount());
            rows.put("fps", fps.getRowCount());
            rows.put("acc", acc.getRowCount());
            rows.put("gyro", gyro.getRowCount());
            rows.put("compass", compass.getRowCount());
            rows.put("gps", gps.getRowCount());
            root.put("rows", rows);

            for (Map.Entry<String, JSONObject> e : sections.entrySet()) {
                root.put(e.getKey(), e.getValue());
            }

            try (OutputStream out = new FileOutputStream(new File(dir, "meta.json"))) {
                out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    public void closeWriters() {
        frames.close();
        fps.close();
        acc.close();
        gyro.close();
        compass.close();
        gps.close();
    }

    private static String isoUtc(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }
}
