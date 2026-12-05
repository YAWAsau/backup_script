@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package io.github.yawasau.speedbackup.webview

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.layout.onSizeChanged
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.springAnimateToPage
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.components.GlassMaterial
import com.kyant.backdrop.catalog.components.LiquidButton
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.kyant.backdrop.catalog.components.LiquidBottomTabs
import com.kyant.backdrop.catalog.components.LiquidBottomTabsHeight
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.extended.GridView
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.icon.extended.Close2

internal data class NativeUiStyle(val titleSize:Int,val titleWeight:FontWeight,val buttonRadius:Int)
internal val nativeListSideMargin=12.dp
internal fun nativeHeaderInset(material:Boolean)=if(material)16.dp else top.yukonga.miuix.kmp.basic.TopAppBarDefaults.TitlePadding-nativeListSideMargin
internal fun nativeUiStyle()=NativeUiStyle(32,FontWeight.Normal,24)

private val nativePageRevision=java.util.concurrent.atomic.AtomicLong()
private fun JSONArray.objects()=(0 until length()).map { getJSONObject(it) }

/** Bounds are checked before accepting an authenticated document's semantic menu. */
internal fun validateNativeMenu(menu:JSONObject?) {
    if(menu==null)return
    fun text(o:JSONObject,k:String)=require(o.getString(k).length<=8192)
    for(k in listOf("title","eyebrow","subtitle","status","cancel"))text(menu,k)
    menu.optJSONObject("addressChangeNotice")?.let{n->text(n,"id");text(n,"protocol");text(n,"oldIp");text(n,"newIp")}
    menu.optJSONObject("connection")?.takeIf{it.length()>0}?.let{c->
        text(c,"label");require(c.getString("id").matches(Regex("control-[0-9]{1,12}")))
        require(c.getString("state") in setOf("local","ready","checking","offline","discovering","setup"))
        c.optJSONArray("daemons")?.let{rows->require(rows.length()<=2);for(r in rows.objects()){text(r,"label");require(r.getString("state") in setOf("idle","ready","checking","offline"))}}
        c.optJSONArray("rows")?.let{rows->require(rows.length()<=6);for(r in rows.objects()){text(r,"label");text(r,"caption")}}
    }
    for(k in listOf("info","choices","appearance"))require(menu.getJSONArray(k).length()<=(if(k=="choices")1000 else 256))
    for(g in menu.getJSONArray("info").objects()) {
        text(g,"title");require(g.getJSONArray("rows").length()<=256)
        for(r in g.getJSONArray("rows").objects()){text(r,"label");text(r,"value")}
    }
    for(k in listOf("choices","appearance"))require(menu.getJSONArray(k).objects().filter{it.has("id")}.map{it.getString("id")}.let{it.size==it.distinct().size})
    for(k in listOf("choices","appearance"))for(r in menu.getJSONArray(k).objects()) {
        text(r,"label")
        require(r.getString("kind") in if(k=="choices")setOf("button","heading") else setOf("note","select","checkbox","range","button"))
        if(k=="choices"||r.optString("kind")!="note")require(r.getString("id").matches(Regex("control-[0-9]{1,12}")))
        if(r.optString("kind")=="range") {
            require(r.getString("key") in setOf("glass-blur-strength","glass-light","glass-transparency","glass-refraction","monitor-transparency"))
            require(r.getString("value").toInt() in 0..100)
        }
        if(r.optString("kind")=="select") {
            text(r,"value");require(r.getJSONArray("options").length()<=256)
            val options=r.getJSONArray("options").objects();require(options.map{it.getString("value")}.distinct().size==options.size)
            for(o in options){text(o,"value");text(o,"label")}
        }
    }
}

