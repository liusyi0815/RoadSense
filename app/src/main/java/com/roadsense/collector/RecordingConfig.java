package com.roadsense.collector;

/**
 * 所有資料蒐集規則集中在這裡。改這裡的數值時，請同步更新 docs/SPEC.md。
 */
public final class RecordingConfig {
    private RecordingConfig() {}

    // ---- 相機 ----
    /**
     * 影片解析度（長邊 x 短邊，實際會選最接近的支援解析度）。
     * APP 鎖直向，影片播放時會轉正成直的（短邊為寬）。
     */
    public static final int VIDEO_WIDTH = 1280;
    public static final int VIDEO_HEIGHT = 960;

    /** 目標相機幀率；會從裝置支援的 AE FPS 範圍挑最接近的。 */
    public static final int TARGET_FPS = 30;

    /** H.264 位元率。6 Mbps 約每小時 2.7 GB。 */
    public static final int VIDEO_BIT_RATE = 6_000_000;

    /** 每隔多久換一個影片檔（毫秒）。APP 意外關閉時最多損失最後一段。 */
    public static final long VIDEO_SEGMENT_MS = 10 * 60 * 1_000L;

    // ---- IMU ----
    /** 加速度計 / 陀螺儀取樣週期（微秒）。10_000 = 100 Hz。 */
    public static final int IMU_SAMPLING_PERIOD_US = 10_000;

    /** 羅盤（磁力計）取樣週期（微秒）。20_000 = 50 Hz。 */
    public static final int COMPASS_SAMPLING_PERIOD_US = 20_000;

    // ---- GPS ----
    public static final long GPS_INTERVAL_MS = 1_000L;

    // ---- 儲存空間 ----
    /** 剩餘空間低於此值不允許開始錄製。 */
    public static final long MIN_FREE_MB_TO_START = 500L;

    /** 錄製中剩餘空間低於此值自動停止。 */
    public static final long MIN_FREE_MB_WHILE_RECORDING = 200L;

    // ---- 即時統計 ----
    /** FPS、震動 RMS、取樣率等即時指標的統計視窗。 */
    public static final long STATS_WINDOW_MS = 1_000L;
}
