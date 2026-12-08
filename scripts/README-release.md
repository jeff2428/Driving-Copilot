# Android 正式版發布

使用 JDK 17、Android SDK 35 與 Gradle Wrapper。先執行 `make.bat check`，再以 `gradlew.bat :app:assembleDebug` 建立測試版。Linux 對應指令為 `make check` 與 `sh gradlew :app:assembleDebug`。

正式 APK 的 keystore 由發布者在專案外建立並離線備份。設定 `ROADGUARD_KEYSTORE`（絕對路徑）、`ROADGUARD_KEY_ALIAS`、`ROADGUARD_STORE_PASSWORD`、`ROADGUARD_KEY_PASSWORD` ，另設置已獨立核對的 `ROADGUARD_SIGNER_SHA256`（正式 APK 憑證 SHA-256，64 個十六進位字元）。正式 APK 使用獨立的簽章金鑰。

```sh
keytool -genkeypair -keystore /secure/roadguard-release.jks -alias roadguard -keyalg RSA -keysize 3072 -validity 10000
```

在本機用 `gradlew.bat :app:assembleRelease` 建置，以 Android SDK 的 `apksigner verify --print-certs` 比對正式憑證指紋，並在測試機驗證安裝。GitHub v2.0.23 的套件名為 tw.roadguard.aegis、versionCode 25，使用 Android Debug 憑證。首次換正式簽章前，先通知使用者並提供設定與自訂點的備份／移轉指引。Android 會拒絕以新金鑰覆蓋現有 Debug 簽章安裝，應在測試裝置確認匯出、解除安裝、從 GitHub 重新安裝與還原，才可用 `--migrate-from-debug` 發布。後續版本以同一正式金鑰驗證覆蓋安裝。

`python scripts/publish_release.py --dry-run` 顯示流程。收到明確發版指令後才執行實際發布。GitHub Release 的版本固定下載網址與 SHA-256 會在 APK 上傳成功後寫入版本檔。若最後推送因遠端圖資更新遭拒，先同步遠端後再推送既有發布提交。
