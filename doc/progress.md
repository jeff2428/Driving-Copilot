# 專案進度追蹤看板 (doc/progress.md)

## 專案狀態概覽 (Executive Status)
- **專案名稱**: 神盾路況行車助手 (TW-RoadGuard-Aegis)
- **當前版本**: v2.0.23 (Code: 25)
- **當前階段**: `Phase 5: 審查與驗收 (APPROVED)`
- **品質閘門狀態**: `✅ ALL PASS (make check: 31 Python + 36 Android Unit Tests, Parity, Swift Validation)`

---

## 階段進度檢驗點 (Phase Gates)

| 階段 | 狀態 | 核心產出物 | 驗證證據 |
| :--- | :--- | :--- | :--- |
| **Phase 0: 需求澄清** | `✅ PASS` | `doc/proposal.md`<br>`doc/open-questions.md` | 使用者確認 4 大核心決策，對標神盾規格確立 |
| **Phase 1: 專案初始化** | `✅ PASS` | `pyproject.toml`<br>`Makefile`<br>`make.bat`<br>`.pre-commit-config.yaml`<br>`tests/` (13 單元測試) | `make.bat check` (13 tests passed, exit code 0) |
| **Phase 2: 架構與契約設計** | `✅ PASS` | `doc/high-level-design.md`<br>`doc/data-contracts.md`<br>`doc/error-catalog.md` | 無需求缺口，契約與錯誤代碼矩陣已定稿 |
| **Phase 3: 任務拆解** | `✅ PASS` | `doc/task/core-features.md`<br>`doc/task/compliance.md`<br>`doc/task/police-hotspot.md`<br>`doc/traceability.md` | 拆解 6 項 15~60 分鐘之最小驗證任務 |
| **Phase 4: 實作迴圈** | `✅ PASS` | 核心程式碼與測試 (DR/SNAP/ARB/AUDIO/COMP/HOTSPOT/COCKPIT) | `make.bat check` (31 Python + 36 Android tests passed, exit code 0) |
| **Phase 5: 審查與驗收** | `✅ PASS` | Review Report & 驗收測試 | `make.bat check` (31 Python + 36 Android tests, parity, swift pass) |

---

## 執行任務清單 (Active Tasks Breakdown)

