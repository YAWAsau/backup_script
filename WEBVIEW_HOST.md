## v1051 / APK 40

APK 負責介面、原生轉場、通知與接回；Root worker 擁有清單及執行狀態。Rust 管理清單同步、確認憑據與權限命令調度，Dex 負責 Android PackageManager／系統 API 存取。準備清單使用 preparing 畫面，備份與恢復設定顯示於「設定」。Xposed 資訊沿用每個應用的 app_details.json，不新增獨立備份格式。

## v1046 / APK 35

原生路徑維持同一背景層與光源座標，保留上一頁語意模型直至新模型就緒，再由 Compose AnimatedContent 執行進出動畫。原生路徑不擷取凍結背景；HTML fallback 保留原本遮罩機制。Miuix 浮動選單同步設定外層 surfaceContainer。

## v1045 / APK 34

儲存後導航以 Activity resumed 狀態判斷可用性；原生 Dialog 短暫持有焦點不再中止控制程序。Dex 仍驗證前景任務、使用者、顯示器、解鎖與工作擁有者。
同頁開源許可、功能分類使用語意路由與一次性原生畫面擷取，接入既有 400ms 進出轉場；語言、主題、對話框及底部分頁不觸發此轉場。

## v1038 / APK 28

- 統一應用清單入口檢查：列表不存在或沒有可選應用時，webui.sh 與應用清單入口均顯示原因與「生成應用列表／返回」按鈕；生成成功後重新檢查才開啟應用編輯頁。
- 生成與編輯一致使用 list_location 的絕對／相對路徑；避免生成成功但讀取另一份空列表。
- 備份／恢復設定及遠端／媒體選擇不受此限制；空恢復清單不以已安裝應用生成。
- 接回既有服務前由新版入口驗證／升級 APK，避免舊內嵌 APK 與新 Dex 混用；不終止或重跑現有工作。

## v1037 / APK 27

- 原生日誌在同一排版週期定位最新內容；只有真正到達底部才恢復跟隨。
- 產生應用清單時排除 SpeedBackup 本身，舊清單中的同包名也不顯示。
- 功能分類改為「備份相關功能／恢復相關功能」；空應用清單提示先生成。
- 保留液態玻璃與底部膠囊動畫。

# v1036 原生日誌間距

- 一般日誌間距從 12 dp 收緊至 4 dp；段落分隔線保留原有留白。高度計算與實際繪製共用相同步距，維持捲動定位。
- 保留完整歷史日誌、液態玻璃與底部膠囊動畫。APK26 / 1.25。

## v1035 原生顯示完整性與圖層精簡

- Rust 保留本次工作完整輸出於私有 output.log；歷史日誌每次最多 64 KiB／100 行，支援最早、較早、較新、即時及原生向上載入。畫面仍使用有界清單，歷史讀取不執行指令。下一次工作開始時重建本次輸出檔。
共用按鈕依賴 drawBackdrop 本身的離屏裁切，移除外層重複 FBO；底部膠囊與材質參數不變。原生日誌保留 divider 欄位並以快取 Paint 繪製虛線；文字／色彩變更失效對應快取，輸入遵守 maxlength。

## v1034 動畫節奏與淺色回饋

黑白移動光暈以 Compose 畫面時鐘同步約 60 Hz，透過 preferredFrameRate(60f) 傳達動畫需求；頁面移動、按鈕按壓與底部膠囊互動使用 High 偏好。這是視窗內的刷新建議，不寫入系統設定；舊系統可繼續使用既有繪製路徑。光暈影像快取直接在繪製階段移動，仍先經過共用玻璃折射。
白色一般按鈕使用中性暗色觸控光影，黑色與星空維持加亮光影。以 rememberUpdatedState 更新主題，保留同一手勢實例。

## v1034 玻璃光源修正

黑白主題將背景與移動光源合併到同一張共用快取紋理，再交由按鈕、底部膠囊及文件頁的共用材質執行選用模糊與折射。已移除折射後的 lighting 疊加路徑。星空仍使用原有背景來源，不加入額外光暈。

## v1033 / APK 23 — native styling and shared license catalogue

