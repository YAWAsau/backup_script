# 內附上游來源

本專案直接附帶建置 APK、Dex、Rust 所需的上游來源與依賴。Clone 或解壓完整專案後，依 [建置指南](../BUILDING.md) 執行 `./build.ps1`，不需要另外下載上游包、還原或上傳 Release 附件。

## 包含內容

- `rust/vendor/`：Rust 固定依賴及授權。
- `webview/third_party/`、`dex/third_party/`：APK／Dex 的第三方建置依賴。
- `third_party/opencc-phrases/`、`third_party/ui/`：簡繁轉換詞組及介面相關來源。
- `compat/`：原生相容性來源。
- 對應建置腳本、修補檔、授權與來源紀錄一併保留。

## 排除內容

`busybox/`、`zstd/`、`smb/`、`tar/`、`findutils/` 五個原始碼及建置目錄不納入此包。`tools/busybox`、`tools/zstd`、`tools/smbclient`、`tools/tar`、`tools/find` 必要執行檔仍保留。根目錄建置 APK → Dex → Rust 不需要這五份工具來源；本包不能用來重新編譯這五個工具。

既有工具的來源版本與授權紀錄仍保留於授權索引；如需重建或另行分發對應來源，可使用先前配套上游包中的五個目錄。

## 完整性與打包

`source-package.json` 列出全部隨附來源；`upstream-sources.json` 核對隨附上游的逐檔 SHA-256。歷史檔名 `restore_upstream.py` 現在只作本機完整性檢查，不下載、不解壓。

執行 `./package_source.ps1` 預設包含全部隨附上游來源。純源碼包不包含 `tools/` 執行檔；提交 GitHub 請使用完整專案包。SDK、NDK、JDK、Rust 工具鏈與 Gradle 平台依賴仍須按建置指南準備，首次建置可能連網。