| 任務 ID | 模組 | 依賴 | 狀態 | 預估時間 | Allowed Files |
| :--- | :--- | :--- | :---: | :---: | :--- |
| **TASK-DR-01** | 隧道盲區慣性推估 | None | `✅ PASS` | 30 分鐘 | `IntervalSpeedTracker.kt`, `IntervalSpeedTrackerTest.kt`, `test_interval_dead_reckoning.py` |
| **TASK-SNAP-02**| 快照持久化與重啟還原 | TASK-DR-01 | `✅ PASS` | 40 分鐘 | `IntervalSpeedTracker.kt`, `RoadGuardService.kt`, `IntervalSpeedTrackerTest.kt` |
| **TASK-ARB-03** | 超速優先警報仲裁器 | None | `✅ PASS` | 35 分鐘 | `AlertArbitrator.kt`, `CameraAlertPolicy.kt`, `CameraAlertPolicyTest.kt`, `test_arbitration.py` |
| **TASK-AUDIO-04**| 通話焦點與漸近逼近音 | TASK-ARB-03 | `✅ PASS` | 45 分鐘 | `VoiceAlertEngine.kt`, `FloatingOverlayView.kt`, `RoadGuardService.kt`, `FloatingOverlayStateTest.kt` |
| **TASK-COMP-05**| 商店上架合規與法規文檔 | None | `✅ PASS` | 25 分鐘 | `doc/privacy-policy.html`, `doc/store-listing.md`, `AndroidManifest.xml` |
| **TASK-HOTSPOT-01**| 國道警察常出沒點智慧預警 | TASK-ARB-03 | `✅ PASS` | 40 分鐘 | `CameraAlertPolicy.kt`, `AlertArbitrator.kt`, `OverlayDisplayState.kt`, `FloatingOverlayView.kt`, `RoadGuardService.kt`, `CameraAlertPolicyTest.kt`, `test_police_hotspot.py` |
| **TASK-COCKPIT-02**| 科技座艙玻璃擬態美化、懸浮膠囊升級與效能優化 | TASK-DR-01, TASK-ARB-03, TASK-AUDIO-04, TASK-HOTSPOT-01 | `✅ PASS` | 60 分鐘 | `Models.kt`, `IntervalSpeedTracker.kt`, `OverlayDisplayState.kt`, `FloatingOverlayView.kt`, `VoiceAlertEngine.kt`, `RoadGuardService.kt`, `MainActivity.kt`, `ProLicenseManager.kt`, `app/build.gradle.kts`, `scripts/publish_release.py`, `radar_map.html`, `FloatingOverlayStateTest.kt`, `test_cockpit_upgrade.py` |
| **TASK-HOT-02** | 警察駐點的兩階段播報與顯示 | None | `✅ PASS` | 25 分鐘 | `CameraAlertPolicy.kt`, `OverlayDisplayState.kt`, `AlertArbitrator.kt`, `CameraAlertPolicyTest.kt`, `FloatingOverlayStateTest.kt` |
| **TASK-CURVE-01/03/04** | 彎道測速鎖定追蹤器、確認通過才叮咚、距離趨勢判斷 | None | `✅ PASS` | 60 分鐘 | `CameraLockTracker.kt`, `RoadGuardService.kt`, `CameraAlertPolicy.kt`, `VoiceAlertEngine.kt`, `CurveScenarioTest.kt`, `SyntheticRoad.kt`, `CameraAlertPolicyTest.kt` |
| **TASK-OSM-00** | 測速點穩定 ID (`cameraKey`) | None | `✅ PASS` | 25 分鐘 | `scripts/update_taiwan_road_data.py`, `TaiwanOpenDataRepository.kt`, `tests/test_camera_key.py`, `CameraKeyTest.kt` |
| **TASK-OSM-01** | OpenStreetMap 接近路段建檔腳本與合成道路驗證 | TASK-OSM-00 | `✅ PASS` | 45 分鐘 | `scripts/build_approach_paths.py`, `tests/test_build_approach_paths.py`, `tests/fixtures/osm/synthetic_roads.osm`, `pyproject.toml` |
| **TASK-OSM-02** | 接上圖資工作流程與 ODbL 授權文件 | TASK-OSM-01 | `✅ PASS` | 20 分鐘 | `.github/workflows/auto_update_road_data.yml`, `cloud_data/LICENSE-ODbL.md` |
| **TASK-OSM-03** | App 端接近路段載入、快取、折線解碼與格網索引 | TASK-OSM-02 | `✅ PASS` | 35 分鐘 | `ApproachPathRepository.kt`, `TaiwanOpenDataRepository.kt`, `ApproachPathRepositoryTest.kt` |
| **TASK-OSM-04** | 沿路段比對並接上鎖定追蹤器（含高架／平面全提醒） | TASK-OSM-03, TASK-CURVE-03 | `✅ PASS` | 45 分鐘 | `PathMatcher.kt`, `CameraLockTracker.kt`, `RoadGuardService.kt`, `PathMatcherTest.kt`, `CurveScenarioTest.kt` |
| **TASK-OSM-05** | OpenStreetMap ODbL 出處標示 | TASK-OSM-03 | `✅ PASS` | 20 分鐘 | `MainActivity.kt`, `radar_map.html`, `doc/privacy-policy.html`, `doc/store-listing.md` |
| **TASK-CURVE-05** | 行車軌跡記錄開關、匯出分享與重播測試 | TASK-CURVE-01 | `✅ PASS` | 30 分鐘 | `TripTraceRecorder.kt`, `RoadGuardService.kt`, `MainActivity.kt`, `CurveScenarioTest.kt` |
| **TASK-MULTI-01** | 選出同時提醒的測速點群組（純函式與 60m 合併） | None | `✅ PASS` | 30 分鐘 | `CameraAlertQueue.kt`, `CameraAlertQueueTest.kt`, `Models.kt` |
| **TASK-MULTI-02** | 雷達接上警示佇列，每支各自追蹤通過與生效速限 | TASK-MULTI-01 | `✅ PASS` | 30 分鐘 | `RoadGuardService.kt`, `Models.kt` |
| **TASK-MULTI-03** | 兩支測速合併語音播報與第二組階段記憶連動 | TASK-MULTI-02 | `✅ PASS` | 25 分鐘 | `CameraAlertPolicy.kt`, `VoiceAlertEngine.kt`, `CameraAlertPolicyTest.kt` |
| **TASK-MULTI-04** | 懸浮窗與主畫面同時顯示兩支（含低速限警示色） | TASK-MULTI-02 | `✅ PASS` | 30 分鐘 | `OverlayDisplayState.kt`, `FloatingOverlayView.kt`, `MainActivity.kt`, `FloatingOverlayStateTest.kt` |
| **TASK-MULTI-05** | 模擬試駕情境：國道一號南下連續兩支測速 | TASK-MULTI-04 | `✅ PASS` | 20 分鐘 | `RoadGuardService.kt`, `MainActivity.kt` |

---

## 待執行與近期驗證指令 (Verified Commands)
- `cmd /c make.bat check` -> **PASS (31 Python unit tests, 36 Android unit tests, test_parity, validate_swift, exit code 0)**

## 整體升級

- 優先順序為行車資訊與發行安全、原生警示驗證與隱私、座艙與效能。任務及契約見 [software-upgrade.md](task/software-upgrade.md)。
- 前次盤點基準為 36 個 Python 測試、Android JUnit 78 項（Gradle 快取）、13 個 Swift 來源檔結構檢查。iOS 編譯和實機效能待驗證。
- 本輪已執行 `make.bat check`，Python 41 項、Android JUnit 79 項，Swift 15 個來源檔結構檢查，結束碼 0。另已建置 Debug 與 Android 儀器測試 APK。兩端地圖的彈出資訊已用含特殊字元的道路文字驗證。
- Android API 34 唯讀模擬器執行儀器測試，輸出 `OK (9 tests)`。已驗證候選 Manifest 的 target SDK 35，並恢復預設 SDK 34 建置設定。
- Android 已檢視首次啟動待機頁、線上圖磚及橫向日夜配置。橫向控制改為單列後三顆按鈕完整可見，並重跑 `make.bat check` 和 `:app:assembleDebug` 通過。弱連線下部分底圖圖磚仍留空。
- 已下載 GitHub v2.0.23 發行 APK，並核對清單 SHA-256、套件 tw.roadguard.aegis、versionCode 25 與 Android Debug 憑證。未配置正式金鑰時 `:app:assembleRelease` 已確認拒絕封裝。換簽流程見 [發布說明](../scripts/README-release.md)。
- iOS Xcode／即時動態、Android API 26／35 候選測試、正式簽章安裝及實車耗電與警示仍待驗收。正式 Android 維持 target SDK 34。
