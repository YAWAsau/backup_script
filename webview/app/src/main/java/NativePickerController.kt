package io.github.yawasau.speedbackup.webview

import org.json.JSONObject
import java.util.UUID

internal class NativePickerController(private val session:NativeSession,private val mode:String,private val field:JSONObject,private val saved:JSONObject?=null,private val done:()->Unit){
    val identity=saved?.optString("identity")?.takeIf{runCatching{UUID.fromString(it)}.isSuccess}?:UUID.randomUUID().toString()
    private val key=field.getString("key")
    private val multi=key=="Custom_path"
    private val filtered=mode.startsWith("source:")
    private var scanGeneration=0L
    @Volatile private var activeTransport:NativeApi?=null
    private var restoreSelection:String?=null
    private val files=key=="list_location"
    private val initial=field.getString("value").let{if(multi)it.split('\n')else listOf(it)}.filter{it.isNotEmpty()&&!Regex("^\\s*[#＃]").containsMatchIn(it)&&it.length<=8192}.toSet()
    private val selected=initial.toMutableSet()
    private var path=""
    private var parent=""
    private var next:Long?=null
    private var entries=emptyList<JSONObject>()
    private var shortcuts=emptyList<JSONObject>()
    private var showHidden=false
    private var sortBy="name"
    private var sortDesc=false
    private var revision=0L
    private var loading=false
    private var error=""
    private var notice=""
    init{require(key in setOf("Custom_path","Output_path","list_location")&&initial.size<=256)}
    fun model()=obj(
        "session" to identity,
        "selectionRevision" to revision,
        "title" to if(multi)"選擇備份資料夾" else if(files)"選擇應用清單檔案" else "選擇備份目的地",
        "multi" to multi,
        "files" to files,
        "filtered" to filtered,
        "selected" to arr(selected),
        "entries" to arr(entries),
        "shortcuts" to arr(shortcuts),
        "showHidden" to showHidden,
        "sortBy" to sortBy,
        "sortDesc" to sortDesc,
        "path" to path,
        "parent" to parent,
        "next" to next,
        "loading" to loading,
        "error" to error,
        "notice" to notice,
        "resumeSession" to session.api.identity
    )
    fun draft()=obj("identity" to identity,"mode" to mode,"key" to key,"base" to field.getString("value"),"path" to path,"selected" to arr(selected),"count" to entries.size)
    private fun cancelInFlight(){
        ++scanGeneration
        activeTransport?.close()
        activeTransport=null
    }
    fun loadInitial(){
        saved?.optJSONArray("selected")?.takeIf{it.length()<=256}?.let{values->
            val paths=values.strings();require(paths.all{it.length<=8192&&!it.contains('\n')&&!it.contains('\r')});selected.clear();selected.addAll(if(multi)paths else paths.take(1))
        }
        if(filtered)restoreSelection=selected.singleOrNull()
        load(saved?.optString("path")?:initial.firstOrNull()?:"")
        val count=saved?.optInt("count",0)?.coerceIn(0,10000)?:0
        while(!filtered&&error.isEmpty()&&entries.size<count&&next!=null){val previous=entries.size;load(path,next!!,true);if(entries.size<=previous)break}
    }
    private fun load(target:String,offset:Long=0,append:Boolean=false){
        require(!target.contains('\n')&&!target.contains('\r')&&target.length<=8192&&offset>=0)
        cancelInFlight()
        val generation=scanGeneration
        if(filtered&&!append){path=target;parent="";entries=emptyList();next=null;selected.clear();revision++}
        val background=filtered && append
        var changed=false
        if(!background){loading=true;error="";session.emit()}
        val payload=if(filtered) listOf(mode,key,offset.toString(),target).joinToString("\n")
            else listOf(mode,key,offset.toString(),target,if(showHidden)"1" else "0",sortBy,if(sortDesc)"1" else "0").joinToString("\n")
        val transport=session.api.fork()
        activeTransport=transport
        try{
            val result=JSONObject(transport.post("browse-path",payload))
            if(generation!=scanGeneration)return
            val found=result.getJSONArray("entries").modelObjects();require(found.size<=1000)
            path=result.getString("path");parent=result.getString("parent");next=if(result.isNull("next"))null else result.getLong("next")
            result.optJSONArray("shortcuts")?.let{shortcuts=it.modelObjects()}
            if(found.isNotEmpty() || !append){entries=if(append)entries+found.take(10000-entries.size) else found;changed=true}
            restoreSelection?.let{candidate->if(found.any{it.getString("path")==candidate}){selected.add(candidate);revision++;restoreSelection=null}}
            if(entries.size>=10000 && next!=null){next=null;error="結果已達一萬筆，請縮小搜尋範圍"}
        }catch(e:Exception){
            if(generation!=scanGeneration)return
            error=e.message?.take(8192)?:session.catalog.text("無法讀取資料夾",session.appearance.values["language"]?:"zh-Hant")
        }finally{
            if(activeTransport===transport)activeTransport=null
            try{transport.close()}catch(_:Exception){}
            if(generation==scanGeneration){
                loading=false
                if(!background || changed || next==null || error.isNotEmpty())session.emit()
            }
        }
        if(filtered && generation==scanGeneration && error.isEmpty() && next!=null && entries.size<10000)session.later(16){
            if(scanGeneration==generation && !session.finished)load(path,next!!,true)
        }
    }
    private fun canonicalForNesting(p:String):String {
        val n=p.trimEnd('/').ifEmpty{"/"}
        return when{
            n=="/sdcard" || n=="/storage/self/primary" -> "/storage/emulated/0"
            n.startsWith("/sdcard/") -> "/storage/emulated/0/"+n.removePrefix("/sdcard/")
            n.startsWith("/storage/self/primary/") -> "/storage/emulated/0/"+n.removePrefix("/storage/self/primary/")
            else -> n
        }
    }
    private fun isDescendantPath(child:String,parent:String):Boolean {
        val c=canonicalForNesting(child);val p=canonicalForNesting(parent)
        return c!=p && (p=="/" || c.startsWith("$p/"))
    }
    private fun isSameOrDescendantOfSelected(target:String):Boolean {
        val c=canonicalForNesting(target)
        return selected.any{val s=canonicalForNesting(it); c==s || s=="/" || c.startsWith("$s/")}
    }
    private fun isAncestorOrShortcut(target:String):Boolean {
        if(target in listOf(parent,"/sdcard","/"))return true
        if(shortcuts.any{it.optString("path")==target})return true
        if(path.startsWith("/") && target.startsWith("/") && (path==target || path.startsWith(if(target=="/")"/" else "$target/")))return true
        return entries.any{it.getBoolean("directory")&&it.getString("path")==target}
    }
    private fun runManage(op:String,targetPath:String,arg:String,successMsg:String){
        if(loading||filtered)return
        error="";notice=""
        try{
            session.api.post("picker-manage",listOf(op,targetPath,arg).joinToString("\n"))
            notice=successMsg
            load(path)
        }catch(e:Exception){
            error=e.message?.take(1024)?:session.catalog.text("操作失敗",session.appearance.values["language"]?:"zh-Hant")
            session.emit()
        }
    }
    fun returnsToEditor()=!loading&&(parent.isEmpty()||parent==path)
    fun back(){
        if(loading){cancelInFlight();loading=false;session.emit();return}
        if(parent.isNotEmpty()&&parent!=path)load(parent)else{cancelInFlight();done()}
    }
    fun action(event:JSONObject){
        if(event.optString("session")!=identity)return
        notice=""
        when(event.optString("kind")){
            "cancel"->{cancelInFlight();done()}
            "open"->{
                val target=event.optString("path")
                val goingUp=target==parent || (path.startsWith("/") && target.startsWith("/") && isDescendantPath(path,target))
                if(multi&&!files&&!filtered&&!goingUp&&target.isNotEmpty()&&isSameOrDescendantOfSelected(target)){
                    notice=session.catalog.text("已選取整個資料夾，取消勾選後即可進入",session.appearance.values["language"]?:"zh-Hant")
                    session.emit()
                }else if(target.isNotEmpty()&&isAncestorOrShortcut(target)){restoreSelection=null;load(target)}
            }
            "open-path"->{
                val target=event.getString("path")
                if(target.startsWith("/") && target.length<=4096 && target.none(Char::isISOControl)){
                    restoreSelection=null
                    load(target)
                }
            }
            "toggle-hidden"->{
                if(!filtered){showHidden=!showHidden;load(path)}
            }
            "sort"->{
                if(!filtered){
                    val nextBy=event.optString("sortBy","name").takeIf{it in setOf("name","mtime","size")}?:"name"
                    val nextDesc=event.optBoolean("sortDesc",false)
                    sortBy=nextBy;sortDesc=nextDesc
                    load(path)
                }
            }
            "mkdir"->{
                val name=event.optString("name").trim()
                if(path.startsWith("/") && name.isNotEmpty())runManage("mkdir",path,name,"已建立資料夾：$name")
            }
            "rename"->{
                val target=event.optString("path")
                val name=event.optString("name").trim()
                if(target.startsWith("/") && name.isNotEmpty())runManage("rename",target,name,"已重新命名為：$name")
            }
            "rmdir"->{
                val target=event.optString("path")
                if(target.startsWith("/"))runManage("rmdir",target,"","已刪除空資料夾")
            }
            "more"->next?.let{if(!loading)load(path,it,true)}
            "remove"->{if(event.optLong("revision",-1)==revision){val indices=event.optJSONArray("indices")?:return;val paths=selected.toList();require(indices.length()<=256);val remove=(0 until indices.length()).map{indices.getInt(it)};require(remove.all{it in paths.indices});remove.forEach{selected.remove(paths[it])};revision++;session.emit()}}
            "select"->{
                val target=event.optString("path")
                val valid=if(files)entries.any{!it.getBoolean("directory")&&it.getString("path")==target}else (!filtered&&target==path)||entries.any{it.getBoolean("directory")&&it.getString("path")==target}
                if(!loading&&valid){
                    restoreSelection=null
                    val lang=session.appearance.values["language"]?:"zh-Hant"
                    val targetCanon=canonicalForNesting(target)
                    val existingSame=selected.firstOrNull{canonicalForNesting(it)==targetCanon}
                    if(existingSame!=null){
                        selected.remove(existingSame)
                    }else if(multi&&!files&&!filtered){
                        if(selected.any{isDescendantPath(target,it)}){
                            notice=session.catalog.text("已被上層已選資料夾涵蓋，無需重複選擇",lang)
                            session.emit()
                            return
                        }
                        val children=selected.filter{isDescendantPath(it,target)}
                        if(children.isNotEmpty()){
                            selected.removeAll(children.toSet())
                            notice=session.catalog.text("已自動合併下層已選子資料夾，避免重複備份",lang)
                        }
                        if(selected.size<256)selected.add(target)else error=session.catalog.text("一次最多選擇 256 個路徑。",lang)
                    }else{
                        if(!multi)selected.clear()
                        if(selected.size<256)selected.add(target)else error=session.catalog.text("一次最多選擇 256 個路徑。",lang)
                    }
                    revision++;session.emit()
                }
            }
            "confirm"->{
                if(loading||(filtered&&selected.isEmpty()))return
                cancelInFlight()
                if(multi){
                    val lines=field.getString("value").split('\n').filterNot{it in initial&&it !in selected}.toMutableList()
                    for(item in selected.sorted())if(item !in lines)lines.add(item)
                    field.put("value",lines.joinToString("\n"))
                }else field.put("value",selected.firstOrNull()?:"")
                done()
            }
        }
    }
}