/** One native motion owner for complete pages: no DOM rectangles or frame messages. */
@Composable internal fun NativeMainMenu(menu:JSONObject,data:JSONObject,backdrop:Backdrop,dispatch:NativeChrome.Action,onMotion:(Boolean)->Unit) {
    val apkRelease = rememberApkRelease()
    var showApkUpdateDialog by remember(apkRelease?.build) { mutableStateOf(false) }
    val epoch=data.getString("epoch")
    val themePage=menu.optBoolean("themePage")
    val selectedPage=data.optInt("selected").coerceIn(0,2)
    // NativeMenuPage restores and persists panel with its group. A second,
    // settled-only viewport cache can still contain Home when a category is
    // opened mid-animation; restoring it would dispatch Home over the new page.
    val pager=rememberPagerState(initialPage=selectedPage,pageCount={3})
    val scope=rememberCoroutineScope()
    val material=LocalNativeMaterial.current
    val materialPageSpec=androidx.compose.material3.MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val pageSpec=if(material)materialPageSpec else PagerNavigationSpringSpec
    val reduceMotion by rememberUpdatedState(data.optBoolean("reducedMotion"))
    var pageAnimations by remember { mutableIntStateOf(0) }
    suspend fun animatePage(index:Int){
        // Programmatic tab motion must not consume the first child DOWN merely
        // to stop its spring. Keep child clicks live while the transition finishes.
        // A count also covers cancellation when a newer tab replaces this motion.
        pageAnimations++
        try {
            if(reduceMotion)pager.scrollToPage(index)
            else if(material)pager.animateScrollToPage(index,animationSpec=materialPageSpec)
            else pager.springAnimateToPage(index)
        } finally { pageAnimations-- }
    }

    val latestData by rememberUpdatedState(data)
    val latestSelected by rememberUpdatedState(selectedPage)
    var lastDispatchedPage by remember { mutableIntStateOf(selectedPage) }
    var predictingBack by remember { mutableStateOf(false) }
    var backGestureGeneration by remember { mutableIntStateOf(0) }
    val activeNavigation by rememberUpdatedState(LocalNativeNavigationActive.current)
    val backPanel=data.optInt("backPanel",-1)
    // Tab Back belongs to this pager, not the outer document history.
    NativePredictiveBackHandler(enabled=LocalNativeNavigationActive.current&&backPanel in 0..2) { events ->
        val startPosition=pager.currentPage+pager.currentPageOffsetFraction
        val startSelected=latestSelected
        val target=latestData.optInt("backPanel",-1)
        if(target !in 0..2)return@NativePredictiveBackHandler
        val gestureGeneration=++backGestureGeneration
        predictingBack=true
        var committed=false
        try {
            pager.scroll(androidx.compose.foundation.MutatePriority.PreventUserInput) {
                events.collect { event ->
                    val progress=if(latestData.optBoolean("reducedMotion"))0f else event.progress.coerceIn(0f,1f)
                    val desired=startPosition+(target-startPosition)*progress
                    val current=pager.currentPage+pager.currentPageOffsetFraction
                    scrollBy((desired-current)*(pager.layoutInfo.pageSize+pager.layoutInfo.pageSpacing))
                }
            }
            if(!activeNavigation)return@NativePredictiveBackHandler
            if(latestData.optInt("backPanel",-1)!=target||latestSelected!=startSelected){
                lastDispatchedPage=latestSelected
                animatePage(latestSelected)
                return@NativePredictiveBackHandler
            }
            committed=true
            lastDispatchedPage=target
            dispatch.invoke("back",epoch)
            animatePage(target)
        } catch(cancelled:kotlinx.coroutines.CancellationException) {
            // A newer tab can cancel the finishing animation after Back committed.
            // Only a cancelled gesture should restore the original page.
            if(!committed&&activeNavigation&&gestureGeneration==backGestureGeneration)kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){animatePage(latestSelected)}
            throw cancelled
        } finally {
            // A cancelled gesture may finish after the next gesture has already started.
            if(gestureGeneration==backGestureGeneration)predictingBack=false
        }
    }
    val uiStyle=nativeUiStyle()
    val text=Color(data.optLong("foreground",0xffeeeeeeL).toInt())
    val controlInk=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
    val secondaryInk=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt())
    val tint=Color(data.optLong("accent",0xff96bdffL).toInt())
    val background=Color(data.optLong("background",0xff151c30L).toInt())
    val glassControls=GlassMaterial.LocalControls.current
    val scale=data.optDouble("scale",1.0).coerceIn(.7,1.5).toFloat()
    val actionRoute=data.optString("sectionRoute")
    val lists=List(3){rememberResumeList(data.optString("resumeSession"),(if(themePage)"theme-menu:$it" else if(it==1)"main-menu:1:$actionRoute" else "main-menu:$it")+if(material&&it==2)":material-rows" else "")}
    val pageOverscroll=List(3){androidx.compose.foundation.rememberOverscrollEffect()}
    val moving=pager.isScrollInProgress||lists.any{it.isScrollInProgress}
    LaunchedEffect(moving){onMotion(moving)}
    DisposableEffect(Unit){onDispose{onMotion(false)}}
    var pendingRevision by remember { mutableLongStateOf(0) }
    var choosing by remember { mutableStateOf<String?>(null) }
    fun send(kind:String,id:String="",value:String=""):Boolean {
        // Miuix starts its scroll mutation on pointer DOWN, even for a tap.
        // Gesture consumption already cancels clicks after horizontal touch slop.
        dispatch.invoke("menu:"+JSONObject().put("kind",kind).put("id",id).put("value",value),epoch)
        return true
    }
    fun commitGlass(id:String,value:Int) {
        val ticket=++glassControls.revision
        glassControls.pending=true;glassControls.editing=false
        dispatch.invoke("menu:"+JSONObject().put("kind","value").put("id",id).put("value",value.toString()),epoch)
        scope.launch {
            kotlinx.coroutines.delay(700)
            snapshotFlow{!glassControls.editing}.first{it}
            if(ticket==glassControls.revision) {
                // Reconcile even a rejected/stale action; never leave local-only state.
                glassControls.light=latestData.optInt("glassLight",100).coerceIn(0,100).toFloat()
                glassControls.transparency=latestData.optInt("glassTransparency",100).coerceIn(0,100).toFloat()
                glassControls.blurStrength=latestData.optInt("glassBlurStrength",100).coerceIn(0,100).toFloat()
                glassControls.refraction=latestData.optInt("glassRefraction",100).coerceIn(0,100).toFloat()
                glassControls.pending=false
            }
        }
    }
    DisposableEffect(glassControls){onDispose{glassControls.editing=false;glassControls.pending=false}}
    fun navigate(index:Int) {
        choosing=null
        // Commit tab intent before its animation: a child can be clicked while
        // the spring is still moving. An older page acknowledgement must not
        // reconcile us back to the previous tab during that interval.
        lastDispatchedPage=index
        pendingRevision=nativePageRevision.incrementAndGet()
        dispatch.invoke("menu:"+JSONObject().put("kind","page").put("index",index).put("revision",pendingRevision),epoch)
        scope.launch { animatePage(index) }
    }
    // A cancelled drag may leave the nearest page selected with a fractional
    // offset. Finish that settle before publishing the tab to the controller.
    LaunchedEffect(pager,epoch) {
        snapshotFlow {
            if(activeNavigation && !predictingBack && pageAnimations==0 && pendingRevision==0L &&
                !pager.isScrollInProgress && pager.currentPageOffsetFraction!=0f) pager.currentPage else null
        }.collect { page ->
            if(page!=null) {
                withFrameNanos { }
                if(activeNavigation && !predictingBack && pageAnimations==0 && pendingRevision==0L &&
                    !pager.isScrollInProgress && pager.currentPage==page && pager.currentPageOffsetFraction!=0f)
                    pager.scrollToPage(page)
            }
        }
    }
    LaunchedEffect(pager,epoch) {
        snapshotFlow { if(!activeNavigation||predictingBack||pager.isScrollInProgress||pager.currentPageOffsetFraction!=0f)null else pager.settledPage }.distinctUntilChanged().collect { page ->
            if(page!=null&&page!=lastDispatchedPage){
                lastDispatchedPage=page
                pendingRevision=nativePageRevision.incrementAndGet()
                dispatch.invoke("menu:"+JSONObject().put("kind","page").put("index",page).put("revision",pendingRevision),epoch)
            }
        }
    }
    LaunchedEffect(pendingRevision) {
        val ticket=pendingRevision
        if(ticket>0){
            kotlinx.coroutines.delay(2000)
            snapshotFlow{predictingBack||pager.isScrollInProgress}.first{!it}
            if(pendingRevision!=ticket)return@LaunchedEffect
            val target=latestSelected
            lastDispatchedPage=target
            // Do not run motion in the effect that clearing pendingRevision cancels.
            scope.launch {
                animatePage(target)
            }
            pendingRevision=0
        }
    }
    // Reconcile every acknowledged snapshot: a page acknowledgement and Back
    // can be coalesced into one model update. Revision equality is not a Back signal.
    LaunchedEffect(selectedPage,menu.optLong("revision")) {
        val ack=menu.optLong("revision")
        if(ack<pendingRevision)return@LaunchedEffect
        pendingRevision=0
        if(pager.settledPage!=selectedPage||pager.isScrollInProgress) {
            // Back may arrive while a pointer is still down. Resolve it when the
            // gesture ends, unless a newer user page request has superseded it.
            snapshotFlow{predictingBack||pager.isScrollInProgress}.first{!it}
            if(pendingRevision==0L&&latestSelected==selectedPage&&pager.settledPage!=selectedPage) {
                lastDispatchedPage=selectedPage
                animatePage(selectedPage)
            }
        }
    }
    @Composable fun style(size:Int=17,bold:Boolean=false,muted:Boolean=false)=nativeTextStyle(color=text.copy(alpha=if(muted).65f else 1f),fontSize=size.sp,fontWeight=if(bold)FontWeight.Medium else FontWeight.Normal,scale=scale)
    @Composable fun nativeBackRowCard(label:String,enabled:Boolean=true,onClick:()->Unit) {
        val controlText=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
        val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
        NativeSettingsCard(if(material)"material" else "miuix",cardColor,controlText,backdrop=backdrop){
            NativeSettingSegment(0,1){
                val ink=controlText.copy(alpha=if(enabled)1f else .4f)
                Row(
                    Modifier.fillMaxWidth().heightIn(min=54.dp)
                        .clickable(enabled=enabled,role=Role.Button,onClick=onClick)
                        .padding(horizontal=16.dp,vertical=14.dp),
                    verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)
                ){
                    NativePreferenceArrow(false,ink.copy(alpha=ink.alpha*.72f),backwards=true)
                    BasicText(label,Modifier.weight(1f),style=style(16,true).copy(color=ink))
                }
            }
        }
    }
    val menuChoices=remember(menu){menu.getJSONArray("choices").objects()}
    val menuInfo=remember(menu){menu.getJSONArray("info").objects()}
    val appearanceRows=remember(menu){menu.getJSONArray("appearance").objects()}
    @Composable fun appearanceRow(i:Int,r:JSONObject,count:Int) {
        val controlText=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
        val controlMuted=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt())
        @Composable fun controlStyle(size:Int,bold:Boolean=false,muted:Boolean=false)=style(size,bold,muted).copy(color=if(muted)controlMuted else controlText)
          NativeSettingSegment(i,count) {
          CompositionLocalProvider(LocalNativeSettingIcon provides r.optString("iconKey")) {
          val options=remember(r){r.optJSONArray("options")?.objects().orEmpty()}
          when(r.getString("kind")) {
              "note" -> if(r.getString("label").isNotBlank())BasicText(r.getString("label"),Modifier.padding(horizontal=if(material)16.dp else 0.dp,vertical=12.dp),style=controlStyle(14,false,true))
              "select" -> if(r.optString("iconKey")=="appearance" && options.size in 2..6){
                  val currentVal=r.optString("value")
                  val chipAccent=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primary else tint
                  val chipActiveBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer else tint.copy(alpha=.14f)
                  val chipActiveFg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer else tint
                  val chipIdleBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha=.6f) else controlText.copy(alpha=.06f)
                  val chipEnabled=!r.optBoolean("disabled")
                  Column(Modifier.fillMaxWidth().padding(horizontal=if(material)16.dp else 0.dp,vertical=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                      Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(material)16.dp else 8.dp)){
                          NativeSettingIcon(enabled=chipEnabled)
                          Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                              BasicText(r.getString("label"),style=controlStyle(17,true))
                              if(r.optString("description").isNotEmpty())BasicText(r.optString("description"),style=controlStyle(13,false,true))
                          }
                      }
                      Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                          options.forEach { opt ->
                              val optVal=opt.getString("value")
                              val optLabel=opt.getString("label")
                              val selectedOpt=optVal==currentVal
                              val optEnabled=chipEnabled&&!opt.optBoolean("disabled")
                              val shape=RoundedCornerShape(12.dp)
                              val chipWeight=optLabel.length.coerceIn(2,6)*.32f+.36f
                              Box(Modifier.weight(chipWeight).clip(shape)
                                  .background(if(selectedOpt)chipActiveBg else chipIdleBg)
                                  .then(if(selectedOpt)Modifier.border(1.5.dp,chipAccent,shape) else Modifier)
                                  .clickable(enabled=optEnabled){if(!selectedOpt)send("value",r.getString("id"),optVal)}
                                  .padding(horizontal=4.dp,vertical=9.dp),contentAlignment=Alignment.Center){
                                  BasicText(optLabel,style=controlStyle(12,selectedOpt).copy(color=if(selectedOpt)chipActiveFg else controlText.copy(alpha=if(optEnabled).85f else .4f)),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                              }
                          }
                      }
                  }
              }else if(options.size==2 && options.all{!it.optBoolean("disabled")} &&
                  options.map{it.getString("value")}.toSet()==setOf("on","off") && r.optString("value") in setOf("on","off")){
                  NativeSwitchPreference(r.getString("label"),r.optString("description"),r.getString("value")=="on",controlText,tint,controlStyle(17),!r.optBoolean("disabled")){checked->
                      send("value",r.getString("id"),if(checked)"on" else "off")
                  }
              }else if(!material)NativeMiuixDropdownPreference(
                  r.getString("label"),r.optString("description"),options,r.getString("value"),
                  enabled=!r.optBoolean("disabled"),onExpandedChange={choosing=if(it)r.getString("id") else null}){value->send("value",r.getString("id"),value)}
              else Box(Modifier.fillMaxWidth()) {
                  val option=options.find{it.getString("value")==r.getString("value")}
                  NativePreferenceRow(r.getString("label"),option?.getString("label")?:"",r.optString("description"),true,controlText,controlStyle(17),!r.optBoolean("disabled"),!r.optBoolean("disabled"),popupContent={
                  NativeSelectionPopup(choosing==r.getString("id"),data.optString("uiStyle"),options,r.getString("value"),controlText,Color(data.optLong("cardColor",0xff242424L).toInt()),tint,{choosing=null}) { value ->
                      if(send("value",r.getString("id"),value))choosing=null
                  }
                  }){choosing=r.getString("id")}
              }
              "button" -> if(r.optBoolean("navigation"))NativePreferenceRow(r.getString("label"),"",r.optString("description"),false,controlText,controlStyle(17),!r.optBoolean("disabled"),!r.optBoolean("disabled")){send("click",r.getString("id"))}
              else Column(Modifier.fillMaxWidth().padding(if(material)16.dp else 0.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                  if(r.optString("description").isNotEmpty())BasicText(r.getString("description"),style=controlStyle(14,false,true))
                  NativeDialogButton(r.getString("label"),data.optString("uiStyle"),controlText,Color(data.optLong("fieldColor",0xff2d2d2dL).toInt()),controlStyle(17),!r.optBoolean("disabled"),Modifier.align(Alignment.End),visualEnabled=!r.optBoolean("disabled")){send("click",r.getString("id"))}
              }
              "range" -> {
                  val key=r.getString("key")
                  if(key=="monitor-transparency") {
                      val id=r.getString("id")
                      val modelValue=r.getString("value").toFloat()
                      val latestModelValue by rememberUpdatedState(modelValue)
                      var monitorValue by remember(id) { mutableFloatStateOf(modelValue) }
                      var editing by remember(id) { mutableStateOf(false) }
                      var pending by remember(id) { mutableStateOf(false) }

                      // Model updates must not move the thumb during a gesture.
                      // After cancellation restore the latest model; after a commit
                      // allow the bridge to acknowledge, then reconcile even rejection.
                      LaunchedEffect(id,modelValue,editing,pending) {
                          if(!editing) {
                              if(pending&&modelValue!=monitorValue.roundToInt().toFloat())
                                  kotlinx.coroutines.delay(700)
                              monitorValue=latestModelValue
                              pending=false
                          }
                      }
                      Column(Modifier.padding(horizontal=if(material)16.dp else 0.dp,vertical=16.dp)) {
                          NativeSliderLabel(r.getString("label"),monitorValue.roundToInt().toString()+"%",controlStyle(17).copy(color=controlText.copy(alpha=if(r.optBoolean("disabled")) .4f else 1f)),r.optString("description"))
                          NativeGlassSlider(data.optString("uiStyle"),r.getString("label"),monitorValue,!r.optBoolean("disabled"),!r.optBoolean("disabled"),tint,{v->
                              editing=true
                              pending=false
                              monitorValue=v
                          },{dragging->
                              editing=dragging
                              if(dragging)pending=false
                          }){
                              val committed=monitorValue.roundToInt()
                              pending=true
                              editing=false
                              send("value",id,committed.toString())
                          }
                      }
                  } else {
                      fun current()=when(key){"glass-blur-strength"->glassControls.blurStrength;"glass-light"->glassControls.light;"glass-refraction"->glassControls.refraction;else->glassControls.transparency}
                      val value=current()
                      Column(Modifier.padding(horizontal=if(material)16.dp else 0.dp,vertical=16.dp)) {
                          NativeSliderLabel(r.getString("label"),value.roundToInt().toString()+"%",controlStyle(17).copy(color=controlText.copy(alpha=if(r.optBoolean("disabled")) .4f else 1f)),r.optString("description"))
                          NativeGlassSlider(data.optString("uiStyle"),r.getString("label"),value,!r.optBoolean("disabled"),!r.optBoolean("disabled"),tint,{v->glassControls.editing=true;when(key){"glass-blur-strength"->glassControls.blurStrength=v;"glass-light"->glassControls.light=v;"glass-refraction"->glassControls.refraction=v;else->glassControls.transparency=v}},{glassControls.editing=it}){
                              commitGlass(r.getString("id"),current().roundToInt())
                          }
                      }
                  }
              }
              "checkbox" -> NativeSwitchPreference(r.getString("label"),"",r.optBoolean("checked"),controlText,tint,controlStyle(17),!r.optBoolean("disabled")){value->if(value!=r.optBoolean("checked"))send("toggle",r.getString("id"))}
          }
          } }
    }
    val tabs=remember(data){data.getJSONArray("buttons").objects()}
    val contentLayer = rememberGraphicsLayer()
    var contentOrigin by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val contentBackdrop = remember(contentLayer) { GlassWindowBackdrop(contentLayer) { contentOrigin } }
    val navigationBackdrop=rememberCombinedBackdrop(backdrop,contentBackdrop)
    val density=androidx.compose.ui.platform.LocalDensity.current
    val feedbackContext=androidx.compose.ui.platform.LocalContext.current
    val feedback=menu.optString("status")
    val monitorFeedback=menu.optString("monitorStatus")
    LaunchedEffect(feedback,monitorFeedback){
        val secondary=pager.currentPage!=0||themePage
        if(secondary){
            val message=listOf(feedback,NativeLanguage.text(feedbackContext,monitorFeedback)).filter{it.isNotBlank()}.joinToString("\n")
            if(message.isNotEmpty())android.widget.Toast.makeText(feedbackContext,message,android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val safeBottom = data.optDouble("safeBottom", (data.optDouble("bottom", 20.0) - 20.0).coerceAtLeast(0.0)).coerceIn(0.0, 152.0).dp
    val navigationBottom = if (safeBottom > 0.dp) safeBottom + 8.dp else 28.dp
    val navigationTopSpace = 8.dp
    // Seed the measured inset so list content stays in place on the first frame.
    var navigationHeight by remember(density,navigationBottom) { mutableIntStateOf(with(density){(LiquidBottomTabsHeight+navigationTopSpace+navigationBottom).roundToPx()}) }
    val throughContent=data.optBoolean("glassContent")
    val navigationInset=if(tabs.size==4)with(density){navigationHeight.toDp()} else 0.dp
    val bottomSpace=if(tabs.size==4&&throughContent)with(density){navigationHeight.toDp()}+24.dp else 24.dp
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top).union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)))) {
        val flingBehavior=PagerDefaults.flingBehavior(pager,snapAnimationSpec=pageSpec)
        val gesturesEnabled=activeNavigation&&!themePage&&choosing==null&&pageAnimations==0&&!predictingBack
        // Cross-axis input leaves vertical velocity to the list in both themes.
        // Share each theme's motion spec across touch release, wheel and tab clicks.
        HorizontalPager(state=pager,userScrollEnabled=gesturesEnabled,overscrollEffect=null,
            flingBehavior=flingBehavior,
            modifier=Modifier.fillMaxSize()
                .then(if(throughContent)Modifier.onGloballyPositioned { contentOrigin = it }.drawWithContent {
                    contentLayer.record { this@drawWithContent.drawContent() }
                    drawLayer(contentLayer)
                } else Modifier.padding(bottom=navigationInset)),key={it}) { page ->
            val cardGap = if(page==0) 14.dp else 12.dp
            @Composable fun connectionDetailsCard(networkRows:List<JSONObject> = emptyList(), networkNote:String = ""){
                val connection=menu.optJSONObject("connection")?.takeIf{it.has("label")}?:return
                val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
                val materialContainer=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else Color.Unspecified
                val entries=remember(connection){listOf(connection)+connection.optJSONArray("daemons")?.objects().orEmpty()}
                val ctx=androidx.compose.ui.platform.LocalContext.current
                val isDark=data.optBoolean("controlDark",controlInk.luminance()>.5f)
                val primaryNet=networkRows.firstOrNull()?.optString("caption").orEmpty()
                val extraNet=if(networkRows.size>1) networkRows.drop(1).filterNot{
                    val l=it.optString("label").removePrefix("Wi-Fi ").trim()
                    l=="頻率"||l=="频率"
                } else emptyList()
                val isWifiNet=primaryNet.contains("Wi-Fi",ignoreCase=true)||primaryNet.contains("WiFi",ignoreCase=true)||primaryNet.contains("乙太",ignoreCase=true)||primaryNet.contains("以太",ignoreCase=true)||primaryNet.contains("有線",ignoreCase=true)||primaryNet.contains("有线",ignoreCase=true)||primaryNet.contains("USB",ignoreCase=true)
                val pillFg=if(isWifiNet) (if(isDark)Color(0xFF34D399) else Color(0xFF059669)) else (if(isDark)Color(0xFFFBBF24) else Color(0xFFD97706))
                val pillBg=pillFg.copy(alpha=if(isDark)0.16f else 0.12f)
                NativeComponentCard(if(material)"material" else "miuix",cardColor,controlInk,materialContainer=materialContainer,miuixRadius=top.yukonga.miuix.kmp.basic.CardDefaults.CornerRadius){
                    Column(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=16.dp),verticalArrangement=Arrangement.spacedBy(13.dp)){
                        if(primaryNet.isNotEmpty()){
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                                BasicText(NativeLanguage.text(ctx,"服務與連線"),style=style(13).copy(color=secondaryInk,fontWeight=FontWeight.Medium))
                                Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(999.dp)).background(pillBg).padding(horizontal=11.dp,vertical=4.dp)){
                                    BasicText(NativeLanguage.text(ctx,primaryNet),style=style(12).copy(color=pillFg,fontWeight=FontWeight.SemiBold),maxLines=1)
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                            entries.forEachIndexed{index,item->
                                val state=item.optString("state")
                                if(index>0)Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical=6.dp).background(controlInk.copy(alpha=.10f)))
                                val action=if(index==0)Modifier.combinedClickable(enabled=connection.optBoolean("modeSwitch")||state!="local",onLongClickLabel=NativeLanguage.text(ctx,"選擇備份位置"),onLongClick=if(connection.optBoolean("modeSwitch"))({send("long",connection.getString("id"));Unit})else null,onClick={send("click",connection.getString("id"))}) else Modifier
                                val colAlign=when{
                                    entries.size<=1 -> Alignment.Start
                                    index==0 -> Alignment.Start
                                    index==entries.lastIndex -> Alignment.End
                                    else -> Alignment.CenterHorizontally
                                }
                                Column(Modifier.then(action).heightIn(min=44.dp),verticalArrangement=Arrangement.Center,horizontalAlignment=colAlign){
                                    BasicText(item.getString("title"),style=style(12).copy(color=secondaryInk),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    val dotColor=when(state){
                                        "ready","local" -> Color(0xFF10B981)
                                        "checking","discovering" -> Color(0xFFF59E0B)
                                        "offline" -> Color(0xFFEF4444)
                                        else -> secondaryInk.copy(alpha=.5f)
                                    }
                                    Row(Modifier.padding(top=3.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                                        Box(Modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape).background(dotColor))
                                        BasicText(item.getString("caption"),style=style(14).copy(color=controlInk,fontWeight=FontWeight.SemiBold),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        if(extraNet.isNotEmpty()){
                            Box(Modifier.fillMaxWidth().height(1.dp).background(controlInk.copy(alpha=.08f)))
                            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)){
                                for(pair in extraNet.chunked(2)){
                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(14.dp)){
                                        for(row in pair){
                                            val lbl=row.getString("label").removePrefix("Wi-Fi ")
                                            val cap=row.getString("caption")
                                            val capColor=when{
                                                cap.contains("非常好")||cap.contains("很好")||cap.contains("良好")||cap.contains("極佳")||cap.contains("极佳") -> if(isDark)Color(0xFF34D399) else Color(0xFF059669)
                                                cap.contains("一般")||cap.contains("普通") -> if(isDark)Color(0xFFFBBF24) else Color(0xFFD97706)
                                                cap.contains("弱")||cap.contains("差") -> if(isDark)Color(0xFFF87171) else Color(0xFFDC2626)
                                                else -> controlInk
                                            }
                                            Row(Modifier.weight(1f),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
                                                BasicText(lbl,style=style(12).copy(color=secondaryInk),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                                BasicText(cap,Modifier.padding(start=6.dp),style=style(12).copy(color=capColor,fontWeight=FontWeight.SemiBold,textAlign=TextAlign.End),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                            }
                                        }
                                        if(pair.size==1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                        val offlineNotes=entries.filter{it.optString("state") !in setOf("local","idle","ready","checking","discovering")}.map{it.getString("label")} + listOfNotNull(networkNote.takeIf{it.isNotBlank()})
                        if(offlineNotes.isNotEmpty()){
                            Box(Modifier.fillMaxWidth().height(1.dp).background(controlInk.copy(alpha=.08f)))
                            BasicText(offlineNotes.distinct().joinToString("\n"),style=style(12).copy(color=secondaryInk))
                        }
                    }
                }
            }
            LazyColumn(state=lists[page],overscrollEffect=pageOverscroll[page],modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(start=nativeListSideMargin,top=8.dp,end=nativeListSideMargin,bottom=bottomSpace),verticalArrangement=Arrangement.spacedBy(cardGap)) {
                if(page!=0||themePage)item("header"){
                    val submenuBack=if(page==1&&menu.has("actionGroup"))menuChoices.firstOrNull{it.optBoolean("backNavigation")} else null
                    val themeBackObj=if(themePage)menu.optJSONObject("themeBack") else null
                    val pageTitle=when{
                        themePage->menu.getString("title")
                        page==1&&menu.has("actionGroup")->menu.getJSONObject("actionGroup").getString("label")
                        else->tabs[page].getString("label")
                    }
                    val headerInset=nativeHeaderInset(material)
                    if(submenuBack!=null){
                        val groupSub=when{
                            pageTitle.contains("備份")||pageTitle.contains("备份") -> NativeLanguage.text(feedbackContext,"應用、資料與媒體完整封存")
                            pageTitle.contains("恢復")||pageTitle.contains("恢复") -> NativeLanguage.text(feedbackContext,"從本地或遠端還原應用與設定")
                            pageTitle.contains("網路")||pageTitle.contains("网络")||pageTitle.contains("連線")||pageTitle.contains("连接") -> NativeLanguage.text(feedbackContext,"管理 SMB 與 WebDAV 遠端連線")
                            pageTitle.contains("工具") -> NativeLanguage.text(feedbackContext,"壓縮檔完整性檢查與維護功能")
                            else -> ""
                        }
                        Column(Modifier.fillMaxWidth().padding(horizontal=headerInset),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            Row(Modifier.fillMaxWidth().offset(x=(-12).dp),verticalAlignment=Alignment.CenterVertically){
                                NativeBackButton(submenuBack.getString("label"),text){send("click",submenuBack.getString("id"))}
                                BasicText(pageTitle,Modifier.weight(1f).semantics{heading()},style=style(uiStyle.titleSize).copy(fontWeight=uiStyle.titleWeight))
                            }
                            if(groupSub.isNotEmpty()){
                                BasicText(groupSub,style=style(15).copy(color=text.copy(alpha=.62f)))
                            }
                        }
                    }else if(themeBackObj!=null){
                        Row(Modifier.fillMaxWidth().padding(horizontal=headerInset).offset(x=(-12).dp),verticalAlignment=Alignment.CenterVertically){
                            NativeBackButton(themeBackObj.getString("label"),text){send("click",themeBackObj.getString("id"))}
                            BasicText(pageTitle,Modifier.weight(1f).semantics{heading()},
                                style=style(uiStyle.titleSize).copy(fontWeight=uiStyle.titleWeight))
                        }
                    }else{
                        Row(Modifier.fillMaxWidth().padding(horizontal=headerInset),verticalAlignment=Alignment.CenterVertically){
                            BasicText(pageTitle,Modifier.weight(1f).semantics{heading()},
                                style=style(uiStyle.titleSize).copy(fontWeight=uiStyle.titleWeight))
                            if(!themePage) ApkReleaseBadge(apkRelease){ showApkUpdateDialog=true }
                        }
                    }
                }
                if(!themePage && page==0)item("header"){
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        val wifiRows=remember(menu){menu.optJSONObject("connection")?.optJSONArray("rows")?.objects().orEmpty()}
                        val titleStyle=style(uiStyle.titleSize).copy(fontWeight=uiStyle.titleWeight)
                        val titleInset=nativeHeaderInset(material)
                        @Composable fun heading(){Column(Modifier.padding(horizontal=titleInset),verticalArrangement=Arrangement.spacedBy(0.dp)){
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                BasicText(menu.getString("title"),Modifier.weight(1f),style=titleStyle)
                                ApkReleaseBadge(apkRelease){ showApkUpdateDialog=true }
                            }
                            menu.getString("subtitle").takeIf{it.isNotBlank()}?.let{BasicText(it,style=style(16))}
                            if(menu.getString("status").isNotBlank()){
                                if(menu.optBoolean("statusLoading"))NativeLoadingStatus(menu.getString("status"),data.optString("uiStyle"),text,tint,style(),rememberNativeResumed()&&!data.optBoolean("reducedMotion"))
                                else BasicText(menu.getString("status"),style=style())
                            }
                            if(menu.optString("monitorStatus").isNotBlank()){
                                val message=NativeLanguage.text(androidx.compose.ui.platform.LocalContext.current,menu.getString("monitorStatus"))
                                if(menu.optBoolean("monitorLoading"))NativeLoadingStatus(message,data.optString("uiStyle"),text,tint,style(),rememberNativeResumed()&&!data.optBoolean("reducedMotion"))
                                else BasicText(message,style=style())
                            }
                        }}
                        if(page==0)heading()
                        val detail=menu.optJSONObject("connection")?.optString("detail").orEmpty()
                        connectionDetailsCard(wifiRows,detail)
                    }
                }
                if(page==0) {
                    val infoGroups=menuInfo
                    val allRows=infoGroups.flatMap{it.getJSONArray("rows").objects()}
                    val hasAppRootAuth=infoGroups.any{it.optBoolean("appRootAuthorization")}
                    if(allRows.isNotEmpty()||hasAppRootAuth){
                        item("info-bento-dashboard") {
                            NativeHomeInfoGroup(allRows,
                                Color(data.optLong("cardColor",0xff242424L).toInt()),
                                Color(data.optLong("controlForeground",0xffffffffL).toInt()),
                                appRootAuthorization=hasAppRootAuth)
                        }
                    }
                } else if(page==1) {
                    val topLevel=!menu.has("actionGroup")
                    val stats=menu.optJSONObject("backupStats")?.takeIf{topLevel && it.length()>0}
                    val backupSourceLabel=stats?.optString("label").orEmpty()
                    if(stats!=null)item("backup-stats-overview"){
                        val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
                        val materialContainer=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else Color.Unspecified
                        val isDark=data.optBoolean("controlDark",controlInk.luminance()>.5f)
                        val tileBg=if(material)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha=.55f) else controlInk.copy(alpha=.05f)
                        val appColor=if(material)androidx.compose.material3.MaterialTheme.colorScheme.primary else if(isDark)Color(0xFF60A5FA) else Color(0xFF2563EB)
                        val customColor=if(material)androidx.compose.material3.MaterialTheme.colorScheme.tertiary else if(isDark)Color(0xFFFBBF24) else Color(0xFFD97706)
                        val isRemote=stats.optString("location")=="remote"
                        val pillBg=if(material){
                            if(isRemote)androidx.compose.material3.MaterialTheme.colorScheme.tertiaryContainer else androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
                        }else (if(isRemote)Color(0xFF06B6D4) else Color(0xFF2563EB)).copy(alpha=.15f)
                        val pillFg=if(material){
                            if(isRemote)androidx.compose.material3.MaterialTheme.colorScheme.onTertiaryContainer else androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer
                        }else if(isRemote)(if(isDark)Color(0xFF22D3EE) else Color(0xFF0E7490)) else (if(isDark)Color(0xFF60A5FA) else Color(0xFF2563EB))
                        val loadingStats=stats.optBoolean("loading")
                        val statsOk=stats.optBoolean("ok")
                        val refreshId=stats.optString("refreshId")
                        val selectId=stats.optString("selectId")
                        val connection=menu.optJSONObject("connection")?.takeIf{it.has("label")}
                        val canSwitchMode=connection?.optBoolean("modeSwitch")==true
                        val canSelect=!statsOk&&selectId.isNotEmpty()&&!loadingStats
                        val canRefresh=refreshId.isNotEmpty()&&!loadingStats
                        NativeComponentCard(if(material)"material" else "miuix",cardColor,controlInk,materialContainer=materialContainer,miuixRadius=top.yukonga.miuix.kmp.basic.CardDefaults.CornerRadius){
                            Column(Modifier.fillMaxWidth().combinedClickable(
                                enabled=canSelect||canRefresh||canSwitchMode,
                                onLongClickLabel=if(canSwitchMode)NativeLanguage.text(feedbackContext,"選擇備份位置") else null,
                                onLongClick=if(canSwitchMode)({send("long",connection!!.getString("id"));Unit}) else null,
                                onClick={if(canSelect)send("click",selectId) else if(canRefresh)send("click",refreshId)}
                            ).padding(start=16.dp,end=16.dp,top=16.dp,bottom=14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                    BasicText(NativeLanguage.text(feedbackContext,"目錄備份統計"),Modifier.weight(1f),style=style(13,true).copy(color=secondaryInk),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    Box(Modifier.clip(RoundedCornerShape(999.dp)).background(pillBg).padding(horizontal=9.dp,vertical=3.dp)){
                                        BasicText(backupSourceLabel,style=style(11,true).copy(color=pillFg),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    }
                                }
                                if(loadingStats&&!statsOk){
                                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                        if(material)androidx.compose.material3.CircularProgressIndicator(modifier=Modifier.size(16.dp),strokeWidth=2.dp)
                                        else top.yukonga.miuix.kmp.basic.CircularProgressIndicator(progress=null,size=16.dp,colors=top.yukonga.miuix.kmp.basic.ProgressIndicatorColors(tint,tint.copy(alpha=.4f),tint.copy(alpha=.16f)))
                                        BasicText(NativeLanguage.text(feedbackContext,"正在掃描備份目錄…"),style=style(13).copy(color=secondaryInk))
                                    }
                                }else if(!statsOk){
                                    val blockedHint=stats.optString("blockedHint")
                                    BasicText(NativeLanguage.text(feedbackContext,if(blockedHint.isNotEmpty()) blockedHint else "點擊掃描目前備份目錄統計"),style=style(13).copy(color=secondaryInk))
                                }else{
                                    val appCount=stats.optLong("appCount",0L)
                                    val appBytes=stats.optLong("appBytes",0L)
                                    val customCount=stats.optLong("customCount",0L)
                                    val customBytes=stats.optLong("customBytes",0L)
                                    val totalBytes=stats.optLong("totalBytes",0L)
                                    val totalItems=appCount+customCount
                                    val statsState=stats.optString("statsState")
                                    val stateSuffix=when{
                                        statsState=="updating"||loadingStats -> " · "+NativeLanguage.text(feedbackContext,"更新中")
                                        statsState=="stale" -> " · "+NativeLanguage.text(feedbackContext,"上次統計")
                                        else -> ""
                                    }
                                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.SpaceBetween){
                                        BasicText(formatBytesShort(totalBytes),style=style(22,true).copy(color=controlInk,fontFeatureSettings="tnum"))
                                        BasicText(NativeLanguage.text(feedbackContext,"共 $totalItems 項備份")+stateSuffix,style=style(12).copy(color=secondaryInk,fontFeatureSettings="tnum"))
                                    }
                                    val denom=(appBytes+customBytes).coerceAtLeast(1L).toFloat()
                                    val appFrac=if(appBytes+customBytes>0L)(appBytes.toFloat()/denom).coerceIn(0f,1f) else 0f
                                    val customFrac=if(appBytes+customBytes>0L)(customBytes.toFloat()/denom).coerceIn(0f,1f) else 0f
                                    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(999.dp)).background(tileBg),horizontalArrangement=Arrangement.spacedBy(2.dp)){
                                        if(appFrac>0f)Box(Modifier.weight(appFrac.coerceAtLeast(.04f)).fillMaxHeight().clip(RoundedCornerShape(999.dp)).background(appColor))
                                        if(customFrac>0f)Box(Modifier.weight(customFrac.coerceAtLeast(.04f)).fillMaxHeight().clip(RoundedCornerShape(999.dp)).background(customColor))
                                    }
                                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                                        Column(Modifier.weight(1f).padding(vertical=2.dp),verticalArrangement=Arrangement.spacedBy(3.dp)){
                                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                                Box(Modifier.size(8.dp).clip(CircleShape).background(appColor))
                                                BasicText(NativeLanguage.text(feedbackContext,"已備份應用"),style=style(12).copy(color=secondaryInk),maxLines=1)
                                            }
                                            BasicText("$appCount ${NativeLanguage.text(feedbackContext,"個")} · ${formatBytesShort(appBytes)}",style=style(14,true).copy(color=controlInk,fontFeatureSettings="tnum"),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                        }
                                        Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical=4.dp).background(controlInk.copy(alpha=.08f)))
                                        Column(Modifier.weight(1f).padding(vertical=2.dp),verticalArrangement=Arrangement.spacedBy(3.dp)){
                                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                                Box(Modifier.size(8.dp).clip(CircleShape).background(customColor))
                                                BasicText(NativeLanguage.text(feedbackContext,"自定義備份"),style=style(12).copy(color=secondaryInk),maxLines=1)
                                            }
                                            BasicText("$customCount ${NativeLanguage.text(feedbackContext,"項")} · ${formatBytesShort(customBytes)}",style=style(14,true).copy(color=controlInk,fontFeatureSettings="tnum"),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                                if(connection!=null){
                                    val connEntries=remember(connection){listOf(connection)+connection.optJSONArray("daemons")?.objects().orEmpty()}
                                    fun stateDot(st:String)=when(st){
                                        "ready","local" -> Color(0xFF10B981)
                                        "checking","discovering" -> Color(0xFFF59E0B)
                                        "offline" -> Color(0xFFEF4444)
                                        else -> secondaryInk.copy(alpha=.5f)
                                    }
                                    Box(Modifier.fillMaxWidth().height(1.dp).background(controlInk.copy(alpha=.08f)))
                                    val connState=connection.optString("state")
                                    val connAction=Modifier.combinedClickable(
                                        enabled=canSwitchMode||connState!="local",
                                        onLongClickLabel=if(canSwitchMode)NativeLanguage.text(feedbackContext,"選擇備份位置") else null,
                                        onLongClick=if(canSwitchMode)({send("long",connection.getString("id"));Unit}) else null,
                                        onClick={send("click",connection.getString("id"))}
                                    )
                                    @Composable fun connEntryChip(index:Int,item:JSONObject){
                                        val st=item.optString("state")
                                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                                            Box(Modifier.size(7.dp).clip(CircleShape).background(stateDot(st)))
                                            if(index==0){
                                                if(st=="local"){
                                                    BasicText(item.getString("caption"),style=style(12,true).copy(color=controlInk),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                                }else{
                                                    BasicText(item.getString("title"),style=style(12,true).copy(color=controlInk),maxLines=1)
                                                    BasicText(item.getString("caption"),style=style(12).copy(color=secondaryInk),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                                }
                                            }else{
                                                val shortName=item.getString("title").removeSuffix(" daemon").trim()
                                                BasicText(shortName,style=style(12,true).copy(color=controlInk),maxLines=1)
                                            }
                                        }
                                    }
                                    if(connEntries.size==3){
                                        Row(Modifier.fillMaxWidth().then(connAction).padding(top=3.dp,bottom=1.dp),verticalAlignment=Alignment.CenterVertically){
                                            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterStart){connEntryChip(0,connEntries[0])}
                                            Box(Modifier.padding(horizontal=8.dp),contentAlignment=Alignment.Center){connEntryChip(1,connEntries[1])}
                                            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterEnd){connEntryChip(2,connEntries[2])}
                                        }
                                    }else{
                                        Row(Modifier.fillMaxWidth().then(connAction).padding(top=3.dp,bottom=1.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                                            connEntries.forEachIndexed{index,item->connEntryChip(index,item)}
                                        }
                                    }
                                    for(item in connEntries)if(item.optString("state") !in setOf("local","idle","ready","checking","discovering")){
                                        BasicText(item.getString("label"),style=style(12).copy(color=secondaryInk))
                                    }
                                }
                            }
                        }
                    }
                    if(stats==null && topLevel && menu.optJSONObject("connection")?.has("label")==true)item("connection-status"){
                        connectionDetailsCard()
                    }
                    val allChoices=menuChoices
                    val forwardRaw=allChoices.filterNot{it.optBoolean("backNavigation") || it.getString("kind")=="heading"}
                    val headingChoices=allChoices.filter{it.getString("kind")=="heading"}
                    for(h in headingChoices)item(h.getString("id")){
                        BasicText(h.getString("label"),Modifier.padding(horizontal=nativeHeaderInset(material)),style=style(20,true))
                    }
                    fun resolveIconKey(choiceId:String,choiceLabel:String,rawKey:String):String = if (rawKey == "list-location") "list_location" else rawKey.ifEmpty{
                        when{
                            choiceId=="group:id:backup" || choiceLabel=="備份" || choiceLabel=="备份" -> "backup"
                            choiceId=="group:id:restore" || choiceLabel=="恢復" || choiceLabel=="恢复" -> "restore"
                            choiceId=="group:id:tools" || choiceLabel=="工具" -> "tools"
                            choiceId=="group:id:network" || choiceLabel=="網路連線" || choiceLabel=="网络连接" -> "remote_type"
                            choiceLabel.contains("進階網路")||choiceLabel.contains("进阶网络")||choiceLabel.contains("診斷")||choiceLabel.contains("诊断") -> "discovery"
                            choiceLabel.contains("上傳")||choiceLabel.contains("上传") -> "remote_upload_per_app"
                            choiceLabel.contains("刪除遠端")||choiceLabel.contains("删除远端") -> "blacklist"
                            choiceLabel.contains("編輯遠端")||choiceLabel.contains("编辑远端") -> "list_location"
                            choiceLabel.contains("非串流恢復")||choiceLabel.contains("非串流恢复")||choiceLabel.contains("先下載")||choiceLabel.contains("先下载") -> "download-restore"
                            choiceLabel.contains("串流恢復")||choiceLabel.contains("串流恢复") -> "remote_stream"
                            choiceLabel=="本地恢復"||choiceLabel=="本地恢复" -> "Output_path"
                            choiceLabel.contains("已更新") -> "update"
                            choiceLabel.contains("ssaid",ignoreCase=true) && choiceLabel.contains("不含") -> "selinux"
                            choiceLabel.contains("ssaid",ignoreCase=true) -> "android"
                            choiceLabel.contains("統計")||choiceLabel.contains("统计") -> "storage"
                            choiceLabel.contains("JSON結構")||choiceLabel.contains("JSON结构") -> "script-version"
                            choiceLabel.contains("重生") -> "reset"
                            choiceLabel.contains("轉換")||choiceLabel.contains("转换") -> "Backup_suffix"
                            choiceLabel.contains("停止執行")||choiceLabel.contains("停止执行")||choiceLabel.contains("殺死")||choiceLabel.contains("杀死") -> "pc_auto_shutdown"
                            choiceLabel.contains("資料夾")||choiceLabel.contains("文件夹")||choiceLabel.contains("媒體")||choiceLabel.contains("媒体") -> "backup_media"
                            choiceLabel.contains("應用")||choiceLabel.contains("应用") -> "action-app"
                            choiceLabel.contains("通訊")||choiceLabel.contains("通信")||choiceLabel.contains("簡訊")||choiceLabel.contains("短信")||choiceLabel.contains("聯絡") -> "action-comms"
                            choiceLabel.contains("Wi-Fi",ignoreCase=true)||choiceLabel.contains("WiFi",ignoreCase=true) -> "action-wifi"
                            choiceLabel.contains("完整性")||choiceLabel.contains("檢查")||choiceLabel.contains("检查") -> "action-check"
                            choiceLabel.contains("壓縮")||choiceLabel.contains("压缩") -> "action-zip"
                            choiceLabel.contains("網路")||choiceLabel.contains("网络")||choiceLabel.contains("連線")||choiceLabel.contains("连接") -> "remote_type"
                            choiceLabel.contains("恢復")||choiceLabel.contains("恢复")||choiceLabel.contains("還原")||choiceLabel.contains("还原") -> "restore"
                            choiceLabel.contains("備份")||choiceLabel.contains("备份") -> "backup"
                            else -> "tools"
                        }
                    }
                    fun resolveSubtitle(choiceId:String,choiceLabel:String):String = when{
                        topLevel && (choiceId=="group:id:backup" || choiceLabel=="備份" || choiceLabel=="备份") -> NativeLanguage.text(feedbackContext,"應用、資料與媒體完整封存")
                        topLevel && (choiceId=="group:id:restore" || choiceLabel=="恢復" || choiceLabel=="恢复") -> NativeLanguage.text(feedbackContext,"從本地或遠端還原應用與設定")
                        topLevel && (choiceId=="group:id:tools" || choiceLabel=="工具") -> NativeLanguage.text(feedbackContext,"壓縮檔完整性檢查與維護功能")
                        topLevel && (choiceId=="group:id:network" || choiceLabel.contains("網路")||choiceLabel.contains("网络")||choiceLabel.contains("連線")||choiceLabel.contains("连接")) -> NativeLanguage.text(feedbackContext,"管理 SMB 與 WebDAV 遠端連線")
                        choiceLabel=="備份應用"||choiceLabel=="备份应用" -> NativeLanguage.text(feedbackContext,"依清單完整封存 APK 與應用資料")
                        choiceLabel.contains("已更新") -> NativeLanguage.text(feedbackContext,"僅封存版本變更的應用，快速省時")
                        choiceLabel.contains("備份")&&choiceLabel.contains("資料夾") || choiceLabel.contains("备份")&&choiceLabel.contains("文件夹") -> NativeLanguage.text(feedbackContext,"封存媒體、相簿與指定外部目錄")
                        choiceLabel.contains("備份")&&choiceLabel.contains("WiFi",ignoreCase=true) || choiceLabel.contains("备份")&&choiceLabel.contains("WiFi",ignoreCase=true) -> NativeLanguage.text(feedbackContext,"匯出並保存目前已儲存的無線網路設定")
                        choiceLabel.contains("上傳")||choiceLabel.contains("上传") -> NativeLanguage.text(feedbackContext,"不重新打包，直接將本地備份推送至遠端")
                        choiceLabel.contains("串流恢復")&&!choiceLabel.contains("非串流") || choiceLabel.contains("串流恢复")&&!choiceLabel.contains("非串流") -> NativeLanguage.text(feedbackContext,"邊下載邊解壓還原，不佔用本機儲存空間")
                        choiceLabel.contains("非串流恢復")||choiceLabel.contains("非串流恢复")||choiceLabel.contains("先下載")||choiceLabel.contains("先下载") -> NativeLanguage.text(feedbackContext,"先完整下載封存檔至本機，校驗後再還原")
                        choiceLabel=="本地恢復"||choiceLabel=="本地恢复" -> NativeLanguage.text(feedbackContext,"從本機備份目錄選擇備份集進行還原")
                        choiceLabel=="恢復備份"||choiceLabel=="恢复备份" -> NativeLanguage.text(feedbackContext,"依恢復清單完整還原應用與資料")
                        choiceLabel.contains("ssaid",ignoreCase=true)&&choiceLabel.contains("不含") -> NativeLanguage.text(feedbackContext,"僅還原含 SSAID 應用的安裝與權限狀態")
                        choiceLabel.contains("ssaid",ignoreCase=true) -> NativeLanguage.text(feedbackContext,"針對含 SSAID 的應用完整還原套件與數據")
                        choiceLabel.contains("恢復")&&choiceLabel.contains("資料夾") || choiceLabel.contains("恢复")&&choiceLabel.contains("文件夹") -> NativeLanguage.text(feedbackContext,"還原先前封存的自訂資料夾與媒體檔案")
                        choiceLabel.contains("恢復")&&choiceLabel.contains("wifi",ignoreCase=true) || choiceLabel.contains("恢复")&&choiceLabel.contains("wifi",ignoreCase=true) -> NativeLanguage.text(feedbackContext,"還原封存檔內的 Wi-Fi 無線網路連線設定")
                        choiceLabel.contains("進階網路")||choiceLabel.contains("进阶网络") -> NativeLanguage.text(feedbackContext,"遠端串流上下行測速、自訂網段與埠掃描")
                        choiceLabel.contains("編輯遠端")||choiceLabel.contains("编辑远端") -> NativeLanguage.text(feedbackContext,"多選刪除遠端備份項目或重新整理圖示")
                        choiceLabel.contains("刪除遠端")||choiceLabel.contains("删除远端") -> NativeLanguage.text(feedbackContext,"比對本機已移除應用，一鍵清理遠端舊備份")
                        choiceLabel.contains("統計")||choiceLabel.contains("统计") -> NativeLanguage.text(feedbackContext,"檢視應用與自訂目錄的封存數量與體積")
                        choiceLabel.contains("完整性") -> NativeLanguage.text(feedbackContext,"逐一驗證 tar / zst 封存檔結構是否完好")
                        choiceLabel.contains("JSON結構")||choiceLabel.contains("JSON结构") -> NativeLanguage.text(feedbackContext,"檢查備份索引與設定 JSON 欄位合法性")
                        choiceLabel.contains("重生") -> NativeLanguage.text(feedbackContext,"保留體積、版本、時間與 SSAID 重建索引")
                        choiceLabel.contains("轉換")||choiceLabel.contains("转换") -> NativeLanguage.text(feedbackContext,"切換包名與應用名稱備份資料夾命名格式")
                        choiceLabel.contains("停止執行")||choiceLabel.contains("停止执行")||choiceLabel.contains("殺死")||choiceLabel.contains("杀死") -> NativeLanguage.text(feedbackContext,"安全中止背景執行中的工作並釋放鎖定")
                        choiceLabel=="工具" -> NativeLanguage.text(feedbackContext,"壓縮檔完整性檢查與維護功能")
                        else -> ""
                    }
                    fun rowSubtitle(row:JSONObject,choiceId:String,choiceLabel:String):String =
                        row.optString("subtitle").ifEmpty{resolveSubtitle(choiceId,choiceLabel)}
                    fun submenuPriority(r:JSONObject):Int {
                        val l=r.getString("label")
                        return when{
                            // Backup heroes
                            l=="備份應用"||l=="备份应用" -> 1
                            l.contains("已更新") -> 2
                            // Remote restore heroes (stream first, then download)
                            l.contains("串流恢復")&&!l.contains("非串流") || l.contains("串流恢复")&&!l.contains("非串流") -> 1
                            l.contains("非串流恢復")||l.contains("非串流恢复") -> 2
                            // Local restore heroes
                            l=="恢復備份"||l=="恢复备份" -> 1
                            (l.contains("恢復")||l.contains("恢复"))&&(l.contains("資料夾")||l.contains("文件夹")) -> 2
                            // Network heroes
                            l.contains("進階網路")||l.contains("进阶网络") -> 1
                            l.contains("編輯遠端")||l.contains("编辑远端") -> 2
                            // Tools heroes & safe tail
                            l.contains("統計")||l.contains("统计") -> 1
                            l.contains("完整性") -> 2
                            l.contains("JSON結構")||l.contains("JSON结构") -> 3
                            l.contains("重生") -> 4
                            l.contains("轉換")||l.contains("转换") -> 5
                            l.contains("停止執行")||l.contains("停止执行")||l.contains("殺死")||l.contains("杀死") -> 99
                            else -> 50
                        }
                    }
                    fun heroAccentFor(iconKey:String,isDark:Boolean):Color = when(iconKey){
                        "restore","update","action-check","remote_stream" -> if(isDark)Color(0xFF34D399) else Color(0xFF10B981)
                        "discovery","action-wifi","backup_wifi","script-version" -> if(isDark)Color(0xFF38BDF8) else Color(0xFF0EA5E9)
                        "backup_media","media_recovery","Output_path","tools","Backup_suffix" -> if(isDark)Color(0xFFFBBF24) else Color(0xFFD97706)
                        "remote_upload_per_app","selinux","reset" -> if(isDark)Color(0xFFA78BFA) else Color(0xFF7C3AED)
                        "pc_auto_shutdown","blacklist" -> if(isDark)Color(0xFFFB7185) else Color(0xFFE11D48)
                        else -> if(isDark)Color(0xFF60A5FA) else Color(0xFF2563EB)
                    }

                    val orderedChoices=if(topLevel) {
                        val manageItems=forwardRaw.filter{it.optBoolean("usesBackupSource")}
                        val otherItems=forwardRaw.filterNot{it.optBoolean("usesBackupSource")}
                        if(manageItems.isEmpty()) forwardRaw else {
                            val toolsIdx=otherItems.indexOfFirst{it.optString("id")=="group:id:tools" || it.optString("label")=="工具"}
                            if(toolsIdx>=0) otherItems.subList(0,toolsIdx)+manageItems+otherItems.subList(toolsIdx,otherItems.size)
                            else otherItems+manageItems
                        }
                    } else forwardRaw.sortedBy(::submenuPriority)
                    val heroChoices=if(orderedChoices.size>=2) orderedChoices.take(2) else emptyList()
                    val secondaryBento=if(topLevel && orderedChoices.size>=4) orderedChoices.subList(2,4) else emptyList()
                    val listChoices=orderedChoices.drop(heroChoices.size + secondaryBento.size)

                    if(heroChoices.isNotEmpty())item("actions-card-heroes-${menu.optJSONObject("actionGroup")?.optString("label")?:"root"}"){
                        val controlText=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
                        val controlMuted=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt())
                        val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
                        val isDark=data.optBoolean("controlDark",controlText.luminance()>.5f)
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            for(r in heroChoices){
                                val choiceId=r.getString("id")
                                val choiceLabel=r.getString("label")
                                val iconKey=resolveIconKey(choiceId,choiceLabel,r.optString("iconKey"))
                                val sub=rowSubtitle(r,choiceId,choiceLabel)
                                val enabled=!r.optBoolean("disabled")
                                val hAccent=heroAccentFor(iconKey,isDark)
                                val wash=androidx.compose.ui.graphics.Brush.linearGradient(
                                    listOf(
                                        hAccent.copy(alpha=if(enabled)(if(isDark).22f else .14f) else .05f),
                                        hAccent.copy(alpha=if(enabled)(if(isDark).05f else .02f) else .01f),
                                        Color.Transparent
                                    )
                                )
                                NativeComponentCard(if(material)"material" else "miuix",cardColor,controlText,modifier=Modifier.weight(1f).fillMaxHeight(),backdrop=backdrop,miuixRadius=22.dp){
                                    Column(
                                        Modifier.fillMaxSize()
                                            .background(wash)
                                            .clickable(enabled=enabled,role=Role.Button){send("click",choiceId)}
                                            .padding(horizontal=14.dp,vertical=15.dp)
                                    ){
                                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                                            CompositionLocalProvider(LocalNativeSettingIcon provides iconKey){
                                                NativeSettingIcon(enabled=enabled,badgeSize=40.dp,iconSize=21.dp)
                                            }
                                            NativePreferenceArrow(false,controlText.copy(alpha=if(enabled).55f else .22f))
                                        }
                                        Spacer(Modifier.height(14.dp))
                                        Column(verticalArrangement=Arrangement.spacedBy(3.dp)){
                                            BasicText(
                                                choiceLabel,
                                                style=style(15,true).copy(fontWeight=FontWeight.Bold,color=controlText.copy(alpha=if(enabled)1f else .4f)),
                                                maxLines=2,
                                                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                            )
                                            if(sub.isNotEmpty()){
                                                BasicText(
                                                    sub,
                                                    style=style(12).copy(color=controlMuted.copy(alpha=if(enabled).92f else .42f)),
                                                    maxLines=3,
                                                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if(secondaryBento.isNotEmpty())item("actions-card-bento2-root"){
                        val controlText=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
                        val controlMuted=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt())
                        val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            for(r in secondaryBento){
                                val choiceId=r.getString("id")
                                val choiceLabel=r.getString("label")
                                val iconKey=resolveIconKey(choiceId,choiceLabel,r.optString("iconKey"))
                                val sub=rowSubtitle(r,choiceId,choiceLabel)
                                val enabled=!r.optBoolean("disabled")
                                NativeComponentCard(if(material)"material" else "miuix",cardColor,controlText,modifier=Modifier.weight(1f).fillMaxHeight(),backdrop=backdrop,miuixRadius=20.dp){
                                    Column(
                                        Modifier.fillMaxSize()
                                            .clickable(enabled=enabled,role=Role.Button){send("click",choiceId)}
                                            .padding(horizontal=13.dp,vertical=13.dp),
                                        verticalArrangement=Arrangement.spacedBy(7.dp)
                                    ){
                                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)){
                                            CompositionLocalProvider(LocalNativeSettingIcon provides iconKey){
                                                NativeSettingIcon(enabled=enabled,badgeSize=32.dp,iconSize=17.dp)
                                            }
                                            BasicText(
                                                choiceLabel,
                                                Modifier.weight(1f),
                                                style=style(14,true).copy(fontWeight=FontWeight.Bold,color=controlText.copy(alpha=if(enabled)1f else .4f)),
                                                maxLines=1,
                                                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                            )
                                        }
                                        if(sub.isNotEmpty()){
                                            BasicText(
                                                sub,
                                                style=style(12).copy(color=controlMuted.copy(alpha=if(enabled).88f else .42f)),
                                                maxLines=3,
                                                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if(heroChoices.isNotEmpty() && listChoices.isNotEmpty())item("actions-more-heading"){
                        BasicText(
                            NativeLanguage.text(feedbackContext,"更多功能"),
                            Modifier.padding(start=nativeHeaderInset(material),top=2.dp).semantics{heading()},
                            style=style(13,true).copy(color=text.copy(alpha=.62f))
                        )
                    }

                    if(listChoices.isNotEmpty())item("actions-card-${menu.optJSONObject("actionGroup")?.optString("label")?:"root"}"){
                        val controlText=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground",data.optLong("foreground")).toInt())
                        val controlMuted=if(material)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else Color(data.optLong("controlMuted",data.optLong("mutedColor")).toInt())
                        val cardColor=Color(data.optLong("cardColor",0xff242424L).toInt())
                        @Composable fun rowStyle(size:Int,bold:Boolean=false,muted:Boolean=false)=style(size,bold,muted).copy(color=if(muted)controlMuted else controlText)
                        val count=listChoices.size
                        NativeSettingsCard(if(material)"material" else "miuix",cardColor,controlText,backdrop=backdrop){
                            Column(Modifier.padding(horizontal=if(material)0.dp else 16.dp),verticalArrangement=Arrangement.spacedBy(if(material)2.dp else 0.dp)){
                                listChoices.forEachIndexed{i,r->
                                    val choiceId=r.getString("id")
                                    val choiceLabel=r.getString("label")
                                    val iconKey=resolveIconKey(choiceId,choiceLabel,r.optString("iconKey"))
                                    val subtitle=rowSubtitle(r,choiceId,choiceLabel)
                                    key(choiceId){
                                        if(!material && i>0)Box(Modifier.fillMaxWidth().height(1.dp).background(controlText.copy(alpha=.06f)))
                                        NativeSettingSegment(i,count){
                                            CompositionLocalProvider(LocalNativeSettingIcon provides iconKey){
                                                val enabled=!r.optBoolean("disabled")
                                                NativePreferenceRow(choiceLabel,"",subtitle,false,controlText,rowStyle(17),enabled,enabled){send("click",choiceId)}
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    if(themePage)stickyHeader("theme-glass-preview"){
                        val previewBackdrop=rememberLayerBackdrop()
                        val isLightPreview=!data.optBoolean("controlDark",text.luminance()>.5f)
                        val gradColors=if(material){
                            val c=androidx.compose.material3.MaterialTheme.colorScheme
                            listOf(c.primary,c.tertiary,c.secondary).map{col->
                                if(col.luminance()>.35f)androidx.compose.ui.graphics.lerp(col,Color(0xFF141824),.58f) else col
                            }
                        }else{
                            val mc=top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
                            listOf(mc.primary,androidx.compose.ui.graphics.lerp(mc.primary,Color(0xFF6366F1),.45f),androidx.compose.ui.graphics.lerp(mc.primary,Color(0xFF06B6D4),.55f)).map{col->
                                if(col.luminance()>.35f)androidx.compose.ui.graphics.lerp(col,Color(0xFF141824),.52f) else col
                            }
                        }
                        val previewHasWallpaper=NativeUserWallpaper.enabled&&NativeUserWallpaper.rendered!=null
                        Box(Modifier.fillMaxWidth().then(if(previewHasWallpaper)Modifier else Modifier.background(background)).padding(bottom=6.dp)){
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(if(material)16.dp else 24.dp))){
                            Box(Modifier.matchParentSize().layerBackdrop(previewBackdrop)
                                .background(androidx.compose.ui.graphics.Brush.linearGradient(gradColors))) {
                                Box(Modifier.align(Alignment.TopEnd).offset(x=24.dp,y=(-24).dp).size(110.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape).background(Color.White.copy(alpha=.22f)))
                                Box(Modifier.align(Alignment.BottomStart).offset(x=(-20).dp,y=24.dp).size(90.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape).background(Color.White.copy(alpha=.16f)))
                            }
                            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                                BasicText(NativeLanguage.text(feedbackContext,"即時液態玻璃預覽"),style=style(12,true).copy(color=Color.White.copy(alpha=.88f)))
                                LiquidButton(onClick={},backdrop=previewBackdrop,isLightTheme=isLightPreview,consumeHorizontalDrag=true,
                                    shape=RoundedCornerShape(uiStyle.buttonRadius.dp),
                                    modifier=Modifier.fillMaxWidth().heightIn(min=64.dp)){
                                    Row(Modifier.fillMaxWidth().padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                                        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha=.24f)),contentAlignment=Alignment.Center){
                                            val previewIcon=if(material)Icons.Default.Apps else MiuixIcons.GridView
                                            if(material)androidx.compose.material3.Icon(previewIcon,null,Modifier.size(20.dp),tint=Color.White)
                                            else top.yukonga.miuix.kmp.basic.Icon(previewIcon,null,Modifier.size(20.dp),tint=Color.White)
                                        }
                                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                                            BasicText(NativeLanguage.text(feedbackContext,"液態玻璃範例"),style=style(15,true).copy(color=Color.White))
                                            val blurPct=if(glassControls.blurStrength>0f&&data.optBoolean("glassBlur",true))glassControls.blurStrength.roundToInt() else 0
                                            BasicText(NativeLanguage.text(feedbackContext,"模糊 ${blurPct}% · 折射 ${glassControls.refraction.roundToInt()}% · 透明 ${glassControls.transparency.roundToInt()}%"),
                                                style=style(12).copy(color=Color.White.copy(alpha=.85f)),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                        }
                                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(Color.White.copy(alpha=.24f)).padding(horizontal=10.dp,vertical=4.dp)){
                                            BasicText(NativeLanguage.text(feedbackContext,"通透"),style=style(11,true).copy(color=Color.White))
                                        }
                                    }
                                }
                            }
                        }
                        }
                    }
                    val groups=appearanceRows.groupBy{it.optString("cardGroup","backup")}.toMutableMap()
                    if(!themePage&&!groups.containsKey("about"))groups["about"]=emptyList()
                    for((group,rows) in groups){
                        val groupHeading=if(themePage) "" else when(group){
                            "backup" -> NativeLanguage.text(feedbackContext,"備份與外觀")
                            "monitor" -> NativeLanguage.text(feedbackContext,"懸浮監控")
                            "about" -> NativeLanguage.text(feedbackContext,"資訊與除錯")
                            else -> ""
                        }
                        if(groupHeading.isNotEmpty()&&rows.isNotEmpty())item("appearance-heading-$group"){
                            BasicText(groupHeading,Modifier.padding(start=nativeHeaderInset(material),top=4.dp).semantics{heading()},
                                style=style(13,true).copy(color=text.copy(alpha=.62f)))
                        }
                        item("appearance-card-$group"){
                            val count=rows.size
                            NativeSettingsCard(if(material)"material" else "miuix",Color(data.optLong("cardColor",0xff242424L).toInt()),Color(data.optLong("controlForeground",data.optLong("foreground")).toInt()),backdrop=backdrop){
                                Column(Modifier.padding(horizontal=if(material)0.dp else 16.dp),verticalArrangement=Arrangement.spacedBy(if(material)2.dp else 0.dp)){
                                    rows.forEachIndexed{i,r->
                                        key(r.optString("id","note-$i")){
                                            DisposableEffect(r.optString("id")){onDispose{if(choosing==r.optString("id"))choosing=null}}
                                            appearanceRow(i,r,count)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if(themePage)item("theme-return"){
                        val back=menu.getJSONObject("themeBack")
                        nativeBackRowCard(back.getString("label")){send("click",back.getString("id"))}
                    }
                }
            }
        }
        val hasWallpaper=NativeUserWallpaper.enabled&&NativeUserWallpaper.rendered!=null
        if(tabs.size==4&&throughContent&&!hasWallpaper){
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(navigationInset+28.dp)
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent,background.copy(alpha=.94f),background))))
        }
        val addressNotice = menu.optJSONObject("addressChangeNotice")
        val noticeId = addressNotice?.optString("id").orEmpty()
        val noticeProtocol = addressNotice?.optString("protocol").orEmpty()
        val noticeOldIp = addressNotice?.optString("oldIp").orEmpty()
        val noticeNewIp = addressNotice?.optString("newIp").orEmpty()
        val showAddressNotice = noticeId.isNotEmpty() && noticeProtocol.isNotEmpty() && noticeOldIp.isNotEmpty() && noticeNewIp.isNotEmpty() && !themePage
        val currentAddressNoticeEpoch by rememberUpdatedState(epoch)
        LaunchedEffect(noticeId, showAddressNotice) {
            if (showAddressNotice) {
                kotlinx.coroutines.delay(6000)
                dispatch.invoke("address-change:dismiss:$noticeId", currentAddressNoticeEpoch)
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = showAddressNotice,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = with(density) { navigationHeight.toDp() }.coerceAtLeast(88.dp) + 8.dp
                )
        ) {
            val bannerBg = if (material) androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright
                else Color(data.optLong("cardColor", 0xff1e232dL).toInt())
            val bannerDark = bannerBg.luminance() < 0.5f
            val okColor = if (bannerDark) Color(0xFF34D399) else Color(0xFF059669)
            val okBg = okColor.copy(alpha = if (bannerDark) 0.16f else 0.12f)
            val bannerBorder = okColor.copy(alpha = if (bannerDark) 0.36f else 0.30f)
            val bannerShape = RoundedCornerShape(16.dp)
            val noticeText = String.format(
                java.util.Locale.ROOT,
                NativeLanguage.text(feedbackContext, "已找回原 %1\$s 裝置，IP 已從 %2\$s 更新為 %3\$s"),
                noticeProtocol, noticeOldIp, noticeNewIp
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(bannerShape)
                    .background(bannerBg)
                    .border(1.dp, bannerBorder, bannerShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(okBg),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = okColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
                BasicText(
                    text = noticeText,
                    modifier = Modifier.weight(1f),
                    style = nativeTextStyle(color = controlInk, fontSize = 13.sp, scale = scale),
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) {
                            dispatch.invoke("address-change:dismiss:$noticeId", epoch)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = NativeLanguage.text(feedbackContext, "關閉"),
                        tint = controlInk.copy(alpha = 0.62f),
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
        if(tabs.size==4) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged{navigationHeight=it.height}.padding(start=28.dp,end=28.dp,bottom=navigationBottom,top=navigationTopSpace), contentAlignment=Alignment.BottomCenter) {
            // The floating bar can cross an opaque list card or exposed wallpaper.
            // layoutInfo offsets include the list's leading content padding.
            val tabCenterFromTop=with(density){(navigationTopSpace + LiquidBottomTabsHeight / 2).roundToPx()}
            val sampleRadius=with(density){12.dp.roundToPx()}
            val overCard by remember(throughContent,lists,pager,navigationHeight,tabCenterFromTop,sampleRadius){
                derivedStateOf {
                    val layout=lists[pager.currentPage].layoutInfo
                    val center=layout.viewportEndOffset-navigationHeight+tabCenterFromTop
                    throughContent&&layout.visibleItemsInfo.any{item->
                        val key=item.key as? String
                        (key?.startsWith("info-")==true||key?.startsWith("appearance-card-")==true||key?.startsWith("actions-card-")==true||key?.startsWith("actions-back-")==true||key=="backup-stats-overview")&&
                            item.offset<center+sampleRadius&&item.offset+item.size>center-sampleRadius
                    }
                }
            }
            val ink=if(overCard||glassControls.opacity>=.5f)controlInk else text
            val navAccent=if(ink.luminance()>.5f&&tint.luminance()<.22f)androidx.compose.ui.graphics.lerp(tint,Color.White,.38f) else tint
            LiquidBottomTabs(selectedTabIndex={if(pager.isScrollInProgress)pager.targetPage else pager.settledPage},onTabSelected={if(it in 0..2)navigate(it)},backdrop=if(throughContent)navigationBackdrop else backdrop,tabsCount=4,selectableTabs=3,
                predictiveBackPosition={if(predictingBack)pager.currentPage+pager.currentPageOffsetFraction else null},
                pageDragPosition={if(pager.isScrollInProgress&&pageAnimations==0&&!predictingBack)pager.currentPage+pager.currentPageOffsetFraction else null},isLightTheme=!data.optBoolean("controlDark"),accentColor=navAccent) {
                tabs.forEachIndexed { index,tab -> LiquidBottomTab(modifier=Modifier.defaultMinSize(minWidth=76.dp).semantics{selected=index==pager.settledPage},onClick={
                    if(!tab.optBoolean("disabled")) { if(index<3)navigate(index) else dispatch.invoke(tab.getString("id"),epoch) }
                }) {
                    val selectedLayer=com.kyant.backdrop.catalog.components.LocalLiquidBottomTabSelectedLayer.current
                    val edge=(if(ink.luminance()>.5f)Color.Black else Color.White).copy(alpha=if(selectedLayer)0f else .8f*glassControls.transparency/100f)
                    val icon=if(material)when(index){0->Icons.Default.Home;1->Icons.Default.Apps;2->Icons.Default.Settings;else->Icons.Default.PowerSettingsNew} else when(index){0->MiuixIcons.Home;1->MiuixIcons.GridView;2->MiuixIcons.Settings;else->MiuixIcons.Close2}
                    val painter=rememberVectorPainter(icon)
                    val iconModifier=Modifier.size(24.dp).drawBehind {
                        if(edge.alpha>0f)translate(left=0f,top=1.dp.toPx()){
                            with(painter){draw(size,colorFilter=ColorFilter.tint(edge))}
                        }
                    }
                    if(material)androidx.compose.material3.Icon(icon,null,iconModifier,tint=ink)
                    else top.yukonga.miuix.kmp.basic.Icon(icon,null,iconModifier,tint=ink)
                    val labelShadow=if(edge.alpha>0f)Shadow(edge,Offset(0f,with(density){1.dp.toPx()}),with(density){1.5.dp.toPx()}) else null
                    BasicText(
                        tab.getString("label"),
                        style=TextStyle(color=ink,shadow=labelShadow,fontSize=(11*scale).sp,lineHeight=(14*scale).sp,fontWeight=FontWeight.Medium),
                        maxLines=1, softWrap=false, overflow=androidx.compose.ui.text.style.TextOverflow.Visible
                    )
                } }
            }
        }
        ApkReleaseDialog(apkRelease,showApkUpdateDialog,{showApkUpdateDialog=false},data.optString("uiLanguage",NativeLanguage.get()),data.optString("uiStyle"),background)
    }

}

/** Native preview only while dragging; one semantic commit when released. */
@Composable private fun NativeGlassSlider(uiStyle:String,label:String,value:Float,enabled:Boolean,visualEnabled:Boolean,tint:Color,onValue:(Float)->Unit,onDragging:(Boolean)->Unit,onCommit:()->Unit) {
    NativeMiuixSlider(label,value,enabled,visualEnabled,tint,onValue,onDragging,onCommit)
}
@Composable internal fun NativeSettingSlider(uiStyle:String,label:String,value:Float,min:Int,max:Int,enabled:Boolean,tint:Color,onValue:(Float)->Unit,onDragging:(Boolean)->Unit,onCommit:()->Unit) {
    NativeMiuixRangeSlider(label,value,min,max,enabled,enabled,tint,onValue,onDragging,onCommit)
}
