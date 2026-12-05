package io.github.yawasau.speedbackup.webview

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import org.json.JSONObject

private val entryToken = Regex("\\S+")
private fun activeTokens(line: String) = entryToken.findAll(line).takeWhile { it.value.first() !in "#＃!！" }

internal class InstalledPackagePicker(
    private val user: Int,
    private val systemOnly: Boolean,
    private val original: List<String>
) {
    private val originalPackages = original.flatMap { line -> activeTokens(line).map { it.value }.toList() }.toSet()
    private val selected = originalPackages.toMutableSet()
    private var query = ""
    private var page = 0
    var entries: List<Pair<String,String>>? = null
    var failed = false

    fun load(context: Context): List<Pair<String,String>> {
        val pm = context.packageManager
        val local = pm.getInstalledApplications(0).associateBy { it.packageName }
        val packages = if (user == Process.myUid()/100000) {
            local.values.filter { !systemOnly || it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }.map { it.packageName }
        } else {
            val output = ArrayList<String>()
            val filter = if (systemOnly) "-s" else ""
            val result = checkedRootShell().newJob().add("/system/bin/cmd package list packages $filter --user $user").to(output).exec()
            check(result.isSuccess && output.all { it.startsWith("package:") })
            output.map { it.removePrefix("package:") }
        }
        return packages.distinct().map { pkg ->
            val label = local[pkg]?.let { runCatching { it.loadLabel(pm).toString() }.getOrNull() }
            pkg to (label?.takeIf { it.isNotBlank() } ?: pkg)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { item: Pair<String,String> -> item.second }.thenBy { it.first })
    }

    fun apply(): List<String> {
        val removed = originalPackages - selected
        val added = selected - originalPackages
        if (added.isEmpty() && removed.isEmpty()) return original
        val rows = original.mapNotNull { line ->
            val matches = activeTokens(line).filter { it.value in removed }.toList()
            if (matches.isEmpty()) line else {
                val text = StringBuilder(line)
                matches.asReversed().forEach { text.delete(it.range.first,it.range.last+1) }
                text.toString().takeUnless { it.isBlank() }
            }
        }.toMutableList()
        if (rows == listOf("") && added.isNotEmpty()) rows.clear()
        rows.addAll(added.sorted())
        return rows
    }

    fun screen(c: NativeControls, title: String, emit: () -> Unit, cancel: () -> Unit, confirm: () -> Unit, manual: () -> Unit, retry: () -> Unit): JSONObject {
        val rows = mutableListOf(c.input("pkgpick:search","搜尋名稱或包名",query,{query=it;page=0;emit()}).put("search",true))
        rows += c.button("pkgpick:manual","手動編輯包名與註釋",action=manual).put("navigation",true)
        val all = entries
        if (failed) rows += c.button("pkgpick:retry","無法讀取應用清單，重試",action=retry)
        else if (all == null) rows += c.node("pkgpick:load","text","正在讀取已安裝應用…")
        else {
            val found = all.filter { (pkg,name) -> name.contains(query.trim(),true) || pkg.contains(query.trim(),true) }
            val last = ((found.size-1).coerceAtLeast(0))/50
            page = page.coerceIn(0,last)
            if (last > 0) rows += c.group("pkgpick:pages","row",listOf(
                c.button("pkgpick:prev","上一頁",page==0){page--;emit()},
                c.node("pkgpick:count","text","${page+1} / ${last+1}"),
                c.button("pkgpick:next","下一頁",page==last){page++;emit()}))
            if (found.isEmpty()) rows += c.node("pkgpick:none","text","沒有符合的應用")
            for ((pkg,name) in found.drop(page*50).take(50)) {
                val toggle=c.node("pkgpick:$pkg","toggle",name){kind,_,_->if(kind=="click"){if(!selected.add(pkg))selected.remove(pkg);emit()}}.put("checked",pkg in selected)
                rows += c.group("pkgpick:row:$pkg","setting",listOf(c.group("pkgpick:switch:$pkg","toggle",listOf(toggle))),name).put("detail",pkg).put("iconKey","package:$pkg")
            }
        }
        return c.screen("editor:pkgpick",title,rows,listOf(c.button("pkgpick:cancel","取消",action=cancel),
            c.button("pkgpick:confirm","套用選取",all==null,confirm).put("materialPrimary",true)))
    }
}