Native style profiles now drive heading typography, button and dialog shapes. Native backgrounds extend under transparent system bars, with contrast-aware icons; HTML fallback retains its sampled opaque bars. A single point with a broad soft halo travels to random targets over 4–7 seconds: existing blue accent in dark mode, neutral white in light mode, no added halo in the space theme. Light-mode ambient illumination is neutral, with a subtle grey base to make white light visible. The approximately 30 Hz light uses its own cached layer behind the UI, separate from the expensive blur input. Glass controls sample the shared light after the fixed blur and before text/capsule rendering, so the capsule receives illumination without washing out labels or recomputing every base blur. Native placement callbacks keep window alignment; no DOM geometry or per-frame bridge update is added. Interaction/lifecycle pauses remain.

The obsolete DOM-coordinate overlay, touch forwarding, frame geometry pump and unused NativeProgressCard are removed. The three shipped document types, Shell prompts and picker retain semantic native rendering. Unsupported models restore the whole HTML document. The hidden WebView remains the data/event adapter; this is not removal of the browser fallback or all JavaScript.

LiquidButton opts into horizontal drag ownership after touch slop: its optical highlight tracks the finger while consuming horizontal movement before the parent pager, and release cannot activate the button. Vertical movement yields to the list. Blank/header swipes and the bottom capsule retain native page navigation; the capsule's gesture inspector keeps its original default behavior.

LiquidButton captures its own blurred/refracted base and samples the combined background/base through the same capsule material functions used by the bottom selection: surface, lens, highlight and inner/outer shadows. Its label has one semantic owner. Native callers supply the actual theme rather than relying on the system theme. Normal buttons retain fixed geometry; bottom selection keeps its navigation-specific spring/scale/translation. The moving light now changes only the cached graphics-layer translation, avoiding full-screen gradient re-recording each tick.

Semantic notifications use a single pending 16 ms timer only after data changes, rather than waiting for WebView RAF, which can be throttled when the native UI owns rendering. Disposal cancels the timer; idle produces no polling or animation messages. Epoch/sequence checks and background-worker coalescing remain.

Rust embeds the generated 156-entry open-source catalogue and serves it through the authenticated `/api/licenses` route. Native lazy cards and browser cards share that data. Native external links are resolved only from the current accepted catalogue model and validated HTTPS URLs. See `docs/OPEN_SOURCE_LICENSES.md` for the 134 resolved Maven modules, source/tool references, known provenance gaps and refresh procedure.

## v1032 / APK 22 — bounded native logs and content-aware upgrades

Application and backup settings layouts restore the original compact grouping. Semantic package/choice IDs survive DOM replacement to retain native row identity. LiquidButton, LiquidBottomTabs and GlassMaterial effects remain intact. Dark/light ambient halos use a separate cached draw layer at approximately 30 Hz, pausing for interaction, background lifecycle and reduced motion.

Model preparation, ANSI text and StaticLayout shaping run on one background worker with a bounded row cache. Pending requests and UI deliveries coalesce; epoch, session, sequence and layout generation reject stale results. Native-owned WebView drawing is suppressed without changing visibility or stopping the bridge. Cutout-aware content width and configuration changes trigger fresh text layout.

Only the native log preview is bounded to 300 rows / 65536 characters and 25 spans per row. A single oversized line is truncated to 8000 characters with an ellipsis before validation. The underlying log is preserved. Long-tail following accounts for chunks taller than the viewport.

The APK installer verifies the pinned signer first. Lower versions install, equal version 22 compares the complete APK SHA-256, and higher compatible versions are accepted without downgrade. A mismatch uses the existing pm install -r --user flow and rechecks afterward. APK signing synchronizes the Dex fingerprint, and repository checks verify it. This check occurs at launch, never in an animation frame.

## v1031 / APK 21 — native presentation, existing data authority

The three shipped document types (menu, application/settings editor, worker console) now expose semantic models to Compose. NativeMainMenu owns HorizontalPager and complete page text and controls. NativeDocument owns lazy lists, text fields, toggles, selections, dialogs, application icons, progress and log text. NativePathPicker remains native. These modes send no body rectangles; native scrolling and animation do not run a JS geometry pump. Only settled page changes cross the bridge, with a monotonic request revision to reject stale echoes. The bottom capsule retains its own press/drag/spring effects; pager position drives it only during a finger drag.

