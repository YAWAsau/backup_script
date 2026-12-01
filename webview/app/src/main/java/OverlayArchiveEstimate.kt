package io.github.yawasau.speedbackup.webview

/** Authoritative terminal/running state mapping for console progress and overlay pill. */
internal enum class OverlayJobState(val label: String) {
    RUNNING(""), FINALISING("正在收尾"), STOPPING("正在停止"), WAITING("等待操作"),
    SUCCESS("任務已完成"), PARTIAL("部分完成"), CANCELLED("工作已停止"), FAILED("工作未完成"), ENDED("工作已結束");

    companion object {
        fun resolve(outcome: String, stop: String, ended: Boolean, rc: Int?, pending: Boolean): OverlayJobState {
            val terminal = ended || pending
            return when {
                outcome == "cancelled" || ended && (stop == "forced" || stop == "graceful") -> CANCELLED
                outcome == "partial" -> PARTIAL
                outcome == "failed" || ended && rc != null && rc != 0 -> FAILED
                stop == "stopping" -> STOPPING
                outcome == "success" -> if (terminal) SUCCESS else FINALISING
                ended -> ENDED
                pending -> WAITING
                else -> RUNNING
            }
        }
    }
}
