package io.github.yawasau.speedbackup.webview

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.layout.SubcomposeLayout
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Velocity
import com.kyant.backdrop.Backdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val nativeControlId=Regex("control-[0-9]{1,12}")
private val nativeEditRevision=java.util.concurrent.atomic.AtomicLong()
private fun JSONArray.nodes()=(0 until length()).map{getJSONObject(it)}
internal fun validateNativeDocument(screen:JSONObject?) {
    if(screen==null)return
    require(screen.optString("unset").length<=256)
    var count=0;var logCount=0;var logCharacters=0
    val ids=HashSet<String>()
    fun validate(a:JSONArray,depth:Int) {
        require(depth<=8&&a.length()<=2200)
        for(n in a.nodes()) {
            require(++count<=6000)
            require(n.getString("kind") in setOf("range","button","toggle","input","select","text","heading","link","log","progress","app","group","license","loading","contributor","brand"))
            require(n.getString("id").matches(nativeControlId)&&ids.add(n.getString("id")))
            for(k in listOf("label","value","detail","description","caption","placeholder"))require(n.optString(k).length<=262144)
            require(n.optString("icon").length<=131072)
            if(n.getString("kind")=="loading")require(n.optString("indicator") in setOf("","orbit","circular"))
            val kind=n.getString("kind")
            if(kind=="license"){val uri=android.net.Uri.parse(n.getString("url"));require(n.getString("url").length<=4096&&uri.scheme=="https"&&!uri.host.isNullOrBlank()&&uri.userInfo==null)}
            if(kind=="log"){require(++logCount<=850);val length=n.getString("label").length;val spans=n.optJSONArray("spans");require((spans?.length()?:0)<=25);val rendered=spans?.nodes()?.sumOf{it.getString("text").length}?:length;logCharacters+=maxOf(length,rendered);require(length<=8193&&rendered<=8193&&logCharacters<=170000)}
            require(n.optString("layout") in setOf("","setting","settings-section","toggle","row","edit-row","toolbar","controls","log-actions","log-content","card","quick-chips"))
            if(kind!="group"&&kind!="progress")require(n.getString("label").length<=262144)
            if(kind=="range") {
                val min=n.getInt("min");val max=n.getInt("max");val value=n.getString("value").toInt()
                require(min>=0&&max<=256&&max>min&&value in min..max)
                require(n.optString("preserved").length<=262144&&n.optString("zeroLabel").length<=256)
            }
            if(kind in setOf("input","select"))require(n.getString("value").length<=262144)
            if(kind=="app"||kind=="license"||(kind=="group"&&n.optString("layout")=="setting"))require(n.getString("detail").trim().length<=262144)
            if(kind in setOf("group","app"))require(n.getJSONArray("children").length()<=2200)
            if(kind=="select") {
                val options=n.getJSONArray("options");require(options.length()<=1000)
                require(options.nodes().map{it.getString("value")}.distinct().size==options.length())
                for(o in options.nodes())for(k in listOf("value","label"))require(o.getString(k).length<=262144)
            }
            if(kind=="progress") {
                val rows=n.getJSONArray("rows");require(rows.length()<=8)
                for(r in rows.nodes()){require(r.getString("label").length<=262144);require(r.getDouble("value").let{it.isFinite()&&it in 0.0..1.0})}
            }
            n.optJSONArray("spans")?.let { for(r in it.nodes())require(r.getString("text").length<=262144) }
            n.optJSONArray("children")?.let{validate(it,depth+1)}
            require((n.optJSONArray("spans")?.length()?:0)<=8192)
        }
    }
    for(k in listOf("key","title","eyebrow","subtitle","hint","cancel"))require(screen.getString(k).length<=262144)
    validate(screen.getJSONArray("nodes"),0);validate(screen.getJSONArray("footer"),0)
    screen.optJSONObject("dialog")?.let { require(it.getString("id").matches(nativeControlId));validate(it.getJSONArray("nodes"),0) }
}


/** Worker-confined, bounded cache. Layout objects are read-only after publication. */
class NativeLogCache {
    private var context=""
    private val rows=LinkedHashMap<String,Pair<String,NativeLogRow>>()
    private var foreground=Color.White;private var width=1;private var textSize=1f
    internal fun begin(epoch:String,color:Color,width:Int,textSize:Float){
        val next="$epoch:$color:$width:$textSize"
        if(context!=next){rows.clear();context=next}
        foreground=color;this.width=width;this.textSize=textSize
    }
    internal fun row(node:JSONObject):NativeLogRow {
        val id=node.getString("id");val signature=node.toString()
        rows[id]?.takeIf{it.first==signature}?.let{return it.second}
        val row=prepareNativeLog(node,foreground,width,textSize)
        if(rows.size>=300)rows.remove(rows.keys.first())
        rows[id]=signature to row;return row
    }
    internal fun retain(ids:Set<String>){rows.keys.retainAll(ids)}
}

@Immutable data class NativeLogChunk(val id:String,val rows:List<NativeLogRow>,val height:Int,val gap:Int,val text:AnnotatedString)
internal fun chunkNativeLogs(rows:List<NativeLogRow>,gap:Int):List<NativeLogChunk> {
    val chunks=ArrayList<NativeLogChunk>();var group=ArrayList<NativeLogRow>();var bucket=-1L
    fun flush(){if(group.isNotEmpty()){val copy=group.toList();chunks.add(NativeLogChunk(copy.first().id,copy,copy.sumOf{it.advance(gap)},gap,buildAnnotatedString{copy.forEachIndexed{i,row->if(i>0)append("\n");append(row.text)}}));group=ArrayList()}}
    for(row in rows){val next=row.id.substringAfter("control-").toLong()/8;if(next!=bucket){flush();bucket=next};group.add(row)}
    flush();return chunks
}

@Immutable data class NativeLogRow(val id:String,val text:AnnotatedString,val layout:android.text.StaticLayout,val divider:Boolean=false) {
    fun advance(gap:Int):Int=layout.height+if(divider)gap*3 else gap
}

private const val logDividerPrefix = """[ \t]*(?:\[?(?:\d{4}-\d{2}-\d{2}[ T])?\d{2}:\d{2}:\d{2}(?:\.\d+)?\]?[ \t]*)?"""
private val elapsedLogPattern = Regex(logDividerPrefix +
    """(_{3,})[ \t]*已[經经]用[時时][：:][ \t]*(?:-?\d{1,3}天)?(?:-?\d{1,2}[時时])?(?:-?\d{1,2}分)?-?\d{1,2}秒[ \t]*(_{3,})[ \t]*""")
private val plainLogDivider = Regex(logDividerPrefix + """(_{36}|_{39})[ \t]*""")

private class LogDividerRules(val ranges: List<IntRange>)

private fun logDividerRules(line: String): LogDividerRules? {
    if ("___" !in line) return null
    val match = (if ('已' in line) elapsedLogPattern else plainLogDivider).matchEntire(line) ?: return null
    return LogDividerRules((1 until match.groups.size).map { match.groups[it]!!.range })
}

// Measure with the actual renderer: fallback fonts, bold spans and device font scale affect the width.
private inline fun elapsedRuleScale(fits: (Float) -> Boolean): Float {
    if (fits(1f)) return 1f
    if (!fits(0f)) return 0f
    var low = 0f
    var high = 1f
    repeat(7) {
        val middle = (low + high) / 2
        if (fits(middle)) low = middle else high = middle
    }
    return low
}