Rust/Shell operations, authenticated HTTP, DOM event validation and existing save/cancel/confirmation logic remain authoritative. The WebView stays alive as the data/event adapter, not the visible UI in these modes. This is native rendering, not removal of the WebView dependency or a new direct APK-to-Rust API. Other browsers retain the original HTML. A rejected model explicitly restores the browser fallback; malformed models must not silently freeze native content.

Whole-document ownership is acknowledged per document epoch. Native mode hides both HTML painting and virtual accessibility nodes; native fields carry input revisions, retained across picker/dialog round trips. UI model limits and icon dimensions are validated before composition/decode. The native log window is bounded to 300 lines / 65536 source characters and at most 25 spans per line, with a visible omitted-history notice; full operation logs are unchanged. Common progress remains glass after animation stops. Random ambient lights use an independent composited overlay outside the static glass sampling layer (avoiding repeated blur evaluation), update two cached shaders at 20 Hz, and pause during native scrolling/paging, background lifecycle, picker, or reduced motion.

APK version 21 remains embedded in speednative. AppListReturn checks the pinned certificate and minimum version; Rust installs with pm install -r --user only when needed, then checks identity again. This is separate from the restore installer. Never publish performance figures from the intermediate pager-only prototype as measurements of the complete native/light build.

## v998 — icons stored inside application JSON

New optional `icon_png_base64` stores the exact existing 48×48 PNG bytes (Base64 only; no additional resize/recompression) inside the app entry of app_details.json. Canonical normalize/refresh/finalize preserves valid icons. The old metadata fields, backup time, version, sizes and app state are unchanged by icon attachment. Equal icons are a no-op. Invalid/missing icons never erase a previous valid icon or fail the backup.

Before freezing apps, a single optional AppListIcons batch connects to the already-running root WebView controller through an abstract UNIX socket derived from the script's origin scope. Both peers require root UID; the controller uses its existing root-only session-bound APK Binder endpoint and target-user checks. No extra APK Activity/service is created. The optional collector has a 5-second total process budget and 1.5-second socket read timeout, at most 20 packages per request / 5000 per collection; each response is staged then atomically renamed. If no live WebUI session exists (e.g. fully headless scheduled backup), collection is skipped and existing JSON icons are retained; new icons are added on a later UI-backed backup. Per-run cache is private and discarded with run temp data.

Normal backup collects only selected packages without saved icons, then attaches their icons in one native batch before collapsed fast-skips. Existing valid icons skip collection; explicit Update icon refreshes already-saved icons too, with a 30-second total cap for large lists. Normal finalization attaches icons to newly created metadata. Streaming icon changes mark existing dirty receipts. Nonstream icon-only changes do not select payload uploads; icons are attached to authoritative remote metadata in the normal bundle publisher after payload publication, preserving its size/state and existing guards. No extra icon files are uploaded. Local restore and remote restore/delete prefer stored JSON icons even when the package/user is absent; old JSON falls back to installed icons or the built-in generic icon. Metadata package and icon must come from records with one consistent package identity.

Untrusted saved icon data must be canonical Base64, decoded <=16 KiB, PNG signature, 48×48 RGBA8 IHDR, valid chunk lengths/CRCs, IDAT and terminal IEND. Display map/cache limits remain bounded. Existing v997 metadata bundle download is reused; no per-app network lookup is introduced. Edit remote backups → Update icon downloads the metadata bundle once, collects target-user installed icons in one bounded batch, and uploads only the metadata bundle when at least one icon changed. It preserves absent-app icons and all other fields, skips identical icons without uploading, and refreshes the existing remote list display map. Delete remains a separate multi-select action with existing confirmations.

Physical evidence: 100-icon batch ~0.52 s; actual menu→terminal handoff plus collection ~0.89 s on the spare device, not a universal latency promise. Per-app calls on collapsed fast-skips were replaced by a single native batch; equal icons are no-ops. JSON → normalize/finalize → remote/local restore icon API tested with missing user 99999 and no APK controller. The group member's OPPO remains untested.

## v997 / APK versionCode 6 — application icons

