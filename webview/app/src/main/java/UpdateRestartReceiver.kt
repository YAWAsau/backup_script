package io.github.yawasau.speedbackup.webview

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.TimeUnit

class UpdateRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("self-update", Context.MODE_PRIVATE)
        val expected = prefs.getString("restart-version", null) ?: return
        if (expected != context.packageManager.getPackageInfo(context.packageName, 0).versionName) return
        prefs.edit().remove("restart-version").commit()
        val completion = goAsync()
        Thread({
            try {
                val component = context.packageName + "/.LauncherActivity"
                val process = ProcessBuilder("su", "-c", "am start --user ${android.os.Process.myUid() / 100000} -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $component")
                    .redirectErrorStream(true).start()
                if (!process.waitFor(7, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (e: Exception) {
                Log.w("SpeedBackupUpdate", "無法重啟桌面入口", e)
            } finally { completion.finish() }
        }, "speedbackup-update-restart").start()
    }
}
