# MD3E 本機網頁配色與動畫（v975）

維持既有 Rust loopback 網頁與 classes.dex，不新增 APK、模組、CDN 或網路色盤服務。

色盤依 KernelSU 75e179d378d7aaa0de8946358a3384444c3e36b0 的預設流程：Android 系統動態 primary 作 seed、TonalSpot、SPEC_2025、PHONE、對比 0。不是讀取已安裝 KernelSU 的私有設定。API 34+ 使用 system_primary_light/dark，31–33 使用 system_accent1_600/200。讀取 com.android.shell 的 framework overlay 資源，避免 Resources.getSystem 裸行程只取得預設色。舊系統或資源不可用採備援種子；網頁保留可用的固定配色，動態讀取失敗不阻擋編輯。

每個編輯器頁面在切換 MD3E／重新取得前景時更新；可見期間每分鐘刷新一次，前後端均節流至少 10 秒。色盤請求不延長 15 分鐘閒置期限；原本僅近期有人操作時才送出的 ping 心跳仍會續期。不更改桌布、系統主題或任何設定。不對每個 App 啟動 Dex。備份／恢復設定、清單格式與原儲存檢查不變。

使用 KSU 引用的 Material Expressive 彈簧參數：預設空間 stiffness 380/damping .8、快速空間 800/.6、KSU 分組形狀 800/.9、色盤 Compose 預設 spring 1500/1。JS 解析彈簧採 90 個樣本，Web Animations 套用；色彩以 Oklab 混色。對話框與頁籤進場、按壓形狀／釋放回彈、明暗色盤切換皆適用。減少動畫、頁面隱藏、結束與切換 Miuix 會停止動畫；不因選取而對 1500 列同時動畫。

這是 HTML/CSS/Web Animations 的對應實作，不載入 Compose；瀏覽器與 Compose 的渲染、原生導覽手勢不宣稱逐像素／逐幀相同。實機驗證範圍為 Android API37 備用機 Chrome；API31–33與舊版備援需更多機型驗證。

## 上游與授權
- KernelSU：https://github.com/tiann/KernelSU/tree/75e179d378d7aaa0de8946358a3384444c3e36b0 （行為與參數參照，未複製 Compose UI）
- MaterialKolor 5.0.1：https://github.com/jordond/MaterialKolor/tree/cc4d2cb931ba0a45995abe988717a2cea9ed478e （KSU 的色彩演算法版本參照）
- Google Material Color Utilities：https://github.com/material-foundation/material-color-utilities/tree/bd811e4ca2ab94c4ce3cadc89c19b1820b9704b3 ，Apache-2.0，原始 Java 子目錄已納入 Dex，授權在 dex/MCU_LICENSE；實際呼叫明確指定 2025，沒有使用預設或 2026 規格。
- AndroidX Material3 ExpressiveMotionTokens 與 DynamicTonalPalette： https://github.com/androidx/androidx/tree/androidx-main/compose/material3/material3/src ，Apache-2.0。數值參照證據隨 release975/evidence 保存。

## 莫奈開關

MD3E 的莫奈動態配色可關閉。關閉後不再要求色盤刷新，已在途回覆不得重新啟用；使用 KSU 所依賴 Miuix 0.9.4 的固定色調（淺色 primary #3482FF、深色 #277AF7），保留目前風格版型與動畫。Miuix 風格使用固定色調。僅本頁偏好，不寫入備份／恢復設定或系統設定。來源：https://github.com/compose-miuix-ui/miuix/blob/39c40f99844227b853f0049a0933b1f3ae6c00ba/miuix-ui/src/commonMain/kotlin/top/yukonga/miuix/kmp/theme/Colors.kt 。

## Fluent Design (v1021)

Fluent is a web adaptation, not a WinUI/Fluent UI runtime. Geometry and elevation reference https://fluent2.microsoft.design/shapes and https://fluent2.microsoft.design/elevation . It uses shared CSS tokens, 4/8/12px corners and static surface shadows. No backdrop blur or added network assets. Style is persisted separately from theme and DPI; Fluent preserves space animation and respects reduced motion.
