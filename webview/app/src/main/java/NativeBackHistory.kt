package io.github.yawasau.speedbackup.webview

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** Worker-owned presentation history. The live controller always decides what Back does. */
internal class NativeBackHistory(context:Context) {
    companion object {
        // Preview files are best effort. Keep disk sync and Android Keystore off
        // the first-frame path and serialize writers across Activity instances.
        private val diskLock=Any()
        private val writer=java.util.concurrent.ThreadPoolExecutor(0,1,30,java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(8),
            java.util.concurrent.ThreadFactory { task -> Thread(task,"native-preview-cache").apply{isDaemon=true} },
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy())
    }
    private val directory=File(context.cacheDir,"back-previews")
    private val visited=linkedMapOf<String,NativeChrome.Prepared>()
    private var menu:NativeChrome.Prepared?=null
    private var lastKey=""
    private var lastParent:NativeChrome.Prepared?=null

    private fun stable(route:String,epoch:String)=route.removePrefix("submenu:$epoch:").let {
        if(it==route)route else "submenu:$it"
    }

    private fun persist(file:AtomicFile,json:String) {
        runCatching {
            synchronized(diskLock) {
                if(json.toByteArray().size>262144) { file.delete();return }
                directory.mkdirs()
                val bytes=NativeStateCipher.seal(json).toByteArray()
                val out=file.startWrite()
                try {out.write(bytes);file.finishWrite(out)}catch(e:Exception){file.failWrite(out);throw e}
                directory.listFiles()?.filter{it.isFile&&it.name.length==64}?.sortedByDescending{it.lastModified()}?.drop(24)?.forEach{it.delete()}
            }
        }
    }

    fun parent(address:String,current:NativeChrome.Prepared):NativeChrome.Prepared? {
        val data=current.data
        val route=nativeDocumentRoute(data)
        val explicit=data.optString("backRoute")
        val managed=data.optBoolean("returnToMenu")
        val key=address+"\n"+stable(route,data.optString("epoch"))+"\n"+stable(explicit,data.optString("epoch"))+"\n"+managed
        val live=if(explicit.isNotEmpty())visited[address+"\n"+explicit] ?: (if(route.startsWith("local-restore:") && explicit in setOf("menu::","local-restore:sets")) visited.values.lastOrNull{nativeDocumentRoute(it.data)==explicit} else null) else if(managed)menu else null
        if(key!=lastKey || (lastParent==null && live!=null)){
            lastKey=key
            lastParent=if(explicit.isEmpty()&&!managed)null else {
                val file=AtomicFile(File(directory,resumeKey(address,key)))
                runCatching {
                    if(live!=null){
                        val json=live.signature
                        writer.execute { persist(file,json) }
                        live
                    }else{
                        val saved=JSONObject(NativeStateCipher.open(synchronized(diskLock){file.readFully()}.decodeToString()))
                        val previous=nativeDocumentRoute(saved)
                        if(explicit.isNotEmpty()){
                            require(stable(previous,saved.getString("epoch"))==stable(explicit,data.getString("epoch")))
                            saved.put("sectionRoute",explicit)
                        }else require(saved.has("menu"))
                        NativeChrome.Prepared(saved,saved.toString(),emptyList(),0)
                    }
                }.getOrElse{live}
            }
        }
        if(!data.optBoolean("prompt")&&!data.optBoolean("menuHandoff")&&!data.has("overlay")&&
            data.optJSONObject("screen")?.has("dialog")!=true&&!data.has("picker")&&
            current.logs.isEmpty()&&!route.contains("console")&&!route.contains("loading")&&
            !data.optBoolean("finished")&&current.signature.length<=262144){
            val id=address+"\n"+route
            visited.remove(id);visited[id]=current
            if(visited.size>24)visited.remove(visited.keys.first())
            if(data.has("menu"))menu=current
        }
        if(lastParent==null && explicit=="menu::" && !data.optBoolean("prompt") && !data.has("overlay")){
            val projection=data.optJSONObject("functionsPreview") ?: return null
            val parent=JSONObject(current.signature)
            parent.remove("functionsPreview")
            parent.put("sectionRoute",explicit).put("backRoute","").put("selected",1)
                .put("backPanel",0).put("navigationRoot",true).put("returnToMenu",false)
            parent.getJSONObject("menu").apply {
                remove("actionGroup")
                put("choices",projection.getJSONArray("choices"))
                put("backupStats",projection.getJSONObject("backupStats"))
            }
            return NativeChrome.Prepared(parent,parent.toString(),emptyList(),0)
        }
        return lastParent
    }
}
