# RoadSense 資料蒐集規則（v0.4.0）

大專生研究計畫用 APP：手機固定在車上，同步蒐集 **路面影片、加速度、角速度、羅盤**，並附帶 GPS 以便把資料對回地圖位置。

> 本文件是「先定規則再寫程式」的依據。所有數值都集中在
> `app/src/main/java/com/roadsense/collector/RecordingConfig.java`，改規則時改那一個檔案即可，並同步更新本文件。

---

## 1. 蒐集項目與頻率

| 項目 | 來源 | 預設頻率 | 輸出檔 |
|---|---|---|---|
| 相機影格時間戳 | CameraX `ImageAnalysis`（後鏡頭，目標 960×1280 直向，實際依機型選最接近的） | 目標 30 fps，**每一格都記錄** | `frames.csv`（寬高欄位是相機原始方向，例如 1280×960） |
| 路面影片（H.264 MP4，無聲音） | 同上，每一格都編碼 | 30 fps、6 Mbps（約 2.7 GB/小時），每 10 分鐘換一個檔 | `video_000.mp4`、`video_001.mp4`… |
| 實際 FPS | 由影格時間戳計算（1 秒滑動視窗） | 每秒 1 筆 | `fps.csv` |
| 加速度計 | `TYPE_ACCELEROMETER`（含重力，m/s²） | 100 Hz | `acc.csv` |
| 角速度（陀螺儀） | `TYPE_GYROSCOPE`（rad/s） | 100 Hz | `gyro.csv` |
| 羅盤 | `TYPE_MAGNETIC_FIELD`（µT）＋ `TYPE_ROTATION_VECTOR` 換算方位角 | 50 Hz | `compass.csv` |
| GPS | `LocationManager.GPS_PROVIDER` | 1 Hz | `gps.csv` |
| 中繼資料 | 裝置、設定、感測器規格、統計 | 開始/結束各寫一次 | `meta.json` |

**為什麼這樣設定**
- 用影片不用定時拍照：每一格都保留，不會剛好錯過坑洞。APP 自己編碼，才能知道每一格的相機時間戳對應影片第幾秒。
- 不錄聲音：研究用不到，也避免錄到路人對話。
- 每 10 分鐘分段：MP4 要正常關檔才能播放，APP 意外關閉時最多損失最後一段。
- 羅盤方位角用「後鏡頭朝向」而不是手機頂端，手機直立或傾斜時才等於行進方向。0 = 磁北（不是地圖正北）。
- 加速度用「含重力」的原始值：路面震動分析（RMS、頻譜、IRI 估計）需要原始訊號，去重力、濾波留到電腦端做，避免手機端處理不可回溯。
- 100 Hz 震動取樣：足以涵蓋車身主要震動頻段（約 0.5–30 Hz，Nyquist 50 Hz）。需要更高可改 `IMU_SAMPLING_PERIOD_US`（APP 已宣告 `HIGH_SAMPLING_RATE_SENSORS`）。

## 2. 時間同步規則（最重要）

- **每個 CSV 的第一欄 `time` 是可讀時間**，格式 `年-月-日, 時:分:秒:毫秒`，例如 `2026-12-25, 00:15:16:123`（手機時區）。
  以按下「開始」時的手機時鐘為準往後推算；手機時鐘可能和 GPS 差約 1 秒，要和其他儀器對時請用 `tools/convert_session.py` 產生的 `time_tw`（已用 GPS 校正）。
- **最後一欄 `t_ns` 用來精確對齊與計算**，一律使用 `SystemClock.elapsedRealtimeNanos()` 時基**（開機後經過的奈秒數，不受改時間/時區影響）。
  - IMU：`SensorEvent.timestamp`（Android 上即 elapsedRealtime 時基）。
  - GPS：`Location.elapsedRealtimeNanos`。
  - 相機：同時記錄 `cam_ts_ns`（相機感光時間戳）與 `recv_ns`（APP 收到影格的 elapsedRealtime）。
    `meta.json` 的 `camera.timestamp_source` 若為 `REALTIME`，`cam_ts_ns` 可直接與 IMU 對齊；若為 `UNKNOWN`，請改用 `recv_ns` 對齊（會有數十毫秒延遲）。
- 換算成真實時間（UTC）：
  `utc_ms = meta.start_wall_ms + (t_ns - meta.start_elapsed_ns) / 1e6`

## 3. 檔案結構與格式

儲存在 APP 專屬外部空間（不需儲存權限）：