Installed-app icons are rendered by the normal APK application Context, using target-user ApplicationInfo queried by the root controller. UID user and package identity must match; missing apps never fall back to user 0. The existing root-only, session-bound Binder endpoint handles icon rendering off the UI thread. No JavaScript bridge/service/new Activity is added. The APK requires QUERY_ALL_PACKAGES for icon resources.

Authenticated list requests are capped at 100 rows; persistent controller stdin/stdout carries one batch with buffered I/O, a separate bounded response channel and an 8-second caller timeout. A daemon worker handles Binder icon calls with a 7-second Future deadline so a stuck icon cannot indefinitely occupy the command reader; late/full icon replies do not stop lifecycle delivery. PNGs are 48×48, at most 16 KiB each; per-session Rust cache is capped at 16 MiB, isolated by selected user. A timed-out icon channel is not reused. APK6 is certificate-checked and auto-upgraded by the existing installer.

All app-list modes show icons, including remote restore and remote multi-delete. Display-only `.icons.tsv` files map exact list labels to verified package names; row IDs, save semantics and destructive confirmations are unchanged. New remote list generation reads one known metadata bundle for mapping with a 10-second limit on its optional network child (no per-app network request or APK download); failure leaves generic icons and does not prevent selection. Remote deletion reuses its existing candidate snapshot. Stored mappings are reused when editing a generated list. Existing lists need regeneration for accurate remote mappings.

Uninstalled apps or old backups without package metadata show a built-in application SVG. Current backup format does not store app icon images; this change does not download/unpack archived APKs just to draw icons. Media lists have built-in folder icons. It cannot recreate a missing historical branded icon.

Physical test scope: connected spare device, main user and temporary managed profile; the group member's OPPO is unavailable and still requires validation. Temporary profile is removed and stay-awake setting restored after tests. Upstream design reference: Android-DataBackup commit 0c413bd3068ea036753704652ce8baad889f82e2, normal application Context/PackageManager, independently adapted to existing authenticated IPC.

## v995 / APK versionCode 5

收到新工作階段時，若舊 Activity 已開始關閉，先以原本已驗證的 Intent 重建自己的 task 一次，再由新 Activity 回覆握手；舊 Activity 不綁定新 Binder。closingRetry 限制重建一次。正常開啟不增加等待。忽略非本輪來源的主頁載入錯誤。Dex 最低容器版本升至 5，沿用既有簽章驗證與自動安裝流程。

# v990 WebView host

The signed UI host is embedded in speednative. First launch installs it for the current Android user after certificate/version checks. Later launches reuse the installed host. No separate APK is required in the runtime update package. The host version (4) and protocol (1) are independent of the tool release version.

HTML/CSS/JavaScript, menus and settings remain served by Rust on authenticated loopback HTTP. The APK only hosts WebView and reports its lifecycle through an authenticated Binder session. It has no root command or JavaScript bridge, no background service, and no launcher entry. Back dispatches once to the current local page: categories return to their parent, root exits, and dirty editors confirm cancellation. Unhandled back closes this task. It does not manipulate browser tabs. Android may retain an idle cached APK process after its Activity is destroyed; this is not an active Rust/Dex server.

Minimum API is 28 (Android 9); newer back handling is SDK guarded. Physical validation uses the spare Android 17 phone. Android 9–16 have not all been physically tested; source/API guards do not substitute for those tests.

Language switching updates the UI preference and the current endpoint conf comments and Shell_LANG immediately. Other literal values (paths, package IDs, credentials) are preserved. Backup and restore settings remain separate. Concurrent changes are rejected by the existing metadata/content checks.

Operations run in a child shell. Commands with an original explicit exit terminate after verified cleanup and the optional one-shot power offer; other commands resume the parent after rebuilding runtime resources. A settings change still reloads the entry to run the original validation. Full cleanup and UI creation still take time; no instantaneous-completion claim is made.

## Building

Run build.ps1. It builds/verifies the signed host before compiling Rust. The source package contains the exact signed embedded APK plus Java/resources and metadata. Without the private release signing key, an unchanged host is verified and reused. Changing host source requires the matching signing key or deliberately provisioning a different package/certificate identity. The build fails on a stale APK or certificate mismatch. Private signing keys/passwords are never included in packages.

