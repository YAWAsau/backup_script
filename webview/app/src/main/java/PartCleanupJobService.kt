package io.github.yawasau.speedbackup.webview

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import java.security.MessageDigest
import java.util.UUID
import android.os.Process
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

// A ticket identifies one root-owned failed attempt. The backend still verifies
// its own ledger and the route to the configured server before issuing DELETE.
internal object PartCleanupQueue {
    const val ACTION = "io.github.yawasau.speedbackup.webview.RETRY_OWNED_PARTS"
    private const val ID = 0x534243
    private val token = Regex("(?:dav|smb)-[a-z0-9._-]{1,196}")
    val events = Executors.newSingleThreadExecutor()
    private fun prefs(c: Context) = c.getSharedPreferences("owned-part-tickets", Context.MODE_PRIVATE)

    // The receiver and service share the APK process. Serialize a new enqueue
    // with the final empty-queue check, including the scheduler completion IPC.
    private var running = false
    private var finishing = false
    @Synchronized fun offer(c: Context, ticket: String?): Boolean {
        if (ticket != null) {
            if (!token.matches(ticket)) return false
            if (!prefs(c).contains(ticket) && !prefs(c).edit().putBoolean(ticket, true).commit()) return false
        }
        if (running || prefs(c).all.isEmpty()) return true
        val scheduler = c.getSystemService(JobScheduler::class.java)
        if (!finishing && scheduler.getPendingJob(ID) != null) return true
        val lan = NetworkRequest.Builder().clearCapabilities()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        val builder = JobInfo.Builder(ID, ComponentName(c, PartCleanupJobService::class.java))
            .setRequiredNetwork(lan).setPersisted(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        // Normal connectivity jobs can be batched for minutes even after Wi-Fi reconnects.
        // Keep the same durable, LAN-constrained job if expedited quota is exhausted.
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            scheduler.schedule(builder.setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS ||
                scheduler.schedule(builder.setExpedited(false).build()) == JobScheduler.RESULT_SUCCESS
        } else {
            scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
        }
        if (accepted) finishing = false else Log.w("SpeedBackup", "System deferred registration of pending cleanup")
        return accepted
    }

    @Synchronized fun started() { running = true; finishing = false }
    @Synchronized fun stopped() { running = false; finishing = true }
    fun tickets(c: Context): List<String> = prefs(c).all.keys.filter(token::matches)
    fun acknowledge(c: Context, ticket: String) = prefs(c).edit().remove(ticket).commit()
    @Synchronized fun finish(c: Context, notifyScheduler: (Boolean) -> Unit) {
        stopped()
        notifyScheduler(prefs(c).all.isNotEmpty())
    }
}

class PartCleanupRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ticket = when (intent.action) {
            PartCleanupQueue.ACTION -> intent.getStringExtra("ticket") ?: return
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> null
            else -> return
        }
        val result = goAsync()
        val app = context.applicationContext
        PartCleanupQueue.events.execute {
            try {
                if (!PartCleanupQueue.offer(app, ticket)) Log.w("SpeedBackup", "Cleanup request was not scheduled")
            } finally { result.finish() }
        }
    }
}

class PartCleanupJobService : JobService() {
    private class Attempt(val lease: ParcelFileDescriptor, val nonce: String) {
        val path = "/proc/${Process.myPid()}/fd/${lease.fd}"
        val identity = Os.fstat(lease.fileDescriptor).let { "${it.st_dev}:${it.st_ino}" }
        @Volatile var canceled = false
        private var child: java.lang.Process? = null
        @Synchronized fun attach(p: java.lang.Process): Boolean {
            if (canceled) { p.destroyForcibly(); return false }
            child = p
            return true
        }
        @Synchronized fun detach() { child = null }
        @Synchronized fun stop() {
            canceled = true
            lease.close()
            child?.destroyForcibly()
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private var active: Attempt? = null

    private fun lanInterface(params: JobParameters): String? {
        val network = params.network ?: return null
        val manager = getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
        return manager.getLinkProperties(network)?.interfaceName?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,15}")) }
    }