private fun LogDividerRules.scaleNative(source: android.text.SpannableString, scale: Float): android.text.SpannableString {
    if (scale == 1f) return source
    val result = android.text.SpannableString(source)
    for (range in ranges) {
        result.setSpan(android.text.style.ScaleXSpan(scale), range.first, range.last + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return result
}

private fun LogDividerRules.scaleCompose(line: String, scale: Float): AnnotatedString = buildAnnotatedString {
    append(line)
    if (scale != 1f) {
        val style = SpanStyle(
            textGeometricTransform = androidx.compose.ui.text.style.TextGeometricTransform(scaleX = scale),
            letterSpacing = 0.sp
        )
        for (range in ranges) addStyle(style, range.first, range.last + 1)
    }
}

@Composable internal fun NativeSelectableLogText(line: String, style: TextStyle) {
    val rules = remember(line) { logDividerRules(line) }
    if (rules == null) {
        BasicText(line, Modifier.fillMaxWidth(), style = style)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        val measurer = rememberTextMeasurer()
        val display = remember(line, style, width, measurer) {
            val scale = elapsedRuleScale { candidate ->
                val measured = measurer.measure(rules.scaleCompose(line, candidate), style = style, softWrap = false)
                measured.multiParagraph.maxIntrinsicWidth <= width
            }
            rules.scaleCompose(line, scale)
        }
        BasicText(display, Modifier.fillMaxWidth(), style = style)
    }
}

internal fun prepareNativeLog(n:JSONObject,foreground:Color,width:Int,textSize:Float):NativeLogRow {
    val lightSurface=foreground.luminance()<.45f
    fun adaptSpanColor(raw:Long):Color {
        if(raw==0L)return foreground
        val base=Color(raw.toInt())
        return if(lightSurface && base.luminance()>.46f) androidx.compose.ui.graphics.lerp(base,Color(0xFF0F172A),.48f) else base
    }
    val text=buildAnnotatedString {
        val spans=n.optJSONArray("spans")
        if(spans==null||spans.length()==0)append(n.getString("label"))
        else for(run in spans.nodes())withStyle(SpanStyle(color=adaptSpanColor(run.optLong("color")),fontWeight=FontWeight(run.optInt("weight",400).coerceIn(100,900)))){append(run.getString("text"))}
    }
    val styled=android.text.SpannableString(text.text)
    for(span in text.spanStyles){
        styled.setSpan(android.text.style.ForegroundColorSpan(span.item.color.toArgb()),span.start,span.end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if((span.item.fontWeight?.weight?:400)>=600)styled.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),span.start,span.end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    val paint=android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply{this.textSize=textSize;color=foreground.toArgb();typeface=android.graphics.Typeface.DEFAULT}
    val rules = logDividerRules(text.text)
    val display = if (rules == null) styled else {
        val scale = elapsedRuleScale { candidate ->
            android.text.Layout.getDesiredWidth(rules.scaleNative(styled, candidate), paint) <= width
        }
        rules.scaleNative(styled, scale)
    }
    val layout=android.text.StaticLayout.Builder.obtain(display,0,display.length,paint,width.coerceAtLeast(1)).setIncludePad(false).setBreakStrategy(android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY).build()
    return NativeLogRow(n.getString("id"),text,layout,n.optBoolean("divider"))
}

private data class NativeDocumentStyle(val text:Color,val accent:Color,val backdrop:Backdrop,val scale:Float,val resumed:Boolean,val uiStyle:String,val card:Color,val field:Color,val muted:Color,val line:Color,val compact:Boolean=false,val grouped:Boolean=false,val inDialog:Boolean=false,val unset:String="未設定",val reducedMotion:Boolean=false,val controlText:Color=text,val controlMuted:Color=muted) {
    fun surfaceStyle()=copy(text=controlText,muted=controlMuted)
    @Composable fun text(size:Int=16,bold:Boolean=false)=nativeTextStyle(color=text,fontSize=size.sp,fontWeight=if(bold)FontWeight.Medium else FontWeight.Normal,scale=scale)

}

// View-only state: scoped to the live HTTP session and route, never backup choices.
internal fun resumeKey(session:String,route:String):String = java.security.MessageDigest.getInstance("SHA-256").digest((session+"\n"+route).toByteArray()).joinToString(""){"%02x".format(it)}
@Composable internal fun rememberResumeList(session:String,route:String,requestedEnabled:Boolean=true):androidx.compose.foundation.lazy.LazyListState {
    val enabled=requestedEnabled&&LocalNativeNavigationActive.current
    val context=androidx.compose.ui.platform.LocalContext.current.applicationContext
    val prefs=remember{context.getSharedPreferences("native_viewport_v1",android.content.Context.MODE_PRIVATE)}
    val id=remember(session,route){resumeKey(session,route)}
    LaunchedEffect(id){withContext(Dispatchers.IO){val entries=prefs.all;if(entries.size>256){val edit=prefs.edit();entries.entries.filter{it.key!=id}.sortedBy{try{org.json.JSONObject(it.value.toString()).optLong("time")}catch(_:Exception){0L}}.take(entries.size-256).forEach{edit.remove(it.key)};edit.apply()}}}
    val initial=remember(id){try{org.json.JSONObject(prefs.getString(id,null)?:"{}")}catch(_:Exception){org.json.JSONObject()}}
    val fresh=System.currentTimeMillis()-initial.optLong("time",0)<7L*24*3600*1000
    val list=key(id){rememberLazyListState(if(fresh)initial.optInt("index",0).coerceIn(0,100000)else 0,if(fresh)initial.optInt("offset",0).coerceIn(0,100000)else 0)}
    var restored by remember(id){mutableStateOf(!fresh)}
    LaunchedEffect(list,id,enabled){
        if(!enabled||restored)return@LaunchedEffect
        val target=initial.optInt("index",0).coerceIn(0,100000)
        val loaded=kotlinx.coroutines.withTimeoutOrNull(3000){snapshotFlow{Pair(list.layoutInfo.totalItemsCount,list.isScrollInProgress)}.first{it.first>target||it.second}}
        if(list.layoutInfo.totalItemsCount==0)snapshotFlow{list.layoutInfo.totalItemsCount}.first{it>0}
        if(loaded?.second!=true&&!list.isScrollInProgress&&list.layoutInfo.totalItemsCount>0)list.scrollToItem(target.coerceAtMost(list.layoutInfo.totalItemsCount-1),initial.optInt("offset",0).coerceIn(0,100000))
        restored=true
    }
    fun save(){
        if(!restored||!enabled||session.isEmpty()||list.layoutInfo.totalItemsCount==0)return
        val value=org.json.JSONObject().put("index",list.firstVisibleItemIndex).put("offset",list.firstVisibleItemScrollOffset).put("time",System.currentTimeMillis()).toString()
        val edit=prefs.edit().putString(id,value)
        edit.apply()
    }
    LaunchedEffect(list,id,enabled){
        if(!enabled)return@LaunchedEffect
        snapshotFlow{list.layoutInfo.totalItemsCount}.first{it>0}
        // While moving, observe only the motion boundary. Reading pixel offsets in
        // snapshotFlow wakes its collector every frame even though checkpoints are
        // only needed every 250 ms. Idle positions remain observed for jumps/layout.
        var checkpoint:Pair<Int,Int>?=null
        snapshotFlow {
            if(list.isScrollInProgress)null
            else Pair(list.firstVisibleItemIndex,list.firstVisibleItemScrollOffset)
        }.collectLatest { idlePosition ->
            if(idlePosition!=null){
                save()
                checkpoint=idlePosition
            }else while(true){
                kotlinx.coroutines.delay(250)
                val position=Pair(list.firstVisibleItemIndex,list.firstVisibleItemScrollOffset)
                // A fling can remain active after reaching an edge; do not rewrite it.
                if(restored&&position!=checkpoint){save();checkpoint=position}
            }
        }
    }
    DisposableEffect(list,id,enabled){onDispose{save()}}
    return list
}

// Preload while there is still room for the current fling; reaching an edge
// first consumes its velocity. Returning to live output requires the real bottom.
internal fun consolePrefetchEdge(direction:Int,before:Long,after:Long,viewport:Int,canOlder:Boolean,canNewer:Boolean,historyActive:Boolean,atBottom:Boolean):String {
    if(viewport<=0)return ""
    val margin=viewport.toLong()*3
    return when {
        direction<0&&before<=margin&&canOlder->"olderId"
        direction>0&&after<=margin&&canNewer->"newerId"
        direction>0&&atBottom&&historyActive&&!canNewer->"latestId"
        else->""
    }
}

@Composable internal fun NativeDocument(screen:JSONObject,data:JSONObject,logs:List<NativeLogChunk>,backdrop:Backdrop,resumed:Boolean,dispatch:NativeChrome.Action,onMotion:(Boolean)->Unit) {
    val rawStyle=NativeDocumentStyle(Color(data.optLong("foreground",0xffeeeeeeL).toInt()),Color(data.optLong("accent",0xff96bdffL).toInt()),backdrop,data.optDouble("scale",1.0).coerceIn(.7,1.5).toFloat(),resumed,data.optString("uiStyle","miuix"),Color(data.optLong("cardColor",0xff242424L).toInt()),Color(data.optLong("fieldColor",0xff2d2d2dL).toInt()),Color(data.optLong("mutedColor",0xffaaaaaaL).toInt()),Color(data.optLong("lineColor",0xff404040L).toInt()),unset=NativeLanguage.text(androidx.compose.ui.platform.LocalContext.current,screen.optString("unset","未設定")),reducedMotion=data.optBoolean("reducedMotion"),controlText=Color(data.optLong("controlForeground",data.optLong("foreground")).toInt()),controlMuted=Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt()))
    val style=if(LocalNativeMaterial.current){
        val c=androidx.compose.material3.MaterialTheme.colorScheme
        rawStyle.copy(text=if(data.optBoolean("fontAdaptive"))rawStyle.text else c.onBackground,
            accent=c.primary,card=c.surfaceBright,field=c.surfaceContainerHighest,
            muted=if(data.optBoolean("fontAdaptive"))rawStyle.muted else c.onSurfaceVariant,
            line=c.outline,controlText=c.onSurface,controlMuted=c.onSurfaceVariant)
    }else rawStyle
    val importWallpaper=rememberWallpaperImport()
    val epoch=data.getString("epoch")
    val navigationActive by rememberUpdatedState(LocalNativeNavigationActive.current)
    val list=rememberResumeList(data.optString("resumeSession"),data.optString("sectionRoute").ifEmpty{screen.getString("key")},(screen.optInt("appPage",-1)>=0||screen.getString("key")!="editor:apps")&&(screen.getString("key")!="console"||screen.optJSONObject("history")?.optBoolean("loading")!=true))
    val appPage=screen.optInt("appPage",-1)
    val previousAppPage=remember {intArrayOf(appPage)}
    SideEffect {
        if(appPage>=0 && previousAppPage[0]!=appPage)list.requestScrollToItem(0)
        previousAppPage[0]=appPage
    }
    LaunchedEffect(list.isScrollInProgress){onMotion(list.isScrollInProgress)}
    DisposableEffect(Unit){onDispose{onMotion(false)}}
    val viewPrefs=androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("native_viewport_v1",android.content.Context.MODE_PRIVATE)
    val followKey=remember(data.optString("resumeSession")){resumeKey(data.optString("resumeSession"),"console:following")}
    var following by remember(followKey) { mutableStateOf(try{JSONObject(viewPrefs.getString(followKey,null)?:"{}").optBoolean("following",true)}catch(_:Exception){true}) }
    var scrollGesture by remember(followKey){mutableIntStateOf(0)}
    var historyRequestPending by remember(followKey){mutableStateOf(false)}
    var scrollDirection by remember(followKey){mutableIntStateOf(0)}
    var inputGestureActive by remember(followKey){mutableStateOf(false)}
    val logScrollConnection=remember(followKey){object:NestedScrollConnection{
        override fun onPreScroll(available:Offset,source:NestedScrollSource):Offset{
            if(source==NestedScrollSource.UserInput&&available.y!=0f){
                scrollDirection=if(available.y>0f)-1 else 1
                if(!inputGestureActive){inputGestureActive=true;scrollGesture++}
            }
            return Offset.Zero
        }
        override suspend fun onPreFling(available:Velocity):Velocity{inputGestureActive=false;return Velocity.Zero}
    }}
    fun saveFollowing(value:Boolean){if(navigationActive&&screen.getString("key")=="console")viewPrefs.edit().putString(followKey,JSONObject().put("following",value).put("time",System.currentTimeMillis()).toString()).apply()}
    var followRequest by remember { mutableIntStateOf(0) }
    val console=screen.getString("key")=="console"
    val history=screen.optJSONObject("history")
    val historyActive=history?.optBoolean("active")==true
    val licensePage=screen.getString("key")=="menu:licenses"
    val nodes=remember(screen){screen.getJSONArray("nodes").nodes()}
    val brandPage=nodes.any{it.optString("kind")=="brand"}
    val dialog=screen.optJSONObject("dialog")
    fun send(kind:String,id:String,value:String=""):Long {
        if(!navigationActive)return -1L
        val r=nativeEditRevision.incrementAndGet()
        if(kind=="license"){dispatch.invoke("license:"+id,epoch);return r}
        dispatch.invoke("screen:"+JSONObject().put("kind",kind).put("id",id).put("value",value).put("revision",r),epoch)
        return r
    }
    val viewportHeight by remember{derivedStateOf{list.layoutInfo.viewportSize.height}}
    val density=LocalDensity.current.density
    val dividerPaint=remember(density,style.scale,style.muted,style.controlMuted,console) {
        val unit=density*style.scale
        val lineColor=(if(console)style.controlMuted.copy(alpha=.38f) else style.muted.copy(alpha=.65f)).toArgb()
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color=lineColor;strokeWidth=unit
            this.style=android.graphics.Paint.Style.STROKE
            pathEffect=android.graphics.DashPathEffect(floatArrayOf(4f*unit,4f*unit),0f)
        }
    }
    val userDragging by list.interactionSource.collectIsDraggedAsState()
    // Queue the tail position for the same measure pass as the new rows. A
    // post-layout coroutine briefly displays the old position before correcting it.
    val tailTarget=listOf(nodes.size,logs.size,logs.lastOrNull()?.rows?.lastOrNull()?.id,
        logs.lastOrNull()?.height,viewportHeight,followRequest,following,historyActive,dialog!=null,userDragging,list.isScrollInProgress)
    val appliedTail=remember { arrayOf<List<Any?>?>(null) }
    SideEffect {
        if(appliedTail[0]!=tailTarget){
            appliedTail[0]=tailTarget
            if(console&&following&&!historyActive&&history?.optBoolean("loading")!=true&&dialog==null&&!userDragging&&!list.isScrollInProgress&&logs.isNotEmpty()){
                val logViewport=list.layoutInfo.viewportSize.height.takeIf{it>0}?:viewportHeight
                list.requestScrollToItem((logs.size-1).coerceAtLeast(0),((logs.lastOrNull()?.height?:0)-logViewport+(28*density).toInt()).coerceAtLeast(0))
            }
        }
    }
    LaunchedEffect(followRequest) {
        if(followRequest>0&&console&&!historyActive&&logs.isNotEmpty()){
            val logViewport=list.layoutInfo.viewportSize.height.takeIf{it>0}?:viewportHeight
            list.scrollToItem((logs.size-1).coerceAtLeast(0),((logs.lastOrNull()?.height?:0)-logViewport+(28*density).toInt()).coerceAtLeast(0))
        }
    }
    LaunchedEffect(userDragging) { if(console&&userDragging){following=false;saveFollowing(false);history?.optString("readId")?.takeIf{it.isNotEmpty()}?.let{send("click",it)}} }
    LaunchedEffect(history?.optLong("revision",0)) {
        historyRequestPending=false
        if(historyActive){following=false}
        else if(history?.optString("direction")=="live"){following=true;saveFollowing(true);followRequest++}
    }
    // History extends the same keyed list. LazyColumn retains the visible anchor;
    // no scrollToItem is issued when older/newer records arrive.
    val logOffsets=remember(logs){LongArray(logs.size+1).also{offsets->logs.forEachIndexed{i,chunk->offsets[i+1]=offsets[i]+chunk.height}}}
    val pagingHistory by rememberUpdatedState(history)
    val pagingLogs by rememberUpdatedState(logs)
    val pagingOffsets by rememberUpdatedState(logOffsets)
    val pagingStart by rememberUpdatedState(if(console)0 else nodes.size+1)
    LaunchedEffect(scrollGesture,history?.optLong("revision",0),console,dialog!=null) {
        if(scrollGesture>0&&console&&dialog==null&&!historyRequestPending&&history?.optBoolean("loading")==false){
            val edge=snapshotFlow{
                val h=pagingHistory ?: return@snapshotFlow ""
                val chunks=pagingLogs
                val offsets=pagingOffsets
                val firstLog=pagingStart // header, then non-log nodes
                val index=list.firstVisibleItemIndex-firstLog
                val first=list.layoutInfo.visibleItemsInfo.firstOrNull{it.index==list.firstVisibleItemIndex}
                // Wait for the matching measure pass after prepending/trimming rows.
                if(index in chunks.indices&&first?.key!=chunks[index].id) ""
                else {
                    val before=offsets[index.coerceIn(0,chunks.size)]+if(index>=0)list.firstVisibleItemScrollOffset else 0
                    val viewport=list.layoutInfo.viewportSize.height
                    val after=(offsets.last()-before-viewport).coerceAtLeast(0)
                    val edge=consolePrefetchEdge(scrollDirection,before,after,viewport,h.optBoolean("canLoadOlder"),h.optBoolean("canLoadNewer"),h.optBoolean("active"),!list.canScrollForward)
                    if(edge=="latestId"&&h.optString(edge).isEmpty()) "" else edge
                }
            }.first{it.isNotEmpty()}
            val h=pagingHistory?:return@LaunchedEffect
            val actionId=h.optString(edge).takeIf{it.isNotEmpty()}?:return@LaunchedEffect
            historyRequestPending=true
            send("click",actionId,h.optLong("revision",0).toString())
        }
    }
    val headerInset=nativeHeaderInset(LocalNativeMaterial.current)
    val underlay=data.optBoolean("glassContent")&&!console
    val scrollBackdrop=rememberLayerBackdrop()
    val footerBackdrop=rememberCombinedBackdrop(backdrop,scrollBackdrop)
    val brandBackground=if(brandPage) nativeBrandBackground(style) else Modifier
    if(!screen.optBoolean("dialogOnly"))NativeDocumentViewport(underlay&&!LocalNativeMaterial.current,Modifier.fillMaxSize().then(brandBackground).windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top).union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))),content={ bottomInset ->
        if(console){
            val surfaceStyle=style.surfaceStyle()
            val context=androidx.compose.ui.platform.LocalContext.current
            Column(Modifier.fillMaxSize().padding(start=nativeListSideMargin,top=8.dp,end=nativeListSideMargin,bottom=12.dp+bottomInset),verticalArrangement=Arrangement.spacedBy(10.dp)){
                for(n in nodes)if(n.getString("kind")!="heading")key(n.getString("id")){
                    NativeNode(n,style,::send)
                }
                NativeComponentCard(style.uiStyle,style.card,surfaceStyle.text,modifier=Modifier.weight(1f),backdrop=style.backdrop,miuixRadius=22.dp){
                    var onlyAnomalies by remember(screen.optString("key")){mutableStateOf(false)}
                    val normalSkipRegex=remember{Regex("""(?:無變化|无变化|無更新|无更新|跳過備份|跳过备份|已是最新)""")}
                    val benignZeroRegex=remember{Regex("""((?:失敗|失败|錯誤|错误|異常|异常|未完成|警告|略過|跳过|跳過)\s*[:：=]?\s*0\b|\b0\s*(?:個|个|項|项|次)?\s*(?:失敗|失败|錯誤|错误|異常|异常|未完成|警告|略過|跳过|跳過)|\b(?:error|errors|err|failed|fail|warnings?|warn|errorRows|lastError|skipped|rc|exit|errno)\s*[:=]\s*(?:0|none|false|null|-)\b|跳過\s*[:：=]\s*\d+|跳过\s*[:：=]\s*\d+|無錯誤|无错误|無異常|无异常|沒有失敗|没有失败|沒有錯誤|没有错误|零失敗|零錯誤)""",RegexOption.IGNORE_CASE)}
                    val hardErrorRegex=remember{Regex("""(\b(?:FATAL|ERROR|FAILED|EXCEPTION|PANIC|SEGFAULT|ABORTED|PERMISSION[\s_]+DENIED|TIMED[\s_]+OUT|BROKEN[\s_]+PIPE|OOM)\b|\b(?:rc|exit|errno)\s*[:=]\s*[1-9]\d*\b|(?:失敗|失败|錯誤|错误|未完成|損毀|损坏)\s*[:：=]\s*[1-9]\d*|備份失敗|备份失败|恢復失敗|恢复失败|上傳失敗|上传失败|下載失敗|下载失败|壓縮失敗|压缩失败|解壓失敗|解压失败|校驗失敗|校验失败|校驗不符|校验不符|連線失敗|连接失败|認證失敗|认证失败|讀取失敗|读取失败|寫入失敗|写入失败|操作失敗|操作失败|執行失敗|执行失败|失敗原因|失败原因|發生錯誤|发生错误|權限不足|权限不足|空間不足|空间不足|無法讀取|无法读取|無法寫入|无法写入|檔案損毀|文件损坏|連線逾時|连接超时|讀取逾時|读取超时|崩潰|崩溃|✕|❌)""",RegexOption.IGNORE_CASE)}
                    val softWarnRegex=remember{Regex("""(\b(?:WARN|WARNING)\b|包含\s*keystore|keystore.*(?:閃退|闪退|失敗|失败|遺失|遗失|失效|不完整)|可能閃退|可能闪退|警告|重試中|重试中|重試第|重试第|降級|降级|部分成功|部分失敗|部分失败|略過執行中|跳过运行中|已中斷|已中断|⚠)""",RegexOption.IGNORE_CASE)}
                    val anomalyEntries=remember(logs){
                        logs.flatMap{it.rows}.mapNotNull{row->
                            if(row.divider)return@mapNotNull null
                            val raw=row.text.text.trim()
                            if(raw.isEmpty()||normalSkipRegex.containsMatchIn(raw))return@mapNotNull null
                            val cleaned=benignZeroRegex.replace(raw," ")
                            val level=when{
                                hardErrorRegex.containsMatchIn(cleaned) -> 2
                                softWarnRegex.containsMatchIn(cleaned) -> 1
                                else -> 0
                            }
                            if(level>0) Pair(row,level) else null
                        }
                    }
                    val totalLogRows=remember(logs){logs.sumOf{it.rows.size}}
                    val isDarkSurface=surfaceStyle.text.luminance()>.5f
                    val errTint=if(isDarkSurface)Color(0xFFF87171) else Color(0xFFDC2626)
                    val warnTint=if(isDarkSurface)Color(0xFFFBBF24) else Color(0xFFD97706)
                    Column(Modifier.fillMaxSize()){
                        Row(
                            Modifier.fillMaxWidth().padding(start=16.dp,end=10.dp,top=6.dp,bottom=4.dp),
                            verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.SpaceBetween
                        ){
                            BasicText(NativeLanguage.text(context,"即時執行日誌"),style=surfaceStyle.text(12,true).copy(color=surfaceStyle.muted))
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
                                if(logs.isNotEmpty()&&(anomalyEntries.isNotEmpty()||onlyAnomalies)){
                                    Box(
                                        Modifier.heightIn(min=36.dp)
                                            .clickable(role=Role.Button){onlyAnomalies=!onlyAnomalies}
                                            .padding(horizontal=2.dp,vertical=4.dp),
                                        contentAlignment=Alignment.Center
                                    ){
                                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(if(onlyAnomalies)Color(0xFFEF4444).copy(alpha=.16f) else surfaceStyle.text.copy(alpha=.07f)).padding(horizontal=10.dp,vertical=5.dp)){
                                            val label=if(onlyAnomalies)"${NativeLanguage.text(context,"顯示全部")} ($totalLogRows)" else "${NativeLanguage.text(context,"僅異常")} (${anomalyEntries.size})"
                                            BasicText(label,style=surfaceStyle.text(11,true).copy(color=if(onlyAnomalies)errTint else surfaceStyle.muted,fontFeatureSettings="tnum"))
                                        }
                                    }
                                }
                                if(logs.isNotEmpty()){
                                    Box(
                                        Modifier.heightIn(min=36.dp)
                                            .clickable(role=Role.Button){
                                                val allText=(if(onlyAnomalies)anomalyEntries.joinToString("\n"){it.first.text.text} else logs.joinToString("\n"){it.text}).takeLast(200_000)
                                                val cm=context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("SpeedBackup Log",allText))
                                                android.widget.Toast.makeText(context,NativeLanguage.text(context,"已複製目前日誌"),android.widget.Toast.LENGTH_SHORT).show()
                                            }
                                            .padding(horizontal=2.dp,vertical=4.dp),
                                        contentAlignment=Alignment.Center
                                    ){
                                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(surfaceStyle.text.copy(alpha=.07f)).padding(horizontal=10.dp,vertical=5.dp)){
                                            BasicText(NativeLanguage.text(context,"複製"),style=surfaceStyle.text(11,true).copy(color=surfaceStyle.muted))
                                        }
                                    }
                                }
                                if(following&&!historyActive){
                                    Box(Modifier.heightIn(min=36.dp).padding(horizontal=4.dp),contentAlignment=Alignment.Center){
                                        BasicText(NativeLanguage.text(context,"自動捲動中"),style=surfaceStyle.text(11,true).copy(color=style.accent))
                                    }
                                }else{
                                    Box(
                                        Modifier.heightIn(min=36.dp)
                                            .clickable(role=Role.Button){
                                                scrollGesture=0
                                                scrollDirection=0
                                                inputGestureActive=false
                                                if(!historyActive){following=true;saveFollowing(true);followRequest++}
                                                history?.optString("followLiveId")?.takeIf{it.isNotEmpty()}?.let{send("click",it)}
                                            }
                                            .padding(horizontal=2.dp,vertical=4.dp),
                                        contentAlignment=Alignment.Center
                                    ){
                                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(style.accent.copy(alpha=.15f)).padding(horizontal=11.dp,vertical=5.dp)){
                                            BasicText("↓ ${NativeLanguage.text(context,"回到底部")}",style=surfaceStyle.text(11,true).copy(color=style.accent))
                                        }
                                    }
                                }
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(surfaceStyle.text.copy(alpha=.07f)))
                        if(logs.isEmpty()){
                            Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){
                                BasicText(NativeLanguage.text(context,"尚無執行日誌"),style=surfaceStyle.text(13).copy(color=surfaceStyle.muted))
                            }
                        }else if(onlyAnomalies){
                            if(anomalyEntries.isEmpty()){
                                Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){
                                    BasicText(NativeLanguage.text(context,"目前沒有警告或錯誤紀錄"),style=surfaceStyle.text(13).copy(color=surfaceStyle.muted))
                                }
                            }else LazyColumn(modifier=Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                                items(anomalyEntries.size,key={anomalyEntries[it].first.id}){idx->
                                    val (row,level)=anomalyEntries[idx]
                                    val isErr=level>=2
                                    val tint=if(isErr)errTint else warnTint
                                    val bg=(if(isErr)Color(0xFFEF4444) else Color(0xFFF59E0B)).copy(alpha=if(isDarkSurface).15f else .11f)
                                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(bg).padding(horizontal=10.dp,vertical=6.dp)){
                                        BasicText(row.text.text,style=surfaceStyle.text(12).copy(color=tint,fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace))
                                    }
                                }
                            }
                        }else LazyColumn(state=list,modifier=Modifier.weight(1f).fillMaxWidth().nestedScroll(logScrollConnection),
                            contentPadding=PaddingValues(horizontal=16.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(0.dp)){
                            for(chunk in logs)item(chunk.id){
                                val localDensity=LocalDensity.current
                                val height=with(localDensity){chunk.height.toDp()}
                                Canvas(Modifier.fillMaxWidth().height(height).semantics{text=chunk.text}){
                                    drawIntoCanvas{canvas->
                                        val native=canvas.nativeCanvas;native.save()
                                        for(row in chunk.rows){
                                            if(row.divider)native.drawLine(0f,row.layout.height*.5f,size.width,row.layout.height*.5f,dividerPaint)
                                            else row.layout.draw(native)
                                            native.translate(0f,row.advance(chunk.gap).toFloat())
                                        }
                                        native.restore()
                                    }
                                }
                            }
                        }
                        val consoleHint=screen.optString("hint")
                        if(consoleHint.isNotEmpty()){
                            Box(Modifier.fillMaxWidth().height(1.dp).background(surfaceStyle.text.copy(alpha=.07f)))
                            Row(
                                Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=9.dp,bottom=12.dp),
                                verticalAlignment=Alignment.CenterVertically
                            ){
                                BasicText(consoleHint,style=surfaceStyle.text(12).copy(color=surfaceStyle.muted))
                            }
                        }
                    }
                }
            }
        } else LazyColumn(state=list,modifier=Modifier.fillMaxSize().then(if(underlay)Modifier.layerBackdrop(scrollBackdrop) else Modifier),contentPadding=PaddingValues(start=nativeListSideMargin,top=8.dp,end=nativeListSideMargin,bottom=24.dp+bottomInset),verticalArrangement=Arrangement.spacedBy(0.dp)) {
            item("header") { Column(Modifier.padding(start=headerInset,end=headerInset,bottom=16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                if(licensePage||brandPage) {
                    val back=screen.getJSONArray("footer").nodes().firstOrNull()
                    if(back!=null)NativeBackButton(back.getString("label"),style.text){send("click",back.getString("id"))}
                }
                BasicText(screen.getString("title"),Modifier.semantics{heading()},style=style.text(32).copy(fontWeight=nativeUiStyle().titleWeight))
                screen.optString("subtitle").takeIf{it.isNotBlank()}?.let{
                    BasicText(it,style=style.text(15).copy(color=style.muted))
                }
            } }
            if(screen.has("wallpaperSystem"))item("wallpaper-preview"){
                NativeWallpaperPreview(Color(data.optLong("background",0xff151c30L).toInt()),style.text,style.text(14))
            }
            if(screen.has("wallpaperSystem"))item("wallpaper-settings"){
                val surfaceStyle=style.surfaceStyle()
                NativeComponentCard("miuix",style.card,surfaceStyle.text,backdrop=style.backdrop) {
                    Box(Modifier.padding(if(LocalNativeMaterial.current)0.dp else 16.dp)) {NativeWallpaperSettings(surfaceStyle.text,style.field,style.accent,surfaceStyle.text(17),!list.isScrollInProgress,importWallpaper,wallpaperText=style.text,animate=resumed&&!style.reducedMotion){send("click",screen.getString("wallpaperSystem"))}}
                }
            }
            for(n in nodes) {
                if(n.getString("kind")=="progress")stickyHeader(key=n.getString("id")) { NativeNode(n,style,::send) }
                else item(n.getString("id")) { Box(Modifier.padding(bottom=if(n.optString("kind")=="app"){9.dp}else if(n.optString("layout")=="setting"){if(n.optBoolean("last"))12.dp else 0.dp}else 12.dp)) { NativeNode(n,style) { kind,id,value ->
                    send(kind,id,value)
                } } }
            }
            for(chunk in logs)item(chunk.id){
                val density=LocalDensity.current
                val height=with(density){chunk.height.toDp()}
                Canvas(Modifier.fillMaxWidth().height(height).semantics{text=chunk.text}){
                    drawIntoCanvas{canvas->
                        val native=canvas.nativeCanvas;native.save()
                        for(row in chunk.rows){
                            if(row.divider)native.drawLine(0f,row.layout.height*.5f,size.width,row.layout.height*.5f,dividerPaint)
                            else row.layout.draw(native)
                            native.translate(0f,row.advance(chunk.gap).toFloat())
                        }
                        native.restore()
                    }
                }
            }
        }
    },footer={
        CompositionLocalProvider(LocalNativeFooterAction provides true,LocalNativeBackdrop provides if(underlay)footerBackdrop else backdrop) {
        val footerStyle=style
        val footerGap=if(LocalNativeMaterial.current)4.dp else 8.dp
        val footer=screen.getJSONArray("footer").nodes()
        val isAppPickerDock=!licensePage&&!brandPage&&screen.optString("key")=="editor:apps"&&footer.size in 1..2
        val footerScrimBg=Color(data.optLong("background",if(style.text.luminance()>.5f)0xff08090cL else 0xfff5f6f9L).toInt())
        val hasWallpaper=NativeUserWallpaper.enabled&&NativeUserWallpaper.rendered!=null
        val footerScrim=if(underlay&&!LocalNativeMaterial.current&&!hasWallpaper)Modifier.background(Brush.verticalGradient(listOf(Color.Transparent,footerScrimBg.copy(alpha=.95f),footerScrimBg))) else Modifier
        if(isAppPickerDock){
            val material=LocalNativeMaterial.current
            val surfaceFooter=footerStyle.surfaceStyle()
            val isDark=surfaceFooter.text.luminance()>.5f
            val dockBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else style.card
            val dockBorder=if(isDark)Color.White.copy(alpha=.12f) else Color.Black.copy(alpha=.06f)
            val primaryBtn=footer.last()
            val cancelBtn=if(footer.size==2)footer.first() else null
            val hintLines=screen.optString("hint").lines().filter{it.isNotBlank()}
            val titleLine=if(hintLines.size>=2)hintLines.first() else hintLines.firstOrNull().orEmpty().substringBefore(" · ")
            val subLine=if(hintLines.size>=2)hintLines.drop(1).joinToString(" · ") else hintLines.firstOrNull().orEmpty().substringAfter(" · ","")
            val primaryBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primary else style.accent
            val primaryFg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onPrimary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onPrimary
            val primaryEnabled=!primaryBtn.optBoolean("disabled")
            val primaryLabel=primaryBtn.getString("label").substringAfter(" · ")
            val dockCtx=androidx.compose.ui.platform.LocalContext.current
            val appFilterNode=remember(nodes){
                fun findFilter(list:List<JSONObject>):JSONObject?{
                    for(item in list){
                        if(item.optBoolean("appFilter"))return item
                        item.optJSONArray("children")?.nodes()?.let{findFilter(it)}?.let{return it}
                    }
                    return null
                }
                findFilter(nodes)
            }
            val appFilterId=appFilterNode?.optString("id").orEmpty()
            val onlySelectedApps=appFilterNode?.optString("value")=="yes"
            val dockSubDisplay=if(appFilterNode!=null&&onlySelectedApps){
                NativeLanguage.text(dockCtx,"正在只顯示已選 · 點此顯示全部")
            }else if(subLine.isNotEmpty()) subLine else if(appFilterNode!=null){
                NativeLanguage.text(dockCtx,"點此單手只看已選")
            }else ""
            Box(Modifier.fillMaxWidth().then(footerScrim).padding(start=16.dp,end=16.dp,bottom=data.optDouble("bottom",20.0).coerceIn(0.0,160.0).dp,top=10.dp)){
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(dockBg)
                    .border(1.dp,dockBorder,RoundedCornerShape(999.dp))
                    .padding(start=14.dp,end=10.dp,top=8.dp,bottom=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .then(if(appFilterId.isNotEmpty())Modifier.clickable(role=Role.Button){send("value",appFilterId,if(onlySelectedApps)"all" else "yes")} else Modifier)
                            .padding(horizontal=6.dp,vertical=4.dp),
                        verticalArrangement=Arrangement.spacedBy(2.dp)
                    ){
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                            if(titleLine.isNotEmpty())BasicText(titleLine,Modifier.weight(1f,fill=false),style=surfaceFooter.text(13,true).copy(color=if(onlySelectedApps)style.accent else surfaceFooter.text,fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                            if(appFilterNode!=null){
                                Box(Modifier.clip(RoundedCornerShape(999.dp)).background(if(onlySelectedApps)primaryBg else style.accent.copy(alpha=.14f)).padding(horizontal=7.dp,vertical=2.dp)){
                                    BasicText(NativeLanguage.text(dockCtx,if(onlySelectedApps)"已選 ▴" else "已選 ▾"),style=surfaceFooter.text(10,true).copy(color=if(onlySelectedApps)primaryFg else style.accent),maxLines=1)
                                }
                            }
                        }
                        if(dockSubDisplay.isNotEmpty())BasicText(dockSubDisplay,style=surfaceFooter.text(11).copy(color=if(onlySelectedApps)style.accent else surfaceFooter.muted,fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                    if(cancelBtn!=null){
                        val cancelEnabled=!cancelBtn.optBoolean("disabled")
                        Box(Modifier.clip(RoundedCornerShape(999.dp))
                            .background(surfaceFooter.text.copy(alpha=.08f))
                            .clickable(enabled=cancelEnabled,role=Role.Button){send("click",cancelBtn.getString("id"),"")}
                            .padding(horizontal=14.dp,vertical=10.dp),contentAlignment=Alignment.Center){
                            BasicText(cancelBtn.getString("label"),style=surfaceFooter.text(13,true).copy(color=surfaceFooter.text.copy(alpha=if(cancelEnabled).85f else .4f)),maxLines=1)
                        }
                    }
                    Box(Modifier.clip(RoundedCornerShape(999.dp))
                        .background(primaryBg.copy(alpha=if(primaryEnabled)1f else .4f))
                        .clickable(enabled=primaryEnabled,role=Role.Button){send("click",primaryBtn.getString("id"),"")}
                        .padding(horizontal=18.dp,vertical=10.dp),contentAlignment=Alignment.Center){
                        BasicText(primaryLabel,style=surfaceFooter.text(13,true).copy(color=primaryFg.copy(alpha=if(primaryEnabled)1f else .7f)),maxLines=1)
                    }
                }
            }
        } else if(!licensePage&&!brandPage)Column(Modifier.fillMaxWidth().then(footerScrim).padding(start=16.dp,end=16.dp,bottom=data.optDouble("bottom",20.0).coerceIn(0.0,160.0).dp,top=if(underlay&&!LocalNativeMaterial.current)12.dp else footerGap),verticalArrangement=Arrangement.spacedBy(footerGap)) {
            val footerHint=if(screen.optString("key")=="console")"" else screen.optString("hint")
            if(footerHint.isNotEmpty()){
                val material=LocalNativeMaterial.current
                val surfaceFooter=footerStyle.surfaceStyle()
                val isDark=surfaceFooter.text.luminance()>.5f
                val hintBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else style.card
                val hintBorder=if(isDark)Color.White.copy(alpha=.12f) else Color.Black.copy(alpha=.06f)
                val hintFg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else surfaceFooter.muted
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(hintBg).border(1.dp,hintBorder,RoundedCornerShape(14.dp)).padding(horizontal=14.dp,vertical=8.dp)){
                    BasicText(footerHint,style=surfaceFooter.text(12).copy(color=hintFg))
                }
            }
            val footerMeasurer=rememberTextMeasurer()
            val footerDensity=LocalDensity.current
            val actionText=if(LocalNativeMaterial.current)materialScaled(androidx.compose.material3.MaterialTheme.typography.labelLarge) else style.text(17)
            val actionPadding=if(LocalNativeMaterial.current)48.dp else 32.dp
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val available=maxWidth-12.dp*(footer.size-1).coerceAtLeast(0)
                val cellWidth=available/footer.size.coerceAtLeast(1)
                val widths=footer.map { n ->
                    val label=n.getString("label")
                    val textWidth=with(footerDensity){footerMeasurer.measure(AnnotatedString(label),actionText,softWrap=false).size.width.toDp()}
                    // Reserve a full touch target even for a one-character action.
                    (textWidth+actionPadding+if(label.startsWith("返回"))24.dp else 0.dp).coerceAtLeast(48.dp)
                }
                val needed=widths.fold(0.dp){sum,width->sum+width}
                val stack=footer.size>1&&needed>available
                val equalWidths=widths.all{it<=cellWidth}
                if(stack)Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
                    for(n in footer)NativeNode(JSONObject(n.toString()).put("centerLabel",true),footerStyle,::send)
                }else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(12.dp,Alignment.End)) {
                    for((index,n) in footer.withIndex())Box(if(footer.size==1)Modifier.widthIn(max=200.dp) else Modifier.weight(if(equalWidths)1f else widths[index]/needed)){NativeNode(JSONObject(n.toString()).put("centerLabel",true),footerStyle,::send,Modifier.fillMaxHeight())}
                }
            }
        }
        }
    })
    // Retain the body until the library finishes its exit animation.
    var retainedDialog by remember(screen.optString("key"),data.optString("epoch")) { mutableStateOf<JSONObject?>(null) }
    SideEffect { if(dialog!=null)retainedDialog=dialog }
    val displayedDialog=dialog?:retainedDialog
    if(displayedDialog!=null)key(displayedDialog.getString("id"),style.uiStyle) {
        val active=dialog!=null&&dialog.optString("id")==displayedDialog.optString("id")
        val dialogSend:(String,String,String)->Long={kind,id,value -> if(active)send(kind,id,value) else -1L}
        NativeComponentDialog(active,style.uiStyle,style.card,style.text,
            onDismissRequest={if(active&&!displayedDialog.optBoolean("buttonOnly"))send("dismiss",displayedDialog.getString("id"))},
            onDismissFinished={if(dialog==null)retainedDialog=null},dismissible=!displayedDialog.optBoolean("buttonOnly")) {
            val items=remember(displayedDialog,active) {
                if(active)displayedDialog.getJSONArray("nodes").nodes()
                else {
                    // Retained exit content must not advertise actions already rejected by dialogSend.
                    // Copy once on dismissal: never mutate the controller's live model.
                    val retained=JSONArray(displayedDialog.getJSONArray("nodes").toString())
                    fun disable(nodes:JSONArray) {
                        for(node in nodes.nodes()) {
                            node.put("disabled",true)
                            node.optJSONArray("children")?.let(::disable)
                            node.optJSONArray("options")?.let(::disable)
                        }
                    }
                    disable(retained)
                    retained.nodes()
                }
            }
            val dialogStyle=if(LocalNativeMaterial.current){
                val palette=androidx.compose.material3.MaterialTheme.colorScheme
                style.copy(inDialog=true,text=palette.onSurface,card=palette.surfaceContainerHigh,
                    field=palette.surfaceContainerHighest,muted=palette.onSurfaceVariant)
            } else {
                val palette=top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
                style.copy(inDialog=true,text=palette.onBackground,card=palette.background,
                    field=palette.secondaryVariant,muted=palette.onSurfaceSecondary)
            }
            Column(Modifier.fillMaxWidth().heightIn(max=(LocalConfiguration.current.screenHeightDp*.85f).dp)
                .padding(20.dp)) {
                LazyColumn(state=rememberResumeList(data.optString("resumeSession"),data.optString("sectionRoute")+":dialog:"+items.take(3).joinToString("|"){it.optString("kind")+":"+it.optString("label")+":"+it.optString("text")}),modifier=Modifier.fillMaxWidth().weight(1f,fill=false),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    for(n in items.filterNot{it.optBoolean("dialogAction")})item(n.getString("id")){NativeNode(n,dialogStyle,dialogSend)}
                }
                for(n in items.filter{it.optBoolean("dialogAction")})key(n.getString("id")) {
                    CompositionLocalProvider(LocalNativeFooterAction provides true) {
                        Box(Modifier.padding(top=12.dp)){NativeNode(n,dialogStyle,dialogSend)}
                    }
                }
            }
        }
    }
}