SPEEDBACKUP_WEBVIEW_DEBUG=1 enables WebView inspection only when explicitly supplied to the root launcher for testing. It is not set by shipped entry scripts.

## v983 lifecycle fix

The host task is now included in Recents. Home leaves the current session available; tapping its card resumes the same page. Swiping away the SpeedBackup task closes its session and lets the terminal clean up. Existing browser tabs are never targeted. Host version 2 is installed as a signed upgrade on first use; the protocol remains 1.


## v985 continuous task handoff

UI-only menu transitions reuse the same Activity via SINGLE_TOP/CLEAR_TOP, with a loading overlay until the next document commits. Each new Binder session invalidates the previous session endpoint and death callback. The prior controller acknowledges HOLD only after the APK reports it; it then watches the outer shell PID/start identity until replacement or exit. The controller does not inherit shell relay descriptors and starts its own session. Android may still remove a card when the user swipes it away, the app crashes, or the system kills it; this is not a promise to override Android lifecycle policy.

Getlist and Edit_app_list_web run in an isolated child without the backup EXIT trap. They keep the parent's runtime, ownership lock and warmed daemon. Other operations still execute the full cleanup path. Non-UI operation prompts put the card in the background so terminal output remains accessible. Terminal-only mode uses the original close behavior. Saving structural settings still performs complete cleanup then execs the original entry validation. Exiting the main menu closes the card. A failed editor APK launch now exits with an error instead of leaving an invisible server waiting for 15 minutes.

The reported intermittent blank editor was not reproduced on the spare phone with v984. The concrete no-host wait defect and task teardown/relaunch design are addressed; no claim is made that every device-specific launch failure has been reproduced. Tests include four complete loops on the final handoff code, stable task/runtime identity, same-port token replacement, owner death while held, config reload and normal-operation cleanup. See packaged verification for precise results and timings. Android 9–16 still lack physical coverage.

The editor also treats controller process exit as window loss (the APK is Binder-death linked), cancelling unsaved work and ending the server. This closes the second invisible-wait route when the bridge dies without a final WINDOW_CLOSED line. Main-menu foreground routing is emitted from the trusted Getlist/Edit_app_list_web command rows; no backup/restore menu indices are hard-coded.

Foreground HOLD is bounded to60seconds without a successor. On timeout the controller only moves its own card to the background so a terminal fallback is accessible; the card remains until replacement, explicit close, or owner exit. This does not shorten backup work or the complete cleanup path. A real60second test confirmed MT returned to foreground with the same card still in Recents.

## v1000 icon transport

Host APK 8 renders 128-square RGBA PNG, falling back to 64 if above 32 KiB. Existing 48-square metadata icons remain valid. Base64 cap 43692, live 100-item response cap 6 MiB, collector 20-item cap 3 MiB. Cache remains bounded at 16 MiB. Loaded icon containers are transparent; fallback tiles retain their background. Remote list bundle downloads now extract into a child directory so destination cleanup does not remove the archive. Use remote edit / update icon to refresh existing low-resolution metadata while the application is installed for the selected user. No per-icon network fetch was added.

## v1021 / APK 13 — visible system bars follow theme

Status/navigation bars stay visible. Transparent bars show the native frame background sampled from the current WebUI theme; icon light/dark appearance follows contrast. Android 30+ opts into edge-to-edge and insets content for system bars, cutouts and IME; API28/29 uses layout flags and legacy insets. No immersive hide flags. Theme changes emit a fixed read-only console signal; the current-origin host coalesces refreshes and uses the existing epoch/URL-guarded style reader. No command bridge or per-frame starfield pixel sampling.

APK14 final correction: the WebView itself covers the full window behind visible transparent bars, so the same live gradient/canvas spans both bar regions. Native passes numeric safe-area CSS variables; body content/footer/sticky progress respect them at every WebUI DPI. Native resizes only for IME, not system bars, and applies insets before revealing each document. No pixel-copy polling or second animation canvas for bars. APK13 solid strips were a test-only intermediate and are superseded.


