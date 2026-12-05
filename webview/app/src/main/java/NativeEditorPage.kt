package io.github.yawasau.speedbackup.webview

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal class NativeEditorPage(private val session:NativeSession,private val context:Context):NativePage {
    private val c get()=session.controls
    private val selection=NativeSelection(context)
    private val form=NativeSettingsForm(context,session.catalog)
    private lateinit var manager:JSONObject
    private val settings=linkedMapOf<String,List<JSONObject>>()
    @Volatile private var usersTransport:NativeApi?=null
    private var usersRequested=false
    @Volatile private var sizesTransport:NativeApi?=null
    private var sizesStarted=false
    private var sizesDone=false
    private var sizesFailed=false
    private val sizesEnabled get()=flow in setOf("backup","restore")&&!single
    private fun stopSizes(){sizesTransport?.close();sizesTransport=null}
    private fun startSizes(){
        if(sizesStarted||!sizesEnabled||closed.get()||session.finished)return
        sizesStarted=true
        val api=session.api.fork();sizesTransport=api
        if(closed.get()){api.close();return}
        Thread({
            try{
                var failures=0
                var lastRev=-1L
                while(!closed.get()&&!session.finished){
                    val payload=try { JSONObject(api.sizes(lastRev)) } catch(e:java.io.IOException) {
                        if(closed.get()||session.finished||++failures>3)throw e
                        Thread.sleep(100L shl (failures-1))
                        continue
                    }
                    failures=0
                    val done=payload.optBoolean("done",true)
                    val rev=payload.optLong("revision",0L)
                    if(rev!=lastRev||done){
                        lastRev=rev
                        val sizes=payload.optJSONObject("sizes")
                        session.execute{
                            if(!closed.get()&&!session.finished){
                                if(sizes!=null){
                                    for(app in selection.apps){
                                        val id=app.getString("pkg")
                                        val item=sizes.optJSONObject(id)?:continue
                                        if(item.has("apkBytes"))app.put("apkBytes",item.optLong("apkBytes",-1L))
                                        if(item.has("dataBytes"))app.put("dataBytes",item.optLong("dataBytes",-1L))
                                    }
                                }
                                sizesDone=done
                                session.emit()
                            }
                        }
                    }
                    if(done)break
                    if(!payload.optBoolean("eventWait"))Thread.sleep(250)
                }
            }catch(_:Exception){
                session.execute{if(!closed.get()&&!session.finished){sizesFailed=true;session.status="容量更新中斷，請重新開啟清單";session.emit()}}
            }finally{
                api.close()
                if(sizesTransport===api)sizesTransport=null
            }
        },"editor-sizes").apply{isDaemon=true;start()}
    }
    private fun loadUsers(){
        if(usersRequested||closed.get()||session.finished)return
        usersRequested=true
        val api=session.api.fork();usersTransport=api
        if(closed.get()){api.close();return}
        Thread({
            try{
                val a=JSONArray(api.get("users"))
                val users=(0 until a.length()).map{a.get(it).toString()}
                session.execute{if(!closed.get()&&!session.finished){form.users=users;session.emit()}}
            }catch(_:Exception){
                session.diagnostic("native-users-unavailable")
                session.execute{if(!closed.get()&&!session.finished){form.users=emptyList();session.emit()}}
            }
            finally{api.close()}
        },"editor-users").apply{isDaemon=true;start()}
    }
    private var panel="apps"
    private var timelineError:String?=null
    private var timeline=obj("sources" to JSONArray(),"targets" to JSONArray())
    private val icons=HashMap<String,String>()
    private val closed=java.util.concurrent.atomic.AtomicBoolean()
    private var iconsRetryAt=0L
    private var iconsRetry:java.util.concurrent.ScheduledFuture<*>?=null
    private var iconsReady=false
    private val iconSettled=HashSet<String>()
    private var iconsPreload:java.util.concurrent.ScheduledFuture<*>?=null
    private var lastDraft=""
    private var draftDirty=false
    private var draftRetryAt=0L
    private var draftFailures=0
    private var submissionUnknown=false
    private var draftTimer:java.util.concurrent.ScheduledFuture<*>?=null
    private var pingAt=0L
    private var picker:NativePickerController?=null
    @Volatile private var discovery:NativeDiscovery?=null
    private var silentDiscovery=false
    private var backgroundInputMatches:(()->Boolean)?=null
    private fun discoveryVisible()=discovery?.let{!silentDiscovery||!it.resolving}==true
    private var networkTransport:NativeApi?=null
    private var networkEpoch=0L
    private var networkVisible=false
    private var lanAvailable=false
    private var networkMessage="正在讀取區域網路狀態…"
    private fun networkChanged(available:Boolean,message:String){
        val changed=lanAvailable!=available||networkMessage!=message
        lanAvailable=available;networkMessage=message
        if(!available)discovery?.networkUnavailable(message)
        if(available&&autoConnectionPending.isNotEmpty()){
            val pending=autoConnectionPending;autoConnectionPending=""
            if(panel==pending)startAutoConnection() else if(changed)session.emit()
        }
        else if(available&&initialDiscoveryPending){initialDiscoveryPending=false;openDiscovery()}
        else if(changed)session.emit()
    }
    private fun startNetwork(){
        if(networkTransport!=null||session.finished)return
        val epoch=++networkEpoch;val api=session.api.fork();networkTransport=api
        Thread({try{api.remoteHealth{line->val update=JSONObject(line);session.execute{
            if(epoch==networkEpoch&&networkVisible&&!closed.get()&&!session.finished){
                val available=update.optBoolean("lanAvailable")
                networkChanged(available,if(available)"" else "未連接區域網路，無法自動搜尋")
            }
        }}}catch(_:Exception){session.execute{if(epoch==networkEpoch&&networkVisible&&!closed.get()&&!session.finished){networkTransport=null;networkChanged(false,"區域網路狀態服務未連線，請返回主選單重試")}}}
        finally{api.close()}},"editor-network-events").apply{isDaemon=true;start()}
    }
    private fun stopNetwork(){++networkEpoch;networkTransport?.close();networkTransport=null;lanAvailable=false;networkMessage="正在讀取區域網路狀態…";discovery?.networkUnavailable(networkMessage)}
    private var initialDiscoveryPending=false
    private fun openDiscovery(){
        if(!lanAvailable){session.status=networkMessage;session.emit();return}
        val protocol=when(settings[panel]?.firstOrNull{it.optString("key")=="remote_type"}?.optString("value")){
            "smb" -> "SMB"
            "webdav" -> "WebDAV"
            else -> ""
        }
        silentDiscovery=false;discoveryLogin=null;discovery?.close();c.forgetPrefix("discovery:")
        discovery=NativeDiscovery(session,protocol)
        discovery?.start(fresh=true)
        session.emit()
    }
    private var autoConnectionPending=""
    private fun startAutoConnection(){
        val fields=settings[panel]?:return
        discovery?.close();discovery=null;discoveryLogin=null
        fun value(key:String)=fields.firstOrNull{it.optString("key")==key}?.optString("value").orEmpty()
        val protocol=value("remote_type")
        autoConnectionPending=""
        if(value("remote_address_mode")!="auto"||protocol !in setOf("smb","webdav"))return
        if(!lanAvailable){autoConnectionPending=panel;session.status=networkMessage;session.emit();return}
        val url=value("${protocol}_url");val user=value("${protocol}_remote_user");val password=value("${protocol}_remote_pass")
        // Only the previously configured endpoint may receive stored credentials without a new selection.
        if(url.isNotBlank()&&user.isNotEmpty()&&password.isNotEmpty()&&value("remote_${protocol}_identity").isNotBlank()){
            discovery?.close();discoveryLogin=null;c.forgetPrefix("discovery:")
            silentDiscovery=true
            val discoveryProtocol=if(protocol=="smb")"SMB" else "WebDAV"
            val scan=NativeDiscovery(session,discoveryProtocol);discovery=scan
            val host=runCatching{java.net.URI(url).host}.getOrNull().orEmpty()
            resolveDiscovery(scan,NativeDiscovery.Endpoint("",discoveryProtocol,host,url,value("remote_${protocol}_identity")),user,password)
        }else{
            openDiscovery()
        }
        session.emit()
    }
    private data class DiscoveryLogin(val endpoint:NativeDiscovery.Endpoint,var user:String,var password:String,val message:String)
    private var discoveryLogin:DiscoveryLogin?=null
    private fun requestDiscoveryLogin(endpoint:NativeDiscovery.Endpoint,message:String,user:String,password:String){
        c.forgetPrefix("discovery:login:")
        discoveryLogin=DiscoveryLogin(endpoint,user,password,message)
        session.emit()
    }
    private fun resolveDiscovery(scan:NativeDiscovery,endpoint:NativeDiscovery.Endpoint,user:String,password:String){
        val background=silentDiscovery
        val originPanel=panel
        val prefix=if(endpoint.type=="SMB")"smb" else "webdav"
        val watched=setOf("remote_type","remote_address_mode","remote_${prefix}_identity","${prefix}_url","${prefix}_remote_user","${prefix}_remote_pass")
        fun inputs()=settings[originPanel].orEmpty().filter{it.optString("key") in watched}.map{it.optString("key") to it.optString("value")}
        val originalInputs=inputs()
        if(background)backgroundInputMatches={panel==originPanel&&inputs()==originalInputs}
        fun current():Boolean {
            if(closed.get()||session.finished||!lanAvailable||discovery!==scan)return false
            if(background&&(panel!=originPanel||inputs()!=originalInputs)){
                scan.close();discovery=null;session.emit();return false
            }
            return true
        }
        scan.resolve(endpoint,user,password,{target,error->
            if(current()){requestDiscoveryLogin(target,error,user,password)}
        },onUnavailable={if(background&&current())openDiscovery()}){verified->
            fun saveVerified(){
                if(!current())return
                val prefix=if(endpoint.type=="SMB")"smb" else "webdav"
                settings.getValue(panel).forEach{field->when(field.optString("key")){
                    "${prefix}_remote_user"->field.put("value",user)
                    "${prefix}_remote_pass"->field.put("value",password)
                }}
                acceptDiscovery(scan,verified)
                if(discovery==null){
                    val keys=setOf("remote_type","remote_address_mode","remote_${prefix}_identity","${prefix}_url","${prefix}_remote_user","${prefix}_remote_pass")
                    val fields=settings.getValue(panel)
                    val saved=fields.map{field->JSONObject(field.toString()).apply{if(optString("key") !in keys)put("value",getString("original"))}}
                    try {
                        session.api.post("save-$panel",encodeSettings(saved))
                        fields.filter{it.optString("key") in keys}.forEach{it.put("original",it.getString("value"))}
                        session.status="連線驗證成功，地址與帳密已儲存。"
                        changed()
                    }catch(_:Exception){session.status="連線可用，但設定儲存失敗；內容已保留，請重試儲存。";session.emit()}
                }
            }
            if(!current())return@resolve
            val auto=inputs().any{it.first=="remote_address_mode"&&it.second=="auto"}
            if(auto&&verified.type=="WebDAV"&&verified.identity.isEmpty()){
                session.confirm("此 WebDAV 服務未提供設備識別，無法在 IP 變更後追蹤。要關閉自動發現並使用此固定地址嗎？"){saveVerified()}
            }else saveVerified()
        }
    }
    private fun discoveryScreen():JSONObject {
        val scan=discovery!!
        val endpoints=scan.endpoints
        val rows=endpoints.mapIndexed { index, endpoint ->
            c.group("discovery:result:${endpoint.url}","setting",listOf(c.button("discovery:select:${endpoint.url}","選擇此地址",scan.resolving||!lanAvailable){
                if(!lanAvailable||discovery!==scan||scan.endpoints.none{it.url==endpoint.url})return@button
                val fields=settings.getValue(panel)
                val prefix=if(endpoint.type=="SMB")"smb" else "webdav"
                fun value(key:String)=fields.firstOrNull{it.optString("key")==key}?.optString("value").orEmpty()
                val entered=scan.credentialsFor(endpoint)
                val savedEndpoint=endpoint.url==value("${prefix}_url")
                val user=entered?.user?:if(savedEndpoint)value("${prefix}_remote_user") else ""
                val password=entered?.password?:if(savedEndpoint)value("${prefix}_remote_pass") else ""
                if(user.isEmpty()||password.isEmpty())requestDiscoveryLogin(endpoint,"請輸入此設備的登入帳密；若服務允許匿名存取，可留空後驗證。",user,password)
                else resolveDiscovery(scan,endpoint,user,password)
            }.put("navigation",true)),endpoint.title).put("iconKey",if(endpoint.type=="SMB")"smb_url" else "webdav_url").put("detail",endpoint.url).put("translateDetail",false).put("first",index==0).put("last",index==endpoints.lastIndex)
        }
        return c.screen("editor:discovery","自動發現電腦／NAS",
            listOf(c.node("discovery:status",if(scan.running||scan.resolving)"loading" else "text",scan.message))+
                (if(rows.isEmpty())emptyList() else listOf(c.group("discovery:results","settings-section",rows))),
            listOf(c.button("discovery:back","返回手動設定"){scan.close();discovery=null;session.emit()},
                c.button("discovery:refresh",if(scan.running)"停止搜尋" else "重新掃描",!scan.running&&!lanAvailable){if(scan.running){scan.stop();session.emit()}else openDiscovery()}),
            session.status.ifEmpty{"選擇設備後讀取完整地址，沿用目前設定的帳密；確認可存取後再儲存。"}).apply{
                discoveryLogin?.let{login->put("dialog",obj("id" to c.id("discovery:login:dialog"),"buttonOnly" to true,"nodes" to arr(listOf(
                    c.node("discovery:login:title","text","${login.endpoint.type} 帳號與密碼"),
                    c.node("discovery:login:address","text",login.endpoint.url).put("translate",false),
                    c.node("discovery:login:message","text",login.message),
                    c.input("discovery:login:user","帳號",login.user){login.user=it}.put("credentialType","username"),
                    c.input("discovery:login:password","密碼",login.password){login.password=it}.put("credentialType","password").put("password",true),
                    c.group("discovery:login:actions","row",listOf(
                        c.button("discovery:login:cancel","取消"){discoveryLogin=null;session.emit()},
                        c.button("discovery:login:verify","驗證連線"){discoveryLogin=null;resolveDiscovery(scan,login.endpoint,login.user,login.password)}.put("materialPrimary",true)
                    )).put("dialogAction",true)
                ))))}
            }
    }
    private fun acceptDiscovery(scan:NativeDiscovery,endpoint:NativeDiscovery.Endpoint){
                val fields=settings.getValue(panel)
                val auto=fields.firstOrNull{it.optString("key")=="remote_address_mode"}?.optString("value")=="auto"
                if(auto&&endpoint.identity.isEmpty()&&endpoint.type!="WebDAV"){session.status="此地址尚未取得設備識別，請稍候或使用手動地址。";session.emit();return}
                val fixedWebdav=auto&&endpoint.identity.isEmpty()&&endpoint.type=="WebDAV"
                val identity=fields.firstOrNull{it.optString("key")==if(endpoint.type=="SMB")"remote_smb_identity" else "remote_webdav_identity"}
                if(auto&&identity==null){session.status="設定缺少設備識別欄位，請重新開啟 SpeedBackup 以更新設定。";session.emit();return}
                val key=if(endpoint.type=="SMB")"smb_url" else "webdav_url"
                val target=fields.firstOrNull{it.optString("key")==key}
                val protocol=fields.firstOrNull{it.optString("key")=="remote_type"}
                if(target==null||protocol==null){session.status="此設定不包含 ${endpoint.type} 地址欄位，請返回手動設定。";session.emit();return}
                if(fixedWebdav)fields.firstOrNull{it.optString("key")=="remote_address_mode"}?.put("value","manual")
                identity?.put("value",endpoint.identity)
                target.put("value",endpoint.url)
                protocol.put("value",if(endpoint.type=="SMB")"smb" else "webdav")
                // Discovery is a child of the current editor. Preserve its entry mode:
                // shrinking a full settings page here also reuses/clamps its scroll state
                // and makes Save finish the editor instead of returning to that page.
                scan.close();discovery=null
                session.status=if(fixedWebdav)"已確認完整地址；此服務使用固定地址，儲存設定後即可使用。" else "已確認並填入完整地址，儲存設定後即可使用。"
                changed()
    }
    private var editing:JSONObject?=null
    private data class ListRow(val id:Long,var value:String)
    private var nextRowId=0L
    private var rowPage=0
    private fun changeRowPage(page:Int){rowPage=page;c.forgetPrefix("rows:item:")}
    private val editRows=mutableListOf<ListRow>()
    private var packagePicker: InstalledPackagePicker? = null
    private var pickerFromRows=false
    private fun pickPackages(field: JSONObject, fromRows: Boolean=false) {
        pickerFromRows=fromRows
        val userValue=settings[panel]?.firstOrNull { it.optString("key")=="user" }?.optString("value")
        val user=if(userValue.isNullOrBlank()) android.os.Process.myUid()/100000 else userValue.toIntOrNull()
        if(user==null || user<0){session.status="請先選擇有效的 Android 使用者";session.emit();return}
        val picker=InstalledPackagePicker(user,field.getString("key")=="system",editRows.map { it.value })
        packagePicker=picker
        session.emit()
        Thread({
            val result=runCatching { picker.load(context) }
            session.execute {
                if(!closed.get() && packagePicker===picker && editing===field) {
                    picker.entries=result.getOrNull()
                    picker.failed=result.isFailure
                    session.emit()
                }
            }
        },"settings-installed-packages").apply { isDaemon=true;start() }
    }
    private fun cancelPackages() {
        if(!pickerFromRows) editing=null
        closePackages()
    }
    private fun closePackages() {
        packagePicker=null
        c.forgetPrefix("pkgpick:")
        session.emit()
    }
    private fun openList(field:JSONObject) {
        editing=field
        changeRowPage(0)
        editRows.clear()
        field.getString("value").split('\n').forEach{editRows.add(ListRow(++nextRowId,it))}
        pickPackages(field)
    }
    private fun listScreen(field:JSONObject):JSONObject {
        val lastPage=((editRows.size-1).coerceAtLeast(0)/100)
        rowPage=rowPage.coerceIn(0,lastPage)
        val rows=editRows.drop(rowPage*100).take(100).mapIndexed { localIndex,row ->
            val index=rowPage*100+localIndex
            val input=c.input("rows:item:${row.id}:value","第 ${index+1} 項",row.value){text->
                val position=editRows.indexOf(row)
                if(editing===field&&position>=0){
                    val parts=text.split('\n')
                    row.value=parts.first()
                    if(parts.size>1){editRows.addAll(position+1,parts.drop(1).map{ListRow(++nextRowId,it)});changeRowPage(rowPage);session.emit()}
                }
            }.put("inGroup",true).put("placeholder","輸入項目或 # 註釋")
            val remove=c.button("rows:item:${row.id}:remove","×") {if(editing===field){editRows.remove(row);c.forgetPrefix("rows:item:${row.id}:");val last=((editRows.size-1).coerceAtLeast(0)/100);if(rowPage>last)changeRowPage(last);session.emit()}}
                .put("description","刪除第 ${index+1} 項").put("standard",true)
            c.group("rows:item:${row.id}:group","edit-row",listOf(input,remove))
        }
        val pages=if(lastPage>0)listOf(c.group("rows:pages","row",listOf(
            c.button("rows:previous","上一頁",rowPage==0){if(editing===field){changeRowPage((rowPage-1).coerceAtLeast(0));session.emit()}},
            c.node("rows:count","text","${rowPage+1} / ${lastPage+1}"),
            c.button("rows:next","下一頁",rowPage==lastPage){if(editing===field){changeRowPage((rowPage+1).coerceAtMost(lastPage));session.emit()}})))else emptyList()
        return c.screen("editor:rows:${field.getString("key")}",session.catalog.label(field.getString("key")),
            listOf(c.button("rows:packages","從已安裝應用選取"){if(editing===field)pickPackages(field,true)}.put("navigation",true),c.node("rows:help","text","每行一個項目；保留 # 註釋與原有順序。"))+pages+rows,
            listOf(c.button("rows:add","新增一行"){if(editing===field){editRows.add(ListRow(++nextRowId,""));val last=(editRows.size-1)/100;if(rowPage!=last)changeRowPage(last);session.emit()}},
                c.button("rows:cancel","取消"){if(editing===field){editing=null;c.forgetPrefix("rows:item:");session.emit()}},
                c.button("rows:save","確定"){if(editing===field){field.put("value",editRows.joinToString("\n"){it.value});editing=null;c.forgetPrefix("rows:item:");settingChanged()}}.put("materialPrimary",true)),
            "確定後回到設定，儲存設定才會寫入檔案。")
    }
    private val mode get()=manager.optString("mode")
    private val flow get()=manager.optString("flow")
    private val isRestoreSelection get()=flow.isNotEmpty() && flow!="backup"
    private val single get()=mode in setOf("remote","media","remote-delete")
    override fun load(){
        manager=JSONObject(session.api.get("manager"))
        form.authSetup=manager.optBoolean("authSetup");form.connectionSetup=manager.optBoolean("discoverySetup")||form.authSetup
        selection.load(session.api.get("list"),session.api.get("draft"),single,manager.optString("choiceScope"),manager.optString("extras"),manager.optString("choiceBefore"),manager.optString("choiceRevision"))
        if(isRestoreSelection && selection.sort=="size"){
            selection.sort="name"
            selection.page=0
        }
        lastDraft=selection.draft()
        if(mode=="remote-delete")selection.apps.forEach{it.put("label",it.getString("label").replace(Regex("^\\d+\\. "),""))}
        if (mode != "media" && selection.apps.none { it.getString("pkg").startsWith("row-") }) selection.sortByDisplayName()
        if(flow in setOf("restore","remote")&&selection.apps.any(::isMaps)){
            try { timeline=JSONObject(session.api.get("timeline")); timelineError=null }
            catch(e:NativeApi.ApiFailure){
                if(e.status!=409)throw e
                timelineError="時間軸選項讀取失敗，請重新同步後再恢復 Google 地圖資料。"
            }
        }
        val savedSettings=selection.saved.optJSONObject("settings")
        for(key in listOf("backup","restore"))if(manager.optBoolean(key)&&savedSettings?.optJSONObject(key)!=null)openSettings(key)
        panel="apps"
        if(manager.optString("panel")=="settings"){openSettings(mode);initialDiscoveryPending=manager.optBoolean("discoverySetup")}
        else if(manager.optString("panel")=="manager")selection.saved.optString("panel").takeIf{it in settings}?.let{panel=it}
        lastDraft=currentDraft()
        selection.saved.optJSONObject("picker")?.let{saved->
            val key=saved.optString("mode")
            if(key in setOf("backup","restore")&&manager.optBoolean(key)){
                openSettings(key)
                settings[key]?.find{it.getString("key")==saved.optString("key")&&it.getString("key") in setOf("Custom_path","Output_path","list_location")&&it.getString("value")==saved.optString("base")}?.let{field->picker=NativePickerController(session,key,field,saved){picker=null;settingChanged()};picker!!.loadInitial()}
            }
        }
        // Publish an initial loading document so Binder navigation can acknowledge
        // before the same controller services icon requests. Never expose blank app rows.
        startSizes()
        session.later(0){try{prepareIcons()}finally{iconsReady=true};session.emit()}
    }
    private fun pagePackages():List<String> {
        val found=selection.filtered()
        selection.page=selection.page.coerceIn(0,((found.size+99)/100-1).coerceAtLeast(0))
        return found.drop(selection.page*100).take(100).map{it.getString("pkg")}
    }
    private fun fetchIcons(packages:List<String>):Boolean {
        val missing=packages.filter{!it.startsWith("removed:")&&!it.startsWith("@picker:")&&it !in icons}.take(12)
        if(missing.isEmpty())return true
        if(android.os.SystemClock.elapsedRealtime()<iconsRetryAt){iconSettled.addAll(pagePackages());return false}
        try{
            val data=JSONObject(session.api.post("icons",missing.joinToString("\n")))
            missing.forEach{icons[it]=data.optString(it)}
            iconsRetry?.cancel(false);iconsRetry=null;iconsRetryAt=0
        }catch(e:Exception){
            iconsRetryAt=android.os.SystemClock.elapsedRealtime()+10000
            iconsRetry?.cancel(false)
            iconsRetry=session.later(10000){if(!closed.get()&&!session.finished){prepareIcons();session.emit()}}
            session.diagnostic("native-icons-failed")
            // A failed service must not hide the list indefinitely. These rows use
            // the existing fallback glyph until a successful, bounded retry.
            iconSettled.addAll(pagePackages())
            return false
        }
        // Decode before publishing actual app rows, never on the Compose thread.
        missing.forEach{icons[it]?.takeIf{value->value.isNotEmpty()}?.let{NativeIconCache.decode(it)}}
        iconSettled.addAll(missing)
        return true
    }
    private fun prepareIcons(){
        iconsPreload?.cancel(false);iconsPreload=null
        if(closed.get()||session.finished||panel!="apps"||mode=="media")return
        val first=pagePackages().take(12)
        fetchIcons(first)
        // Rehydrate content-keyed cache after eviction, preserving icons on return.
        first.forEach{icons[it]?.takeIf{v->v.isNotEmpty()}?.let{NativeIconCache.decode(it)}}
        scheduleIconPreload()
    }
    private fun scheduleIconPreload(){
        if(closed.get()||session.finished||panel!="apps"||mode=="media"||android.os.SystemClock.elapsedRealtime()<iconsRetryAt)return
        iconsPreload=session.later(40){
            iconsPreload=null
            if(!closed.get()&&!session.finished&&panel=="apps"){
                val current=pagePackages()
                val next=selection.filtered().drop((selection.page+1)*100).take(12).map{it.getString("pkg")}
                val pending=(current+next).filter{!it.startsWith("removed:")&&!it.startsWith("@picker:")&&it !in icons}.take(12)
                if(pending.isNotEmpty()){
                    val ok=fetchIcons(pending)
                    if(pending.any{it in current})session.emit()
                    if(ok)scheduleIconPreload()
                }
            }
        }
    }
    private fun openSettings(key:String){
        form.authSetup=manager.optBoolean("authSetup");form.connectionSetup=manager.optBoolean("discoverySetup")||form.authSetup
        require(key in setOf("backup","restore")&&manager.optBoolean(key))
        if(key !in settings){
            val fields=JSONArray(session.api.get(key)).modelObjects().map{it.put("original",it.getString("value"))}
            require(fields.size<=1000)
            val saved=if(form.authSetup)null else selection.saved.optJSONObject("settings")?.optJSONObject(key)
            for(field in fields){
                val edit=saved?.optJSONArray(field.getString("key"))?:continue
                // Replay only against the identical source value. Never overwrite
                // an external edit with a stale draft from another conf revision.
                if(edit.length()==2&&edit.opt(0) is String&&edit.opt(1) is String){
                    if(edit.getString(0)==field.getString("original"))field.put("value",edit.getString(1))
                    else session.status="部分設定已由其他程序變更；這些欄位已載入最新值，未套用舊草稿。"
                }
            }
            settings[key]=fields
            // User enumeration runs after the first document is published.
            // Preserve the actual conf value while the optional choices arrive.
            if(fields.any{it.getString("key")=="user"}&&!usersRequested)session.later(0){loadUsers()}
        }
        panel=key
    }
    private val autoSaveSettings get()=panel in setOf("backup","restore") && !form.connectionSetup && flow.isEmpty()
    private fun settingChanged(){
        if(autoSaveSettings && settings.getValue(panel).any{it.getString("value")!=it.getString("original")}){
            try { saveSettings(panel) }
            catch(_:Exception){ /* saveSettings keeps the edited fields and displays the write error. */ }
        }
        changed()
    }
    private fun changed(){
        if(silentDiscovery&&discovery!=null&&backgroundInputMatches?.invoke()==false){discovery?.close();discovery=null}
        draftDirty=true;draftTimer?.cancel(false);draftTimer=session.later(100){flushDraft()};prepareIcons();session.emit()
    }
    private fun currentDraft():String {
        val edits=JSONObject()
        for((key,fields) in settings){val values=JSONObject();for(f in fields)if(f.getString("value")!=f.getString("original"))values.put(f.getString("key"),arr(listOf(f.getString("original"),f.getString("value"))));edits.put(key,values)}
        return selection.draft(obj("settings" to edits,"panel" to panel,"picker" to picker?.draft()))
    }
    private fun flushDraft(force:Boolean=false){
        if(session.finished||submissionUnknown||!draftDirty)return
        val remaining=draftRetryAt-android.os.SystemClock.elapsedRealtime()
        if(!force&&remaining>0){
            // A new edit may replace the retry timer with the 100 ms debounce.
            // Preserve the outstanding retry deadline instead of losing the dirty draft.
            draftTimer?.cancel(false)
            draftTimer=session.later(remaining){flushDraft()}
            return
        }
        try{
            val draft=currentDraft();require(draft.toByteArray(Charsets.UTF_8).size<=1024*1024){"草稿過大，無法暫存；請先儲存設定"}
            if(draft!=lastDraft){session.api.post("draft",draft);lastDraft=draft}
            draftDirty=false;draftFailures=0;draftRetryAt=0
        }catch(e:Exception){
            // A timed-out POST can still reach root later. Even reverting to the
            // previous confirmed draft must be sent again to overwrite that late write.
            lastDraft=""
            draftFailures=(draftFailures+1).coerceAtMost(6)
            draftRetryAt=android.os.SystemClock.elapsedRealtime()+(1000L shl draftFailures)
            draftTimer?.cancel(false)
            draftTimer=session.later(1000L shl draftFailures){flushDraft()}
            throw e
        }
    }
    private fun toggle(key:String,label:String,checked:Boolean,disabled:Boolean=false,action:()->Unit)=c.node(key,"toggle",label){kind,_,_->if(kind=="click"&&!disabled)action()}.put("checked",checked).put("disabled",disabled)
    private fun settingsChanged()=settings.values.flatten().count{it.getString("value")!=it.getString("original")}
    private fun saveSettings(key:String){
        val fields=settings.getValue(key)
        if(!form.connectionSetup)fields.forEach{field->
            binarySettingValue(field.getString("key"),field.getString("value"))?.let{field.put("value",it)}
        }
        if(session.status.isNotEmpty()){session.status="";session.emit()}
        try {session.api.post("save-$key",encodeSettings(fields))}
        catch(e:Exception){session.status="儲存失敗：${e.message}。編輯內容已保留，請確認檔案狀態後重試。";session.emit();throw e}
        fields.forEach{it.put("original",it.getString("value"))};draftDirty=true;try{flushDraft()}catch(e:Exception){session.status="設定已儲存，但草稿暫存失敗；請保留目前畫面。";session.diagnostic("native-settings-draft-failed")}
    }
    private fun timelineNodes():List<JSONObject>{
        val choice=selection.timeline
        val sources=timeline.getJSONArray("sources").modelObjects().map{it.getString("id") to it.getString("label")}
        val targets=timeline.getJSONArray("targets").modelObjects().map{it.getString("id") to it.getString("label")}
        val kind=choice.optString("mode","match")
        if(targets.isEmpty()){
            val note=c.node("timeline:no-target","text","未找到已登入的目的 Google 帳號。按原帳號恢復時，沒有相符帳號就會略過時間軸。")
            if(kind=="match")return listOf(note)
            return listOf(note,c.button("timeline:reset-mode","改用原帳號對應恢復"){
                selection.timeline=obj("mode" to "match","target" to "","sources" to JSONArray());changed()
            })
        }
        val selected=if(kind=="account")"account:"+choice.optString("target") else if(kind in setOf("cross","merge"))"cross" else "match"
        val nodes=mutableListOf(c.select("timeline:mode","地圖時間軸恢復方式",selected,listOf("match" to "按原帳號對應恢復")+targets.map{"account:"+it.first to it.second}+listOf("cross" to "跨帳號恢復")){value->
            selection.timeline=obj("mode" to if(value.startsWith("account:"))"account" else value,"target" to if(value.startsWith("account:"))value.substringAfter(':') else "","sources" to JSONArray());changed()
        })
        if(kind in setOf("cross","merge")){
            nodes+=c.select("timeline:cross","跨帳號方式",kind,listOf("cross" to "來源 → 目的","merge" to "合併後恢復")){v->choice.put("mode",v);if(v=="cross")choice.put("sources",arr(choice.getJSONArray("sources").strings().take(1)));changed()}
            if(kind=="cross")nodes+=c.select("timeline:source","選擇來源帳號",choice.getJSONArray("sources").optString(0),listOf("" to "請選擇來源帳號")+sources){v->choice.put("sources",arr(if(v.isEmpty())emptyList() else listOf(v)));changed()}
            else for((id,label) in sources)nodes+=toggle("timeline:source:$id",label,id in choice.getJSONArray("sources").strings()){
                val ids=choice.getJSONArray("sources").strings().toMutableSet();if(!ids.remove(id))ids.add(id);choice.put("sources",arr(ids));changed()
            }.put("inlineControl",true)
            nodes+=c.select("timeline:target","選擇目的帳號",choice.optString("target"),listOf("" to "請選擇目的帳號")+targets){v->choice.put("target",v);changed()}
            nodes+=c.node("timeline:note","text",if(kind=="merge")"保留目的帳號既有紀錄；完全重複的紀錄略過。" else "以所選來源取代目的帳號的語意時間軸紀錄；其他帳號不變。要保留既有紀錄，請選「合併後恢復」。")
        }
        return nodes.map{if(it.optString("kind")=="select")it.put("standard",true) else it}
    }
    private fun isMaps(app:JSONObject)=!app.optBoolean("removed")&&app.optString("displayPackage").ifEmpty{app.getString("pkg")}=="com.google.android.apps.maps"
    private fun timelineSubmission():String {
        timelineError?.let{reason->require(selection.apps.none{isMaps(it)&&it.optBoolean("selected")&&!it.optBoolean("apk")}){reason}}
        if(flow !in setOf("restore","remote")||timeline.getJSONArray("sources").length()==0||selection.apps.none{!it.optBoolean("removed")&&it.optBoolean("selected")&&!it.optBoolean("apk")&&it.optString("displayPackage").ifEmpty{it.getString("pkg")}=="com.google.android.apps.maps"})return ""
        val choice=selection.timeline;val kind=choice.getString("mode");val target=choice.getString("target");val sources=choice.getJSONArray("sources").strings()
        require(kind in setOf("match","account","cross","merge"))
        require(kind=="match"||timeline.getJSONArray("targets").modelObjects().any{it.getString("id")==target}){"請選擇已登入的目的 Google 帳號"}
        if(kind in setOf("cross","merge"))require(sources.isNotEmpty()&&(kind!="cross"||sources.size==1)&&sources.all{id->timeline.getJSONArray("sources").modelObjects().any{it.getString("id")==id}}){"請選擇時間軸來源帳號"}
        return "\n@timeline\t$kind\t$target\t${sources.joinToString(",")}"
    }
    private fun appNodes(selectedCount:Int):List<JSONObject>{
        val totalCount=selection.apps.size
        val unselectedCount=(totalCount-selectedCount).coerceAtLeast(0)
        val nodes=mutableListOf(c.input("apps:search","搜尋應用名稱或包名",selection.search){selection.search=it;selection.page=0;changed()}.put("inGroup",true).put("search",true).put("placeholder","搜尋應用名稱或包名"))
        nodes+=c.group("apps:toolbar","toolbar",listOf(c.select("apps:filter","篩選",selection.filter,listOf("all" to "全部 $totalCount","yes" to "已選 $selectedCount","no" to "未選 $unselectedCount")){selection.filter=it;selection.page=0;changed()}.put("appFilter",true))+listOf("all" to "全選","none" to "清空","invert" to "反選").map{(key,label)->c.button("apps:$key",label){val edited=selection.filtered().filterNot{it.optBoolean("removed")};edited.forEach{val active=if(key=="invert")!it.getBoolean("selected") else key=="all";it.put("selected",active);if(!active)it.put("apk",false)};selection.remember(edited);changed()}})
        val sortOptions=buildList {
            add("name" to "名稱（預設）")
            if(!isRestoreSelection)add("size" to "容量由大到小")
            add("selected" to "已選優先")
        }
        nodes+=c.select("apps:sort","排序方式",selection.sort,sortOptions){selection.sort=it;selection.page=0;changed()}
        val found=selection.filtered();val pages=((found.size+99)/100).coerceAtLeast(1);selection.page=selection.page.coerceIn(0,pages-1)
        val countBadge=if(selection.search.isNotBlank())"${found.size} · $selectedCount/$totalCount" else "$selectedCount / $totalCount"
        nodes+=c.node("apps:count","text",countBadge).put("muted",true)
        val controls=c.group("apps:controls","controls",nodes.toList());nodes.clear();nodes+=controls
        val pageApps=found.drop(selection.page*100).take(100)
        val readyApps=if(mode=="media")pageApps else pageApps.takeWhile{it.getString("pkg").let{id->id.startsWith("removed:")||id.startsWith("@picker:")||id in iconSettled}}
        for(app in readyApps){
            val id=app.getString("pkg");val removed=app.optBoolean("removed");val selected=app.getBoolean("selected");val apk=app.getBoolean("apk")
            val appSingle=id.startsWith("@picker:") || single&&!app.optBoolean("apkSupported")
            val children=mutableListOf<JSONObject>()
            if(!appSingle)children+=toggle("app:$id:apk","僅 APK",selected&&apk,removed){val active=!selected||!apk;app.put("selected",active).put("apk",active);selection.remember(listOf(app));changed()}.put("caption","僅 APK")
            children+=toggle("app:$id:full",if(appSingle)"選取" else "完整",selected&&(!apk||appSingle),removed){app.put("selected",!selected||apk).put("apk",false);selection.remember(listOf(app));changed()}.put("caption",if(appSingle)"選取" else "完整")
            if(!removed&&app.optString("displayPackage").ifEmpty{id}=="com.google.android.apps.maps"&&flow in setOf("restore","remote")&&timeline.getJSONArray("sources").length()>0)children+=timelineNodes()
            if(isMaps(app))timelineError?.let{children+=c.node("timeline:error","text",it)}
            val presentation=if(mode=="remote-delete" && !app.optString("displayPackage").startsWith("@manage:"))null else nativeSelectionPresentation(app)
            val node=c.node("app:$id","app",presentation?.name?:app.getString("label")).put("detail",presentation?.detail?:app.optString("displayPackage").ifEmpty{if(appSingle)"" else id}).put("translateLabel",presentation?.friendly==true).put("translateDetail",presentation!=null).put("iconKey",presentation?.icon?:"").put("icon",icons[id]?:"").put("badge",app.optString("badge")).put("removed",removed).put("children",arr(children))
            val hasApk=app.has("apkBytes");val hasData=app.has("dataBytes")
            if(hasApk)node.put("apkBytes",app.optLong("apkBytes",-1L))
            if(hasData)node.put("dataBytes",app.optLong("dataBytes",-1L))
            if(!hasApk&&!hasData&&sizesEnabled&&!sizesDone&&!sizesFailed&&!removed)node.put("sizesPending",true)
            nodes+=node
        }
        if(found.isEmpty()){
            val emptyChildren=mutableListOf<JSONObject>(c.node("apps:empty:text","text",if(selection.search.isNotBlank()||selection.filter!="all")"找不到符合目前搜尋或篩選條件的項目。" else "目前沒有可顯示的項目。"))
            if(selection.search.isNotBlank()||selection.filter!="all"){
                emptyChildren+=c.button("apps:empty:clear","清除搜尋／篩選"){selection.search="";selection.filter="all";selection.page=0;changed()}.put("primary",true)
            }
            nodes+=c.group("apps:empty","card",emptyChildren)
        }
        if(readyApps.size<pageApps.size)nodes+=c.node("apps:icons-loading","loading","正在載入其餘應用圖示…").put("indicator","orbit").put("muted",true)
        if(pages>1)nodes+=c.group("apps:paging","row",listOf(c.button("apps:prev","上一頁",selection.page==0){selection.page--;changed()},c.node("apps:page","text","${selection.page+1} / $pages").put("centerLabel",true),c.button("apps:next","下一頁",selection.page+1>=pages){selection.page++;changed()}))
        return nodes
    }
    private fun save(){
        if(session.finished||submissionUnknown)return
        if(silentDiscovery){discovery?.close();discovery=null}
        val run=run@{
            if(session.finished||submissionUnknown)return@run
            val saved=mutableListOf<String>()
            try{
                if(flow.isNotEmpty())require(selection.apps.any{!it.optBoolean("removed")&&it.getBoolean("selected")}){"請至少選擇一個項目"}
                if(form.authSetup){session.status="正在儲存帳密…";session.emit()}
                val trailer=try { if(form.authSetup)"" else timelineSubmission() }
                catch(e:IllegalArgumentException){
                    val message=e.message ?: "請檢查地圖時間軸選項。"
                    session.status=message
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(context,message,android.widget.Toast.LENGTH_LONG).show()
                    }
                    session.emit();return@run
                }
                for((key,fields) in settings)if(fields.any{it.getString("value")!=it.getString("original")}){saveSettings(key);saved+=key}
                val submit=!form.authSetup&&(selection.changed().isNotEmpty()||flow.isNotEmpty())
                val retryStatus=if(saved.isNotEmpty())"帳密已儲存，正在重新驗證…" else "帳密未修改，正在重新驗證…"
                if(form.authSetup){session.status=retryStatus;session.emit()}
                val response=session.api.post(if(submit)"save" else "finish",if(submit)selection.submission()+trailer else "")
                session.finish(if(form.authSetup)retryStatus else response)
            }catch(e:Exception){if(e is java.io.IOException&&e !is NativeApi.ApiFailure)submissionUnknown=true;session.status=(if(saved.isNotEmpty())"已儲存：${saved.joinToString("、")}。" else "")+"儲存／提交未完成：${e.message}。若連線中斷，請確認日誌與原檔狀態，勿假設未寫入。";session.emit()}
        }
        if(flow.isEmpty()&&!form.authSetup)session.confirm(if(mode=="remote-delete")"提交所選備份？接下來會顯示刪除清單，需兩次確認才會刪除。" else "儲存並返回？各檔案分別儲存；中途失敗時已儲存的檔案會保留。",run)else run()
    }
    override fun render(model:JSONObject){
        val baseRoute="editor:$panel:${if(panel=="apps")selection.page else "settings"}"
        // Only a managed editor whose Back returns directly to the menu (no confirm dialog)
        // can advertise predictive back to its parent menu. Flow pickers (backup/restore)
        // cancel directly without confirmation even when app selections changed.
        val stats by lazy(LazyThreadSafetyMode.NONE) { selection.summary() }
        val settingsEdits=settingsChanged()
        model.put("returnToMenu",manager.optBoolean("managed")&&!form.authSetup&&
            !submissionUnknown&&!discoveryVisible()&&editing==null&&picker==null&&
            !(panel!="apps"&&manager.optString("panel")=="manager")&&
            !(panel=="apps"&&selection.page>0)&&settingsEdits==0&&
            (flow.isNotEmpty()||(stats.edits==0&&selection.timeline.optString("mode","match")=="match")))
        model.put("backRoute",when {
            submissionUnknown->""
            packagePicker!=null&&!pickerFromRows->baseRoute
            packagePicker!=null->"editor:rows:${editing?.optString("key")}"
            discoveryVisible()||editing!=null->baseRoute
            picker!=null->if(picker!!.returnsToEditor())baseRoute else ""
            panel!="apps"&&manager.optString("panel")=="manager"->"editor:apps:${selection.page}"
            panel=="apps"&&selection.page>0->"editor:apps:${selection.page-1}"
            else->"" // Cancel can require confirmation or close an external session.
        })
        // Rendering must never schedule writes or retry failed requests.
        if(!iconsReady&&panel=="apps"&&mode!="media"){
            pagePackages() // Clamp the restored page before assigning its stable route.
            model.put("screen",c.screen("editor:apps","載入應用清單",listOf(c.node("editor:loading:message","loading","正在準備應用圖示…").put("indicator","orbit")),emptyList()).put("appPage",selection.page))
            model.put("sectionRoute","editor:apps:${selection.page}")
            return
        }
        if(discoveryVisible()){model.put("screen",discoveryScreen()).put("sectionRoute","editor:discovery");return}
        picker?.let{model.put("picker",it.model());model.put("sectionRoute","picker:${it.identity}");return}
        editing?.let { field ->
            val pkgPicker=packagePicker
            val screen=if(pkgPicker==null) listScreen(field) else pkgPicker.screen(c,session.catalog.label(field.getString("key")),session::emit,::cancelPackages,{
                if(packagePicker===pkgPicker) {
                    val values=pkgPicker.apply()
                    if(pickerFromRows) {
                        editRows.clear();values.forEach { editRows.add(ListRow(++nextRowId,it)) }
                        changeRowPage(0);closePackages()
                    } else {
                        field.put("value",values.joinToString("\n"))
                        packagePicker=null;editing=null;c.forgetPrefix("pkgpick:");settingChanged()
                    }
                }
            },{
                editRows.clear();pkgPicker.apply().forEach { editRows.add(ListRow(++nextRowId,it)) }
                changeRowPage(0);closePackages()
            },{pickPackages(field,pickerFromRows)})
            model.put("screen",screen);return
        }
        val nodes=if(panel=="apps")appNodes(stats.selected) else form.rows(panel,if(manager.optBoolean("discoverySetup"))settings.getValue(panel).filter{it.optString("key") in setOf("remote_type","remote_address_mode","remote_smb_identity","remote_webdav_identity","smb_url","smb_remote_user","smb_remote_pass","webdav_url","webdav_remote_user","webdav_remote_pass")}else settings.getValue(panel),c,{settingChanged()},{field->
            picker=NativePickerController(session,panel,field){picker=null;settingChanged()};picker!!.loadInitial();changed()
        },{field->openList(field)},{openDiscovery()},lanAvailable,networkMessage,{startAutoConnection()})
        val tabs=if(manager.optString("panel")=="manager" || (manager.optString("panel")=="settings" && manager.optBoolean("backup") && manager.optBoolean("restore") && !form.connectionSetup))listOf("backup" to "備份","restore" to "恢復").filter{manager.optBoolean(it.first)}.map{(key,label)->c.button("editor:panel:$key",label,session.finished){openSettings(key);changed()}.put("selected",key==panel)} else emptyList()
        val title=if(form.authSetup)"認證失敗，請重新輸入帳密" else if(panel!="apps"&&form.connectionSetup)(if(settings.getValue(panel).any{it.optString("key")=="remote_type"&&it.optString("value")=="smb"})"SMB" else "WebDAV")+" 連線設定" else if(panel!="apps")"配置選項" else if(flow=="backup")"選擇備份應用" else if(flow.isNotEmpty())"選擇恢復項目" else if(mode=="remote-delete")"選擇要刪除的備份" else "應用清單"
        val label=if(form.authSetup)"儲存並重試" else if(manager.optBoolean("discoverySetup"))"連線並繼續" else if(flow=="backup")"下一步 · 開始備份" else if(flow.isNotEmpty())"下一步 · 開始恢復" else if(mode=="remote-delete")"刪除所選備份" else "儲存並返回"
        val count=stats.edits+settingsEdits
        val appSummary=if(panel=="apps"){
            val fullCount=stats.active-stats.apkOnly
            val apkCount=stats.apkOnly
            val estStr=if(sizesEnabled&&!sizesDone&&!sizesFailed&&stats.unknown)" · 計算中…" else if(stats.bytes>0L) " · ${formatBytesShort(stats.bytes)}" else ""
            val modStr=if(count>0)" · $count 項已改" else ""
            if(single || apkCount==0)"已選 ${stats.active} 項$estStr$modStr"
            else "已選 ${stats.active} 個$estStr\n完整 $fullCount 個 · 僅 APK $apkCount 個$modStr"
        } else (if(count>0)"$count 項已修改" else "尚未修改")
        val hint=if(form.authSetup){if(count>0)"帳密尚未儲存" else "目前儲存的帳密未通過認證，請檢查使用者名稱與密碼。"}else appSummary+if(flow in setOf("restore","remote"))"\n恢復前請記得開啟目的 Google 帳號的時間軸，否則可能看不到歷史紀錄。" else ""
        val screen=c.screen("editor:$panel",title,(if(tabs.isNotEmpty())listOf(c.group("editor:tabs","row",tabs))else emptyList())+nodes,if(autoSaveSettings)emptyList() else listOf(c.button("editor:cancel",if(form.authSetup)"返回" else "取消",session.finished){cancel()},c.button("editor:save",label,session.finished||submissionUnknown||(mode=="remote-delete" && stats.active==0)){save()}.put(if(mode=="remote-delete")"destructive" else "materialPrimary",true)),session.status.ifEmpty{if(autoSaveSettings)"" else hint})
        if(panel=="apps")screen.put("appPage",selection.page)
        model.put("screen",screen).put("sectionRoute","editor:$panel:${if(panel=="apps")selection.page else "settings"}")
    }
    override fun action(value:String){if(value.startsWith("picker:")){picker?.action(JSONObject(value.substringAfter(':')));changed();return};when(value){"cancel"->cancel();"back"->back();"save"->if(autoSaveSettings)settingChanged() else save()}}
    override fun back(){
        if(submissionUnknown){session.exit();return}
        if(discoveryLogin!=null)return
        discovery?.let{val visible=discoveryVisible();it.close();discovery=null;if(visible){session.emit();return}}
        picker?.let{it.back();changed();return}
        if(packagePicker!=null){cancelPackages();return}
        if(editing!=null){editing=null;session.emit();return}
        if(autoSaveSettings && settings.getValue(panel).any{it.getString("value")!=it.getString("original")}){
            try { saveSettings(panel) } catch(_:Exception){
                session.confirm("設定尚未儲存，放棄這次修改並返回？"){
                    settings.getValue(panel).forEach{it.put("value",it.getString("original"))}
                    session.status="";back()
                }
                return
            }
        }
        if(panel!="apps"&&manager.optString("panel")=="manager"){panel="apps";changed();return}
        if(panel=="apps"&&selection.page>0){selection.page--;changed();return}
        cancel()
    }
    private fun cancel(){
        if(submissionUnknown){session.exit();return}
        if(silentDiscovery){discovery?.close();discovery=null}
        val cancel={session.finish(session.api.post("cancel",""),returning=manager.optBoolean("managed")&&!form.authSetup)}
        if(form.authSetup || flow.isNotEmpty() && settingsChanged()==0)cancel() else if(selection.changed().isNotEmpty()||settingsChanged()>0||selection.timeline.optString("mode","match")!="match")session.confirm("取消並返回？未儲存修改將放棄；先前已儲存的設定會保留。",cancel)else cancel()
    }
    override fun tick(){
        if(android.os.SystemClock.elapsedRealtime()-pingAt>=30000){pingAt=android.os.SystemClock.elapsedRealtime();session.api.get("ping")}
    }
    override val tickIntervalMillis:Long get()=30000
    override fun close(){closed.set(true);usersTransport?.close();stopSizes();stopNetwork();discovery?.close();iconsPreload?.cancel(false);iconsRetry?.cancel(false);draftTimer?.cancel(false)}
    override fun lifecycle(visible:Boolean){networkVisible=visible;if(visible)startNetwork() else stopNetwork();if(session.finished)return;try{flushDraft(!visible)}finally{session.api.post("lifecycle",if(visible)"visible" else "hidden")}}
}