/** Measure the footer before the viewport: no first-frame inset jump or hidden last row. */
@Composable private fun NativeDocumentViewport(overlay:Boolean,modifier:Modifier,content:@Composable (Dp)->Unit,footer:@Composable ()->Unit) {
    SubcomposeLayout(modifier) { constraints ->
        val footerNodes=subcompose("footer"){Box(Modifier.fillMaxWidth()){footer()}}
            .map{it.measure(constraints.copy(minHeight=0))}
        val footerHeight=footerNodes.maxOfOrNull{it.height}?:0
        val bodyHeight=(constraints.maxHeight-if(overlay)0 else footerHeight).coerceAtLeast(0)
        val body=subcompose("body"){content(if(overlay)footerHeight.toDp() else 0.dp)}
            .map{it.measure(constraints.copy(minHeight=bodyHeight,maxHeight=bodyHeight))}
        layout(constraints.maxWidth,constraints.maxHeight) {
            body.forEach{it.placeRelative(0,0)}
            footerNodes.forEach{it.placeRelative(0,constraints.maxHeight-it.height)}
        }
    }
}

@Composable private fun nativeBrandBackground(s:NativeDocumentStyle):Modifier {
    // Opaque semantic surface, matching the About model background.
    // Brand ink/logo motion and glass/navigation effects remain independent.
    val base=if(LocalNativeMaterial.current)
        androidx.compose.material3.MaterialTheme.colorScheme.background else s.card
    return Modifier.background(base)
}