## v1023 / APK 15
狀態列與手勢列改為原生不透明遮罩，覆蓋 edge-to-edge 下方捲動內容。星空取樣 canvas 上下緣像素與底色合成後的平均色，固定至外觀切換；頁面上下緣使用各自同色背景過渡，避免深色接縫。跨頁相同主題沿用已取樣色，捲動與動畫不重新取色。WebUI DPI 僅影響安全區 CSS 換算。
v1025 已撤回內嵌 OPPO Sans，改用裝置系統字型；按鈕使用 Web 液態玻璃視覺與局部 Gaussian backdrop blur，動態效果參考 Tweak-Alpha。不是直接執行 Compose shader。來源與授權見 third_party/ui/README.md。
撤回 v1022 進度位置選項，回復既有 sticky 進度列；自動跟隨捲動修正保留。

## v1026 / APK 16 — native glass controls

APK 16 uses Compose and AndroidLiquidGlass Backdrop 2.0.1 to render controls over the live WebView backdrop. Press highlights, damped drag, rebound, blur and lens rendering use the pinned upstream implementation. The WebView uses a hardware layer and a stable offscreen Compose layer to avoid partial AndroidView rendering. Shader availability follows the library's platform capability checks; older Android versions do not provide identical optical effects.

The native layer receives only a bounded UI snapshot and dispatches identifiers back to the current authenticated document. Epoch, document, Binder owner, disabled state and modal checks reject stale actions. It has no root command bridge. Scroll gestures beginning on body controls are cancelled in Compose and forwarded to the existing WebView gesture stream. Native rendering failure restores the original functional HTML controls.

The fullscreen native file picker adapts Tweak-Alpha's selection/navigation flow: tap a selectable row to select, use its arrow to enter a directory, retain selections across directories, then confirm to fill the existing field. Only the original Save action writes configuration. Directory enumeration remains in the authenticated Rust API. External browser access retains the existing HTML picker.

The replaced CSS glass, SVG displacement and simulated press logic have been removed. Page transition coordination and existing CSS progress interpolation remain; reported percentages, MB/s, logs, worker lifetime and backup/restore operations are unchanged. APK remains embedded in speednative and upgraded through the existing certificate-pinned Dex path.

For capable host pages, the space background is rendered natively behind the transparent WebView. Aurora/glow raster data is cached at bounded resolution; only its transform changes. Stars, meteors and archive icons animate in a draw-only 30 Hz layer, independently of the display-rate control and page animations. Web canvas animation is suspended while this native background is active, and resumes on fallback. Background animation stops while the Activity is not resumed or the fullscreen picker covers it. External browsers retain the original canvas renderer.

Build with webview/build.py using JDK 21, Gradle wrapper 9.7.1, Android platform 37.0 and build-tools 37.0.0. Signing identity stays outside the source tree. A source package without the private key verifies and reuses the signed embedded APK only when all native inputs match. See webview/third_party/upstream.json and APK assets/licenses for pinned sources, licenses and adaptations.

## v1027 / APK 17 — host layout and transition corrections

WebView explicitly uses MATCH_PARENT layout parameters. Without these, AndroidView wrapping left CSS viewport units at zero on the tested POCO device, clipping appearance dialogs. WebView is no longer recorded into the glass backdrop or forced through an alpha offscreen layer. Native glass samples a separate wallpaper layer; it does not blur page text. This avoids repeatedly recording the full WebView for each glass control.

All finite entry/exit animations refresh native control geometry, including animations already running when the bridge attaches. Transition clones use native glass and are noninteractive. A per-document WebMessagePort pushes coalesced UI snapshots directly; a monotonic sequence rejects stale pull/push results. Port callbacks retain the epoch, document and Binder-owner checks. The console/read path remains a fallback. Only acknowledged control identities are hidden in HTML.

Normal page controls live in a ComposeView child of WebView, so the parent scroll moves content and controls together. Dialogs and fixed/sticky controls use viewport coordinates. Geometry updates use graphics-layer translation rather than repeated offset layout. The child extent is bounded to three viewports and rebased in whole-viewport steps; it never grows with total document length. Only a quarter-viewport overscan is retained, refreshed after one-eighth-viewport scrolling. Overscan bounds the current set to 24 normal and 24 transition controls. Animation geometry is coalesced once per animation frame and delivered through the document-bound message port. Controls beyond the native limit keep usable HTML fallback.