```
/sdcard/Android/data/com.roadsense.collector/files/sessions/
└── 20261202_143015/          ← 每次按「開始」建立一個 session，名稱 = 開始時間
    ├── meta.json
    ├── frames.csv   time,frame_idx,width,height,video_file,video_time_s,cam_ts_ns,recv_ns
    ├── fps.csv      time,fps,t_ns
    ├── acc.csv      time,ax,ay,az,t_ns
    ├── gyro.csv     time,gx,gy,gz,t_ns
    ├── compass.csv  time,heading_deg,mx,my,mz,accuracy,t_ns
    ├── gps.csv      time,lat,lon,alt_m,speed_mps,bearing_deg,h_acc_m,utc_ms,t_ns
    └── video_000.mp4、video_001.mp4…
```

- CSV：UTF-8、逗號分隔、第一列為欄名、無單位字串。缺值留空。`time` 內含逗號，所以有加引號；用程式讀取時請用 CSV 函式庫，不要直接用逗號切開。
- v0.3.0 以前沒有 `time` 欄位，且 `t_ns` 在第一欄。請依欄名而不是欄位順序讀取。
- `video_file`、`video_time_s`：這一格在哪個影片檔、從該檔開頭算起第幾秒。兩欄留空代表這一格沒有錄進影片。
- `compass.csv` 的 `accuracy`：3 高、2 中、1 低、0 不可靠。低於 2 時先把手機在空中畫 8 字校正。
- v0.2.0 以前的錄影是 `images/*.jpg` 照片，`frames.csv` 欄位為 `saved_file`，且沒有 `compass.csv`。`tools/convert_session.py` 兩種都能轉。
- 取出資料：USB 接電腦，用 Android Studio「Device Explorer」或
  `adb pull /sdcard/Android/data/com.roadsense.collector/files/sessions`

## 4. 手機安裝規則（實驗 SOP）

1. 手機 **直向** 固定在擋風玻璃或儀表板支架（一般手機支架即可），**後鏡頭朝前方路面**，鏡頭看到的畫面下半部應為路面。
2. 支架要鎖緊，不可晃動（否則量到的是支架震動不是路面）。每次實驗用同一支架、同一位置，並拍照記錄安裝方式。
3. 手機感測器座標軸是固定在機身上的（不隨螢幕旋轉）：直拿時 X 朝右、Y 朝上、Z 朝螢幕外。
   APP 鎖定直向，手機直立安裝、螢幕朝駕駛時：**Y ≈ 朝上（路面垂直震動）、X ≈ 朝車子右側、Z ≈ 朝車尾**。
   支架通常有傾角，分析前用開頭靜止段的重力方向做軸校正。
4. 出發前在原地靜止 10 秒再開車（作為零點/校正段）；結束後也靜止 5 秒再按停止。
5. 不要用磁吸式手機架（磁鐵會讓羅盤失準）。
6. 接上車充；關閉省電模式；開啟 GPS。

## 5. 錄製流程規則（APP 行為）

- 開 APP 就會顯示預覽與即時數值（FPS、震動 RMS、GPS），但 **只有按下「開始」才寫檔**。
- 開始前檢查：
  - 相機權限必須允許（沒有就不能錄）。
  - 剩餘空間 ≥ 500 MB，否則拒絕開始。
  - 位置權限或 GPS 未開啟：可以錄，但畫面會警告，`gps.csv` 將為空。
- 錄製中：
  - 螢幕保持常亮；APP 鎖定直向。
  - 剩餘空間 < 200 MB 時自動停止。
  - 編碼器來不及時，該格不進影片並計入 `video_frames_dropped`，不影響時間戳與感測器紀錄。
  - **APP 被切到背景或關螢幕 = 自動停止錄製**（v1 不做背景錄影，避免 Android 前景服務限制造成資料不完整）。
- 停止時：關閉所有檔案、更新 `meta.json`（結束時間、影片秒數、影格數、各感測器筆數）。

## 6. 即時顯示的指標

- **FPS**：過去 1 秒收到的影格數。
- **震動 RMS**：過去 1 秒加速度大小 |a| 的標準差（m/s²），等於去掉重力後的震動強度近似值。路面越差數值越大。
- **IMU 實際取樣率**：過去 1 秒收到的加速度/陀螺儀筆數（Hz），用來確認手機有達到設定頻率。
- **羅盤**：後鏡頭朝向的方位角（磁北 0°、東 90°）。
- **GPS**：速度（km/h）、水平精度（m）。

## 7. v1 不做、之後可擴充

- 背景錄影（前景服務）、低速自動暫停。
- 固定短曝光以減少動態模糊（需 Camera2 手動曝光，各機型差異大）。
- 手機端即時路面分類（ML 模型）。
- 雲端上傳。
