package io.github.yawasau.speedbackup.webview

import android.content.Context
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** A launcher receipt survives an absent backend. Classification/privileged capture belongs to Rust. */
internal object LauncherDiagnostics {
    private val timer=Executors.newSingleThreadScheduledExecutor()
    private val collector=Executors.newSingleThreadExecutor()
    class Attempt(private val context:Context,private val complete:(File?,String)->Unit) {
        private val recorded=AtomicBoolean(false)
        @Volatile var rootAvailable=false
        @Volatile var callerOutput:()->String={""}
        private val deadline=timer.schedule({failure("launcher_timeout")},150,TimeUnit.SECONDS)
        fun finished(code:Int){deadline.cancel(false);if(code!=0)failure("launcher_exit_failed",code)}
        fun failure(reason:String,exit:Int?=null){
            deadline.cancel(false)
            if(!recorded.compareAndSet(false,true))return
            val root=rootAvailable
            val details=runCatching{callerOutput().takeLast(32768)}.getOrDefault("")
            collector.execute {
                try {complete(capture(context,reason,exit,root,details),"")}
                catch(e:Exception){
                    // Keep a minimal reason even when capture/archive publication failed.
                    val message="reason=$reason\ncollection_failed=${e.javaClass.simpleName}\noriginalWork=untouched\n"
                    val receipt=runCatching {File(context.filesDir,"diagnostic-share/SpeedBackup_launcher_error.txt").apply{parentFile?.mkdirs();writeText(message)}}.getOrNull()
                    complete(receipt,message)
                }
            }
        }
    }
    fun attempt(context:Context,complete:(File?,String)->Unit)=Attempt(context.applicationContext,complete)
    private fun process(command:List<String>,directory:File,name:String,seconds:Long):Int {
        val out=File(directory,"$name.out");val err=File(directory,"$name.err")
        val child=ProcessBuilder(command).redirectOutput(out).redirectError(err).start()
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds)
        try {
            while(!child.waitFor(100,TimeUnit.MILLISECONDS)) {
                check(System.nanoTime()<end){"diagnostic process timeout"}
                check(out.length()<=32L*1024*1024&&err.length()<=65536){"diagnostic size limit"}
            }
            check(out.length()<=32L*1024*1024&&err.length()<=65536){"diagnostic size limit"}
            return child.exitValue()
        }finally{if(child.isAlive)child.destroyForcibly()}
    }
    private fun capture(context:Context,reason:String,exit:Int?,root:Boolean,details:String):File {
        require(reason in setOf("launcher_timeout","launcher_exit_failed","launcher_root_unavailable","launcher_entry_unregistered"))
        val store=File(context.filesDir,"diagnostic-share");check(store.isDirectory||store.mkdirs())
        val id=UUID.randomUUID().toString()
        val directory=File(store,"launcher_$id");check(directory.mkdir())
        val receipt=JSONObject().put("schema",1).put("reason",reason).put("exit",exit?:JSONObject.NULL)
            .put("time",System.currentTimeMillis()).put("rootAvailable",root).put("originalWork","untouched")
        File(directory,"reason.json").writeText(receipt.toString(2))
        File(directory,"launcher-output.log").writeText(details)
        var nativeUnavailable=!root
        if(root) {
            // Independent process, never the cached shell that owns a pending start/backup.
            // Trust only root-owned, non-writable fixed runtime components; no intent paths.
            val hostUser = android.os.Process.myUid() / 100000
            val apk = context.applicationInfo.sourceDir
            require(apk.matches(Regex("/data/app/[a-zA-Z0-9_./~=+-]+/base[.]apk")))
            val command = """
                set -eu
                umask 077
                export SPEEDBACKUP_HOST_USER=$hostUser
                stage=$(mktemp -d /data/local/tmp/sb-launch-diag.XXXXXXXX)
                trap 'rm -f "${'$'}stage/speednative"; rmdir "${'$'}stage"' EXIT
                unzip -p '$apk' assets/backend/tools/speednative > "${'$'}stage/speednative"
                chmod 700 "${'$'}stage/speednative"
                "${'$'}stage/speednative" speedscan startup-diagnostics $reason --stream
            """.trimIndent()
            try {
                val transport=process(listOf("su","-c",command),directory,"native",40)
                val result=File(directory,"native.err").readText().lineSequence().lastOrNull{it.matches(Regex("SPEEDBACKUP_DIAGNOSTIC_EXIT=[0-9]{1,3}"))}
                val rc=result?.substringAfter('=')?.toInt()?:transport
                receipt.put("nativeExit",rc)
                receipt.put("transportExit",transport)
                // Any failed native capture needs the independent app-only fallback,
                // including exit 1 before the runtime directory has been provisioned.
                nativeUnavailable=rc!=0
                if(rc==0){
                    val archive=File(directory,"native.out")
                    val header=ByteArray(512);val count=archive.inputStream().use{it.read(header)}
                    check(count==512&&String(header,257,5,Charsets.US_ASCII)=="ustar"){"invalid diagnostic archive"}
                    check(archive.renameTo(File(directory,"native-diagnostics.tar")))
                }
            }catch(e:Exception){nativeUnavailable=true;receipt.put("nativeCollectionFailure",e.javaClass.simpleName)}
        }
        if(nativeUnavailable) {
            // Unprivileged fallback can only see this app's logs. Denial/empty output is recorded.
            try {receipt.put("fallbackLogcatExit",process(listOf("/system/bin/logcat","-d","-b","crash","-b","main","--pid=${android.os.Process.myPid()}","-t","300","-v","threadtime"),directory,"app-logcat",4))}
            catch(e:Exception){receipt.put("fallbackCollectionFailure",e.javaClass.simpleName)}
            receipt.put("scope","App-only fallback; root/native unavailable; system logs may be inaccessible")
        }
        File(directory,"reason.json").writeText(receipt.toString(2))
        directory.listFiles()?.filter{it.name!="native-diagnostics.tar"&&it.isFile}?.forEach { file->
            val text=file.inputStream().use{input->
                val bytes=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                while(bytes.size()<1024*1024){val n=input.read(buffer,0,minOf(buffer.size,1024*1024-bytes.size()));if(n<0)break;bytes.write(buffer,0,n)}
                bytes.toString("UTF-8")
            }
            file.writeText(text.replace(Regex("(?:https?://|unix://sb-ui-)[^\\s\\\"]+"),"[redacted-url]"))
        }
        val partial=File(store,"SpeedBackup_launcher_$id.zip.part")
        ZipOutputStream(partial.outputStream()).use { zip->
            directory.listFiles()!!.filter{it.isFile}.sortedBy{it.name}.forEach { file->
                zip.putNextEntry(ZipEntry(file.name));file.inputStream().use{it.copyTo(zip)};zip.closeEntry()
            }
        }
        val archive=File(store,"SpeedBackup_launcher_$id.zip");check(partial.renameTo(archive))
        directory.deleteRecursively() // Only this fresh UUID directory; never runtime/work directories.
        store.listFiles()?.filter{it.isFile&&it.name.matches(Regex("SpeedBackup_launcher_[0-9a-f-]{36}\\.zip"))}
            ?.sortedByDescending{it.lastModified()}?.drop(10)?.forEach{it.delete()}
        return archive
    }
}
