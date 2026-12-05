package io.github.yawasau.speedbackup.webview

import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import android.os.Bundle
import android.view.ViewTreeObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import java.io.File

/** Public desktop entry. Commands and source paths come only from the installed package. */
class LauncherActivity : ComponentActivity() {
    companion object {
        private var waiting = java.lang.ref.WeakReference<LauncherActivity>(null)
        @JvmStatic fun desktopFocused(host: MainActivity) {
            val launcher = waiting.get() ?: return
            // Foreground admission already checked the keyguard before the move.
            // This callback only removes our starting window once the exact host has focus.
            if (launcher.movingTask && launcher.warmTask?.matches(host) == true) {
                android.util.Log.i("SpeedBackupNative", "desktop live task focused")
                launcher.clearWarm()
                waiting.clear()
                launcher.finish()
            }
        }
        @JvmStatic fun backendVisible() {
            val launcher = waiting.get() ?: return
            if (launcher.handingOff && !launcher.isDestroyed) {
                waiting.clear()
                launcher.finish()
            }
        }
    }
    private var diagnosticFile by mutableStateOf<File?>(null)
    private fun shareDiagnostic() {
        val file = diagnosticFile ?: run { android.widget.Toast.makeText(this, NativeLanguage.text(this, "正在準備啟動診斷"), android.widget.Toast.LENGTH_SHORT).show(); return }
        val uri = androidx.core.content.FileProvider.getUriForFile(this, packageName + ".diagnostics", file)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = if (file.extension == "zip") "application/zip" else "text/plain"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(android.content.Intent.createChooser(intent, NativeLanguage.text(this, "分享啟動診斷")))
    }
    private var lastLaunchError: String? = null
    private var checking by mutableStateOf(false)
    private var handingOff = false
    private var rootFailureVisible = false
    private var showContent = false
    private var startupContentInstalled = false
    private var startupMessage by mutableStateOf("")
    private var recoveryConfirmation by mutableStateOf<String?>(null)
    private var warmTask: MainActivity.WarmTask? = null
    private var warmAuthorized = false
    private var movingTask = false
    private var launcherResumed = false
    private var fallbackPending = false
    private val warmTimeout = Runnable { fallbackFromWarm() }
    private val warmAuthTimeout = Runnable {
        if (warmTask != null && !warmAuthorized && !isFinishing && !isDestroyed) {
            clearWarm()
            showRootFailure(RootAccessFailure("確認 Root 授權逾時，請在 Root 管理器確認後重試。"), null)
        }
    }
    private val startupHint = Runnable {
        if (checking && !showContent && !isFinishing && !isDestroyed) showRetry("正在開啟 SpeedBackup…")
    }

    private fun unlocked(): Boolean =
        getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == true &&
        getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
        getSystemService(android.app.KeyguardManager::class.java)?.let { !it.isKeyguardLocked && !it.isDeviceLocked } == true

    private fun desktopIcon(): Boolean = intent.action == android.content.Intent.ACTION_MAIN &&
        intent.categories == setOf(android.content.Intent.CATEGORY_LAUNCHER) && intent.component == componentName &&
        intent.data == null && intent.type == null && intent.clipData == null && intent.selector == null &&
        intent.flags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0

