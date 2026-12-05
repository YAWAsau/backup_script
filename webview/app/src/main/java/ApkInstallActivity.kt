package io.github.yawasau.speedbackup.webview

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors

/** Keeps the install UI alive after the old menu releases its Activity. */
class ApkInstallActivity : androidx.activity.ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val statusText = mutableStateOf("")
    private val canReturn = mutableStateOf(false)
    @Volatile private var lease: Process? = null
    @Volatile private var closed = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        val targetBuild = intent.getIntExtra("build", 0)
        val releaseUrl = intent.getStringExtra("url")
        val apiAddress = intent.getStringExtra("address")
        if (targetBuild <= BuildConfig.PROJECT_BUILD || releaseUrl.isNullOrBlank() || apiAddress.isNullOrBlank()) {
            returnHome()
            return
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (canReturn.value) returnHome() }
        })
        setContent {
            val context = LocalContext.current
            val configuration = LocalConfiguration.current
            val defaultModel = remember(context, configuration) { NativeAppearance(context).apply(JSONObject()) }
            val model by produceState(initialValue = defaultModel, context, configuration) {
                value = withContext(Dispatchers.IO) {
                    NativeAppearance(context).run { loadLocal(); apply(JSONObject()) }
                }
            }
            val uiScale = model.optDouble("scale", 1.0).toFloat().coerceIn(.7f, 1.5f)
            val style = model.getString("uiStyle")
            NativeAppTheme(model) {
                CompositionLocalProvider(LocalNativeUiScale provides uiScale) {
                    val isMaterial = LocalNativeMaterial.current
                    val bg = if (isMaterial) MaterialTheme.colorScheme.surfaceContainer else Color(model.getLong("background").toInt())
                    val card = if (isMaterial) MaterialTheme.colorScheme.surfaceBright else Color(model.getLong("cardColor").toInt())
                    val ink = if (isMaterial) MaterialTheme.colorScheme.onSurface else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onBackground
                    val muted = if (isMaterial) MaterialTheme.colorScheme.onSurfaceVariant else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurfaceVariantSummary
                    val accent = if (isMaterial) MaterialTheme.colorScheme.primary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.primary
                    val isDark = card.luminance() < 0.5f
                    val failed = canReturn.value
                    val badgeColor = if (failed) (if (isDark) Color(0xFFFCA5A5) else Color(0xFFDC2626)) else accent
                    val title = if (targetBuild > 0) "SpeedBackup v$targetBuild" else NativeLanguage.text(context, "系統更新")
                    Box(
                        modifier = Modifier.fillMaxSize().background(bg).safeDrawingPadding().padding(horizontal = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 420.dp)
                                .clip(RoundedCornerShape(26.dp))
                                .background(card)
                                .border(1.dp, ink.copy(alpha = if (isDark) 0.09f else 0.06f), RoundedCornerShape(26.dp))
                                .padding(horizontal = 24.dp, vertical = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(badgeColor.copy(alpha = if (isDark) 0.20f else 0.12f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.SystemUpdate,
                                    contentDescription = null,
                                    tint = badgeColor,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            BasicText(
                                text = title,
                                style = nativeTextStyle(color = ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, scale = uiScale).copy(textAlign = TextAlign.Center)
                            )
                            BasicText(
                                text = statusText.value,
                                style = nativeTextStyle(color = muted, fontSize = 14.sp, scale = uiScale).copy(textAlign = TextAlign.Center)
                            )
                            if (failed) {
                                Spacer(Modifier.height(4.dp))
                                NativeDialogButton(
                                    label = NativeLanguage.text(context, "回到首頁"),
                                    style = style,
                                    foreground = ink,
                                    background = accent,
                                    textStyle = nativeTextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, scale = uiScale),
                                    modifier = Modifier.fillMaxWidth(),
                                    primary = true,
                                    onClick = { returnHome() }
                                )
                            } else {
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp)),
                                    color = accent,
                                    trackColor = ink.copy(alpha = 0.12f)
                                )
                            }
                        }
                    }
                }
            }
        }
        if (state != null) {
            showReturn("更新畫面已重新建立，請回首頁重新安裝")
            return
        }
        message("正在結束後端並封存日誌…")
        worker.submit {
            try {
                val release = ApkRelease(targetBuild, "", releaseUrl)
                val download = UpdateDownload(applicationContext, release)
                val id = intent.getLongExtra("download", -1)
                download.validate()
                val address = apiAddress
                val ticket = org.json.JSONObject(NativeApi(address).use { it.post("prepare-apk-update", "") })
                val session = ticket.getString("session")
                val supervisor = ticket.getInt("supervisor")
                check(supervisor > 1)
                check(session.matches(Regex("[0-9a-f]{32}"))) { "無法確認更新工作階段" }
                acquireLease(session, supervisor)
                if (closed || Thread.currentThread().isInterrupted) return@submit
                val stagedApk = download.stageVerifiedApk(id)
                if (closed || Thread.currentThread().isInterrupted) { stagedApk.delete(); return@submit }
                check(getSharedPreferences("self-update", MODE_PRIVATE).edit()
                    .putString("restart-version", "v" + release.build).commit()) { "無法記錄更新版本" }
                main.post { if (!closed) message("正在透過 Root 權限安裝更新…") }
                val rootOk = try { installViaRoot(stagedApk) } finally { stagedApk.delete() }
                if (rootOk) {
                    main.post { if (!closed) message("更新已安裝，正在重啟 SpeedBackup…") }
                    return@submit
                }
                if (closed || Thread.currentThread().isInterrupted) {
                    getSharedPreferences("self-update", MODE_PRIVATE).edit().remove("restart-version").apply()
                    return@submit
                }
                val checked = download.installIntent(this, id)
                if (checked.action == Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES) {
                    getSharedPreferences("self-update", MODE_PRIVATE).edit().remove("restart-version").apply()
                    main.post {
                        if (!closed) try {
                            releaseLease()
                            startActivity(checked)
                            showReturn("Root 靜默安裝失敗，請允許安裝未知來源應用程式後再重試")
                        } catch (e: RuntimeException) { fail(e) }
                    }
                    return@submit
                }
                check(checked.action == Intent.ACTION_VIEW) { "安裝權限已變更" }
                main.post {
                    if (!closed) try {
                        checked.putExtra(Intent.EXTRA_RETURN_RESULT, true)
                        startActivityForResult(checked, 1)
                    } catch (e: RuntimeException) { fail(e) }
                }
            } catch (e: Exception) { main.post { if (!closed) fail(e) } }
        }
    }
    private fun message(value: String) { statusText.value = NativeLanguage.text(this, value) }
    private fun fail(e: Exception) {
        getSharedPreferences("self-update", MODE_PRIVATE).edit().remove("restart-version").apply()
        releaseLease()
        showReturn(e.localizedMessage ?: "更新未完成")
    }
    private fun returnHome() {
        closed = true
        getSharedPreferences("self-update", MODE_PRIVATE).edit().remove("restart-version").apply()
        releaseLease()
        startActivity(Intent(this, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
    private fun showReturn(value: String) {
        canReturn.value = true
        message(value)
    }
    private fun acquireLease(session: String, supervisor: Int) {
        // The supervisor and installer must lock the same existing inode. Keep
        // stdin open until the installer returns or Android replaces this app.
        val script = """
            cd ${filesDir.absolutePath}/.speedbackup/console/active || exit 1
            [ -f lock ] && [ ! -L lock ] || exit 1
            exec 9<lock || exit 1
            i=0
            # Android mksh marks its extra descriptors close-on-exec.
            until flock -xn 0 <&9; do
                [ "${'$'}i" -lt 120 ] || exit 1
                sleep 1; i=$((i+1))
            done
            [ "$(cat apk-update-finish)" = '$session' ] || exit 1
            [ ! -e control ] && [ ! -e ready ] || exit 1
            while [ -d /proc/$supervisor ]; do
                [ "${'$'}i" -lt 120 ] || exit 1
                sleep 1; i=$((i+1))
            done
            gate=/data/misc/speedbackup-update.lock
            [ -f "${'$'}gate" ] && [ ! -L "${'$'}gate" ] || exit 1
            exec 7<"${'$'}gate" || exit 1
            flock -xn 0 <&7 || { echo BUSY; exit 1; }
            # Older extractions may have started before the shared lock existed.
            for old in /data/user/*/io.github.yawasau.speedbackup.webview/files/.speedbackup/console/active/lock; do
                [ -f "${'$'}old" ] && [ ! -L "${'$'}old" ] || continue
                [ "${'$'}old" -ef lock ] && continue
                exec 6<"${'$'}old" || exit 1
                flock -xn 0 <&6 || { echo BUSY; exit 1; }
                exec 6<&-
            done
            echo READY
            read -r release
        """.trimIndent()
        val process = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        lease = process
        if (closed) { releaseLease(); throw IOException("更新已取消") }
        val timeout = Runnable { process.destroy() }
        main.postDelayed(timeout, 130_000)
        try {
            val ready = process.inputStream.bufferedReader().readLine()
            check(ready != "BUSY") { "其他使用者仍在使用 SpeedBackup。請先結束該工作，再重新更新。" }
            check(ready == "READY" && process.isAlive) { "未能確認日誌封存與後端退出，請查看執行日誌" }
        } finally { main.removeCallbacks(timeout) }
    }
    private fun installViaRoot(apkFile: java.io.File): Boolean {
        val size = apkFile.length()
        if (size <= 0L) return false
        val process = try {
            ProcessBuilder("su", "-c", "pm install -r -S $size").redirectErrorStream(true).start()
        } catch (_: Exception) {
            return false
        }
        val output = StringBuffer()
        val reader = Thread({
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    var line = r.readLine()
                    while (line != null) {
                        if (output.length < 4096) output.append(line).append('\n')
                        line = r.readLine()
                    }
                }
            }
        }, "apk-root-install-out").apply { isDaemon = true; start() }
        try {
            var written = 0L
            apkFile.inputStream().use { input ->
                process.outputStream.use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                    }
                    out.flush()
                }
            }
            if (written != size) {
                process.destroyForcibly()
                return false
            }
            val finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            reader.join(1000)
            return process.exitValue() == 0 && output.toString().contains("Success")
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            process.destroyForcibly()
            return false
        }
    }
    private fun releaseLease() {
        lease?.let { process ->
            runCatching { process.outputStream.close() }
            process.destroy()
        }
        lease = null
    }
    @Deprecated("Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1) {
            if(resultCode != RESULT_OK)getSharedPreferences("self-update", MODE_PRIVATE).edit().remove("restart-version").apply()
            releaseLease()
            if (resultCode != RESULT_OK) returnHome() else finish()
        }
    }
    override fun onDestroy() {
        closed = true
        releaseLease()
        worker.shutdownNow()
        super.onDestroy()
    }
}