    private val pins by lazy {
        listOf("tools.sh", "classes.dex", "speednative", "smbclient").associateWith { name ->
            val asset = if (name == "classes.dex") "classes.dex.payload" else name
            val digest = MessageDigest.getInstance("SHA-256")
            assets.open("backend/tools/$asset").use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun command(run: Attempt, iface: String, ticket: String): String {
        val user = Process.myUid() / 100000
        val base = "/data/user/$user/$packageName/files/.speedbackup"
        val checks = pins.entries.joinToString("\n") { (name, sha) ->
            val target = if (name == "tools.sh") "/proc/\$\$/fd/8" else "$base/tools/$name"
            "safe '$base/tools/$name' && pin \"$target\" '$sha' || exit 75"
        }
        val body = """
            set -eu
            PATH=/system/bin:/system/xbin; export PATH
            safe() {
                [ ! -L "${'$'}1" ] && [ "${'$'}(stat -c %u "${'$'}1")" = 0 ] || return 1
                # Android mksh defaults to decimal arithmetic, including leading-zero modes.
                # The last two octal digits are the group and other permissions.
                case "${'$'}(stat -c %a "${'$'}1")" in
                    *[0145][0145]) return 0 ;;
                    *) return 1 ;;
                esac
            }
            pin() { h=${'$'}(sha256sum "${'$'}1") && [ "${'$'}{h%% *}" = "${'$'}2" ]; }
            safe '$base' && safe '$base/tools' || exit 75
            cd '$base'
            [ ! -L deploy.lock ] || exit 75
            umask 077; exec 9>>deploy.lock
            flock -xn 0 <&9 && [ deploy.lock -ef /proc/${'$'}${'$'}/fd/9 ] || exit 75
            exec 8<'$base/tools/tools.sh'
            $checks
            [ "${'$'}(cat '${run.path}')" = '${run.nonce}' ] || exit 75
            export SPEEDBACKUP_HOST_USER=$user SPEEDBACKUP_CLEANUP_LEASE='${run.path}' SPEEDBACKUP_CLEANUP_LEASE_ID='${run.identity}'
            set +eu
            . "/proc/${'$'}${'$'}/fd/8"
        """.trimIndent()
        return "exec /system/bin/timeout -k 2 90 /system/bin/sh -c " + quote(body) +
            " '$base/tools/tools.sh' --cleanup-owned-parts '$iface' '$ticket'"
    }

    private fun newAttempt(): Attempt {
        val file = File.createTempFile("owned-part-job-", ".lease", cacheDir)
        try {
            val nonce = UUID.randomUUID().toString()
            file.writeText(nonce)
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                check(file.delete())
                return Attempt(descriptor, nonce)
            } catch (failure: Exception) {
                descriptor.close()
                throw failure
            }
        } finally { file.delete() }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        active?.stop()
        val run = try { newAttempt() } catch (_: Exception) {
            PartCleanupQueue.stopped()
            main.post { jobFinished(params, true) }
            return true
        }
        active = run
        PartCleanupQueue.started()
        Thread({
            try {
                for (ticket in PartCleanupQueue.tickets(this)) {
                    if (run.canceled) break
                    val iface = lanInterface(params) ?: break
                    val command = command(run, iface, ticket)
                    val proc = ProcessBuilder("su", "-c", command)
                        .redirectOutput(File("/dev/null")).redirectError(File("/dev/null")).start()
                    if (!run.attach(proc)) break
                    val rc = try { proc.waitFor() } finally { run.detach() }
                    if (rc == 0 && !run.canceled) PartCleanupQueue.acknowledge(this, ticket)
                }
            } catch (e: Exception) {
                Log.w("SpeedBackup", "Cleanup worker will retry", e)
            } finally {
                main.post {
                    if (active === run) {
                        active = null
                        run.stop()
                        PartCleanupQueue.finish(this) { retry -> jobFinished(params, retry) }
                    }
                }
            }
        }, "SpeedBackup-owned-part-cleanup").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active?.stop()
        active = null
        PartCleanupQueue.stopped()
        return true
    }

    override fun onDestroy() {
        active?.let { it.stop(); PartCleanupQueue.stopped() }
        active = null
        super.onDestroy()
    }
}