@Composable private fun NativeBrandHeader(n:JSONObject,s:NativeDocumentStyle) {
    val context=androidx.compose.ui.platform.LocalContext.current
    val appVersion=remember(context){runCatching{context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()}.getOrDefault("")}
    val runtimeVersion=n.optString("detail").trim()
    val version=listOf(runtimeVersion,appVersion.takeIf{it.isNotBlank()}?.let{"App $it"}.orEmpty()).filter{it.isNotBlank()}.joinToString(" · ")
    val compact=LocalConfiguration.current.screenHeightDp<520
    val material=LocalNativeMaterial.current
    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=if(compact)24.dp else 56.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        if(material) Image(androidx.compose.ui.res.painterResource(R.drawable.brand_logo),null,Modifier.size(if(compact)80.dp else 96.dp))
        else Image(androidx.compose.ui.res.painterResource(R.drawable.brand_mark),null,Modifier.size(if(compact)80.dp else 100.dp).brandInk(s.resumed&&!s.reducedMotion&&LocalNativeNavigationActive.current,s.card.luminance()<.5f))
        Spacer(Modifier.height(12.dp))
        if(version.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            BasicText(version,Modifier.fillMaxWidth(),style=s.text(15).copy(color=s.muted,textAlign=androidx.compose.ui.text.style.TextAlign.Center))
        }
        Spacer(Modifier.height(if(compact)8.dp else 24.dp))
    }
}

@Composable private fun NativeNode(n:JSONObject,s:NativeDocumentStyle,send:(String,String,String)->Long) = NativeNode(n,s,send,Modifier)

@Composable private fun NativeNode(n:JSONObject,incoming:NativeDocumentStyle,send:(String,String,String)->Long,modifier:Modifier) {
    // Cards follow the selected appearance; wallpaper labels retain adaptive ink.
    val ownsSurface=n.optString("kind") in setOf("progress","app","license","contributor") ||
        (n.optString("kind")=="group" && n.optString("layout") in setOf("settings-section","setting","controls","log-content","card"))
    val s=if(ownsSurface&&!incoming.inDialog)incoming.surfaceStyle() else incoming
    val id=n.getString("id")
    val enabled=!n.optBoolean("disabled")
    when(n.getString("kind")) {
        "button","link" -> NativeDialogButton(n.getString("label"),s.uiStyle,s.text,
            if(n.optBoolean("primary")||n.optBoolean("selected"))s.accent.copy(alpha=.28f) else s.field,s.text(17),enabled,
            modifier.fillMaxWidth().semantics{if(n.optString("description").isNotEmpty())contentDescription=n.getString("description");selected=n.optBoolean("selected")},
            centered=s.inDialog||n.optBoolean("standard")||s.compact||n.optBoolean("centerLabel"),dropdown=n.optBoolean("dropdown"),navigation=n.optBoolean("navigation"),primary=n.optBoolean("primary")||n.optBoolean("selected")||n.optBoolean("materialPrimary"),destructive=n.optBoolean("destructive")){send("click",id,"")}
        "log" -> androidx.compose.foundation.text.selection.SelectionContainer {
            NativeSelectableLogText(n.getString("label"),s.text(14).copy(fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace))
        }
        "heading" -> if(n.has("trailingNumber")) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                BasicText(n.getString("label"),Modifier.weight(1f).semantics{heading()},style=s.text(20,true))
                BasicText(n.getString("trailingNumber"),style=s.text(28,true))
            }
        } else BasicText(n.getString("label"),Modifier.semantics{heading()},style=if(n.optBoolean("settingCategory"))s.text(18,true).copy(color=s.text,shadow=if(s.text.luminance()>.5f)androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha=.7f),blurRadius=4f) else null) else s.text(if(n.optString("level")=="H3")14 else 20,n.optString("level")!="H3").copy(color=if(n.optString("level")=="H3")s.accent else s.text))
        "text" -> {
            val labelText=n.getString("label")
            val pillState=n.optString("statusPill")
            if(pillState.isNotEmpty()){
                val material=LocalNativeMaterial.current
                val isDark=s.text.luminance()>.5f
                val (badgeBg,badgeFg,dotColor)=when(pillState){
                    "ready" -> Triple(if(material)androidx.compose.material3.MaterialTheme.colorScheme.tertiaryContainer else Color(0xFF10B981).copy(alpha=.15f),if(material)androidx.compose.material3.MaterialTheme.colorScheme.onTertiaryContainer else if(isDark)Color(0xFF34D399) else Color(0xFF059669),Color(0xFF10B981))
                    "running" -> Triple(if(material)androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer else Color(0xFF2563EB).copy(alpha=.15f),if(material)androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer else if(isDark)Color(0xFF60A5FA) else Color(0xFF2563EB),Color(0xFF2563EB))
                    "checking" -> Triple(Color(0xFFF59E0B).copy(alpha=.18f),if(isDark)Color(0xFFFBBF24) else Color(0xFFB45309),Color(0xFFF59E0B))
                    "offline" -> Triple(if(material)androidx.compose.material3.MaterialTheme.colorScheme.errorContainer else Color(0xFFEF4444).copy(alpha=.15f),if(material)androidx.compose.material3.MaterialTheme.colorScheme.onErrorContainer else if(isDark)Color(0xFFF87171) else Color(0xFFDC2626),Color(0xFFEF4444))
                    else -> Triple(s.text.copy(alpha=.08f),s.muted,null)
                }
                Row(Modifier.clip(RoundedCornerShape(999.dp)).background(badgeBg).padding(horizontal=10.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                    if(dotColor!=null)Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(dotColor))
                    BasicText(labelText,style=s.text(12,true).copy(color=badgeFg),maxLines=1)
                }
            }else if(!s.grouped&&!s.inDialog&&!s.compact&&!n.optBoolean("centerLabel")){
                val cs=s.surfaceStyle()
                NativeComponentCard(s.uiStyle,s.card,cs.text,backdrop=s.backdrop){
                    BasicText(labelText,Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=12.dp),
                        style=cs.text(if(n.optBoolean("muted"))14 else 15).copy(color=if(n.optBoolean("muted"))cs.muted else cs.text))
                }
            }else{
                val wallpaperNote=n.optBoolean("muted")&&!s.grouped
                BasicText(labelText,style=s.text(if(n.optBoolean("muted"))14 else 16).copy(
                    color=if(wallpaperNote)s.text else if(n.optBoolean("muted"))s.muted else s.text,
                    shadow=if(wallpaperNote)androidx.compose.ui.graphics.Shadow(if(s.text.luminance()>.5f)Color.Black.copy(alpha=.8f) else Color.White.copy(alpha=.85f),androidx.compose.ui.geometry.Offset(0f,1f),3f) else null,
                    textAlign=if(n.optBoolean("centerLabel"))androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start),modifier=if(n.optBoolean("centerLabel"))Modifier.fillMaxWidth() else Modifier)
            }
        }
        "toggle" -> Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(n.optBoolean("checked"),enabled=enabled,role=if(n.optBoolean("radio"))Role.RadioButton else Role.Checkbox,onValueChange={send("click",id,"")}),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            if(n.optBoolean("radio"))NativeChoiceMark(n.optBoolean("checked"),s.uiStyle,s.accent,enabled) else NativeCheck(n,s)
            BasicText(n.getString("label"),Modifier.weight(1f),style=s.text(17))
        }
        "range" -> {
            val min=n.getInt("min");val max=n.getInt("max")
            var value by remember(id){mutableFloatStateOf(n.getString("value").toFloat())}
            var pending by remember(id){mutableLongStateOf(0)}
            var dragging by remember(id){mutableStateOf(false)}
            var touched by remember(id){mutableStateOf(false)}
            LaunchedEffect(n.optLong("revision"),n.getString("value")) {if(!dragging&&n.optLong("revision")>=pending)value=n.getString("value").toFloat()}
            Column(Modifier.fillMaxWidth()) {
                NativeSliderLabel(n.getString("label"),if(!touched&&n.optString("preserved").isNotEmpty())n.getString("preserved") else if(value.toInt()==0&&n.optString("zeroLabel").isNotEmpty())n.getString("zeroLabel") else value.toInt().toString(),style=s.text(17),summary=n.optString("description"))
                NativeSettingSlider(s.uiStyle,n.getString("label"),value,min,max,enabled,s.accent,{value=kotlin.math.round(it);touched=true},{dragging=it}){pending=send("value",id,value.toInt().toString())}
            }
        }
        "input" -> if(n.optBoolean("terminalPalette")) {
            NativeTerminalPalette(n,s,enabled){send("value",id,it.toString())}
        } else {
            var value by remember(id){mutableStateOf(TextFieldValue(n.getString("value")))}
            var pending by remember(id){mutableLongStateOf(0)}
            LaunchedEffect(n.optLong("revision"),n.getString("value")) {
                if(n.optLong("revision")>=pending&&value.text!=n.getString("value"))value=TextFieldValue(n.getString("value"),selection=TextRange(value.selection.start.coerceIn(0,n.getString("value").length),value.selection.end.coerceIn(0,n.getString("value").length)))
            }
            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if(!n.optBoolean("inGroup")&&n.getString("label").isNotBlank())BasicText(n.getString("label"),style=s.text(14))
                val change:(TextFieldValue)->Unit={v->if(v.text.length<=n.optInt("maxLength",262144).coerceIn(0,262144)||v.text.length<value.text.length){val changed=v.text!=value.text;value=v;if(changed)pending=send("value",id,v.text)}}
                // Miuix owns the field background and focus border; no mismatched outer glass contour.
                val isSearch=n.optBoolean("search")
                val fieldStyle=s.surfaceStyle()
                val boxBg=if(!s.grouped&&!s.inDialog)s.card else s.field
                val clearSearch:(@Composable ()->Unit)?=if(isSearch&&enabled&&value.text.isNotEmpty())({
                    val ctx=androidx.compose.ui.platform.LocalContext.current
                    Box(Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(role=Role.Button){change(TextFieldValue(""))}.semantics{contentDescription=NativeLanguage.text(ctx,"清除搜尋")},contentAlignment=Alignment.Center){
                        BasicText("✕",style=fieldStyle.text(13,true).copy(color=fieldStyle.muted))
                    }
                }) else null
                if(LocalNativeMaterial.current)androidx.compose.material3.OutlinedTextField(
                    value=value,onValueChange=change,enabled=enabled,readOnly=n.optBoolean("readOnly"),singleLine=!n.optBoolean("multi"),
                    shape=RoundedCornerShape(14.dp),
                    leadingIcon=if(isSearch)({androidx.compose.material3.Icon(Icons.Rounded.Search,null,modifier=Modifier.size(18.dp),tint=fieldStyle.muted)}) else null,
                    trailingIcon=clearSearch,
                    colors=androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedContainerColor=boxBg,unfocusedContainerColor=boxBg,disabledContainerColor=boxBg,
                        focusedBorderColor=s.accent,unfocusedBorderColor=fieldStyle.text.copy(alpha=if(!s.grouped&&!s.inDialog).10f else .22f),
                        cursorColor=s.accent
                    ),
                    textStyle=materialScaled(androidx.compose.material3.MaterialTheme.typography.bodyLarge).copy(color=fieldStyle.text),
                    placeholder={androidx.compose.material3.Text(n.optString("placeholder"),style=materialScaled(androidx.compose.material3.MaterialTheme.typography.bodyLarge).copy(color=fieldStyle.muted))},
                    keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=if(n.optBoolean("password"))KeyboardType.Password else KeyboardType.Text),
                    visualTransformation=if(n.optBoolean("password"))PasswordVisualTransformation() else VisualTransformation.None,
                    modifier=Modifier.fillMaxWidth().semantics {
                        contentDescription=n.getString("label")
                        when(n.optString("credentialType")) {
                            "username" -> contentType=androidx.compose.ui.autofill.ContentType.Username
                            "password" -> contentType=androidx.compose.ui.autofill.ContentType.Password
                        }
                    })
                else top.yukonga.miuix.kmp.basic.TextField(
                    value=value,onValueChange=change,enabled=enabled,readOnly=n.optBoolean("readOnly"),singleLine=!n.optBoolean("multi"),minLines=1,
                    leadingIcon=if(isSearch)({androidx.compose.material3.Icon(Icons.Rounded.Search,null,modifier=Modifier.padding(start=12.dp,end=2.dp).size(18.dp),tint=fieldStyle.muted)}) else null,
                    trailingIcon=if(clearSearch!=null)({Box(Modifier.padding(end=6.dp)){clearSearch()}}) else null,
                    label=n.optString("placeholder"),useLabelAsPlaceholder=true,textStyle=fieldStyle.text(17),
                    insideMargin=androidx.compose.ui.unit.DpSize(if(isSearch)8.dp else 16.dp,10.dp),
                    colors=top.yukonga.miuix.kmp.basic.TextFieldColors(boxBg,fieldStyle.muted,s.accent),cursorBrush=SolidColor(s.accent),
                    keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=if(n.optBoolean("password"))KeyboardType.Password else KeyboardType.Text),
                    visualTransformation=if(n.optBoolean("password"))PasswordVisualTransformation() else VisualTransformation.None,
                    modifier=Modifier.fillMaxWidth().semantics{contentDescription=n.getString("label")})

            }
        }
        "select" -> {
            var open by remember(id){mutableStateOf(false)}
            val options=remember(n){n.getJSONArray("options").nodes()}
            val selected=options.find{it.getString("value")==n.getString("value")}
            if(!LocalNativeMaterial.current) NativeMiuixDropdownPreference(n.getString("label"),"",options,n.getString("value"),enabled){value->send("value",id,value)}
            else Box(Modifier.fillMaxWidth()) {
                val popup:@Composable ()->Unit={NativeSelectionPopup(open,s.uiStyle,options,n.getString("value"),s.text,s.card,s.accent,{open=false}) { value ->send("value",id,value);open=false}}
                if(s.compact){
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        androidx.compose.material3.Text(n.getString("label"),Modifier.weight(1f),style=materialScaled(androidx.compose.material3.MaterialTheme.typography.bodyMedium))
                        Box {
                            androidx.compose.material3.TextButton(onClick={open=true},enabled=enabled) {
                                androidx.compose.material3.Text(selected?.getString("label")?:n.getString("value"),style=materialScaled(androidx.compose.material3.MaterialTheme.typography.labelLarge))
                                MaterialArrow(true)
                            }
                            Box(Modifier.align(Alignment.BottomEnd)){popup()}
                        }
                    }
                }else MaterialPreference(n.getString("label"),selected?.getString("label")?:n.getString("value"),"",true,enabled,popupContent=popup){open=true}
            }
        }
        "brand" -> NativeBrandHeader(n,s)
        "contributor" -> NativeComponentCard(s.uiStyle,s.card,s.text) {
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                Image(androidx.compose.ui.res.painterResource(when(n.optString("avatar")){"xayah"->R.drawable.xayah;"skkk"->R.drawable.skkk;"rainy"->R.drawable.rainy;else->R.drawable.h1acker}),n.getString("label")+NativeLanguage.text(androidx.compose.ui.platform.LocalContext.current," 頭像"),Modifier.size(56.dp).clip(androidx.compose.foundation.shape.CircleShape),contentScale=androidx.compose.ui.layout.ContentScale.Crop)
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    BasicText(n.getString("label"),style=s.text(17,true))
                    BasicText(n.getString("detail").trim(),style=s.text(14).copy(color=s.muted))
                }
            }
        }
        "license" -> NativeComponentCard(s.uiStyle,s.card,s.text) {
            CompositionLocalProvider(LocalNativeSettingIcon provides "licenses") {
                Box(Modifier.padding(horizontal=if(LocalNativeMaterial.current)0.dp else 16.dp)) {
                    NativePreferenceRow(n.getString("label"),"",n.getString("detail").trim(),false,s.text,s.text(17)) {send("license",id,"")}
                }
            }
        }
        "group" -> NativeGroup(n,s,send)
        "app" -> NativeAppRow(n,s,send)
        "loading" -> if(!s.grouped&&!s.inDialog&&!s.compact){
            val cs=s.surfaceStyle()
            NativeComponentCard(s.uiStyle,s.card,cs.text,backdrop=s.backdrop){
                Box(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=14.dp)){
                    NativeLoadingStatus(n.getString("label"),s.uiStyle,cs.text,s.accent,cs.text(14),s.resumed&&!s.reducedMotion,n.optString("indicator")=="orbit")
                }
            }
        } else NativeLoadingStatus(n.getString("label"),s.uiStyle,s.text,s.accent,s.text(14),s.resumed&&!s.reducedMotion,n.optString("indicator")=="orbit")
        "progress" -> NativeFlowProgress(n,s)
    }
}

