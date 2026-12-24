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

## 把錄影複製到電腦
先在 APP 按「停止」，用 USB 接上電腦並解鎖手機。每個資料夾是一次錄影，名稱是開始時間，例如 `20261225_001516`。

**方法一：檔案總管**
1. 手機下拉通知，點 USB 那一則，選「檔案傳輸」。
2. 電腦打開「本機」→ 你的手機 → 依上面的路徑進到 `sessions`。
3. 把整個錄影資料夾複製到電腦。

**方法二：指令一次全部複製**

手機要開啟 USB 偵錯。在 Android Studio 的 Terminal（`Alt + F12`）或 PowerShell 執行：
```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\Documents\RoadSense_data" | Out-Null; & "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.roadsense.collector/files/sessions "$env:USERPROFILE\Documents\RoadSense_data"
```
完成後檔案在「文件\RoadSense_data\sessions」。先確認影片能播放，再刪除手機上的檔案。

## 轉成 Excel
需要 Python。第一次使用先安裝套件：
```powershell
pip install openpyxl
```
在專案資料夾執行，把最後的資料夾名稱換成要轉換的錄影（也可以是 `.zip`）：
```powershell
python tools/convert_session.py "$env:USERPROFILE\Documents\RoadSense_data\sessions\20261225_001516"
```
會在錄影資料夾旁邊產生 `<名稱>_整理版.xlsx`，原始檔不會更動。同名的整理版會被覆蓋。

不要用 Excel 開啟原始 CSV 後再存檔，`t_ns` 會變成 `7.4E+13` 而失去精確度。
