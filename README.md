# RoadSense

蒐集路面影片、加速度、角速度、羅盤、GPS 與相機 FPS 的 Android APP。

- 資料蒐集規則：[docs/SPEC.md](docs/SPEC.md)
- 規則數值：`app/src/main/java/com/roadsense/collector/RecordingConfig.java`

## 開啟與執行
1. Android Studio → **Open** → 選這個 `RoadSense` 資料夾。
2. 手機開啟「開發人員選項 → USB 偵錯」，接上電腦，按 ▶ Run。
3. 第一次開啟允許「相機」與「位置」權限。

環境：**Java**（app 程式全部是 Java，畫面用 XML 版面）、AGP 8.13.2、Gradle 8.13、CameraX 1.4.2、minSdk 26、targetSdk 36。
`build.gradle.kts` 是 Gradle 設定檔的格式（Android Studio 預設），不影響 app 用 Java 撰寫。
Gradle daemon 透過 `gradle/gradle-daemon-jvm.properties` 固定使用 JDK 21（Gradle 8.13 無法跑在 JDK 25 上）。

## 程式結構
```
collector/
├── MainActivity.java          畫面、權限；onStart 開始監看、onStop 自動停止錄製
├── RecordingConfig.java       所有規則數值
├── RecordingViewModel.java    開始/停止錄製、空間檢查
├── camera/CameraRecorder.java 預覽 + ImageAnalysis：FPS
├── camera/VideoEncoder.java   影格編成 MP4，並寫 frames.csv（每一格對應影片第幾秒）
├── sensor/ImuRecorder.java    加速度/角速度/羅盤 → acc.csv / gyro.csv / compass.csv、震動 RMS
├── location/GpsRecorder.java  GPS → gps.csv
└── session/                   session 資料夾、meta.json、背景 CSV 寫入
res/layout/activity_main.xml   畫面版面（直向）
```

## 檔案路徑
```
內部共用儲存空間/Android/data/com.roadsense.collector/files/sessions/
```
或 Android Studio → View → Tool Windows → **Device Explorer**。