// Stable numeric cells shared by packaging/compression and extraction. The
// event stream and progress animation retain their original update cadence.
private val transferProgress=Regex("^(.+?)\\s+已[處处]理[約约]([0-9]+(?:\\.[0-9]+)?\\s+\\S+)\\s+([0-9]+(?:\\.[0-9]+)?\\s+\\S+/s)$")
private val transferPercentage=Regex("^(.*?)([0-9]+(?:\\.[0-9]+)?%)$")
@Composable private fun NativeProgressLabel(label:String,s:NativeDocumentStyle) {
    val match=transferProgress.matchEntire(label.trim())
    if(match==null){BasicText(label,style=s.text().copy(fontFeatureSettings="tnum"));return}
    val phase=match.groupValues[1]
    val phaseMatch=transferPercentage.matchEntire(phase)
    val numeric=s.text().copy(fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace,fontFeatureSettings="tnum")
    val measurer=rememberTextMeasurer()
    val density=LocalDensity.current
    val metricWidth=with(density){measurer.measure("1023.99 GB/s",numeric).size.width.toDp()}
    val tileBg=if(LocalNativeMaterial.current)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha=.55f) else s.text.copy(alpha=.05f)
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
            BasicText(phaseMatch?.groupValues?.get(1)?.trim()?:phase,Modifier.weight(1f),style=s.text(16,true))
            phaseMatch?.let{BasicText(it.groupValues[2],style=numeric.copy(color=s.accent,fontWeight=FontWeight.Bold,fontSize=s.text(18).fontSize))}
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide=maxWidth>=metricWidth*2+36.dp
            @Composable fun metric(title:String,value:String,valueColor:Color=s.text,modifier:Modifier=Modifier){
                Column(modifier.clip(RoundedCornerShape(14.dp)).background(tileBg).padding(horizontal=12.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                    BasicText(title,style=s.text().copy(color=s.muted,fontSize=s.text().fontSize*.78f))
                    BasicText(value,style=numeric.copy(color=valueColor,fontWeight=FontWeight.SemiBold),maxLines=1)
                }
            }
            val speedColor=if(LocalNativeMaterial.current)androidx.compose.material3.MaterialTheme.colorScheme.tertiary else Color(0xFF10B981)
            if(wide)Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                metric(if(label.contains("已处理"))"已处理约" else "已處理約",match.groupValues[2],s.text,Modifier.weight(1f))
                metric("速度",match.groupValues[3],speedColor,Modifier.weight(1f))
            }else Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                metric(if(label.contains("已处理"))"已处理约" else "已處理約",match.groupValues[2],s.text,Modifier.fillMaxWidth())
                metric("速度",match.groupValues[3],speedColor,Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable private fun NativeFlowProgress(n:JSONObject,s:NativeDocumentStyle) {
    val rows=n.getJSONArray("rows").nodes()
    val animate=s.resumed&&!s.reducedMotion&&n.optBoolean("animate",true)
    val consoleFixed=n.optBoolean("consoleFixed")
    val ended=n.optBoolean("ended")
    val surface=s.surfaceStyle()
    val positions=rows.mapIndexed { index,r -> key(r.optString("key",index.toString())) {
                val target=r.optDouble("value").toFloat().coerceIn(0f,1f)
                val position=remember { Animatable(target) }
                val waiting=r.optBoolean("indeterminate")
                LaunchedEffect(animate,waiting,target,r.optBoolean("visible"),s.uiStyle) {
                    if(!animate||!r.optBoolean("visible"))position.snapTo(target)
                    else if(waiting)position.snapTo(0f)
                    else if(target<position.value)position.snapTo(target) // A new phase must not sweep backwards.
                    else position.animateTo(target,tween(160,easing=LinearEasing))
                }
                position
    } }
    if(consoleFixed && rows.size>=2) {
        val context=androidx.compose.ui.platform.LocalContext.current
        val dark=surface.text.luminance()>.5f
        val workers=n.optJSONArray("workers")?.nodes().orEmpty()
        val phaseRow=rows[1]
        val rawPhase=phaseRow.getString("label").trim()
        val match=transferProgress.matchEntire(rawPhase)
        var lastBytes by remember { mutableStateOf("—") }
        var lastSpeed by remember { mutableStateOf("—") }
        var hasTransferMetrics by remember { mutableStateOf(false) }
        if(match!=null){
            lastBytes=match.groupValues[2]
            lastSpeed=match.groupValues[3]
            hasTransferMetrics=true
        }
        val phaseCore=match?.groupValues?.get(1)?:rawPhase
        val pctMatch=transferPercentage.matchEntire(phaseCore)
        val cleanPhase=(pctMatch?.groupValues?.get(1)?.trim()?.takeIf{it.isNotEmpty()}?:phaseCore)
        val pctText=pctMatch?.groupValues?.get(2)?:(if(ended)NativeLanguage.text(context,"完成") else if(phaseRow.optBoolean("indeterminate"))NativeLanguage.text(context,"準備中") else "")

        val blueC=if(dark)Color(0xFF60A5FA) else Color(0xFF2563EB)
        val cyanC=if(dark)Color(0xFF38BDF8) else Color(0xFF0284C7)
        val violetC=if(dark)Color(0xFFA78BFA) else Color(0xFF7C3AED)
        val greenC=if(dark)Color(0xFF34D399) else Color(0xFF059669)
        val amberC=if(dark)Color(0xFFFBBF24) else Color(0xFFD97706)
        val roseC=if(dark)Color(0xFFFB7185) else Color(0xFFE11D48)

        val outcome=n.optString("outcome")
        if((ended || n.optBoolean("pendingComplete")) && outcome.isEmpty()) {
            val label=if(ended)"本輪工作已結束" else "等待返回主選單"
            NativeComponentCard(s.uiStyle,s.card,surface.text,backdrop=s.backdrop,miuixRadius=22.dp) {
                Column(
                    Modifier.fillMaxWidth().padding(18.dp),
                    verticalArrangement=Arrangement.spacedBy(4.dp)
                ) {
                    BasicText(NativeLanguage.text(context,label),style=surface.text(18,true))
                    BasicText(NativeLanguage.text(context,"可捲動查看執行日誌。"),style=surface.text(13).copy(color=surface.muted))
                }
            }
            return
        }
        if((ended || n.optBoolean("pendingComplete")) && outcome.isNotEmpty()) {
            val isSuccess=outcome=="success"
            val isPartial=outcome=="partial"
            val isCancelled=outcome=="cancelled"
            val resultColor=when{
                isSuccess->greenC
                isPartial->amberC
                isCancelled->surface.muted
                else->roseC
            }
            val headline=n.optString("outcomeTitle").ifBlank{NativeLanguage.text(context,when{
                isSuccess->"工作已完成"
                isPartial->"作業部分完成"
                isCancelled->"作業已中止"
                else->"工作未完成"
            })}
            val detail=n.optString("outcomeDetail").ifBlank{NativeLanguage.text(context,if(isSuccess)"全部流程已順利完成，詳細結果請查看下方日誌。" else "請查看下方日誌中的錯誤與處理結果。")}
            val summaryCount=n.optString("countText").trim()
            val summarySize=n.optString("sizeText").ifBlank{if(lastBytes=="—")"" else lastBytes}.trim()
            val drawProgress=remember(outcome) { Animatable(if(s.reducedMotion)1f else 0f) }
            val badgeScale=remember(outcome) { Animatable(if(s.reducedMotion)1f else 0.72f) }
            LaunchedEffect(outcome,s.reducedMotion) {
                if(s.reducedMotion){drawProgress.snapTo(1f);badgeScale.snapTo(1f)}
                else{
                    badgeScale.animateTo(1f,spring(dampingRatio=0.58f,stiffness=380f))
                    drawProgress.animateTo(1f,tween(380,easing=FastOutSlowInEasing))
                }
            }
            val resultWash=Brush.linearGradient(listOf(resultColor.copy(alpha=if(dark).24f else .15f),resultColor.copy(alpha=if(dark).06f else .03f),Color.Transparent))
            NativeComponentCard(s.uiStyle,s.card,surface.text,backdrop=s.backdrop,miuixRadius=24.dp) {
                Row(
                    Modifier.fillMaxWidth().background(resultWash).padding(horizontal=18.dp,vertical=20.dp),
                    verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        Modifier.size(56.dp)
                            .graphicsLayer{scaleX=badgeScale.value;scaleY=badgeScale.value}
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(resultColor.copy(alpha=if(dark).22f else .14f)),
                        contentAlignment=Alignment.Center
                    ) {
                        Canvas(Modifier.size(28.dp)) {
                            val p=drawProgress.value
                            val stroke=Stroke(width=3.2.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
                            if(isSuccess) {
                                val p1=(p/0.42f).coerceIn(0f,1f)
                                val p2=((p-0.42f)/0.58f).coerceIn(0f,1f)
                                val x0=size.width*0.16f; val y0=size.height*0.54f
                                val x1=size.width*0.42f; val y1=size.height*0.78f
                                val x2=size.width*0.86f; val y2=size.height*0.24f
                                val path=Path().apply {
                                    moveTo(x0,y0)
                                    lineTo(x0+(x1-x0)*p1,y0+(y1-y0)*p1)
                                    if(p2>0f) lineTo(x1+(x2-x1)*p2,y1+(y2-y1)*p2)
                                }
                                drawPath(path,color=resultColor,style=stroke)
                            } else if(isPartial) {
                                val p1=(p/0.65f).coerceIn(0f,1f)
                                val cx=size.width*0.5f
                                if(p1>0f) drawLine(resultColor,Offset(cx,size.height*0.18f),Offset(cx,size.height*(0.18f+0.42f*p1)),strokeWidth=3.4.dp.toPx(),cap=StrokeCap.Round)
                                if(p>0.65f) drawCircle(resultColor,radius=2.2.dp.toPx()*((p-0.65f)/0.35f).coerceIn(0f,1f),center=Offset(cx,size.height*0.78f))
                            } else if(isCancelled) {
                                val inset=size.width*0.24f
                                val side=(size.width-inset*2f)*p.coerceIn(0f,1f)
                                if(side>0f) drawRoundRect(resultColor,topLeft=Offset((size.width-side)/2f,(size.height-side)/2f),size=Size(side,side),cornerRadius=CornerRadius(4.dp.toPx()))
                            } else {
                                val p1=(p/0.5f).coerceIn(0f,1f)
                                val p2=((p-0.5f)/0.5f).coerceIn(0f,1f)
                                val a=size.width*0.22f; val b=size.width*0.78f
                                if(p1>0f) drawLine(resultColor,Offset(a,a),Offset(a+(b-a)*p1,a+(b-a)*p1),strokeWidth=3.2.dp.toPx(),cap=StrokeCap.Round)
                                if(p2>0f) drawLine(resultColor,Offset(b,a),Offset(b-(b-a)*p2,a+(b-a)*p2),strokeWidth=3.2.dp.toPx(),cap=StrokeCap.Round)
                            }
                        }
                    }
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        BasicText(headline,style=surface.text(18,true).copy(fontWeight=FontWeight.Bold),maxLines=1,overflow=TextOverflow.Ellipsis)
                        BasicText(detail,style=surface.text(13).copy(color=surface.muted))
                        if(summaryCount.isNotEmpty()||summarySize.isNotEmpty()){
                            Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
                                if(summaryCount.isNotEmpty()){
                                    Box(Modifier.clip(RoundedCornerShape(999.dp)).background(surface.text.copy(alpha=.08f)).padding(horizontal=8.dp,vertical=3.dp)){
                                        BasicText(summaryCount,style=surface.text(11,true).copy(color=surface.muted,fontFeatureSettings="tnum"))
                                    }
                                }
                                if(summarySize.isNotEmpty()){
                                    Box(Modifier.clip(RoundedCornerShape(999.dp)).background(surface.text.copy(alpha=.08f)).padding(horizontal=8.dp,vertical=3.dp)){
                                        BasicText(summarySize,style=surface.text(11,true).copy(color=surface.muted,fontFeatureSettings="tnum"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return
        }

        val jobTitle=n.optString("jobTitle")
        val phaseHint="$jobTitle $rawPhase"
        val (targetColor,stageBadge)=when{
            ended -> greenC to NativeLanguage.text(context,"工作已完成")
            rawPhase.contains("失敗")||rawPhase.contains("失败")||rawPhase.contains("錯誤")||rawPhase.contains("错误")||rawPhase.contains("中斷")||rawPhase.contains("中断")||rawPhase.contains("停止") -> roseC to NativeLanguage.text(context,"狀態異常／中止")
            jobTitle=="備份管理"||jobTitle=="备份管理" -> violetC to NativeLanguage.text(context,"備份管理")
            phaseHint.contains("串流")||phaseHint.contains("上傳")||phaseHint.contains("上传")||phaseHint.contains("發送")||phaseHint.contains("发送") -> cyanC to NativeLanguage.text(context,"遠端串流傳輸")
            phaseHint.contains("解壓")||phaseHint.contains("解压")||phaseHint.contains("還原")||phaseHint.contains("还原")||phaseHint.contains("恢復")||phaseHint.contains("恢复")||phaseHint.contains("下載")||phaseHint.contains("下载")||phaseHint.contains("安裝")||phaseHint.contains("安装") -> greenC to NativeLanguage.text(context,"正在解壓還原")
            phaseHint.contains("守護")||phaseHint.contains("守护")||phaseHint.contains("cgroup",ignoreCase=true)||phaseHint.contains("凍結")||phaseHint.contains("冻结")||phaseHint.contains("快照") -> violetC to NativeLanguage.text(context,"備份守護與快照")
            phaseHint.contains("檢查")||phaseHint.contains("检查")||phaseHint.contains("驗證")||phaseHint.contains("验证")||phaseHint.contains("校驗")||phaseHint.contains("校验")||phaseHint.contains("掃描")||phaseHint.contains("扫描")||phaseHint.contains("JSON",ignoreCase=true) -> amberC to NativeLanguage.text(context,"正在校驗檢查")
            phaseHint.contains("統計")||phaseHint.contains("统计") -> cyanC to NativeLanguage.text(context,"正在統計分析")
            phaseHint.contains("重生")||phaseHint.contains("轉換")||phaseHint.contains("转换")||phaseHint.contains("刪除")||phaseHint.contains("删除")||phaseHint.contains("清理") -> violetC to NativeLanguage.text(context,"正在維護處理")
            hasTransferMetrics||phaseHint.contains("備份")||phaseHint.contains("备份")||phaseHint.contains("壓縮")||phaseHint.contains("压缩")||phaseHint.contains("封裝")||phaseHint.contains("封装") -> blueC to NativeLanguage.text(context,"正在封裝處理")
            else -> blueC to NativeLanguage.text(context,"作業執行中")
        }
        val phaseColor by androidx.compose.animation.animateColorAsState(targetColor,tween(320),label="consolePhaseColor")
        val wash=Brush.linearGradient(listOf(phaseColor.copy(alpha=if(dark).21f else .13f),phaseColor.copy(alpha=if(dark).04f else .02f),Color.Transparent))
        val tileBg=if(LocalNativeMaterial.current)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha=.55f) else surface.text.copy(alpha=if(dark).06f else .045f)

        val itemKind=n.optString("itemKind","app")
        val pkgName=n.optString("packageName")
        val rawAppName=n.optString("appName")
        val countText=n.optString("countText")
        val stepTextRaw=n.optString("stepText").ifBlank{cleanPhase}
        val speedVal=n.optString("speedText").ifBlank{if(lastSpeed=="—")"" else lastSpeed}
        val sizeVal=n.optString("sizeText").ifBlank{if(lastBytes=="—")"" else lastBytes}
        val etaVal=n.optString("etaText").ifBlank{"—"}
        val iconB64=n.optString("iconBase64")
        val outcomeStr=n.optString("outcome")
        val outcomeTitleStr=n.optString("outcomeTitle")
        val outcomeDetailStr=n.optString("outcomeDetail")
        val isErrorState=outcomeStr=="failed"||outcomeStr=="cancelled"
        val isDoneState=ended||n.optBoolean("pendingComplete")||outcomeStr=="success"
        val displayPct=if(isDoneState&&!isErrorState)100 else n.optInt("overallPct",((positions.getOrNull(0)?.value?:0f)*100f).toInt()).coerceIn(0,100)
        val overallFraction by androidx.compose.animation.core.animateFloatAsState(
            targetValue=if(isDoneState&&!isErrorState)1f else (displayPct/100f).coerceIn(0f,1f),
            animationSpec=tween(if(animate)180 else 0,easing=LinearEasing),
            label="consoleOverallFraction"
        )
        val phaseIndeterminate=!isDoneState && phaseRow.optBoolean("indeterminate")
        val phaseFraction=(if(isDoneState&&!isErrorState)1f else (positions.getOrNull(1)?.value?:0f)).coerceIn(0f,1f)
        val phasePctBadge=when{
            isDoneState&&!isErrorState->"100%"
            pctText.isNotEmpty()->pctText
            phaseIndeterminate->NativeLanguage.text(context,"進行中")
            else->""
        }
        val cleanStepText=run{
            val stripped=if(pctText.isNotEmpty()&&stepTextRaw.contains(pctText)) stepTextRaw.replace("約$pctText","").replace("约$pctText","").replace(pctText,"").trim().trimEnd('·','・',' ') else stepTextRaw
            when(stripped){
                "封裝","封装","封存"->NativeLanguage.text(context,"即時封裝")
                "解壓","解压"->NativeLanguage.text(context,"即時解壓")
                "壓縮","压缩"->NativeLanguage.text(context,"即時壓縮")
                "傳輸","传输"->NativeLanguage.text(context,"即時傳輸")
                ""->if(pctText.isNotEmpty())NativeLanguage.text(context,"即時進度") else stepTextRaw
                else->stripped
            }
        }
        val displayApp=when{
            outcomeTitleStr.isNotEmpty()->outcomeTitleStr
            rawAppName.isNotEmpty()->rawAppName
            jobTitle.isNotEmpty()->jobTitle
            else->cleanPhase
        }
        val displayStep=when{
            outcomeDetailStr.isNotEmpty()->outcomeDetailStr.lines().firstOrNull().orEmpty()
            countText.isNotEmpty()&&!cleanStepText.contains(countText)->"$cleanStepText · $countText"
            else->cleanStepText
        }
        val appBitmap by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null,if(workers.isEmpty())pkgName else "",if(workers.isEmpty())iconB64 else "",itemKind,workers.isEmpty()) {
            if(workers.isNotEmpty()){value=null;return@produceState}
            value=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if(itemKind=="restore_app"&&iconB64.isNotEmpty()){
                    try{
                        val raw=android.util.Base64.decode(iconB64,android.util.Base64.DEFAULT)
                        val opts=android.graphics.BitmapFactory.Options().apply{inJustDecodeBounds=true}
                        android.graphics.BitmapFactory.decodeByteArray(raw,0,raw.size,opts)
                        if(opts.outWidth in 1..512&&opts.outHeight in 1..512){
                            android.graphics.BitmapFactory.decodeByteArray(raw,0,raw.size)?.asImageBitmap()?.let{return@withContext it}
                        }
                    }catch(_:Exception){}
                }
                if(pkgName.isNotEmpty()&&itemKind in setOf("app","restore_app")){
                    try{
                        val d=context.packageManager.getApplicationIcon(pkgName)
                        val sz=96
                        val bmp=android.graphics.Bitmap.createBitmap(sz,sz,android.graphics.Bitmap.Config.ARGB_8888)
                        val c=android.graphics.Canvas(bmp)
                        d.setBounds(0,0,sz,sz);d.draw(c)
                        bmp.asImageBitmap()
                    }catch(_:Exception){null}
                }else null
            }
        }
        val barGradient=remember(isErrorState) {
            if(isErrorState) Brush.horizontalGradient(listOf(Color(0xFFF59E0B),Color(0xFFFB7185)))
            else Brush.horizontalGradient(listOf(Color(0xFFF59E0B),Color(0xFF34D399),Color(0xFF38BDF8)))
        }
        val workerSpeedTotal=if(workers.isNotEmpty())workers.sumOf{it.optLong("bytesPerSec",0L).coerceAtLeast(0L)} else 0L
        val effectiveSpeedVal=speedVal.ifEmpty{if(workerSpeedTotal>0L)"${formatBytesShort(workerSpeedTotal)}/s" else ""}
        val showMetrics=hasTransferMetrics||effectiveSpeedVal.isNotEmpty()||sizeVal.isNotEmpty()||(workers.isNotEmpty()&&etaVal!="—")

        NativeComponentCard(s.uiStyle,s.card,surface.text,backdrop=s.backdrop,miuixRadius=22.dp) {
            Column(Modifier.fillMaxWidth().background(wash).padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                // Row 1: Mode pill + clearly labeled overall progress
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        Row(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(phaseColor.copy(alpha=if(dark).18f else .12f))
                                .padding(horizontal=10.dp,vertical=4.dp),
                            verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(6.dp)
                        ){
                            Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(phaseColor))
                            BasicText(stageBadge,style=surface.text(11,true).copy(color=phaseColor),maxLines=1)
                        }
                        if(workers.isNotEmpty()){
                            Box(Modifier.clip(RoundedCornerShape(999.dp)).background(tileBg).padding(horizontal=8.dp,vertical=4.dp)){
                                BasicText("${NativeLanguage.text(context,"並發")} ×${workers.size}",style=surface.text(10,true).copy(color=surface.muted,fontFeatureSettings="tnum"),maxLines=1)
                            }
                        }
                    }
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                        BasicText(NativeLanguage.text(context,"整體進度"),style=surface.text(11).copy(color=surface.muted),maxLines=1)
                        BasicText("$displayPct%",style=surface.text(15,true).copy(fontFeatureSettings="tnum"),maxLines=1)
                    }
                }
                // Overall job progress bar (thin 4dp bar)
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)).background(surface.text.copy(alpha=.10f))){
                    if(overallFraction>0f){
                        Box(Modifier.fillMaxWidth(overallFraction.coerceAtLeast(.03f)).fillMaxHeight().clip(RoundedCornerShape(999.dp)).background(phaseColor))
                    }
                }
                if(workers.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)){
                        for(worker in workers) key(worker.optString("op"),worker.optInt("index"),worker.optString("pkg")) {
                            NativeWorkerProgress(worker,surface,phaseColor,tileBg,animate)
                        }
                    }
                } else {
                    // Row 2: Real App Icon + App Name & live step + right-aligned current tar/phase percentage
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        val bitmap = appBitmap
                        if(bitmap!=null){
                            androidx.compose.foundation.Image(
                                bitmap=bitmap,
                                contentDescription=displayApp,
                                modifier=Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                            )
                        }else{
                            val badgeGrad=when{
                                isErrorState->Brush.linearGradient(listOf(Color(0xFFF59E0B),Color(0xFFFB7185)))
                                isDoneState->Brush.linearGradient(listOf(Color(0xFF22C55E),Color(0xFF10B981)))
                                else->Brush.linearGradient(listOf(Color(0xFF38BDF8),Color(0xFF6366F1)))
                            }
                            val glyph=when{
                                isErrorState->"!"
                                isDoneState->"✓"
                                else->displayApp.firstOrNull()?.uppercaseChar()?.toString()?:"S"
                            }
                            Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(badgeGrad),contentAlignment=Alignment.Center){
                                BasicText(glyph,style=surface.text(14,true).copy(color=Color.White),maxLines=1)
                            }
                        }
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            BasicText(displayApp,style=surface.text(14,true),maxLines=1,overflow=TextOverflow.Ellipsis)
                            if(displayStep.isNotEmpty()){
                                BasicText(displayStep,style=surface.text(12).copy(color=surface.muted),maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                        if(phasePctBadge.isNotEmpty()){
                            BasicText(phasePctBadge,style=surface.text(13,true).copy(color=phaseColor,fontFeatureSettings="tnum"),maxLines=1)
                        }
                    }
                    // Row 3: Live current tar/phase 3-stop gradient progress bar (or waiting bar when indeterminate)
                    if(phaseIndeterminate){
                        NativeMiuixWaitingBar(cleanPhase,animate,phaseColor,surface.text.copy(alpha=.12f))
                    }else{
                        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)).background(surface.text.copy(alpha=.10f))){
                            if(phaseFraction>0f){
                                Box(Modifier.fillMaxWidth(phaseFraction.coerceAtLeast(.04f)).fillMaxHeight().clip(RoundedCornerShape(999.dp)).background(barGradient))
                            }
                        }
                    }
                }
                // Row 4: 3-column stat cells (Speed | Processed | ETA)
                if(showMetrics){
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(7.dp)){
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(tileBg).padding(horizontal=9.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            BasicText(NativeLanguage.text(context,if(workers.isNotEmpty())"總速率" else "即時速率"),style=surface.text(10).copy(color=surface.muted),maxLines=1)
                            BasicText(effectiveSpeedVal.ifEmpty{"—"},style=surface.text(12,true).copy(color=if(effectiveSpeedVal.isEmpty())surface.muted else greenC,fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(tileBg).padding(horizontal=9.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            BasicText(NativeLanguage.text(context,"已處理"),style=surface.text(10).copy(color=surface.muted),maxLines=1)
                            BasicText(sizeVal.ifEmpty{"—"},style=surface.text(12,true).copy(fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(tileBg).padding(horizontal=9.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            BasicText(NativeLanguage.text(context,"預估剩餘"),style=surface.text(10).copy(color=surface.muted),maxLines=1)
                            BasicText(etaVal,style=surface.text(12,true).copy(fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        return
    }
    NativeComponentCard(s.uiStyle,s.card,surface.text,backdrop=s.backdrop) {
        Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            for((index,r) in rows.withIndex())key(r.optString("key",index.toString())) {
                val position=positions[index]
                val waiting=r.optBoolean("indeterminate")
                if(r.getString("label").isNotEmpty())NativeProgressLabel(r.getString("label"),surface)
                if(r.optBoolean("visible")) {
                    if(waiting)NativeMiuixWaitingBar(r.getString("label"),animate,s.accent,surface.text.copy(alpha=.16f))
                    else NativeMiuixProgress(r.getString("label"),{position.value},s.accent,surface.text.copy(alpha=.16f))
                }

            }
        }
    }
}

@Composable private fun NativeWorkerProgress(worker:JSONObject,style:NativeDocumentStyle,accent:Color,tileBg:Color,animate:Boolean) {
    val context=androidx.compose.ui.platform.LocalContext.current
    val pkg=worker.optString("pkg")
    val name=worker.optString("app").ifBlank{pkg}
    val entry=worker.optString("entry").takeUnless{it.isBlank()||it=="-"}
    val phase=when {
        worker.optString("stage")=="start" -> "準備中"
        worker.optString("op")=="restore" -> "還原中"
        else -> "備份中"
    }
    val stage=NativeLanguage.text(context,phase)
    val bytes=worker.optLong("bytes",-1)
    val total=worker.optLong("totalBytes",-1)
    val speed=worker.optLong("bytesPerSec",-1)
    val fraction=if(bytes>=0 && total>0)(bytes.toDouble()/total).coerceIn(0.0,0.999) else null
    val animatedFraction by animateFloatAsState(
        targetValue=(fraction?.toFloat() ?: 0f),
        animationSpec=tween(if(animate)160 else 0,easing=LinearEasing),
        label="workerFraction"
    )
    val completed=worker.optInt("itemsDone",-1)
    val items=worker.optInt("itemsTotal",-1)
    val transferred=when {
        bytes<0 -> null
        total>0 -> "${formatBytesShort(bytes)} / ${formatBytesShort(total)}"
        else -> formatBytesShort(bytes)
    }
    val speedText=if(speed>0)"${formatBytesShort(speed)}/s" else null
    val detail=listOfNotNull(entry,stage,transferred).joinToString(" · ")
    val count=when {
        fraction!=null -> "${(fraction*100).toInt()}%"
        items>0 && completed in 0..items -> "$completed/$items"
        else -> ""
    }
    val iconBitmap by produceState<ImageBitmap?>(null,pkg) {
        value=if(pkg.isNotEmpty()) withContext(Dispatchers.IO) {
            try {
                val d=context.packageManager.getApplicationIcon(pkg)
                val sz=72
                val bmp=android.graphics.Bitmap.createBitmap(sz,sz,android.graphics.Bitmap.Config.ARGB_8888)
                val c=android.graphics.Canvas(bmp)
                d.setBounds(0,0,sz,sz);d.draw(c)
                bmp.asImageBitmap()
            } catch(_:Exception) { null }
        } else null
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tileBg).padding(horizontal=10.dp,vertical=8.dp),
        verticalArrangement=Arrangement.spacedBy(5.dp)
    ) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            val bmp=iconBitmap
            if(bmp!=null) {
                Image(bitmap=bmp,contentDescription=name,modifier=Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)))
            } else {
                val glyph=name.firstOrNull()?.uppercaseChar()?.toString() ?: "S"
                Box(Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)).background(accent.copy(alpha=.16f)),contentAlignment=Alignment.Center) {
                    BasicText(glyph,style=style.text(11,true).copy(color=accent),maxLines=1)
                }
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(1.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    BasicText(name,Modifier.weight(1f),style=style.text(13,true),maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(count.isNotEmpty())BasicText(count,style=style.text(12,true).copy(color=accent,fontFeatureSettings="tnum"))
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    BasicText(detail,Modifier.weight(1f),style=style.text(11).copy(color=style.muted),maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(speedText!=null)BasicText(speedText,style=style.text(10,true).copy(color=style.muted,fontFeatureSettings="tnum"),maxLines=1)
                }
            }
        }
        val label="$name · $detail"
        if(fraction==null) NativeMiuixWaitingBar(label,animate,accent,style.text.copy(alpha=.12f))
        else NativeMiuixProgress(label,{animatedFraction},accent,style.text.copy(alpha=.12f))
    }
}

private fun rowShape(n:JSONObject,s:NativeDocumentStyle,normal:Int)=if(n.optString("layout")=="setting")
    RoundedCornerShape(topStart=if(n.optBoolean("first"))normal.dp else 0.dp,topEnd=if(n.optBoolean("first"))normal.dp else 0.dp,bottomStart=if(n.optBoolean("last"))normal.dp else 0.dp,bottomEnd=if(n.optBoolean("last"))normal.dp else 0.dp)
    else RoundedCornerShape(normal.dp)

@Composable internal fun NativeMiuixSwitch(checked:Boolean,accent:Color,track:Color,enabled:Boolean=true,label:String="",unset:Boolean=false,unsetLabel:String="未設定",visualEnabled:Boolean=enabled,onChange:((Boolean)->Unit)?=null) {
        if(LocalNativeMaterial.current){
            MaterialSwitch(checked=checked,onCheckedChange=onChange,enabled=enabled,
                modifier=Modifier.semantics{contentDescription=label;if(unset)stateDescription=unsetLabel});return
        }
        top.yukonga.miuix.kmp.basic.Switch(checked=checked,onCheckedChange=onChange,enabled=enabled,modifier=Modifier.semantics{contentDescription=label;if(unset)stateDescription=unsetLabel},
            colors=top.yukonga.miuix.kmp.basic.SwitchColors(Color.White,Color.White,Color.White.copy(alpha=if(visualEnabled)1f else .4f),Color.White.copy(alpha=if(visualEnabled)1f else .4f),accent,track,if(visualEnabled)accent else accent.copy(alpha=.4f),if(visualEnabled)track else track.copy(alpha=.4f)))
}

@Composable private fun NativeCheck(n:JSONObject,s:NativeDocumentStyle) {
    val checked=n.optBoolean("checked");val mixed=n.optBoolean("indeterminate")
    if(LocalNativeMaterial.current){
        androidx.compose.material3.TriStateCheckbox(state=if(mixed)androidx.compose.ui.state.ToggleableState.Indeterminate else if(checked)androidx.compose.ui.state.ToggleableState.On else androidx.compose.ui.state.ToggleableState.Off,
            onClick=null,enabled=!n.optBoolean("disabled"),modifier=Modifier.clearAndSetSemantics{});return
    }

        top.yukonga.miuix.kmp.basic.Checkbox(
            state=if(mixed)androidx.compose.ui.state.ToggleableState.Indeterminate else if(checked)androidx.compose.ui.state.ToggleableState.On else androidx.compose.ui.state.ToggleableState.Off,
            onClick=null,enabled=!n.optBoolean("disabled"),modifier=Modifier.drawBehind { if(!checked&&!mixed)drawCircle(s.muted.copy(alpha=if(n.optBoolean("disabled")) .4f else 1f),radius=(size.minDimension/2-1.dp.toPx()).coerceAtLeast(0f),style=Stroke(2.dp.toPx())) }.clearAndSetSemantics{},
            colors=top.yukonga.miuix.kmp.basic.CheckboxColors(
                checkedForegroundColor=if(s.accent.luminance()>.45f)Color.Black else Color.White,
                uncheckedForegroundColor=s.muted,
                disabledCheckedForegroundColor=(if(s.accent.luminance()>.45f)Color.Black else Color.White).copy(alpha=.5f),
                disabledUncheckedForegroundColor=s.muted.copy(alpha=.4f),
                checkedBackgroundColor=s.accent,uncheckedBackgroundColor=Color.Transparent,
                disabledCheckedBackgroundColor=s.accent.copy(alpha=.4f),disabledUncheckedBackgroundColor=Color.Transparent))
}

internal object NativeIconCache {
    // Content keys prevent cross-user/package collisions and naturally invalidate changed icons.
    private val images=object:android.util.LruCache<String,ImageBitmap>(32*1024*1024){
        override fun sizeOf(key:String,value:ImageBitmap)=key.length*2+value.width*value.height*4
    }
    fun get(icon:String):ImageBitmap?=images.get(icon)
    fun decode(icon:String):ImageBitmap? {
        if(icon.isEmpty()||icon.length>131072)return null
        images.get(icon)?.let{return it}
        return try{
            val bytes=Base64.decode(icon,Base64.DEFAULT)
            val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            if(bounds.outWidth !in 1..256||bounds.outHeight !in 1..256)null
            else BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap()?.also{images.put(icon,it)}
        }catch(_:Exception){null}
    }
}

internal fun formatBytesShort(bytes:Long):String {
    val v=bytes.coerceAtLeast(0L).toDouble()
    return when {
        v>=1024.0*1024.0*1024.0 -> String.format(java.util.Locale.ROOT,"%.2f GB",v/(1024.0*1024.0*1024.0))
        v>=1024.0*1024.0 -> String.format(java.util.Locale.ROOT,"%.1f MB",v/(1024.0*1024.0))
        v>=1024.0 -> String.format(java.util.Locale.ROOT,"%.0f KB",v/1024.0)
        else -> "${bytes.coerceAtLeast(0L)} B"
    }
}

@Composable private fun NativeAppRow(n:JSONObject,s:NativeDocumentStyle,send:(String,String,String)->Long) {
    val allChildren=remember(n){n.getJSONArray("children").nodes()}
    val toggles=remember(allChildren){allChildren.filter{it.optString("kind")=="toggle"&&!it.optBoolean("inlineControl")}}
    val isSelected=toggles.any{it.optBoolean("checked")}
    val primaryToggle=toggles.lastOrNull()
    val removed=n.optBoolean("removed")
    val isDark=s.text.luminance()>.5f
    val rowTapModifier=if(!removed&&primaryToggle!=null&&!primaryToggle.optBoolean("disabled")){
        Modifier.clickable(role=Role.Checkbox){send("click",primaryToggle.getString("id"),"")}
    } else Modifier
    NativeComponentCard(s.uiStyle,s.card,s.text) { Row(Modifier.fillMaxWidth().background(if(isSelected&&!removed)s.accent.copy(alpha=if(isDark).10f else .07f) else Color.Transparent).then(rowTapModifier).heightIn(min=70.dp).padding(horizontal=14.dp,vertical=11.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        val icon=n.optString("icon")
        val cached=NativeIconCache.get(icon)
        val bitmap by key(icon){produceState<ImageBitmap?>(cached,icon) {
            if(value==null)value=withContext(Dispatchers.Default){NativeIconCache.decode(icon)}
        }}
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(if(bitmap==null)s.field else Color.Transparent),contentAlignment=Alignment.Center) {
            if(n.optString("iconKey").isNotEmpty())CompositionLocalProvider(LocalNativeSettingIcon provides n.getString("iconKey")){NativeSettingIcon(tint=if(removed)s.muted else s.accent)}
            else if(bitmap!=null)Image(bitmap!!,null,Modifier.fillMaxSize())
            else Canvas(Modifier.size(28.dp)){drawRoundRect(if(removed)s.muted else s.accent,Offset(size.width*.22f,size.height*.07f),Size(size.width*.56f,size.height*.86f),CornerRadius(2.dp.toPx()),style=Stroke(2.dp.toPx()));drawCircle(if(removed)s.muted else s.accent,1.5.dp.toPx(),Offset(size.width*.5f,size.height*.8f))}
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val badgeStr=n.optString("badge")
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                BasicText(n.getString("label"),Modifier.weight(1f,fill=false),style=s.text(16,true),maxLines=1,overflow=TextOverflow.Ellipsis)
                if(badgeStr.isNotEmpty()){
                    val badgeFg=if(removed)s.muted else if(badgeStr.contains("Xposed"))(if(isDark)Color(0xff60a5fa) else Color(0xff2563eb)) else s.accent
                    val badgeBg=if(removed)s.text.copy(alpha=.08f) else badgeFg.copy(alpha=.14f)
                    Box(Modifier.clip(RoundedCornerShape(999.dp)).background(badgeBg).padding(horizontal=6.dp,vertical=2.dp)){
                        BasicText(badgeStr,style=s.text(10,true).copy(color=badgeFg),maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
            val apkBytes=n.optLong("apkBytes",-1L)
            val dataBytes=n.optLong("dataBytes",-1L)
            val sizesPending=n.optBoolean("sizesPending")
            if(apkBytes>=0L||dataBytes>=0L||sizesPending){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    if(apkBytes<0L&&dataBytes<0L&&sizesPending){
                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(s.text.copy(alpha=.08f)).padding(horizontal=5.dp,vertical=2.dp)){
                            BasicText(NativeLanguage.text(androidx.compose.ui.platform.LocalContext.current,"計算中…"),style=s.text(10,true).copy(color=s.muted),maxLines=1,softWrap=false)
                        }
                    }
                    if(apkBytes>=0L){
                        val material=LocalNativeMaterial.current
                        val fg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer else if(isDark)Color(0xff60a5fa) else Color(0xff2563eb)
                        val bg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer else Color(0xff2563eb).copy(alpha=.14f)
                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal=5.dp,vertical=2.dp)){
                            BasicText("APK ${formatBytesShort(apkBytes)}",style=s.text(10,true).copy(color=fg,fontFeatureSettings="tnum"),maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                        }
                    }
                    if(dataBytes>=0L){
                        val material=LocalNativeMaterial.current
                        val fg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onTertiaryContainer else if(isDark)Color(0xff34d399) else Color(0xff059669)
                        val bg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.tertiaryContainer else Color(0xff10b981).copy(alpha=.14f)
                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal=5.dp,vertical=2.dp)){
                            BasicText("${NativeLanguage.text(androidx.compose.ui.platform.LocalContext.current,"資料")} ${formatBytesShort(dataBytes)}",style=s.text(10,true).copy(color=fg,fontFeatureSettings="tnum"),maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if(n.getString("detail").trim().isNotEmpty())BasicText(n.getString("detail").trim(),style=s.text(12).copy(color=s.muted,fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
            for(c in n.getJSONArray("children").nodes().filter{it.optString("kind")!="toggle"||it.optBoolean("inlineControl")})key(c.getString("id")) {
                NativeNode(c,s.copy(compact=true),send)
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            for(c in n.getJSONArray("children").nodes().filter{it.optString("kind")=="toggle"&&!it.optBoolean("inlineControl")})key(c.getString("id")) {
                Column(Modifier.widthIn(min=44.dp).heightIn(min=50.dp).toggleable(c.optBoolean("checked"),enabled=!c.optBoolean("disabled"),role=Role.Checkbox,onValueChange={send("click",c.getString("id"),"")}).semantics{contentDescription=c.getString("label")},horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(4.dp,Alignment.CenterVertically)) {
                    NativeCheck(c,s)
                    BasicText(c.optString("caption").ifEmpty{c.getString("label").substringBefore('：')},Modifier.clearAndSetSemantics{},style=s.text(11).copy(color=if(c.optBoolean("checked"))s.accent else s.muted))
                }
            }
        }
    }
}
}

@Composable private fun NativeGroup(n:JSONObject,s:NativeDocumentStyle,send:(String,String,String)->Long) {
    CompositionLocalProvider(LocalNativeSettingIcon provides n.optString("iconKey",LocalNativeSettingIcon.current)) {
        NativeGroupContent(n,s,send)
    }
}
@Composable private fun NativeGroupContent(n:JSONObject,s:NativeDocumentStyle,send:(String,String,String)->Long) {
    val children=remember(n){n.getJSONArray("children").nodes()}
    when(n.optString("layout")) {
        "edit-row" -> Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for(c in children)key(c.getString("id")){Box(if(c.optString("kind")=="input")Modifier.weight(1f) else Modifier.width(48.dp)){NativeNode(c,s.copy(compact=true),send)}}
        }
        "settings-section" -> {
            val content:@Composable ColumnScope.()->Unit={children.forEach { c->key(c.getString("id")){NativeNode(c,s.copy(grouped=true),send)}}}
            if(LocalNativeMaterial.current)Column(verticalArrangement=Arrangement.spacedBy(2.dp)){
                children.forEachIndexed { index,child -> key(child.getString("id")){
                    NativeSettingSegment(index,children.size){NativeNode(child,s.copy(grouped=true),send)}
                }}
            }else NativeComponentCard(s.uiStyle,s.card,s.text,content=content)
        }
        "setting" -> {
            val single=children.singleOrNull()
            if(single!=null&&(single.optString("kind")=="select"||single.optBoolean("navigation"))){
                val dropdown=single.optString("kind")=="select"
                var open by remember(single.getString("id")){mutableStateOf(false)}
                val options=remember(single){single.optJSONArray("options")?.nodes().orEmpty()}
                val value=if(dropdown)options.find{it.getString("value")==single.optString("value")}?.getString("label")?:single.optString("value") else ""
                val spacious=n.optBoolean("spacious")
                Box(Modifier.fillMaxWidth().padding(horizontal=if(LocalNativeMaterial.current)0.dp else 16.dp,vertical=0.dp)){
                    if(dropdown&&!LocalNativeMaterial.current) NativeMiuixDropdownPreference(n.getString("label"),n.getString("detail").trim(),options,single.getString("value"),!single.optBoolean("disabled")){value->send("value",single.getString("id"),value)}
                    else {
                    NativePreferenceRow(n.getString("label"),value,n.getString("detail").trim(),dropdown,s.text,s.text(17),!single.optBoolean("disabled"),spacious=spacious,popupContent={
                        if(dropdown)NativeSelectionPopup(open,s.uiStyle,options,single.getString("value"),s.text,s.card,s.accent,{open=false}){value->send("value",single.getString("id"),value);open=false}
                    }){
                        if(dropdown)open=true else send("click",single.getString("id"),"")
                    }
                    }
                }
                return
            }
            if(single?.optString("layout")=="toggle"){
                val toggle=single.getJSONArray("children").nodes().singleOrNull()
                if(toggle!=null&&toggle.optString("kind")=="toggle"&&!toggle.optBoolean("indeterminate")){
                    Box(Modifier.padding(horizontal=if(LocalNativeMaterial.current)0.dp else 16.dp,vertical=0.dp)){
                        NativeSwitchPreference(n.getString("label"),n.getString("detail").trim(),toggle.optBoolean("checked"),s.text,s.accent,s.text(17),!toggle.optBoolean("disabled")){value->if(value!=toggle.optBoolean("checked"))send("click",toggle.getString("id"),"")}
                    }
                    return
                }
            }
            if(single?.optString("kind")=="range"){
                val slider=remember(n){JSONObject(single.toString()).put("description",n.optString("detail").trim())}
                Box(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=12.dp)){NativeNode(slider,s,send)}
                return
            }
            val wide=children.filter{it.optString("kind") in setOf("input","range")}
            val right=children.filter{it.optString("kind") !in setOf("input","range")}
            val stacked=right.size>1
            val toggleOnly=right.size==1&&right[0].optString("layout")=="toggle"
            val rowSurface=nativeSurface(s.card,rowShape(n,s,18))
            Column(Modifier.fillMaxWidth().then(if(s.grouped)Modifier else rowSurface.modifier.background(rowSurface.color,rowShape(n,s,18))).padding(start=16.dp,end=16.dp,top=10.dp,bottom=10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(LocalNativeMaterial.current)16.dp else 8.dp)) {
                    NativeSettingIcon(tint=s.text)
                    Column(Modifier.weight(if(toggleOnly)1f else .65f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                        if(single?.optString("kind")!="range")BasicText(n.getString("label"),style=s.text(17,true))
                        if(n.getString("detail").trim().isNotBlank())BasicText(n.getString("detail").trim(),style=s.text(14).copy(color=s.muted))
                    }
                    if(right.isNotEmpty()&&!stacked)Column(if(toggleOnly)Modifier.wrapContentWidth(Alignment.End) else Modifier.weight(.35f),horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(6.dp)){for(c in right)key(c.getString("id")){NativeNode(c,s.copy(compact=true),send)}}
                }
                if(stacked)Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)){
                    for(c in right)key(c.getString("id")){NativeNode(c,s.copy(compact=true),send)}
                }
                for(c in wide)key(c.getString("id")){NativeNode(c,s,send)}
            }
        }
        "toggle" -> FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            for(c in children) {
                if(c.getString("kind")=="toggle")Row(Modifier.heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {if(c.optBoolean("indeterminate"))BasicText(s.unset,style=s.text(11).copy(color=s.muted));NativeMiuixSwitch(c.optBoolean("checked"),s.accent,s.line,!c.optBoolean("disabled"),label=c.getString("label"),unset=c.optBoolean("indeterminate"),unsetLabel=s.unset){value->if(value!=c.optBoolean("checked"))send("click",c.getString("id"),"")}}
                else Box(Modifier.widthIn(max=64.dp)){NativeNode(c,s.copy(compact=true),send)}
            }
        }
        "log-actions" -> BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns=if(maxWidth<240.dp)1 else if(maxWidth>=600.dp)4 else 2
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                for(row in children.chunked(columns))Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    for(c in row)key(c.getString("id")){Box(Modifier.weight(1f)){NativeNode(c,s.copy(compact=true),send,Modifier.fillMaxHeight())}}
                    repeat(columns-row.size){Spacer(Modifier.weight(1f))}
                }
            }
        }
        "toolbar" -> Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val selectors=children.filter{it.optString("kind")=="select"||it.optBoolean("dropdown")}
            val actions=children.filterNot{it.optString("kind")=="select"||it.optBoolean("dropdown")}
            val material=LocalNativeMaterial.current
            for(c in selectors)key(c.getString("id")){
                val opts=c.optJSONArray("options")?.nodes().orEmpty()
                if(c.optString("kind")=="select" && opts.size in 2..3){
                    val current=c.optString("value")
                    val trackBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh else s.field
                    val activeBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else s.card
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(trackBg).padding(3.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                        for(opt in opts){
                            val v=opt.getString("value")
                            val active=v==current
                            Box(Modifier.weight(1f).clip(RoundedCornerShape(9.dp))
                                .background(if(active)activeBg else Color.Transparent)
                                .clickable(role=Role.Tab){if(!active)send("value",c.getString("id"),v)}
                                .padding(vertical=7.dp,horizontal=4.dp),contentAlignment=Alignment.Center){
                                BasicText(opt.getString("label"),style=s.text(12,active).copy(color=if(active)s.text else s.muted,fontFeatureSettings="tnum"),maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                } else NativeNode(c,s.copy(compact=true),send)
            }
            if(actions.isNotEmpty()){
                val divColor=s.text.copy(alpha=.08f)
                val actFg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primary else s.accent
                Box(Modifier.fillMaxWidth().height(1.dp).background(divColor))
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),verticalAlignment=Alignment.CenterVertically) {
                    actions.forEachIndexed { idx, c ->
                        if(idx>0)Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical=4.dp).background(divColor))
                        val enabled=!c.optBoolean("disabled")
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                            .clickable(enabled=enabled,role=Role.Button){send("click",c.getString("id"),"")}
                            .padding(vertical=6.dp),contentAlignment=Alignment.Center){
                            BasicText(c.getString("label"),style=s.text(13,true).copy(color=actFg.copy(alpha=if(enabled)1f else .4f)),maxLines=1)
                        }
                    }
                }
            }
        }
        "row" -> {
            val actionsOnly=children.all{it.optString("kind") in setOf("button","link")}
            if(!actionsOnly||!s.inDialog)Row(Modifier.fillMaxWidth().then(if(actionsOnly)Modifier.height(IntrinsicSize.Min)else Modifier),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for(c in children)key(c.getString("id")){Box(Modifier.weight(1f)){NativeNode(c,s.copy(compact=true),send,if(actionsOnly)Modifier.fillMaxHeight()else Modifier)}}
            } else BoxWithConstraints(Modifier.fillMaxWidth()) {
            val measurer=rememberTextMeasurer()
            val density=LocalDensity.current
            val actionText=if(LocalNativeMaterial.current)materialScaled(androidx.compose.material3.MaterialTheme.typography.labelLarge) else s.text(17)
            val available=maxWidth-6.dp*(children.size-1).coerceAtLeast(0)
            val widths=children.map { node ->
                val labelWidth=with(density){measurer.measure(node.getString("label"),actionText,softWrap=false).size.width.toDp()}
                labelWidth+48.dp
            }
            val needed=widths.fold(0.dp){sum,width->sum+width}
            val stack=children.size>1&&needed>available
            val equalWidths=widths.all{it<=available/children.size.coerceAtLeast(1)}
            if(stack)Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                for(c in children)key(c.getString("id")){NativeNode(c,s.copy(compact=true),send)}
            } else Row(Modifier.fillMaxWidth().then(if(actionsOnly)Modifier.height(IntrinsicSize.Min)else Modifier),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for((index,c) in children.withIndex())key(c.getString("id")){Box(Modifier.weight(if(equalWidths)1f else widths[index]/needed)){NativeNode(c,s.copy(compact=true),send,if(actionsOnly)Modifier.fillMaxHeight()else Modifier)}}
            }
            }
        }
        "log-content" -> NativeComponentCard(s.uiStyle,s.card,s.text,backdrop=s.backdrop) {
            val childStyle = s.copy(grouped = true)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (c in children) key(c.getString("id")) {
                        if (c.getString("kind") == "log") {
                            NativeSelectableLogText(
                                c.getString("label"),
                                style = childStyle.text(14).copy(
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                )
                            )
                        } else {
                            NativeNode(c, childStyle, send)
                        }
                    }
                }
            }
        }
        "controls" -> NativeComponentCard(s.uiStyle,s.card,s.text,backdrop=s.backdrop) {
            val searchNode=children.firstOrNull{it.optString("kind")=="input"}
            val countNode=children.lastOrNull{it.optString("kind")=="text"&&it.optBoolean("muted")}
            val rest=children.filter{it!==searchNode&&it!==countNode}
            val material=LocalNativeMaterial.current
            val isDark=s.text.luminance()>.5f
            val badgeBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer else Color(0xff2563eb).copy(alpha=.16f)
            val badgeFg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer else if(isDark)Color(0xff60a5fa) else Color(0xff2563eb)
            Column(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                val innerStyle=s.copy(compact=true,grouped=true)
                if(searchNode!=null){
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Box(Modifier.weight(1f)){NativeNode(searchNode,innerStyle,send)}
                        if(countNode!=null){
                            Box(Modifier.clip(RoundedCornerShape(999.dp)).background(badgeBg).padding(horizontal=10.dp,vertical=6.dp)){
                                BasicText(countNode.getString("label"),style=s.text(12,true).copy(color=badgeFg,fontFeatureSettings="tnum"),maxLines=1)
                            }
                        }
                    }
                } else if(countNode!=null){
                    NativeNode(countNode,innerStyle,send)
                }
                for(c in rest)key(c.getString("id")){NativeNode(c,innerStyle,send)}
            }
        }
        "card" -> NativeComponentCard(s.uiStyle,s.card,s.text,backdrop=s.backdrop) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                for(c in children)key(c.getString("id")){NativeNode(c,s.copy(grouped=true),send)}
            }
        }
        "quick-chips" -> {
            val chipStyle=s.surfaceStyle()
            val chipButtons=children.filter{it.optString("kind")=="button"}
            val countNode=children.firstOrNull{it.optString("kind")=="text"}
            val textShadow=if(s.text.luminance()>.5f)androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha=.7f),blurRadius=4f) else null
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                Row(Modifier.weight(1f).horizontalScroll(androidx.compose.foundation.rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
                    for(btn in chipButtons)key(btn.getString("id")){
                        val active=btn.optBoolean("selected")
                        val chipBg=if(active)s.accent.copy(alpha=.18f) else s.card
                        val chipFg=if(active)s.accent else chipStyle.text.copy(alpha=.82f)
                        Box(
                            Modifier.clip(RoundedCornerShape(999.dp))
                                .background(chipBg)
                                .then(if(active)Modifier.border(1.dp,s.accent.copy(alpha=.4f),RoundedCornerShape(999.dp)) else Modifier)
                                .clickable(role=Role.Button){send("click",btn.getString("id"),"")}
                                .padding(horizontal=12.dp,vertical=6.dp),
                            contentAlignment=Alignment.Center
                        ){
                            BasicText(btn.getString("label"),style=chipStyle.text(12,active).copy(color=chipFg),maxLines=1)
                        }
                    }
                }
                if(countNode!=null){
                    BasicText(countNode.getString("label"),style=s.text(12,true).copy(color=s.text,shadow=textShadow,fontFeatureSettings="tnum"),maxLines=1)
                }
            }
        }
        else -> Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)){for(c in children)key(c.getString("id")){NativeNode(c,s,send)}}
    }
}

