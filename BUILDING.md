# 從原始碼建置

完整專案已包含 APK／Dex／Rust 所需上游來源、依賴、建置腳本與 patch；不需要另外下載或還原上游 ZIP。來源範圍見 [內附上游說明](docs/UPSTREAM_SOURCES.md)。

## 環境與建置

Windows：PowerShell、Python 3.13、JDK 21+、Android SDK 37.2／Build Tools 37.0.0、NDK r30 `30.0.16248370`、Rust 1.100.0 與 `aarch64-linux-android` target。工具鏈版本見 `ci/toolchain.json` 與 `rust-toolchain.toml`。首次建置仍可能下載 Gradle 與 Android 平台依賴。

```powershell
./build.ps1 -JavaHome 'C:/path/to/jdk-21' -SdkRoot 'C:/path/to/Android/Sdk' -Ndk 'C:/path/to/ndk/30.0.16248370'
```

若已設定 `JAVA_HOME`、`ANDROID_HOME` 等環境，可直接執行 `./build.ps1`。流程先檢查隨附來源，再編譯 Dex 與 Rust，同步 `tools/` 後打包並簽署 APK。`-Offline` 需預先備妥依賴快取。

發行檔為 `webview/out/SpeedBackup-v<版本>.apk`，內含 `dex/classes.dex`、`rust/out/speednative`、工具與預設配置。busybox、zstd、SMB、tar、find 不在此建置流程，其必要執行檔沿用 `tools/` 內版本，本包不包含這五個工具的來源。

## 簽章

首次建置會在使用者目錄 `.speedbackup/signing/` 建立自己的簽章，亦可使用 `-SigningDir` 指定位置。後續更新請保留同一組簽章；私鑰與密碼不要提交 Git。自己的簽章不能直接覆蓋安裝原作者簽章的 APK。CI 使用暫存簽章供建置驗證。

## 提交與打包

完整專案包可直接提交 GitHub，包含 `tools/` 必要執行檔及全部隨附來源。版本由 `versions.properties` 管理；修改程式後應重新建置相應元件，保持嵌入 APK、Dex 與 Rust 產物一致。

```powershell
./package_source.ps1
python ci/check_whitespace.py
python ci/check_repository.py check
```

`package_source.ps1` 預設產生包含隨附上游的純源碼包，核對來源清單、固定雜湊及 ZIP 位元組；純源碼包不包含手機執行工具，不能當作完整 GitHub 專案包。`-WithUpstream` 保留為相容參數，結果相同。

Rust 依賴固定於 `Cargo.lock` 與 `rust/vendor/`；手動執行 Cargo 時請切到 `rust/`，以讀取 `.cargo/config.toml`。
# Reviewed APK releases

`ci/release.py` is the local entry point for single-APK releases. Build order is version/capability generation, optional
license metadata refresh, Dex, Rust, APK signing, then repository verification. Signing
uses the explicitly supplied existing directory.

```powershell
python ci/release.py build --logs ../release-evidence/build --java-home $env:JAVA_HOME --signing-dir C:/path/to/existing-signing --license-metadata C:/path/to/webview-licenses.json C:/path/to/dex-licenses.json
python ci/release.py review --claude-exe C:/path/to/claude.cmd --prompt ../release-evidence/review-prompt.txt --output ../release-evidence/review.json
python ci/release.py package --logs ../release-evidence/build --review ../release-evidence/review.json --output ../deliverables
```

The review prompt specifies scope and completed test evidence. Packaging requires
an explicit APPROVED result and the exact source/artifact snapshot verified by
both build and review. Later edits invalidate that evidence. Packaging writes the signed APK into the selected output directory and prints its SHA-256 digest.

`ci/capabilities.json` owns static Dex capability declarations and Rust consumer
contracts; regenerate with `python ci/generate_capabilities.py`. Runtime probes
and capability result checks remain mandatory. Add new source files to
`source-package.json` before building.

From v1201, bundled speedscan backup planning commands accept one `BACKUP_MODE`
argument instead of the former three mode/user/OBB flags. Deploy Shell, Dex and
native artifacts together; the `speedscan.backup_scope_single.v1` gate rejects
older native interfaces. Per-row APK-only and existing package exclusions remain.
