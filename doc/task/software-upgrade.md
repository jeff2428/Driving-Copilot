# 行車助手升級任務

每項以 15–60 分鐘為單位。先完成第一批，再導入第二批，第三批以量測及相容性結果為準。每批以 `make.bat check` 驗收。

| ID／分鐘 | 依賴 | Allowed Files | 契約與 DoD | 測試 |
|---|---|---|---|---|
| UP-01／45 | — | 兩端 `HsuehshanTunnelClient`、`Models`、`VoiceAlertEngine`；Android `MainActivity.kt`、`OverlayDisplayState.kt`、`FloatingOverlayStateTest.kt`；iOS `MainView.swift`、`HsuehshanCardView.swift`、`LiveActivityManager.swift`；`tests/test_software_upgrade.py` | 方向資料、兩側速度與有效車道為輸入；回傳有效、過期、無資料。過期或缺資料時不帶車道、速度及時間，且不消耗播報機會。 | `make.bat test` |
| UP-02／45 | UP-01 | `scripts/update_taiwan_road_data.py`、`.github/workflows/auto_update_road_data.yml`、`cloud_data/manifest.json`、兩端三個雲端種子檔、`tests/test_software_upgrade.py` | 分別記錄來源成功與嘗試。失敗沿用上次驗證資料；合法空清單仍成功；兩端種子取自同一批。 | `make.bat test` |
| UP-03／45 | UP-02 | `OpenDataRepository.swift`、`TaiwanOpenDataRepository.kt`、`SettingsView.swift`、`MainActivity.kt`、`tests/test_software_upgrade.py` | 檢查雜湊與資料格式；異常時保留目前批次；持久寫入成功後切換。 | `make.bat check` |
| UP-04／50 | UP-01 | `app/build.gradle.kts`、`scripts/publish_release.py`、`scripts/README-release.md`、`AppUpdateManager.kt`、`tests/test_software_upgrade.py` | 缺金鑰、APK 套件／版本／簽章不符時停止發布；線上檢查失敗有明確訊息。正式簽章覆蓋測試須使用 GitHub 現行 APK。 | `make.bat check`、`apksigner verify` |
| UP-05／45 | UP-03 | 兩端 `radar_map.html`、`RadarMapView.swift`、`MainActivity.kt`、`AndroidManifest.xml`、`app/build.gradle.kts`、`tests/test_software_upgrade.py` | 外部文字以純文字渲染，橋接只接收內建主頁，圖磚走 HTTPS。 | `make.bat check`、模擬器地圖 |
| UP-06／45 | UP-05 | `TripTraceRecorder.kt`、`MainActivity.kt`、`AndroidManifest.xml`、`app/src/main/res/xml/` 備份及分享規則、`doc/privacy-policy.html` | 舊軌跡可受控遷移，新舊路徑均排除備份；分享前告知，經 URI 暫時授權；可刪除。 | `make.bat check`、模擬器分享 |
| UP-07／45 | UP-04 | `MainActivity.kt`、`RoadGuardService.kt`、`AppUpdateManager.kt`、`AdRevenueManager.kt`、`ProLicenseManager.kt`、`app/build.gradle.kts`、`AndroidManifest.xml`、`doc/privacy-policy.html`、`doc/store-listing.md`、`scripts/publish_release.py`、`tests/test_cockpit_upgrade.py` | 公開版直接同步且維持原設定；廣告、付款及會員名單不再進入公開流程。 | `make.bat check` |
| UP-08／60 | UP-01 | `scripts/generate_pbxproj.py`、`ios/RoadGuard.xcodeproj/`、`ios/RoadGuardLiveActivity/`、`LiveActivityManager.swift`、`Info.plist`、`SettingsView.swift`、`.github/workflows/build_ios.yml` | 將 Widget Extension 嵌入 App，與主程式共用 Attributes，CI 執行 Swift XCTest。 | `xcodebuild test` |
| UP-09／60 | UP-08 | `tests/fixtures/`、`app/src/test/java/tw/roadguard/aegis/service/`、`ios/RoadGuardTests/`、`RadarEngine.swift`、`scripts/generate_pbxproj.py`、`CameraLockTracker.kt`、`RoadGuardService.kt`、`RoadGuardOverlayIntegrationTest.kt` | 共用合成路線，報出警示目標、順序與次數；明列平台差異。 | `make.bat check`、`xcodebuild test` |
| UP-10／60 | UP-09 | `RadarEngine.swift`、`RadarMapView.swift`、`ios/RoadGuardTests/` | 記錄候選數、運算時間及更新次數，再以索引減少候選；警示輸出相同。 | 原生路線重播與效能基準 |
| UP-11／60 | UP-05、UP-07 | `MainActivity.kt`、`FloatingOverlayView.kt`、`OverlayDisplayState.kt`、`MainView.swift`、`SettingsView.swift`、兩端定位管理與狀態、Android 服務 | 保留座艙主視覺，先說明後請求權限，行車顯示固定位置，使用原生或內建圖示。 | Android / iOS 模擬器、無障礙畫面驗收 |
| UP-12／45 | UP-11 | `app/build.gradle.kts`、`app/src/androidTest/`、`.github/workflows/android-check.yml` | 相容性矩陣通過後才提高 target SDK，獨立一批交付。 | API 26 與升級目標裝置測試 |

## 實作與驗收界線

- 雪隧以來源的行向觀測時間計算；觀測逾五分鐘、時鐘超前或本機快取逾 25 秒視為過期。缺少來源時間、任一側速度或有效推薦車道視為無資料。兩種狀態均保留進洞狀態但不帶數值與推薦。
- 共用 CSV 重播的是 Kotlin / Swift 的原生通過判定。Android 另外有鎖定、折返、區間失去定位與雙目標測試。iOS 目前的引擎仍採單目標，雙目標仲裁與 Android 的區間推估、重啟復原仍需另行對齊。共用 CSV 的 GPS 與重啟案例只驗證通過閥值。
- 將 GitHub Android SDK 35 候選版放入 API 26 與 35 模擬器矩陣。正式設定保留 SDK 34，待這兩組測試及持有正式簽章的實機更新驗收後獨立升級。
- iOS 使用 Instruments Points of Interest 記錄候選數、運算區間與地圖更新事件。比較時用同一台實機、同一條路線及相同螢幕、網路與電源設定，記錄 p95、更新次數及耗電，並附上測量條件。
