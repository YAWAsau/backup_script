package io.github.yawasau.speedbackup.webview

import com.topjohnwu.superuser.Shell

internal class RootAccessFailure(message: String, val denied: Boolean = false, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal fun rootAccessFailure(denied: Boolean = false, cause: Throwable? = null): RootAccessFailure {
    val message = if (denied) "SpeedBackup 尚未取得 Root 權限。" else "無法建立 Root 連線，請確認 Root 管理器已啟用 su。"
    return RootAccessFailure(message, denied, cause)
}

/** Validate a shell owned by the caller. */
internal fun validateShortcutRootShell(shell: Shell): Shell {
    if (!shell.isRoot) throw rootAccessFailure(denied = true)
    val output = ArrayList<String>()
    val result = shell.newJob().add(
        "while read -r key value rest; do case \"\$key\" in CapEff:) printf '%s\\n' \"\$value\"; break;; esac; done < /proc/\$\$/status"
    ).to(output).exec()
    val cap = output.singleOrNull()?.trim()
    if (!result.isSuccess || cap == null || !cap.matches(Regex("[0-9a-fA-F]{1,16}"))) {
        throw RootAccessFailure("無法確認 Root 權能，請確認 Root 管理器的授權，再按重試。")
    }
    if (cap.all { it == '0' }) {
        throw RootAccessFailure("Root 權能不足，無法存取備份目錄或切換掛載環境。請在 Root 管理器將 SpeedBackup 的自訂 Root 設定檔恢復預設，或修正權能設定，再按重試。")
    }
    return shell
}

/**
 * Acquire and validate the cached shortcut shell. Leave it open on success for reuse;
 * only this wrapper owns failure cleanup of the cached shell it acquired.
 */
internal fun checkedShortcutRootShell(): Shell {
    val shell = try {
        Shell.getShell()
    } catch (e: Exception) {
        throw rootAccessFailure(cause = e)
    }
    try {
        return validateShortcutRootShell(shell)
    } catch (e: Exception) {
        // A profile change cannot repair credentials of an already-running cached shell.
        runCatching { shell.close() }
        throw e
    }
}