Buttons, action bars and navigation share material parameters. Press feedback scales around the anchored centre and changes lighting; it does not translate controls or the navigation container. The navigation selection indicator still moves between tabs. The shared wallpaper is sampled in window coordinates across Compose owners without exception-driven fallback. It intentionally does not blur webpage text. Homepage blank areas participate in horizontal paging; a missing adjacent page does not drag text beyond the boundary. Backup, restore and configuration save semantics remain unchanged.

### v1033 玻璃外觀控制

外觀內提供高斯模糊開關（預設開啟）、透光強度（0–100，預設 100）、透明度（0–100，預設 100）及恢復預設。資料存於 Rust 共用偏好設定，APK 原生滑桿拖動只改本地預覽，放手發送一次語意值並儲存，無逐幀跨 WebView 訊息。關閉模糊不移除高光、折射與底部動畫；星空不加入額外光點。對話框取樣以螢幕座標對齊；離開或拒絕滑桿操作會重新對齊語意模型，避免預覽永久脫離資料。

玻璃底層使用獨立離屏圖層快取，移動照明與文字位於另一層；按壓時仍混合取樣完整表面。透明度只控制底層填色，不抹除選中／按壓高光。星空在切頁、捲動與減少動態效果模式下暫停動畫。

星空的 96 個星點在 Android 10+ 使用一個帶頂點顏色的圓形貼圖批次，Android 9 使用原 drawCircle 回退。流星漸層快取，原本被星空完全覆蓋的底圖不再繪製。保留原星點數、位置、大小、顏色、透明度與移動速度。共用模糊／降採樣實驗因實測較慢而未採用；正式版本維持每個玻璃表面的原模糊與折射。


## v1048 工作保護與通知接回

APK 37 的 :guardian 前景服務只監看既有 Rust 工作，不啟動備份／恢復。通知使用與 Dex 相同的備份盒點陣圖繪製方式；首次授權在 Binder READY 之前完成。拒絕授權不阻止工作，但不會有可點擊接回通知，可在系統應用設定中重新開啟。

Root 原始終端守護程序只在 guard-active 存在期間，核對簽章、使用者 UID、程序名稱與 PID 啟動時間，將 APK 與 guardian 的 oom_score_adj 降到 -900；既有 -1000 保留。工作結束或 supervisor 離開後，只對相同程序且仍為 -900 的值還原。Rust 與 Dex 控制程序也保留更強值並補上自我保護。這是降低記憶體回收風險，不保證抵抗系統／使用者強制停止、SIGKILL 或程序自身記憶體分配失敗。

通知只帶明確指定元件、不可變的 MainActivity PendingIntent；主畫面取得焦點後才進入原有 ResumeActivity 接回驗證，避免直接冷啟動 guardian 程序被啟動管理工具攔截。主畫面在交接期間保留，完成前不移除任務卡片。入口受 DUMP 權限保護；URL 憑證保存在 guardian 程序的私有偏好設定。Rust 接回端點除原有 Host／Token 驗證外，還要驗證同一使用者、螢幕與已解鎖的官方 ResumeActivity 在前景；僅接回原工作。正常完成移除通知；伺服器連續無回應後停止監看。

APK 兩個程序都消失時，外部 Dex 以本機連線 EOF 事件觸發備援通知；連線只接受已驗證 APK 的 UID 與程序名稱，不傳送憑證或心跳。低頻檢查作為事件連線不可用時的回退。系統持有的 PendingIntent 可在 APK 強制停止後由使用者點擊接回；不自動啟動 UI，也不重啟任務。接回或工作完成後撤銷備援通知，通知另有 30 秒逾時並由仍存活的工作守護程序續期，避免守護程序也被殺後永久殘留。

啟動先對 root 私有快取做完整 SHA-256；命中當版 SHA 表便直接使用，未命中才複製來源、完整驗證後原子置換。speednative 與 classes.dex 並行處理，兩者皆成功才啟動。通知接回由 Rust 直接向已存在的 root origin 控制程序請求同一個 HOST_OPEN 前景驗證，省去額外 JVM；仍檢查 root socket 對端、目前 supervisor 的 PID 啟動身分、使用者、螢幕、解鎖與官方 ResumeActivity。
