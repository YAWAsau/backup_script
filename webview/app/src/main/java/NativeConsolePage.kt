package io.github.yawasau.speedbackup.webview

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class NativeConsolePage(private val session:NativeSession):NativePage{
    private companion object {
        private val eventLine=Regex("^WEBUI_EVENT(?:\\s|$)")
        private val overallLine=Regex("^-?\\s*完成\\s*(\\d{1,3})%")
        private val ansiEscape=Regex("\u001b\\[[0-?]*[ -/]*[@-~]")
        private val terminalProgress=Regex("(?:%|[0-9]+/[0-9]+)\\s*\\[[\\s█▓▒░■□▏▎▍▌▋▊▉\\\\/━─=><.\\-]*\\]")
        private val percentage=Regex("(?:^|[^0-9])([0-9]{1,3}(?:\\.[0-9]+)?)\\s*%")
        private val countFraction=Regex("(?:^|[^0-9/])([0-9]{1,5})\\s*/\\s*([1-9][0-9]{0,4})(?:$|[^0-9/])")
        private val speedPattern=Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(KB|MB|GB)/s",RegexOption.IGNORE_CASE)
        private val fallbackAppLine=Regex("^(?:備份|备份|恢復|恢复)\\s+(.+)$")
    }
    private val c get()=session.controls
    private val polling=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"native-console-poll").apply{isDaemon=true}}
    private val displayTimer=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"display-hint-expiry").apply{isDaemon=true}}
    private val closed=AtomicBoolean()
    override val tickIntervalMillis:Long=1000L
    private var visible=false
    private var powerApi:NativeApi?=null
    private var powerUrl=""
    private var powerDismissed=""
    private var powerRemaining=30000L
    private fun clearPower(){powerApi?.close();powerApi=null;powerUrl=""}
    private fun finishPower(send:Boolean){
        val api=powerApi?:return
        powerDismissed=powerUrl
        try { api.post(if(send)"choose" else "cancel",if(send)"1" else "") }
        catch(_:Exception){if(send)session.status="關機請求結果尚未確認，請查看日誌。"}
        finally {clearPower();session.emit()}
    }
    private fun syncPower(url:String){
        if(url==powerUrl)return
        clearPower()
        if(url.isEmpty())return
        if(url==powerDismissed)return
        powerApi=NativeApi(url);powerUrl=url
        tick()
    }
    override fun tick(){
        val api=powerApi
        if(api!=null && visible){
            try {powerRemaining=JSONObject(api.post("countdown","")).getLong("remainingMs");session.emit()}
            catch(_:Exception){powerDismissed=powerUrl;clearPower();session.emit()}
        }
        if(!ended && pending.isEmpty() && hasBackendTelemetry && backendEtaAnchor!=null){
            val cur=liveBackendEtaSec()
            if(cur!=lastEmittedEtaSec){
                lastEmittedEtaSec=cur
                pushOverlaySnapshot()
                if(visible) session.emit()
            }
        }
    }
    override fun lifecycle(visible:Boolean){
        this.visible=visible
        if (visible) TaskOverlayState.setForeground(session.appContext, true) else pushOverlaySnapshot()
    }
    private var overlayKind="app"
    private var overlayPkg=""
    private var overlayAppName=""
    private var overlayCount=""
    private var overlaySpeed=""
    private var overlaySize=""
    private var overlayIconB64=""
    private var workers:JSONArray?=null
    private var workerSignature=""
    private var hasBackendTelemetry=false
    private var backendPct:Int?=null
    private var backendEtaSec:Long?=null
    @Volatile private var backendEtaAnchor:Pair<Long,Long>?=null
    private var lastEmittedEtaSec:Long?=null
    private fun liveBackendEtaSec():Long?{
        val (base,baseMs)=backendEtaAnchor ?: return null
        val elapsed=((android.os.SystemClock.elapsedRealtime()-baseMs)/1000L).coerceAtLeast(0L)
        return (base-elapsed).coerceAtLeast(1L)
    }
    private fun resetOverlayTelemetry(){
        workers=null;workerSignature=""
        overlayKind="app";overlayPkg="";overlayAppName="";overlayCount="";overlaySpeed="";overlaySize="";overlayIconB64=""
        overall=null;hasBackendTelemetry=false;backendPct=null;backendEtaSec=null;backendEtaAnchor=null;lastEmittedEtaSec=null
    }
    private fun applyBackendTelemetry(t:JSONObject){
        hasBackendTelemetry=true
        val nextWorkers=t.optJSONArray("workers")?.takeIf{it.length() in 1..3}
        val signature=nextWorkers?.toString().orEmpty()
        if(signature!=workerSignature){
            workers=nextWorkers
            workerSignature=signature
        }
        if(!t.optBoolean("active",false)){
            overlayCount="";overlaySpeed="";overlaySize="";backendPct=null;backendEtaSec=null;backendEtaAnchor=null;lastEmittedEtaSec=null
            return
        }
        val k=t.optString("kind")
        if(k.isNotEmpty()) overlayKind=k
        val p=t.optString("pkg")
        if(p.isNotEmpty() || k in setOf("tail","wifi","comms")) overlayPkg=p
        val a=t.optString("app")
        if(a.isNotEmpty()) overlayAppName=a
        val cnt=t.optString("count")
        if(cnt.isNotEmpty() || k in setOf("wifi","comms")) overlayCount=cnt
        // Backend speed/size are authoritative and intentionally empty between tar phases.
        overlaySpeed=t.optString("speed")
        overlaySize=t.optString("size")
        // Icon is only embedded on initial/reconnect polls; preserve live OVERLAY_ICON otherwise.
        val ic=t.optString("icon")
        if(ic.isNotEmpty()) overlayIconB64=ic
        backendPct=if(t.has("pct")&&!t.isNull("pct")) t.optInt("pct").coerceIn(0,99) else null
        val nextEta=if(t.has("etaSec")&&!t.isNull("etaSec")) t.optLong("etaSec").coerceAtLeast(1L) else null
        backendEtaSec=nextEta
        backendEtaAnchor=nextEta?.let{ it to android.os.SystemClock.elapsedRealtime() }
        lastEmittedEtaSec=nextEta
        if(backendPct!=null) overall=backendPct
    }
    private fun formatSeconds(sec:Long):String {
        val s=sec.coerceAtLeast(1L)
        val m=s/60
        val r=s%60
        return if(m>=60)String.format(java.util.Locale.ROOT,"%d:%02d:%02d",m/60,m%60,r)
        else String.format(java.util.Locale.ROOT,"%02d:%02d",m,r)
    }
    private fun archiveEta():String = liveBackendEtaSec()?.let(::formatSeconds) ?: "估算中"
    private fun cleanOverlayStep(raw:String):String {
        val stripped=raw
            .replace(Regex("(?:已處理約|已处理约)\\s*[0-9]+(?:\\.[0-9]+)?\\s*(?:KB|MB|GB|B)",RegexOption.IGNORE_CASE),"")
            .replace(speedPattern,"")
            .replace(Regex("\\s{2,}")," ")
            .trim()
        return stripped.ifEmpty{"正在處理…"}
    }
    private fun pushOverlaySnapshot(){
        val state=OverlayJobState.resolve(operationOutcome,stop,ended,exitCode,pending.isNotEmpty())
        val running=state==OverlayJobState.RUNNING
        val success=state==OverlayJobState.SUCCESS
        val error=state==OverlayJobState.FAILED || state==OverlayJobState.PARTIAL
        val resolvedPct=backendPct ?: overall
        val pct=if(success)100 else (resolvedPct ?: 0).coerceIn(0,99)
        val mode=state.label.ifEmpty { jobTitle.ifBlank { "任務執行中" } }
        val app=if(success)"全部完成" else overlayAppName.ifEmpty {jobTitle.ifBlank {mode}}
        val step=when(state){
            OverlayJobState.RUNNING->cleanOverlayStep(progress)
            OverlayJobState.FINALISING->"已回報成功，正在收尾"
            OverlayJobState.STOPPING->"正在停止工作並清理暫存"
            OverlayJobState.WAITING->"點擊返回查看待處理操作"
            OverlayJobState.FAILED,OverlayJobState.PARTIAL->if(!ended && pending.isEmpty())"正在收尾，點擊查看日誌" else "點擊查看原因與執行日誌"
            else->"點擊查看執行日誌"
        }
        val glyph=when {error->"!";success->"✓";else->app.firstOrNull()?.uppercaseChar()?.toString()?:"S"}
        val speed=if(running)overlaySpeed.ifEmpty{"—"} else state.label
        TaskOverlayState.update(session.appContext,TaskOverlaySnapshot(
            active=true,
            itemKind=when{error->"error";success->"done";else->overlayKind},
            packageName=overlayPkg,
            iconBase64=overlayIconB64,
            modeLabel=mode,
            appName=app,
            appGlyph=glyph,
            countText=overlayCount,
            stepText=if(overlayCount.isNotEmpty()&&!step.contains(overlayCount))"$step · $overlayCount" else step,
            percent=pct,
            speedText=speed,
            doneSizeText=overlaySize.ifEmpty{"—"},
            etaText=when { success->"00:00"; !ended && pending.isEmpty()->archiveEta(); else->"—" },
            isDone=success,
            isError=error
        ),visible)
    }
    private var cursor=0L
    private var stateRevision:Long?=null
    private var displaySleep=0
    private var displaySleepDeadline=0L
    private var pending=""
    private var stop=""
    private var rebootReceipt=""
    private var ended=false
    private var operationOutcome=""
    private var failureDetail=""
    private var failureCode=0
    private var exitCode:Int?=null
    private var title="工作執行中"
    private var jobTitle=""
    private var progress="正在執行，請查看下方日誌"
    private var streamProgress=""
    private var overall:Int?=null
    private val live=ArrayDeque<JSONObject>()
    private var liveCharacters=0
    private var history:JSONObject?=null
    private val historic=ArrayDeque<JSONObject>()
    private var historyRevision=0L
    private var archiveEnd=0L
    private var direction=""
    private var decoder=logDecoder(live,0,true)
    private fun logDecoder(target:ArrayDeque<JSONObject>,start:Long,updateProgress:Boolean=false,skipIconTail:Boolean=false):NativeLogDecoder {
        var from=start
        lateinit var result:NativeLogDecoder
        result=NativeLogDecoder({text,runs->
            if(updateProgress && text.startsWith("WEBUI_EVENT OVERLAY_ITEM\t")){
                val cols=text.trimEnd('\r','\n').split('\t')
                if(cols.size>=5){
                    overlayKind=cols[1].ifEmpty{"app"}
                    val cnt=cols[2]
                    if(cnt!="-" && cnt.isNotEmpty()){
                        overlayCount=cnt
                        val frac=cnt.split('/')
                        val cur=frac.getOrNull(0)?.toIntOrNull()
                        val tot=frac.getOrNull(1)?.toIntOrNull()
                        if(cur!=null && tot!=null && tot>0 && cur in 0..tot && !hasBackendTelemetry) {
                            overall=((cur*100)/tot).coerceIn(0,100)
                        }
                    } else if(overlayKind in setOf("wifi","comms")) {
                        overlayCount=""
                    }
                    val pkg=cols[3]
                    overlayPkg=if(pkg=="-")"" else pkg
                    val lbl=cols[4].trim()
                    if(lbl.isNotEmpty()) overlayAppName=lbl
                    overlayIconB64=""
                    if(!hasBackendTelemetry){overlaySpeed="";overlaySize=""}
                }
            }
            if(updateProgress && text.startsWith("WEBUI_EVENT OVERLAY_ICON\t")){
                val cols=text.trimEnd('\r','\n').split('\t')
                if(cols.size>=3 && (overlayPkg.isEmpty() || cols[1]==overlayPkg)){
                    overlayIconB64=cols[2]
                }
            }
            if(updateProgress && text.startsWith("WEBUI_EVENT DISPLAY_SLEEP ")){
                val parts=text.trim().split(' ')
                val deadline=parts.getOrNull(2)?.toLongOrNull()?.times(1000)?:0L
                val count=parts.getOrNull(3)?.toIntOrNull()?:-1
                val delay=deadline-System.currentTimeMillis()
                if(count in 0..3 && delay in 1..5000){
                    displaySleep=count;displaySleepDeadline=deadline
                    if(count>0 && !closed.get())displayTimer.schedule({session.execute{
                        if(!closed.get() && displaySleepDeadline==deadline && displaySleep>0){displaySleep=0;session.emit()}
                    }},delay,TimeUnit.MILLISECONDS)
                }
            }
            if(!eventLine.containsMatchIn(text.trimStart())){
                if(updateProgress){
                    val trimmed=text.trim()
                    if(trimmed.startsWith("執行：")||trimmed.startsWith("执行：")){
                        val parsed=trimmed.substringAfter("：").trim()
                        if(parsed.isNotEmpty())jobTitle=parsed
                    }
                    val pct=overallLine.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.takeIf{it<=100}
                    if(pct!=null){
                        overall=pct
                    } else if(!trimmed.contains("MB/") && !trimmed.contains("KB/") && !trimmed.contains("GB/") && !trimmed.contains("/data/") && !trimmed.contains("/storage/")) {
                        countFraction.find(trimmed)?.let { m ->
                            val cur=m.groupValues[1].toIntOrNull()
                            val tot=m.groupValues[2].toIntOrNull()
                            if(cur!=null && tot!=null && cur in 0..tot){
                                overall=((cur*100)/tot).coerceIn(0,100)
                                overlayCount="$cur/$tot"
                            }
                        }
                    }
                    if(overlayAppName.isEmpty())fallbackAppLine.find(trimmed)?.groupValues?.get(1)?.trim()?.takeIf{
                        it.isNotEmpty() && !it.startsWith("第") && !it.startsWith("剩下") && !it.contains("完成")
                    }?.let{overlayAppName=it}
                }
                target.add(c.ephemeral("log",text).put("from",from).put("next",result.position).put("spans",arr(runs.map{obj("text" to it.text,"color" to it.color,"weight" to it.weight)})))
                if(target===live){liveCharacters+=text.length;while(live.size>800||liveCharacters>160000)liveCharacters-=live.removeFirst().getString("label").length}
            }
            from=result.position
        },{value->if(updateProgress&&value.isNotBlank()&&!terminalProgress.containsMatchIn(value))progress=value},start,skipIconTail)
        return result
    }
    private fun trimWindow(rows:ArrayDeque<JSONObject>,removeEnd:Boolean){
        var chars=rows.sumOf{it.getString("label").length}
        while(rows.size>800||chars>160000){val row=if(removeEnd)rows.removeLast()else rows.removeFirst();chars-=row.getString("label").length}
    }
    private fun updateHistory(from:Long?=null,next:Long?=null){
        if(historic.isNotEmpty()||from!=null||next!=null)history=obj(
            "from" to (from?:historic.firstOrNull()?.getLong("from")?:history?.optLong("from")?:0L),
            "next" to (next?:historic.lastOrNull()?.getLong("next")?:history?.optLong("next")?:0L))
        historyRevision++
        history?.let{session.writeState(obj("historyFrom" to it.getLong("from")));session.api.post("history-view",it.getLong("from").toString())}
    }
    override fun load(){
        try{
            val page=JSONObject(session.api.post("history","tail"))
            archiveEnd=page.getLong("total")
            val from=page.getLong("from");decoder=logDecoder(live,from,true,page.optBoolean("iconTail"))
            decoder.bytes(android.util.Base64.decode(page.getString("data"),android.util.Base64.DEFAULT));cursor=page.getLong("next")
            val saved=session.api.get("history-view").trim().toLongOrNull()
            if(saved!=null){val old=JSONObject(session.api.post("history","after\t$saved"));history=old;historic.clear();logDecoder(historic,old.getLong("from"),skipIconTail=old.optBoolean("iconTail")).bytes(android.util.Base64.decode(old.getString("data"),android.util.Base64.DEFAULT));direction="resume";updateHistory()}
        }catch(e:Exception){
            // A history fallback is ready only after real live data was read and decoded.
            val result=JSONObject(session.api.post("output","0"))
            val from=result.getLong("from");val next=result.getLong("next")
            val bytes=android.util.Base64.decode(result.getString("data"),android.util.Base64.DEFAULT)
            history=null;historic.clear();live.clear();liveCharacters=0;resetOverlayTelemetry()
            decoder=logDecoder(live,from,true,result.optBoolean("iconTail"));decoder.bytes(bytes);cursor=next
            result.optJSONObject("telemetry")?.let(::applyBackendTelemetry)
            session.status="無法接回較早日誌，已改為即時日誌：${e.message}"
        }
        poll()
    }
    private fun schedulePoll(delay:Long){
        if(closed.get()||ended)return
        try{polling.schedule({session.execute{poll()}},delay,TimeUnit.MILLISECONDS)}catch(_:java.util.concurrent.RejectedExecutionException){}
    }
    private fun poll(){
        if(closed.get())return
        // Long polling owns a separate worker; stop/continue never queue behind it.
        val request=cursor.toString()+(stateRevision?.let{"\t$it"}?:"")
        polling.execute{
            try{
                val result=JSONObject(session.api.post("output",request))
                session.execute{
                    if(!closed.get()){
                      var retryDelay:Long?=null
                      try{
                        val priorWorkers=workerSignature
                        val before=listOf(cursor,pending,stop,ended,operationOutcome,failureDetail,failureCode,title,progress,session.status,powerUrl,rebootReceipt,backendPct,backendEtaSec,overlayKind,overlayPkg,overlayAppName,overlayCount,overlaySpeed,overlaySize,overlayIconB64)
                        syncPower(result.optString("modal"))
                        val bytes=android.util.Base64.decode(result.getString("data"),android.util.Base64.DEFAULT)
                        if(result.getLong("from")!=cursor){live.clear();liveCharacters=0;resetOverlayTelemetry();decoder=logDecoder(live,result.getLong("from"),true,result.optBoolean("iconTail"))}
                        decoder.bytes(bytes);cursor=result.getLong("next");stateRevision=if(result.has("revision")&&!result.isNull("revision"))result.getLong("revision") else null
                        if(session.status.startsWith("日誌連線失敗：")||session.status.startsWith("日誌資料處理失敗："))session.status=""
                        operationOutcome=result.optString("operationOutcome")
                        failureDetail=result.optString("failureDetail")
                        failureCode=result.optInt("failureCode")
                        pending=result.optString("pending");stop=result.optString("stopStatus");rebootReceipt=result.optString("rebootReceipt")
                        if(stop=="failed")session.status="停止未完成；請查看日誌中的原因，可再次點擊停止工作。"
                        else if(stop in setOf("graceful","forced")&&session.status.startsWith("已要求停止"))session.status=""
                        if(result.has("progress")){
                            val nextProgress=result.getString("progress").replace(ansiEscape,"").filter{it>=' '}
                            if(nextProgress.isNotEmpty()||streamProgress.isNotEmpty())progress=nextProgress.ifBlank{"正在執行，請查看下方日誌"}
                            streamProgress=nextProgress
                        }
                        result.optJSONObject("telemetry")?.let(::applyBackendTelemetry)
                        if(!result.isNull("rc")&&bytes.isEmpty()&&stop!="stopping"){
                            ended=true;decoder.bytes(ByteArray(0),true)
                            val rc=result.getInt("rc");exitCode=rc
                            if(rc==0&&operationOutcome=="clean-exit"){
                                runCatching{session.api.post("close","")}
                                session.exit()
                                return@execute
                            }
                            title=when(stop){"graceful"->"工作已停止";"forced"->"工作已強制終止";else->if(rc==0)"工作已結束" else "工作未完成（返回碼 $rc）"}
                            progress=if(rc==0)"工作已結束，詳細結果請查看下方日誌。" else "請查看下方日誌中的錯誤與處理結果。"
                        }else title=if(pending.isNotEmpty())"等待操作" else if(stop=="stopping")"正在停止工作" else "工作執行中"
                        if(bytes.isNotEmpty()||before!=listOf(cursor,pending,stop,ended,operationOutcome,failureDetail,failureCode,title,progress,session.status,powerUrl,rebootReceipt,backendPct,backendEtaSec,overlayKind,overlayPkg,overlayAppName,overlayCount,overlaySpeed,overlaySize,overlayIconB64)){
                            pushOverlaySnapshot()
                            session.emit()
                        }else if(visible && priorWorkers!=workerSignature){
                            session.emit()
                        }
                      }catch(e:Exception){retryDelay=2000;session.status="日誌資料處理失敗：${e.javaClass.simpleName}";session.diagnostic("native-output-decode");runCatching{session.emit()}}
                      // Immediately re-arm the server event wait. No client sampling delay.
                      finally{
                        if(!ended){
                            // Legacy/no-revision and exit-during-stop responses cannot long-wait.
                            val delay=retryDelay?:if(stateRevision==null||(!result.isNull("rc")&&stop=="stopping"))250L else null
                            if(delay!=null)schedulePoll(delay)else poll()
                        }
                      }
                    }
                }
            }catch(e:Exception){if(!closed.get())session.execute{session.status="日誌連線失敗：${e.message}";session.emit();schedulePoll(2000)}}
        }
    }
    private fun loadHistory(which:String){
        if(history==null){historic.clear();historic.addAll(live);if(historic.isEmpty())return;history=obj("from" to historic.first().getLong("from"),"next" to historic.last().getLong("next"))}
        val from=history!!.getLong("from");val next=history!!.getLong("next")
        if(which=="after"&&next>=maxOf(cursor,archiveEnd))return
        val page=JSONObject(session.api.post("history",if(which=="before")"before\t$from" else "after\t$next"))
        archiveEnd=maxOf(archiveEnd,page.getLong("total"))
        val rows=ArrayDeque<JSONObject>()
        logDecoder(rows,page.getLong("from"),skipIconTail=page.optBoolean("iconTail")).bytes(android.util.Base64.decode(page.getString("data"),android.util.Base64.DEFAULT),which=="before"||ended)
        if(which=="before"){for(row in rows.toList().asReversed())historic.addFirst(row);trimWindow(historic,true)}
        else{historic.addAll(rows);trimWindow(historic,false)}
        direction=which
        // Hidden diagnostic/blank rows still consume archive bytes. Advance even
        // when a whole page has no visible rows, avoiding repeated prefetches.
        updateHistory(if(which=="before")page.getLong("from")else historic.firstOrNull()?.getLong("from")?:from,
            if(which=="after")page.getLong("next")else historic.lastOrNull()?.getLong("next")?:next)
    }
    private fun latest(){
        session.api.post("history-view","live")
        session.writeState(JSONObject())
        history=null;historic.clear();direction="live"
        historyRevision++;session.emit()
    }
    override fun render(model:JSONObject){
        fun navigate(which:String,value:String){
            if(value.toLongOrNull()!=historyRevision)return
            try{loadHistory(which)}finally{historyRevision++;session.emit()}
        }
        val readId=c.bind("console:read"){kind,_,_->if(kind=="click"&&history==null&&live.isNotEmpty()){historic.clear();historic.addAll(live);direction="read";updateHistory();session.emit()}}
        val canOlder=(history?.optLong("from")?:live.firstOrNull()?.optLong("from")?:0)>0
        val older=c.bind("console:older"){kind,value,_->if(kind=="click"&&canOlder)navigate("before",value)}
        val newer=c.bind("console:newer"){kind,value,_->if(kind=="click"&&history!=null)navigate("after",value)}
        val canNewer=history?.optLong("next")?.let{it<maxOf(cursor,archiveEnd)}?:false
        val latestId=c.bind("console:latest"){kind,value,_->
            if(kind=="click"&&history!=null&&value.toLongOrNull()==historyRevision){
                // New output may have arrived since the UI observed the bottom.
                if(history!!.getLong("next")<maxOf(cursor,archiveEnd))navigate("after",value)else if(history!!.getLong("next")<=cursor)latest()
            }
        }
        // A deliberate jump follows the live buffer even if paging advanced the revision.
        val followLiveId=c.bind("console:followLive"){kind,_,_->
            if(kind=="click"&&history!=null)latest()
        }
        val cleanedProgress=if(terminalProgress.containsMatchIn(progress))"" else progress
        val shownProgress=when{
            ended->"原工作已結束"
            pending.isNotEmpty()->"點擊返回主選單"
            cleanedProgress.isNotBlank()->cleanedProgress
            jobTitle.isNotBlank()->jobTitle
            else->"正在執行，請查看下方日誌"
        }
        val percent=percentage.find(shownProgress)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf{it<=100}
        val shownOverall=if(hasBackendTelemetry) (backendPct ?: overall) else overall
        val rows=mutableListOf<JSONObject>(
            obj("key" to "overall","label" to (shownOverall?.let{"整體進度 $it%"}?:"整體進度 · 準備中"),"value" to ((shownOverall?:0)/100.0),"visible" to !ended,"indeterminate" to false),
            obj("key" to "phase","label" to shownProgress,"value" to (if(ended)1.0 else (percent?:0.0)/100),"visible" to (!ended&&pending.isEmpty()),"indeterminate" to (!ended&&percent==null))
        )
        val pendingComplete=!ended && pending.isNotEmpty()
        val outcome=when {
            !ended && !pendingComplete -> ""
            ended && stop in setOf("graceful","forced") -> "cancelled"
            ended && exitCode!=0 && operationOutcome!="cancelled" && operationOutcome!="partial" -> "failed"
            else -> operationOutcome
        }
        val outcomeTitle=when(outcome) {
            "success" -> "作業已完成"
            "partial" -> "作業部分完成"
            "failed" -> "作業未完成"
            "cancelled" -> "作業已中止"
            else -> ""
        }
        val outcomeDetail=when(outcome) {
            "success" -> "本輪作業成功完成。"
            "partial","failed" -> {
                val reason=failureDetail.ifBlank { "請捲動查看本輪執行日誌，確認失敗項目。" }
                val code=if(failureCode!=0)failureCode else exitCode?:0
                if(code!=0)"$reason\n退出碼：$code" else reason
            }
            "cancelled" -> "請查看下方日誌中的中止原因。"
            else -> ""
        }
        val displayTitle=outcomeTitle.ifEmpty { if(pendingComplete)"等待返回主選單" else title }
        val animate=!ended&&!pendingComplete&&!model.getBoolean("reducedMotion")
        val jobState=OverlayJobState.resolve(operationOutcome,stop,ended,exitCode,pending.isNotEmpty())
        val isSuccess=jobState==OverlayJobState.SUCCESS
        val isError=jobState==OverlayJobState.FAILED || jobState==OverlayJobState.PARTIAL
        val resolvedPct=backendPct ?: overall
        val effectivePct=if(isSuccess)100 else (resolvedPct ?: 0).coerceIn(0,99)
        val effectiveSize=overlaySize
        val effectiveEta=when { isSuccess->"00:00"; !ended && !pendingComplete->archiveEta(); else->"—" }
        val nodes=mutableListOf(c.node("console:status","progress")
            .put("rows",arr(rows))
            .put("consoleFixed",true)
            .put("workers",if(ended||pendingComplete)null else workers)
            .put("jobTitle",jobTitle)
            .put("ended",ended)
            .put("pendingComplete",pendingComplete)
            .put("outcome",outcome)
            .put("outcomeTitle",outcomeTitle)
            .put("outcomeDetail",outcomeDetail)
            .put("itemKind",when{isError->"error"; isSuccess->"done"; else->overlayKind})
            .put("packageName",overlayPkg)
            .put("appName",overlayAppName)
            .put("countText",overlayCount)
            .put("stepText",cleanOverlayStep(shownProgress))
            .put("speedText",overlaySpeed)
            .put("sizeText",effectiveSize)
            .put("etaText",effectiveEta)
            .put("iconBase64",overlayIconB64)
            .put("overallPct",effectivePct)
            .put("animate",animate)
            .put("motion",animate&&session.appearance.dark()),c.node("console:heading","heading","執行日誌"))
        nodes+=if(history!=null)historic.toList() else live.toList()
        val footer=mutableListOf<JSONObject>()
        if(rebootReceipt.isNotEmpty())footer+=c.button("console:reboot","重啟手機"){
            val receipt=rebootReceipt
            session.confirm("現在重啟手機？請先儲存其他應用中尚未儲存的內容。"){
                try{session.status=session.api.post("reboot",receipt)}
                catch(_:Exception){session.status="重啟請求結果尚未確認，請檢查手機狀態。"}
                finally{rebootReceipt="";session.emit()}
            }
        }
        if(ended){
            footer+=c.button("console:menu","返回主選單"){session.openMainMenu()}.put("primary",true).put("materialPrimary",true)
            footer+=c.button("console:close","關閉"){session.api.post("close","");session.exit()}
        }
        else{
            if(pending.isNotEmpty()&&stop!="stopping")footer+=c.button("console:continue","返回主選單"){val receipt=pending;if(receipt.isNotEmpty()){session.api.post("continue",receipt);pending="";session.emit()}}.put("primary",true).put("materialPrimary",true)
            footer+=c.button("console:background","收合至背景"){session.background()}
            if(!pendingComplete)footer+=c.button("console:stop","停止工作",stop=="stopping"){session.confirm("停止目前工作？執行中的備份／恢復會中斷。"){session.status=session.api.post("stop","stop-current-job");stop="stopping";session.emit()}}.put("destructive",true)
        }
        val screen=c.screen("console",displayTitle,nodes,footer,session.status.ifEmpty{if(ended)"原工作已結束，不會自動再跑一次" else if(pendingComplete)"可捲動查看日誌，或返回主選單" else "離開 SpeedBackup 後，工作仍會繼續執行"},"已連線 · 關閉畫面不會中止作業")
        if(displaySleep>0 && !ended && System.currentTimeMillis()<displaySleepDeadline){
            screen.put("dialog",obj("id" to c.bind("console:display-sleep"){_,_,_->},"nodes" to arr(listOf(
                c.node("console:display-sleep:title","heading","螢幕即將關閉").put("trailingNumber",displaySleep.toString()),
                c.node("console:display-sleep:hint","text","短按音量上喚醒螢幕，短按音量下再次關閉。\n請勿按電源鍵，真正鎖屏可能干擾備份／恢復。")
            ))))
        }
        if(powerApi!=null){
            val actions=c.group("console:power:actions","row",listOf(
                c.button("console:power:cancel","取消"){finishPower(false)},
                c.button("console:power:send","送出"){finishPower(true)}.put("primary",true)
            )).put("dialogAction",true)
            screen.put("dialog",obj("id" to c.id("console:power"),"buttonOnly" to true,"nodes" to arr(listOf(
                c.node("console:power:title","heading","電腦關機倒數").put("trailingNumber",((powerRemaining+999)/1000).toString()),
                c.node("console:power:hint","text","熄屏或切到背景仍會倒數，到期自動送出關機請求；可按取消停止。"),actions
            ))))
        }
        screen.put("history",obj("active" to (history!=null),"loading" to false,"revision" to historyRevision,"direction" to direction,"canLoadOlder" to canOlder,"olderId" to older,"canLoadNewer" to canNewer,"newerId" to newer,"followLiveId" to followLiveId,"latestId" to (if((history?.optLong("next")?:0)<=cursor)latestId else ""),"readId" to readId))
        // Reading older log rows is an in-place scroll mode, not a navigation entry.
        // Keep the same route and LazyListState through live/history handoff.
        model.put("screen",screen).put("sectionRoute","console")
            .put("backRoute","")
    }
    override fun action(value:String){when(value){"back","close"->back()}}
    override fun back(){if(powerApi!=null)return;if(history!=null){latest();return};if(ended){session.api.post("close","");session.exit()}else session.background()}
    override fun close(){TaskOverlayState.clear(session.appContext);clearPower();closed.set(true);polling.shutdownNow();displayTimer.shutdownNow()}
}
