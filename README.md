# SpeedBackup

Android 應用與資料備份工具，提供原生 App 介面、本地備份及 SMB／WebDAV 遠端備份。

<p align="center">
 <a href="https://deepwiki.com/YAWAsau/backup_script"><img src="https://deepwiki.com/badge.svg" alt="Ask DeepWiki" /></a>
 <a href="https://github.com/YAWAsau/backup_script/stargazers"><img src="https://img.shields.io/github/stars/YAWAsau/backup_script?label=stars&style=flat-square" /></a>
 <a href="https://github.com/YAWAsau/backup_script/releases"><img src="https://img.shields.io/github/downloads/YAWAsau/backup_script/total?style=flat-square" /></a>
 <a href="https://github.com/YAWAsau/backup_script/releases/latest"><img src="https://img.shields.io/github/v/release/YAWAsau/backup_script?label=release&style=flat-square" /></a>
 <a href="https://choosealicense.com/licenses/gpl-3.0"><img src="https://img.shields.io/github/license/YAWAsau/backup_script?label=License&style=flat-square" /></a>
 <a href="https://t.me/yawasau_script"><img src="https://img.shields.io/badge/Follow-Telegram-blue.svg?logo=telegram&style=flat-square" /></a>
</p>

<p align="center">
  <a href="https://github.com/YAWAsau/backup_script/releases/latest">下載最新版</a> ·
  <a href="docs/USER_GUIDE.md">使用指南</a> ·
  <a href="docs/FAQ.md">常見問題</a> ·
  <a href="RELEASE_NOTES.md">本次更新</a> · <a href="CHANGELOG.md">完整更新日誌</a>
</p>

## 特色

- **獨立 APK 執行與自動更新**：內嵌完整後端（Shell／Dex／Rust），無須手動解壓或透過終端執行 `start.sh`；內建 GitHub Release 新版檢測、簽章驗證與 Root 靜默升級。
- **應用、系統與媒體備份**：批次備份／恢復 APK、Split APK、應用資料、OBB、通話紀錄、簡訊、Wi-Fi 設定與自訂資料夾，並支援完整本機與遠端備份管理。
- **應用狀態與安全守護**：支援 SSAID、權限、AppOps 與電池策略備份還原；採 Rust daemon 獨占 UID 凍結守護與 `SettingsProvider` 安裝驗證策略。
- **本地與遠端**：支援 SMB／WebDAV、自動搜尋設備及串流備份／恢復；內建「速度測試」工具可實測本機 UFS 與遠端傳輸速率。
- **跳過未變更項目**：依版本、大小與狀態紀錄判斷是否需要重新備份；異常中斷遺留的暫存封存檔支援背景自動清理。
- **雙介面風格與原生繁簡**：支援 Material 3／Miuix 雙風格、深淺色、自訂桌布與液態玻璃；內建純 Rust OpenCC（`s2twp`／`tw2sp`）即時切換繁體／簡體地區用詞。
- **懸浮窗與跨版本接回**：提供系統懸浮窗即時進度與 Rust 權威 ETA；退至背景或跨版本重開皆可安全接回進行中的工作，並自動封存異常診斷包。

目前版本：**v1417**。本次新增與修復見 [發行說明](RELEASE_NOTES.md) 或 [GitHub Releases](https://github.com/YAWAsau/backup_script/releases/latest)。

## 開始使用

**需求：Android 9 以上、arm64 裝置及 Root 權限（Magisk／KernelSU／KernelSU Next／APatch）。**

1. 從 [Releases](https://github.com/YAWAsau/backup_script/releases/latest) 下載並安裝 `SpeedBackup-v*.apk`。
2. 開啟 SpeedBackup，依引導授予 Root 權限後即自動進入主介面。
3. 在「設定 → 備份設定」選擇備份位置與項目，儲存後到「功能」頁開始備份或恢復。

> **舊版腳本用戶遷移**：直接下載安裝新版獨立 APK 即可使用，既有的本機／遠端備份目錄與資料格式完全相容，無須透過舊版腳本執行線上更新。

GitHub 自動產生的 **Source code** 壓縮檔為原始碼，並非可安裝的手機執行包。完整操作說明見 [使用指南](docs/USER_GUIDE.md)。

## 文件

| 想了解的內容 | 文件 |
|---|---|
| 備份、恢復、遠端連線、外觀與更新 | [使用指南](docs/USER_GUIDE.md) |
| 進階設定欄位 | [設定檔參考](docs/CONFIGURATION.md) |
| 常見問題、日誌與核驗範圍 | [問題排查](docs/FAQ.md) |
| 後端分工、資料格式與相容性 | [架構說明](docs/ARCHITECTURE.md) |
| 從原始碼編譯 | [建置指南](BUILDING.md) · [來源範圍](docs/UPSTREAM_SOURCES.md) |

## 原始碼與建置

本專案已附帶 APK／Dex／Rust 所需的上游來源與依賴。依 [建置指南](BUILDING.md) 備妥工具後，直接執行 `./build.ps1`，即可依序建置 APK → Dex → Rust；Fork 可產生自己的簽章，無須另外還原上游包。

busybox、zstd、SMB、tar 的原始碼及建置目錄不包含在此包，`tools/` 必要執行檔仍保留。詳見 [來源範圍](docs/UPSTREAM_SOURCES.md)。

## 問題回報

請附上版本、重現步驟、截圖及 App 匯出的 `speed_debug` 除錯包。

- [GitHub Issues](https://github.com/YAWAsau/backup_script/issues)
- [Telegram 頻道](https://t.me/yawasau_script)
- QQ 群：`976613477`
- 酷安：[@落葉淒涼TEL](http://www.coolapk.com/u/2277637)

## 鳴謝

感謝所有提供程式碼、想法、測試與文件協助的貢獻者。

<details>
<summary>查看貢獻者與貢獻內容</summary>

App 內可從「關於 → 鳴謝」查看頭像與貢獻說明；說明跟隨繁簡語言，名稱保留原樣。

| 貢獻者 | 貢獻內容 |
|--------|----------|
| [kmou424](https://github.com/kmou424)(臭批老k) | 提供部分驗證函數思路 |
| skkk-10p | 提供早期 native static 支持 |
| 雨季少年 | 提供早期 Samba 構建與伺服器支持，遠端備份思路發起者 |
| h1jacker | 提供自動發現 WebDAV 方案，以及早期各種構建支持 |
| [雄氏老方](http://www.coolapk.com/u/665894)(屑老方) | 提供自動更新腳本方案 |
| [sakuradairong](https://github.com/sakuradairong)(雨季騷年/胖子老陳) | 新增 WebDAV / SMB 功能與測試 |
| [XayahSuSuSu](https://github.com/XayahSuSuSu) | 數據備份 App 作者，提供 SELinux context 與腳本早期 Dex 支持 |

`文檔編輯：Petit-Abba, YuKongA`

</details>

第三方元件及授權見 [開源授權說明](docs/OPEN_SOURCE_LICENSES.md)。

## 支持與授權

如果 SpeedBackup 對你有幫助，歡迎 [贊助支持](https://paypal.me/YAWAsau?country.x=TW&locale.x=zh_TW)。

本專案採用 [GNU GPL v3.0](LICENSE)，第三方元件依各自授權條款提供。