/** Miuix HSV controls; only confirmed ANSI colors enter the settings draft. */
@Composable private fun NativeTerminalPalette(n:JSONObject,s:NativeDocumentStyle,enabled:Boolean,onSelect:(Int)->Unit) {
    var expanded by remember(n.getString("id")){mutableStateOf(false)}
    val current=n.getString("value").toIntOrNull()?.takeIf{it in 0..255}
    var hue by remember(n.getString("id")){mutableFloatStateOf(0f)}
    var saturation by remember(n.getString("id")){mutableFloatStateOf(0f)}
    var brightness by remember(n.getString("id")){mutableFloatStateOf(1f)}
    val context=androidx.compose.ui.platform.LocalContext.current
    fun label(text:String)=NativeLanguage.text(context,text)
    fun nearest():Int {
        val rgb=android.graphics.Color.HSVToColor(floatArrayOf(hue,saturation,brightness))
        val r=android.graphics.Color.red(rgb);val g=android.graphics.Color.green(rgb);val b=android.graphics.Color.blue(rgb)
        return (0..255).minBy { index ->
            val c=terminalAnsiColor(index).toInt()
            val dr=r-android.graphics.Color.red(c);val dg=g-android.graphics.Color.green(c);val db=b-android.graphics.Color.blue(c)
            dr*dr+dg*dg+db*db
        }
    }
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(current?.let{Color(terminalAnsiColor(it))}?:s.field).border(1.dp,s.muted,RoundedCornerShape(8.dp)))
        NativeDialogButton(if(current==null)label("選擇顏色") else "ANSI $current",s.uiStyle,s.text,s.field,s.text(17),enabled,Modifier.weight(1f),dropdown=true){
            val hsv=FloatArray(3)
            android.graphics.Color.colorToHSV((current?.let{terminalAnsiColor(it)}?:0xffffffffL).toInt(),hsv)
            hue=hsv[0];saturation=hsv[1];brightness=hsv[2];expanded=true
        }
    }
    NativeComponentDialog(expanded,s.uiStyle,s.card,s.text,onDismissRequest={expanded=false},onDismissFinished={}) {
        val preview=nearest()
        val maxHeight=(LocalConfiguration.current.screenHeightDp.dp-64.dp).coerceAtLeast(200.dp)
        Column(Modifier.fillMaxWidth().heightIn(max=maxHeight).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            BasicText(label("選擇顏色"),style=s.text(20).copy(fontWeight=FontWeight.Medium))
            Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                BasicText(label("色相"),style=s.text(16))
                if(LocalNativeMaterial.current)androidx.compose.material3.Slider(value=hue,onValueChange={hue=it},valueRange=0f..360f) else top.yukonga.miuix.kmp.basic.HsvHueSlider(currentHue=hue,onHueChanged={hue=it*360f})
                BasicText(label("飽和度"),style=s.text(16))
                if(LocalNativeMaterial.current)androidx.compose.material3.Slider(value=saturation,onValueChange={saturation=it}) else top.yukonga.miuix.kmp.basic.HsvSaturationSlider(currentHue=hue,currentSaturation=saturation,onSaturationChanged={saturation=it})
                BasicText(label("明暗"),style=s.text(16))
                if(LocalNativeMaterial.current)androidx.compose.material3.Slider(value=brightness,onValueChange={brightness=it}) else top.yukonga.miuix.kmp.basic.HsvValueSlider(currentHue=hue,currentSaturation=saturation,currentValue=brightness,onValueChanged={brightness=it})
                BasicText(label("執行日誌文字預覽")+" · ANSI $preview",Modifier.fillMaxWidth().background(s.field,RoundedCornerShape(8.dp)).padding(12.dp),style=s.text(17).copy(color=Color(terminalAnsiColor(preview))))
                BasicText(label("預覽為最接近的 ANSI 256 色"),style=s.text(14).copy(color=s.muted))
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                NativeDialogButton(label("取消"),s.uiStyle,s.text,s.field,s.text(17),modifier=Modifier.weight(1f)){expanded=false}
                NativeDialogButton(label("確定"),s.uiStyle,s.text,s.field,s.text(17),enabled,Modifier.weight(1f)){onSelect(preview);expanded=false}
            }
        }
    }
}