    private fun clearWarm() {
        window.decorView.removeCallbacks(warmTimeout)
        window.decorView.removeCallbacks(warmAuthTimeout)
        warmTask = null
        warmAuthorized = false
        movingTask = false
        checking = false
    }
    private fun fallbackFromWarm() {
        if (warmTask == null) return
        android.util.Log.i("SpeedBackupNative", "desktop live task unavailable; using normal entry")
        clearWarm()
        fallbackPending = true
        continueDesktopEntry()
    }
    private fun continueDesktopEntry() {
        // During a cold starting window the decor intentionally suppresses its first
        // draw. Android can resume this Activity without ever giving that decor focus.
        if (!launcherResumed || isFinishing || isDestroyed) return
        if (fallbackPending) {
            fallbackPending = false
            launchBackend()
            return
        }
        val target = warmTask ?: return
        if (!warmAuthorized || movingTask) return
        if (!desktopIcon() || !unlocked() || isInMultiWindowMode || isInPictureInPictureMode) {
            fallbackFromWarm()
            return
        }
        movingTask = true
        if (target.move(this)) {
            android.util.Log.i("SpeedBackupNative", "desktop live task moved")
            window.decorView.postDelayed(warmTimeout, 1000)
        }
        else fallbackFromWarm()
    }
    private fun openDesktopEntry() {
        val target = if (desktopIcon() && unlocked()) MainActivity.desktopTask()?.takeIf { it.sameContext(this) } else null
        if (target == null) { launchBackend(); return }
        warmTask = target
        checking = true
        window.decorView.postDelayed(warmAuthTimeout, 30000)
        Thread({
            // Use fresh root credentials: the old console can still be alive
            // after a manager revokes this app's grant.
            val failure = try {
                com.topjohnwu.superuser.Shell.Builder.create().setFlags(com.topjohnwu.superuser.Shell.FLAG_MOUNT_MASTER)
                    .setTimeout(30).build().use { validateRootShell(it) }
                null
            } catch (e: Exception) { if (e is RootAccessFailure) e else rootAccessFailure(cause = e) }
            val manager = if (failure != null) SuManager.detect() else null
            runOnUiThread {
                if (warmTask !== target || isFinishing || isDestroyed) return@runOnUiThread
                if (failure != null) {
                    clearWarm()
                    showRootFailure(failure, manager)
                } else {
                    window.decorView.removeCallbacks(warmAuthTimeout)
                    warmAuthorized = true
                    continueDesktopEntry()
                }
            }
        }, "speedbackup-live-task").start()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val app = applicationContext
        PartCleanupQueue.events.execute { PartCleanupQueue.offer(app, null) }
        waiting = java.lang.ref.WeakReference(this)
        // Keep the system starting window until there is an actionable screen.
        val decor = window.decorView
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            val dark = NativeAppearance(this).run { loadLocal(); dark() }
            decor.post {
                val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
            }
        }
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!showContent) return false
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        openDesktopEntry()
        decor.postDelayed(startupHint, 2000)
    }

    override fun onResume() { super.onResume(); launcherResumed = true; continueDesktopEntry() }
    override fun onPause() { launcherResumed = false; super.onPause() }
    override fun onWindowFocusChanged(focus: Boolean) { super.onWindowFocusChanged(focus); if (focus) continueDesktopEntry() }
    override fun onDestroy() { window.decorView.removeCallbacks(startupHint); clearWarm(); super.onDestroy() }
    override fun onNewIntent(next: android.content.Intent) {
        super.onNewIntent(next)
        setIntent(next)
        if (warmTask != null && !desktopIcon()) fallbackFromWarm()
    }

    override fun onRestart() {
        super.onRestart()
        if (rootFailureVisible) launchBackend()
    }

    private fun showRetry(message: String) {
        showContent = true
        startupMessage = message
        if (!startupContentInstalled) {
            startupContentInstalled = true
            setContentView(ComposeView(this).apply {
                setContent {
                    StartupPage(startupMessage, checking, diagnosticFile != null,
                        recoveryConfirmation != null, ::launchBackend, ::prepareRecovery, ::shareDiagnostic,
                        { recoveryConfirmation = null }, {
                            val token = recoveryConfirmation
                            recoveryConfirmation = null
                            if (token != null) recoverSession(token)
                        })
                }
            })
        }
    }
    private fun wrapGlobalMount(inner: String): String {
        val sh = "/system/bin/sh -c " + quote(inner)
        // Prefer --mount=/proc/1/ns/mnt over -t 1 -m: some Android 14 toybox/busybox
        // nsenter builds misparse `-t 1 -m --` and try to open /proc/0/ns/mnt.
        // Always include `--` and probe with `/system/bin/sh -c true` so toybox getopt
        // never tries to parse `-c` as an nsenter option.
        return "if [ /proc/self/ns/mnt -ef /proc/1/ns/mnt ]; then $sh" +
            "; elif command -v nsenter >/dev/null 2>&1 && nsenter --mount=/proc/1/ns/mnt -- /system/bin/sh -c true 2>/dev/null; then nsenter --mount=/proc/1/ns/mnt -- $sh" +
            "; elif command -v nsenter >/dev/null 2>&1 && nsenter -m/proc/1/ns/mnt -- /system/bin/sh -c true 2>/dev/null; then nsenter -m/proc/1/ns/mnt -- $sh" +
            "; elif command -v nsenter >/dev/null 2>&1 && nsenter -t 1 -m -- /system/bin/sh -c true 2>/dev/null; then nsenter -t 1 -m -- $sh" +
            "; else $sh; fi"
    }
    private fun recoveryCommand(vararg args: String): String {
        val exe = File(filesDir, ".speedbackup/tools/speednative")
        val command = "export SPEEDBACKUP_HOST_USER=${android.os.Process.myUid() / 100000}; " +
            quote(exe.absolutePath) + " speedscan console-recover " + args.joinToString(" ") { quote(it) }
        val bounded = "/system/bin/timeout -k 2 45 /system/bin/sh -c " + quote(command)
        return wrapGlobalMount(bounded)
    }
    private fun prepareRecovery() {
        if (checking) return
        checking = true
        showRetry(lastLaunchError ?: "正在確認舊工作")
        Thread({
            val output = ArrayList<String>()
            try {
                val result = checkedRootShell().newJob().add(recoveryCommand("probe")).to(output, output).exec()
                val token = output.singleOrNull { it.matches(Regex("[0-9a-fA-F]{64}")) }
                check(result.isSuccess && token != null) { "無法確認舊工作，請重試。" }
                runOnUiThread {
                    checking = false
                    if (!isFinishing && !isDestroyed) {
                        showRetry(lastLaunchError ?: "舊工作尚未結束")
                        recoveryConfirmation = token
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { checking = false; if (!isFinishing && !isDestroyed) showRetry(e.localizedMessage ?: "無法確認舊工作") }
            }
        }, "SpeedBackup-recovery-probe").start()
    }
    private fun recoverSession(token: String) {
        if (checking) return
        checking = true
        showRetry("正在結束舊工作並等待清理，請稍候。")
        Thread({
            val output = ArrayList<String>()
            try {
                val result = checkedRootShell().newJob().add(recoveryCommand("confirm", token)).to(output, output).exec()
                check(result.isSuccess) { output.takeLast(6).joinToString("\n").take(1024).ifBlank { "舊工作尚未完成清理，請重試。" } }
                runOnUiThread { checking = false; if (!isFinishing && !isDestroyed) launchBackend() }
            } catch (e: Exception) {
                runOnUiThread { checking = false; if (!isFinishing && !isDestroyed) showRetry(e.localizedMessage ?: "舊工作清理失敗") }
            }
        }, "SpeedBackup-recovery").start()
    }
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun showRootFailure(failure: RootAccessFailure, manager: SuManager?) {
        handingOff = false
        showContent = true
        rootFailureVisible = true
        startupContentInstalled = false
        setContentView(ComposeView(this).apply { setContent { AuthorizationPage(failure, manager, ::launchBackend, ::shareDiagnostic) } })
    }
    private fun launchBackend() {
        if (checking || isFinishing || isDestroyed) return
        checking = true
        recoveryConfirmation = null
        lastLaunchError = null
        handingOff = false
        val apk = applicationInfo.sourceDir
        val release = packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        val base = File(filesDir, ".speedbackup")
        val hostUser = android.os.Process.myUid() / 100000
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val attempt = LauncherDiagnostics.attempt(this) { file, failure ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    diagnosticFile = file
                    if (!rootFailureVisible) showRetry(
                        lastLaunchError ?: if (checking) {
                            if (file != null) "啟動仍在等待，診斷已備妥。可先分享診斷；本次啟動結束後才能重試。"
                            else "啟動仍在等待，診斷保存失敗。請關閉後重新開啟 App。\n$failure"
                        } else startupMessage.ifBlank { "後端啟動診斷已備妥" }
                    )
                }
            }
        }
        attempt.callerOutput = { synchronized(lines) { lines.takeLast(80).joinToString("\n") } }
        Thread({
            try {
                val shell = checkedRootShell()
                runOnUiThread { handingOff = true; rootFailureVisible = false }
                attempt.rootAvailable = true
                val appearance=NativeAppearance(this)
                val command = """
                    (
                    set -eu
                    umask 077
                    export SPEEDBACKUP_HOST_USER=$hostUser
                    base=${quote(base.absolutePath)}
                    apk=${quote(apk)}
                    [ ! -L "${'$'}base" ] && mkdir -p "${'$'}base" && [ "${'$'}(stat -c %u "${'$'}base")" = 0 ] || exit 1
                    chmod 711 "${'$'}base"
                    cd "${'$'}base"
                    exec 8>>deploy.lock
                    lock_wait=0
                    until flock -xn 0 <&8; do
                        lock_wait=$((lock_wait + 1))
                        [ "${'$'}lock_wait" -lt 60 ] || { echo '部署仍由其他啟動程序處理，請稍後重試' >&2; exit 1; }
                        sleep 1
                    done
                    release=${quote("release-" + release)}
                    runtime="${'$'}base"
                    tools="${'$'}runtime/tools"
                    config=${quote(File(filesDir,"backup_settings.json").absolutePath)}
                    legacy_config=${quote(File(filesDir,"backup_settings.conf").absolutePath)}
                    service_lock="${'$'}runtime/console/active/lock"
                    if [ ! -f "${'$'}runtime/start.sh" ] || [ "${'$'}(cat "${'$'}tools/.deployed" 2>/dev/null)" != "${'$'}release" ]; then
                        (
                            lock_idle() {
                                flock -xn 0 || { echo '目前工作使用其他後端版本' >&2; exit 1; }
                            }
                            if [ -e "${'$'}service_lock" ]; then
                                [ ! -L "${'$'}service_lock" ] && [ -f "${'$'}service_lock" ] || exit 1
                                exec 9<"${'$'}service_lock"
                                lock_idle <&9
                            fi
                            legacy_lock=../.speedbackup_console/active/lock
                            if [ -e "${'$'}legacy_lock" ]; then
                                [ ! -L "${'$'}legacy_lock" ] && [ -f "${'$'}legacy_lock" ] || exit 1
                                exec 7<"${'$'}legacy_lock"
                                lock_idle <&7
                            fi
                            stage="${'$'}(mktemp -d stage.XXXXXXXX)"
                            trap 'rm -rf "${'$'}stage"' EXIT
                            unzip -oq "${'$'}apk" 'assets/backend/*' -d "${'$'}stage"
                            payload="${'$'}stage/assets/backend"
                            mv "${'$'}payload/tools/classes.dex.payload" "${'$'}payload/tools/classes.dex"
                            chmod 700 "${'$'}payload/start.sh" "${'$'}payload"/tools/*
                            for dir in "${'$'}runtime" "${'$'}tools"; do
                                [ ! -L "${'$'}dir" ] && mkdir -p "${'$'}dir" && [ "${'$'}(stat -c %u "${'$'}dir")" = 0 ] || exit 1
                            done
                            chmod 711 "${'$'}runtime"
                            chmod 755 "${'$'}tools"
                            rm -f "${'$'}tools/.deployed" "${'$'}tools/.release"
                            for src in "${'$'}payload"/tools/*; do
                                mv -f "${'$'}src" "${'$'}tools/"
                            done
                            mv -f "${'$'}payload/start.sh" "${'$'}runtime/start.sh"
                            printf '%s\n' "${'$'}release" > "${'$'}stage/deployed"
                            mv -f "${'$'}stage/deployed" "${'$'}tools/.deployed"
                        )
                    fi
                    if [ ! -e "${'$'}config" ]; then
                        if [ -f "${'$'}legacy_config" ] && [ ! -L "${'$'}legacy_config" ]; then
                            "${'$'}tools/speednative" speedscan conf migrate-to-json "${'$'}legacy_config" "${'$'}config" || exit 1
                            chmod 600 "${'$'}config" || exit 1
                            mv -f "${'$'}legacy_config" "${'$'}legacy_config.migrated" 2>/dev/null || :
                        else
                            # Some ROMs append scheduler diagnostics to unzip stdout.
                            # Extract the file itself so only archive bytes reach the JSON parser.
                            (
                                template_dir="${'$'}(mktemp -d ./config.XXXXXXXX)" || exit 1
                                trap 'rm -rf "${'$'}template_dir"' EXIT
                                unzip -oq "${'$'}apk" assets/backend/backup_settings.json -d "${'$'}template_dir" || exit 1
                                template="${'$'}template_dir/assets/backend/backup_settings.json"
                                [ -f "${'$'}template" ] && [ ! -L "${'$'}template" ] && [ -s "${'$'}template" ] || exit 1
                                "${'$'}tools/speednative" speedscan conf set-user "${'$'}template" "$hostUser" || exit 1
                                chmod 600 "${'$'}template" || exit 1
                                mv "${'$'}template" "${'$'}config"
                            ) || exit 1
                        fi
                    fi
                    work=../work
                    [ ! -L "${'$'}work" ] && mkdir -p "${'$'}work" || exit 1
                    (
                        if [ -e "${'$'}service_lock" ]; then
                            [ ! -L "${'$'}service_lock" ] && [ -f "${'$'}service_lock" ] || exit 1
                            exec 9<"${'$'}service_lock"
                            flock -xn 0 <&9 || exit 0
                        fi
                        [ -d ../backend ] || exit 0
                        [ ! -L ../backend ] || exit 1
                        cd ../backend
                        if [ -e deploy.lock ]; then
                            [ ! -L deploy.lock ] && [ -f deploy.lock ] || exit 1
                            exec 7<deploy.lock
                            flock -xn 0 <&7 || exit 0
                        fi
                        for previous in ${'$'}(ls -d release-* 2>/dev/null | sort -t- -k2,2nr); do
                            stamp=${'$'}{previous#release-}
                            case ${'$'}stamp in ''|*[!0-9]*) continue ;; esac
                            [ ! -L "${'$'}previous" ] && [ -d "${'$'}previous" ] || continue
                            for src in "${'$'}previous"/* "${'$'}previous"/.[!.]* "${'$'}previous"/..?*; do
                                [ -e "${'$'}src" ] || [ -L "${'$'}src" ] || continue
                                name=${'$'}{src##*/}
                                case ${'$'}name in tools|start.sh|backup_settings.conf|backup_settings.json) continue ;; esac
                                dest="${'$'}work/${'$'}name"
                                if [ -e "${'$'}dest" ] || [ -L "${'$'}dest" ] || [ -L "${'$'}src" ]; then
                                    saved="../recovered/${'$'}previous"
                                    [ ! -L ../recovered ] && [ ! -L "${'$'}saved" ] && mkdir -p "${'$'}saved" || exit 1
                                    dest="${'$'}saved/${'$'}name"
                                    suffix=0
                                    while [ -e "${'$'}dest" ] || [ -L "${'$'}dest" ]; do
                                        suffix=${'$'}((suffix + 1))
                                        dest="${'$'}saved/${'$'}name.${'$'}suffix"
                                    done
                                fi
                                mv "${'$'}src" "${'$'}dest" || { echo '舊工作檔搬移未完成，保留原檔待下次重試' >&2; exit 0; }
                            done
                            rm -rf "./${'$'}previous"
                        done
                        rm -f deploy.lock
                        cd ..
                        rmdir backend 2>/dev/null || :
                    )
                    "${'$'}tools/speednative" speedscan appearance-import ${quote(appearance.legacyValues(true).toString())} ${quote(appearance.legacyValues(false).toString())}
                    export SPEEDBACKUP_SHARED_CONFIG=${quote(File(filesDir,"backup_settings.json").absolutePath)}
                    ${quote(File(filesDir,".speedbackup/tools/speednative").absolutePath)} speedscan console-start "${'$'}PWD/start.sh" 8>&-
                    )
                """.trimIndent()
                // APatch and some KernelSU Next setups can grant UID 0 while retaining the calling app's mount namespace.
                val launch = wrapGlobalMount(command)
                val result = shell.newJob().add(launch).to(lines, lines).exec()
                attempt.finished(result.code)
                check(result.isSuccess) { lines.takeLast(6).joinToString("\n").take(1024).ifBlank { "後端啟動失敗 (${result.code})" } }
                appearance.finishImport()
                // A ready service can still be waiting for Android to show its activity.
                // Reopening uses the existing service and keeps its work intact.
                runOnUiThread {
                    window.decorView.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            checking = false
                            showRetry("後端已啟動。如果首頁尚未顯示，請解鎖裝置後按重試。")
                        }
                    }, 4000)
                }
            } catch (e: Exception) {
                attempt.failure(if (e is RootAccessFailure) "launcher_root_unavailable" else "launcher_exit_failed")
                val manager = if (e is RootAccessFailure) SuManager.detect() else null
                runOnUiThread { if (!isFinishing && !isDestroyed) {
                    checking = false
                    handingOff = false
                    showContent = true
                    rootFailureVisible = e is RootAccessFailure
                    if (e is RootAccessFailure) {
                        showRootFailure(e, manager)
                    } else {
                        lastLaunchError = e.localizedMessage ?: "後端啟動失敗"
                        showRetry(lastLaunchError!!)
                    }
                } }
            }
        }, "speedbackup-launch").start()
    }
}
