package io.github.yawasau.speedbackup.webview

import org.json.JSONObject

/** Native UI streaming remote speed test page (dedicated Compose dashboard, no terminal). */
internal class NativeSpeedTestPage(private val session: NativeSession) : NativePage {
    override val tickIntervalMillis: Long? = null
    override val awaitHostNavigationAfterFinish = true

    private var data = JSONObject()
    private var testMode = "remote"
    private var sizePreset = "5120"
    private var customSizeMb = "2048"
    private var direction = "both"
    private var stopping = false
    private var confirmLeave = false
    @Volatile private var streamApi: NativeApi? = null
    @Volatile private var streamClosed = false

    override fun load() {
        data = JSONObject(session.api.get("speedtest"))
        val sz = data.optLong("sizeMb", 5120L).toString()
        sizePreset = if (sz in setOf("512", "1024", "5120")) sz else "custom"
        if (sizePreset == "custom") customSizeMb = sz
        direction = data.optString("direction", "both").takeIf { it in setOf("both", "up", "down") } ?: "both"
        val remoteReady = data.optJSONObject("target")?.optBoolean("ready", false) == true
        val phase = data.optString("phase", "idle")
        val savedMode = data.optString("mode", "")
        testMode = when {
            phase != "idle" && savedMode in setOf("remote", "local") -> savedMode
            remoteReady -> "remote"
            else -> "local"
        }
        startStream()
    }

    @Synchronized private fun startStream() {
        if (streamClosed || streamApi != null) return
        val api = session.api.fork()
        streamApi = api
        Thread({
            try {
                api.followSpeedTest { line ->
                    if (!streamClosed) {
                        val next = runCatching { JSONObject(line) }.getOrNull() ?: return@followSpeedTest
                        publishSnapshot(next)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                api.close()
            }
        }, "speedtest-stream").apply { isDaemon = true; start() }
    }

    private fun publishSnapshot(next: JSONObject) {
        session.execute {
            if (streamClosed || session.finished) return@execute
            data = next
            if (data.optString("phase") !in setOf("preparing", "uploading", "downloading", "cleaning")) {
                stopping = false
                confirmLeave = false
            }
            session.emit()
        }
    }

    @Synchronized override fun close() {
        streamClosed = true
        streamApi?.close()
        streamApi = null
    }

    private fun activeSizeMb(): Long? =
        if (sizePreset == "custom") customSizeMb.trim().toLongOrNull() else sizePreset.toLongOrNull()

    private fun startTest() {
        val sizeMb = activeSizeMb()
        if (sizeMb == null || sizeMb !in 16L..65536L) {
            session.status = "請輸入 16 至 65536 之間的測速大小（MB）"
            session.emit()
            return
        }
        session.status = ""
        confirmLeave = false
        val payload = obj("mode" to testMode, "sizeMb" to sizeMb, "direction" to direction).toString()
        session.api.post("start", payload)
        data = JSONObject(session.api.get("speedtest"))
        session.emit()
    }

    private fun stopTest() {
        stopping = true
        confirmLeave = false
        session.api.post("stop", "")
        data = JSONObject(session.api.get("speedtest"))
        session.emit()
    }

    private fun closePage() {
        if (!session.finished) {
            close()
            confirmLeave = false
            session.finish(session.api.post("cancel", ""), returning = true)
        }
    }

    override fun back() {
        if (confirmLeave) {
            confirmLeave = false
            session.emit()
            return
        }
        val phase = data.optString("phase", "idle")
        if (phase in setOf("preparing", "uploading", "downloading", "cleaning")) {
            confirmLeave = true
            session.emit()
        } else {
            closePage()
        }
    }

    override fun action(value: String) {
        when {
            value == "close" || value == "cancel" || value == "speedtest:back" -> back()
            value == "speedtest:start" -> startTest()
            value == "speedtest:stop" -> stopTest()
            value == "speedtest:confirm-leave" -> closePage()
            value == "speedtest:cancel-leave" -> { confirmLeave = false; session.emit() }
            value.startsWith("speedtest:size:") -> {
                val sz = value.removePrefix("speedtest:size:")
                if (sz in setOf("512", "1024", "5120", "custom")) {
                    sizePreset = sz
                    session.status = ""
                    session.emit()
                }
            }
            value.startsWith("speedtest:custom:") -> {
                customSizeMb = value.removePrefix("speedtest:custom:").filter { it.isDigit() }.take(5)
                session.status = ""
                session.emit()
            }
            value.startsWith("speedtest:mode:") -> {
                val m = value.removePrefix("speedtest:mode:")
                if (m in setOf("remote", "local")) {
                    testMode = m
                    session.status = ""
                    session.emit()
                }
            }
            value.startsWith("speedtest:dir:") -> {
                val d = value.removePrefix("speedtest:dir:")
                if (d in setOf("both", "up", "down")) {
                    direction = d
                    session.emit()
                }
            }
        }
    }

    override fun render(model: JSONObject) {
        val target = data.optJSONObject("target") ?: JSONObject()
        val phase = data.optString("phase", "idle")
        val isRunning = phase in setOf("preparing", "uploading", "downloading", "cleaning")

        val st = JSONObject()
            .put("mode", if (isRunning) data.optString("mode", testMode) else testMode)
            .put("phase", phase)
            .put("protocol", target.optString("protocol", ""))
            .put("url", target.optString("url", ""))
            .put("ready", target.optBoolean("ready", false))
            .put("sizePreset", sizePreset)
            .put("customSizeMb", customSizeMb)
            .put("direction", direction)
            .put("stopping", stopping)
            .put("finished", session.finished)
            .put("confirmLeave", confirmLeave)
            .put("status", session.status)
            .put("percent", data.optDouble("percent", 0.0))
            .put("speedMiBs", data.optDouble("speedMiBs", 0.0))
            .put("speedMbps", data.optDouble("speedMbps", 0.0))
            .put("bytesDone", data.optLong("bytesDone", 0L))
            .put("bytesTotal", data.optLong("bytesTotal", 0L))
            .put("elapsedMs", data.optLong("elapsedMs", 0L))
            .put("grade", data.optString("grade", ""))
            .put("error", data.optString("error", ""))
            .put("cleanupWarning", data.optString("cleanupWarning", ""))
        for (key in listOf("doneDisplay", "totalDisplay", "speedDisplay", "upDisplay", "downDisplay")) {
            if (!data.isNull(key)) st.put(key, data.getString(key))
        }
        if (!data.isNull("upMiBs")) {
            st.put("upMiBs", data.optDouble("upMiBs", 0.0))
            st.put("upMbps", data.optDouble("upMbps", 0.0))
        }
        if (!data.isNull("downMiBs")) {
            st.put("downMiBs", data.optDouble("downMiBs", 0.0))
            st.put("downMbps", data.optDouble("downMbps", 0.0))
        }

        model.put("sectionRoute", "speedtest")
            .put("returnToMenu", !isRunning)
            .put("speedtest", st)
    }
}
