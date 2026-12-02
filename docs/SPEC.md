# RoadSense 資料蒐集規則（v1）

大專生研究計畫用 APP：手機固定在車上，同步蒐集 **路面影像、相機 FPS、震動（IMU）**，並附帶 GPS 以便把資料對回地圖位置。

> 本文件是「先定規則再寫程式」的依據。所有數值都集中在
> `app/src/main/java/com/roadsense/collector/RecordingConfig.java`，改規則時改那一個檔案即可，並同步更新本文件。

---

## 1. 蒐集項目與頻率

| 項目 | 來源 | 預設頻率 | 輸出檔 |
|---|---|---|---|
| 相機影格時間戳 | CameraX `ImageAnalysis`（後鏡頭，目標 720×1280 直向，實際依機型選最接近的，例如 960×1280） | 目標 30 fps，**每一格都記錄** | `frames.csv`（寬高欄位是相機原始方向，例如 1280×960） |
| 路面影像（JPEG） | 同上，抽樣存檔 | 每 500 ms 存 1 張（2 張/秒），品質 90 | `images/*.jpg` |
| 實際 FPS | 由影格時間戳計算（1 秒滑動視窗） | 每秒 1 筆 | `fps.csv` |
| 加速度計 | `TYPE_ACCELEROMETER`（含重力，m/s²） | 100 Hz | `acc.csv` |
| 陀螺儀 | `TYPE_GYROSCOPE`（rad/s） | 100 Hz | `gyro.csv` |
| GPS | `LocationManager.GPS_PROVIDER` | 1 Hz | `gps.csv` |
| 中繼資料 | 裝置、設定、感測器規格、統計 | 開始/結束各寫一次 | `meta.json` |

**為什麼這樣設定**
- 影像只抽樣存檔：30 fps 全存 JPEG 每分鐘會產生上千張、數百 MB，手機寫入也跟不上。時間戳每格都記，FPS 分析不受影響。
- 加速度用「含重力」的原始值：路面震動分析（RMS、頻譜、IRI 估計）需要原始訊號，去重力、濾波留到電腦端做，避免手機端處理不可回溯。
- 100 Hz 震動取樣：足以涵蓋車身主要震動頻段（約 0.5–30 Hz，Nyquist 50 Hz）。需要更高可改 `IMU_SAMPLING_PERIOD_US`（APP 已宣告 `HIGH_SAMPLING_RATE_SENSORS`）。

## 2. 時間同步規則（最重要）

- **所有 CSV 的時間欄位 `t_ns` 一律使用 `SystemClock.elapsedRealtimeNanos()` 時基**（開機後經過的奈秒數，不受改時間/時區影響）。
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
    ├── frames.csv   frame_idx,cam_ts_ns,recv_ns,width,height,saved_file
    ├── fps.csv      t_ns,fps
    ├── acc.csv      t_ns,ax,ay,az
    ├── gyro.csv     t_ns,gx,gy,gz
    ├── gps.csv      t_ns,utc_ms,lat,lon,alt_m,speed_mps,bearing_deg,h_acc_m
    └── images/
        └── 00000123_<cam_ts_ns>.jpg
```

- CSV：UTF-8、逗號分隔、第一列為欄名、無單位字串。缺值留空。
- 影像檔名 = `8 位數影格編號_相機時間戳`，可直接用 `frames.csv` 的 `saved_file` 欄對回。
- 取出資料：USB 接電腦，用 Android Studio「Device Explorer」或
  `adb pull /sdcard/Android/data/com.roadsense.collector/files/sessions`

## 4. 手機安裝規則（實驗 SOP）

1. 手機 **直向** 固定在擋風玻璃或儀表板支架（一般手機支架即可），**後鏡頭朝前方路面**，鏡頭看到的畫面下半部應為路面。
2. 支架要鎖緊，不可晃動（否則量到的是支架震動不是路面）。每次實驗用同一支架、同一位置，並拍照記錄安裝方式。
3. 手機感測器座標軸是固定在機身上的（不隨螢幕旋轉）：直拿時 X 朝右、Y 朝上、Z 朝螢幕外。
   APP 鎖定直向，手機直立安裝、螢幕朝駕駛時：**Y ≈ 朝上（路面垂直震動）、X ≈ 朝車子右側、Z ≈ 朝車尾**。
   支架通常有傾角，分析前用開頭靜止段的重力方向做軸校正。
4. 出發前在原地靜止 10 秒再開車（作為零點/校正段）；結束後也靜止 5 秒再按停止。
5. 接上車充；關閉省電模式；開啟 GPS。

## 5. 錄製流程規則（APP 行為）

- 開 APP 就會顯示預覽與即時數值（FPS、震動 RMS、GPS），但 **只有按下「開始」才寫檔**。
- 開始前檢查：
  - 相機權限必須允許（沒有就不能錄）。
  - 剩餘空間 ≥ 500 MB，否則拒絕開始。
  - 位置權限或 GPS 未開啟：可以錄，但畫面會警告，`gps.csv` 將為空。
- 錄製中：
  - 螢幕保持常亮；APP 鎖定直向。
  - 剩餘空間 < 200 MB 時自動停止。
  - 影像存檔佇列積壓（> 5 張等待寫入）時，該張略過不存並計入 `images_dropped`，不影響時間戳與 IMU 紀錄。
  - **APP 被切到背景或關螢幕 = 自動停止錄製**（v1 不做背景錄影，避免 Android 前景服務限制造成資料不完整）。
- 停止時：關閉所有檔案、更新 `meta.json`（結束時間、影格數、存檔張數、IMU 筆數、GPS 筆數）。

## 6. 即時顯示的指標

- **FPS**：過去 1 秒收到的影格數。
- **震動 RMS**：過去 1 秒加速度大小 |a| 的標準差（m/s²），等於去掉重力後的震動強度近似值。路面越差數值越大。
- **IMU 實際取樣率**：過去 1 秒收到的加速度/陀螺儀筆數（Hz），用來確認手機有達到設定頻率。
- **GPS**：速度（km/h）、水平精度（m）。

## 7. v1 不做、之後可擴充

- 背景錄影（前景服務）、依距離觸發拍照（例如每 5 公尺一張）、低速自動暫停。
- 固定短曝光以減少動態模糊（需 Camera2 手動曝光，各機型差異大）。
- 手機端即時路面分類（ML 模型）。
- 雲端上傳。
