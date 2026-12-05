package io.github.yawasau.speedbackup.webview

import android.content.Context
import org.json.JSONObject

// Values are the literal configuration bits consumed by the backup and restore scripts.
private val binarySettingDefaults = mapOf(
    "Backup_Mode" to "1",
    "blacklist_mode" to "0",
    "Background_apps_ignore" to "0",
    "remote_keep_local" to "0",
    "recovery_mode" to "0",
    "pc_auto_shutdown" to "0",
    "notification_enable" to "1",
    "setDisplayPowerMode" to "0",
    "backup_media" to "0",
    "backup_messages" to "1",
    "backup_calllogs" to "1",
    "Zstd_size_hint" to "1",
    "remote_stream" to "0",
    "remote_upload_per_app" to "0",
    "media_recovery" to "0",
    "restore_messages" to "0",
    "restore_calllogs" to "0",
    "restore_allow_low_target_sdk" to "0",
)

internal fun binarySettingValue(key:String, value:String):String? {
    val fallback = binarySettingDefaults[key] ?: return null
    return when(value.lowercase()) {
        "" -> fallback
        "1", "true" -> "1"
        "0", "false" -> "0"
        else -> null
    }
}

internal class NativeSettingsForm(context:Context,private val catalog:NativeCatalog) {
    private val choices=context.assets.open("settings-options.json").bufferedReader().use{JSONObject(it.readText())}
    private val paths=setOf("Custom_path","Output_path","list_location")
    private val lists=setOf("blacklist","whitelist","system")
    private val ranges=mapOf("Zstd_level" to Triple(1,22,6),"Zstd_threads" to Triple(0,256,0),"Zstd_small_threads" to Triple(0,256,1))
    // null = pending, empty = unavailable (retain the editable fallback).
    var users:List<String>?=null
    var connectionSetup=false
    var authSetup=false
    private var searchQuery=""
    private var davPreset="custom"
    private var davMessage=""
    private val davPresets=listOf("custom" to "一般 WebDAV", "nextcloud" to "Nextcloud", "owncloud" to "ownCloud", "synology" to "Synology NAS", "wd" to "WD My Cloud", "koofr" to "Koofr", "seafile" to "Seafile", "hidrive" to "HiDrive")
    private fun applyDavPreset(fields:List<JSONObject>,field:JSONObject) {
        val existing=field.optString("value").trim()
        val user=fields.firstOrNull{it.optString("key")=="webdav_remote_user"}?.optString("value").orEmpty()
        val encodedUser=java.net.URLEncoder.encode(user,"UTF-8").replace("+","%20")
        val url=runCatching{java.net.URI(existing)}.getOrNull()
        if(davPreset !in setOf("koofr","hidrive")&&(url?.host.isNullOrEmpty()||url?.scheme !in setOf("http","https")||url?.userInfo!=null)) {
            davMessage="請先在 WebDAV 網址填入伺服器位址（包含 https:// 與自訂連接埠）。";return
        }
        if(davPreset in setOf("nextcloud","owncloud")&&user.isEmpty()) {davMessage="請先填寫 WebDAV 帳號；若伺服器的使用者 ID 與登入帳號不同，套用後請依伺服器提供的 WebDAV 位址修正。";return}
        val origin=if(url?.host!=null)java.net.URI(url.scheme,null,url.host,url.port,null,null,null).toASCIIString() else ""
        val path=url?.rawPath.orEmpty().trimEnd('/')
        val installPath=path.substringBefore("/remote.php/").substringBefore("/seafdav")
        val value=when(davPreset){
            "nextcloud","owncloud"->"$origin$installPath/remote.php/dav/files/$encodedUser"
            "koofr"->"https://app.koofr.net/dav/Koofr"
            "hidrive"->"https://webdav.hidrive.strato.com"
            "seafile"->"$origin$installPath/seafdav"
            else->existing
        }
        field.put("value",value)
        davMessage="已套用範本，可測試連線。Synology／WD 的連接埠與共用資料夾請以 NAS 設定為準。"
    }
    fun rows(mode:String,fields:List<JSONObject>,c:NativeControls,change:()->Unit,browse:(JSONObject)->Unit,editList:(JSONObject)->Unit,discover:()->Unit,lanAvailable:Boolean,networkMessage:String,remoteChanged:()->Unit):List<JSONObject> {
        val groups=linkedMapOf<String,MutableList<JSONObject>>()
        val protocol=fields.firstOrNull{it.optString("key")=="remote_type"}?.optString("value").orEmpty()
        val compact=connectionSetup&&protocol in setOf("smb","webdav")
        val showSearch=!connectionSetup&&fields.size>10
        val query=if(showSearch)searchQuery.trim().lowercase() else ""
        val visible=if(compact)fields.filter{it.optString("key") in (if(authSetup)setOf("${protocol}_remote_user","${protocol}_remote_pass")else setOf("${protocol}_url","${protocol}_remote_user","${protocol}_remote_pass"))}else fields
        for(f in visible){
            val key=f.getString("key");if(key in setOf("Shell_LANG","remote_smb_identity","remote_webdav_identity"))continue;val value=f.getString("value");val label=catalog.label(key)
            if(!compact&&query.isEmpty()){
                if(key.startsWith("smb_")&&protocol!="smb")continue
                if(key.startsWith("webdav_")&&protocol!="webdav")continue
            }
            val category=when{
                key.startsWith("smb_")->"SMB 連線"
                key.startsWith("webdav_")->"WebDAV 連線"
                key in setOf("remote_type","remote_address_mode")->"遠端連線"
                key.startsWith("remote_")->"遠端傳輸"
                key in setOf("low_battery_mode","pc_auto_shutdown","local_parallel_apps")->"執行設定"
                key in setOf("notification_enable","setDisplayPowerMode")->"通知與螢幕"
                key=="user"->"使用者"
                key in setOf("rgb_a","rgb_b","rgb_c")->"執行日誌配色（ANSI）"
                Regex("^(Zstd_|Compression_method|Backup_suffix)").containsMatchIn(key)->"壓縮與封裝"
                Regex("^(restore_|recovery_mode|media_recovery)").containsMatchIn(key)->"恢復設定"
                key in paths||key in lists||key=="mount_point"->"路徑與清單"
                Regex("^Backup_|^backup_|^Background_apps|blacklist_mode").containsMatchIn(key)->"備份資料範圍"
                else->"一般設定"
            }
            if(query.isNotEmpty()){
                val helpText=catalog.help(key)
                if(!label.lowercase().contains(query)&&!category.lowercase().contains(query)&&!key.lowercase().contains(query)&&!helpText.lowercase().contains(query))continue
            }
            val rows=groups.getOrPut(category){mutableListOf()}
            val id="settings:$mode:$key"
            val set:(String)->Unit={next->
                if(key in setOf("smb_url","webdav_url")) {
                    fun origin(text:String)=runCatching{java.net.URI(text).let{u->"${u.scheme}://${u.rawAuthority}"}}.getOrNull()
                    if(origin(value)!=origin(next))fields.firstOrNull{it.optString("key")=="remote_${key.substringBefore('_')}_identity"}?.put("value","")
                }
                // The existing protocol selector still means local when cleared.
                // An explicit protocol choice resumes its legacy inferred mode.
                if(key=="remote_type"&&next!=value)fields.firstOrNull{it.optString("key")=="backup_location"}?.put("value","")
                f.put("value",next);change()
                if(next!=value&&key in setOf("remote_type","remote_address_mode"))remoteChanged()
            }
            val options=if(key=="backup_location")listOf("" to "依備份方式設定","local" to "本地備份","remote" to "遠端備份") else if(key=="user"&&users?.isNotEmpty()!=false)listOf("" to "留空（啟動時選擇）")+users.orEmpty().map{it to "使用者 $it"}
                else choices.optJSONArray(key)?.let{a->(0 until a.length()).map{a.getJSONArray(it).let{v->v.getString(0) to v.getString(1)}}}?.filter{!connectionSetup||key!="remote_type"||it.first.isNotEmpty()}
            val range=ranges[key]
            val bit=binarySettingValue(key,value)
            val child=when{
                bit!=null->c.group("$id:switch","toggle",listOf(c.node(id,"toggle",label){kind,_,_->
                    if(kind=="click")set(if(bit=="1")"0" else "1")
                }.put("checked",bit=="1")))
                key=="remote_address_mode"->c.group("$id:switch","toggle",listOf(c.node(id,"toggle",label){kind,_,_->if(kind=="click"&&(lanAvailable||value=="auto"))set(if(value=="auto")"manual" else "auto")}.put("checked",value=="auto").put("disabled",!lanAvailable&&value!="auto")))
                key in paths->c.button("$id:browse",if(key=="Custom_path")"瀏覽／多選資料夾" else "瀏覽選擇"){browse(f)}.put("standard",true).put("navigation",true)
                key in lists->c.button("$id:rows","選取應用"){editList(f)}.put("standard",true).put("navigation",true)
                options!=null->c.select(id,label,value,options,set).put("standard",true)
                range!=null->{
                    val number=value.toIntOrNull();val representable=number!=null&&number in range.first..range.second&&number.toString()==value
                    val slider=c.node(id,"range",label){kind,text,_->
                        val n=text.toIntOrNull();if(kind=="value"&&n!=null&&n in range.first..range.second&&n.toString()==text)set(text)
                    }.put("min",range.first).put("max",range.second).put("value",(if(representable)number else range.third).toString())
                        .put("preserved",if(representable)"" else value.ifEmpty{"留空（沿用原設定）"}).put("zeroLabel",if(key.contains("threads"))"自動使用可用核心" else "")
                    slider
                }
                else->c.input(id,label,value,{next->if(key !in setOf("rgb_a","rgb_b","rgb_c") || next.toIntOrNull() in 0..255)set(next)}).put("terminalPalette",key in setOf("rgb_a","rgb_b","rgb_c")).put("inGroup",true).put("standard",true).put("multi",key=="mount_point"||value.contains('\n')).put("password",key.endsWith("_pass"))
            }
            when(key) {
                "smb_remote_user","webdav_remote_user" -> child.put("credentialType","username")
                "smb_remote_pass","webdav_remote_pass" -> child.put("credentialType","password")
            }
            if(key=="remote_type") rows.add(c.group("$id:discovery","setting",listOf(c.button("$id:discover","自動發現電腦／NAS",!lanAvailable,action=discover).put("standard",true).put("navigation",true)),"區域網路服務").put("iconKey","discovery").put("detail",if(lanAvailable)"搜尋 WebDAV／SMB 服務並選擇地址；也可繼續手動填寫下方欄位。" else networkMessage).put("translateDetail",true))
            if(key=="webdav_url"&&!compact) {
                val preset=c.select("$id:preset","WebDAV／NAS 範本",davPreset,davPresets){davPreset=it;davMessage="";change()}.put("standard",true)
                val apply=c.button("$id:apply","套用所選範本"){applyDavPreset(fields,f);change()}.put("standard",true).put("materialPrimary",true)
                rows.add(c.group("$id:preset-row","setting",listOf(preset,apply),"WebDAV／NAS 範本").put("iconKey","preset").put("detail",davMessage.ifEmpty{"先填入伺服器位址與帳號，再套用範本；不會修改密碼。Nextcloud／ownCloud／Koofr 建議使用專用應用程式密碼。"}).put("translateDetail",true))
            }
            rows.add(c.group("$id:row","setting",listOf(child),label).put("iconKey",key).put("detail",(if(compact)if(key.endsWith("_url"))if(protocol=="smb")"填入伺服器地址與共用資料夾路徑。" else "確認伺服器地址與 WebDAV 路徑。" else "" else catalog.help(key))).put("translateDetail",true).put("literalDetailSuffix",if(key in paths&&value.isNotEmpty())"\n$value" else "").put("first",true).put("last",true))
        }
        val out=mutableListOf<JSONObject>()
        if(showSearch){
            out+=c.input("settings:$mode:search","搜尋設定",searchQuery,{searchQuery=it;change()}).put("inGroup",true).put("search",true).put("placeholder","搜尋設定名稱或說明…")
            val quickTerms=listOf("遠端","壓縮","路徑","恢復")
            val quickChildren=mutableListOf<JSONObject>()
            for(term in quickTerms){
                val active=searchQuery.trim()==term
                quickChildren+=c.button("settings:$mode:quick:$term",term){
                    searchQuery=if(active)"" else term
                    change()
                }.put("selected",active)
            }
            if(query.isNotEmpty()){
                quickChildren+=c.button("settings:$mode:quick:clear","✕ 清除"){searchQuery="";change()}
                val matchCount=groups.values.sumOf{it.size}
                quickChildren+=c.node("settings:$mode:quick:count","text","找到 $matchCount 項")
            }
            out+=c.group("settings:$mode:quick","quick-chips",quickChildren)
        }
        if(groups.isEmpty()&&query.isNotEmpty()){
            out+=c.group("settings:$mode:empty","card",listOf(
                c.node("settings:$mode:empty:text","text","找不到符合「$searchQuery」的設定項目。"),
                c.button("settings:$mode:empty:clear","清除搜尋"){searchQuery="";change()}.put("primary",true)
            ))
            return out
        }
        out+=groups.flatMap{(category,rows)->
            rows.forEachIndexed{i,row->row.put("first",i==0).put("last",i==rows.lastIndex)}
            val section = "settings:$mode:section:$category"
            val group = c.group(section,"settings-section",rows)
            if (connectionSetup) listOf(group)
            else listOf(c.node("$section:heading","heading",category).put("settingCategory",true), group)
        }
        return out
    }
}
