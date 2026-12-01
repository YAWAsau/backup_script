package io.github.yawasau.speedbackup.webview

import java.util.concurrent.TimeUnit

internal data class SuManager(val name: String, val pkg: String?) {
    companion object {
        private val apatch = SuManager("APatch", "me.bmax.apatch")
        private val magiskManager = SuManager("Magisk", "com.topjohnwu.magisk")
        private val kernelSu = SuManager("KernelSU", "me.weishu.kernelsu")
        private val kernelSuNext = SuManager("KernelSU Next", "com.rifsxd.ksunext")
        private val suki = SuManager("SukiSU", "com.sukisu.ultra")
        private val reSukiPackage = "com.resukisu.resukisu"

        // A visible manager offers a navigation target only. It does not identify su.
        fun onlyInstalledManager(pm: android.content.pm.PackageManager): SuManager? =
            listOf(apatch, magiskManager, kernelSu, kernelSuNext, suki, SuManager("ReSukiSU／BakaSU", reSukiPackage))
                .filter { pm.getLaunchIntentForPackage(requireNotNull(it.pkg)) != null }.singleOrNull()

        fun detect(): SuManager? {
            val process = try {
                ProcessBuilder("su", "-v").redirectErrorStream(true).start()
            } catch (_: java.io.IOException) { return null }
            try {
                process.outputStream.close()
                if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return null
                val bytes = ByteArray(512)
                val n = process.inputStream.read(bytes)
                return if (n > 0) fromVersion(String(bytes, 0, n, Charsets.UTF_8)) else null
            } catch (_: java.io.IOException) { return null }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
            finally {
                process.destroyForcibly()
                process.inputStream.close()
            }
        }

        fun fromVersion(version: String): SuManager? {
            val v = version.lowercase(java.util.Locale.ROOT)
            val ksu = listOf("kernelsu", "sukisu", "bakasu").any(v::contains)
            val ap = v.contains("apatch") || v.contains("kernelpatch")
            val magisk = v.contains("magisk") || v.contains("kitsune")
            if (listOf(ksu, ap, magisk).count { it } != 1) return null
            return when {
                ap && v.contains("apatch") -> apatch
                ap -> SuManager("KernelPatch", null)
                v.contains("kitsune") -> SuManager("Kitsune Mask", null)
                magisk -> magiskManager
                v.contains("bakasu") -> SuManager("BakaSU", reSukiPackage)
                v.contains("resukisu") -> SuManager("ReSukiSU", reSukiPackage)
                v.contains("sukisu") -> suki
                v.contains("kernelsu-next") || v.contains("kernelsu next") -> kernelSuNext
                else -> kernelSu
            }
        }
    }
}
