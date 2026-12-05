package io.github.yawasau.speedbackup.webview

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatPickerSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes > 0L -> "$bytes B"
    else -> ""
}

private fun formatPickerTime(epochSec: Long): String {
    if (epochSec <= 0L) return ""
    return try {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(epochSec * 1000L))
    } catch (_: Exception) { "" }
}

private fun buildFriendlyCrumbs(pagePath: String, internalLabel: String): List<Pair<String, String>> {
    val internalPrefix = "/storage/emulated/0"
    if (pagePath == internalPrefix || pagePath.startsWith("$internalPrefix/")) {
        val list = mutableListOf(internalLabel to internalPrefix)
        val tail = pagePath.removePrefix(internalPrefix).trim('/')
        if (tail.isNotEmpty()) {
            var acc = internalPrefix
            for (part in tail.split('/').filter { it.isNotEmpty() }) {
                acc += "/$part"
                list += part to acc
            }
        }
        return list
    }
    val parts = pagePath.split('/').filter { it.isNotEmpty() }
    val list = mutableListOf("/" to "/")
    var acc = ""
    for (part in parts) {
        acc += "/$part"
        list += part to acc
    }
    return list
}

/** MaterialFiles-inspired full-screen browser; all filesystem access remains in Rust syscalls. */
@Composable
fun NativePathPicker(state: JSONObject, foreground: Color, background: Color, accent: Color, uiStyle:String, reducedMotion:Boolean=false, resumed:Boolean=true, onBack:(()->Unit)?=null, delegateRootBack:Boolean=false, cardColor:Color=Color.Unspecified, controlForeground:Color=foreground, pageBackdrop:Modifier?=null, send: (String)->Unit) {
    val session=state.getString("session")
    var manageSelected by remember(session) { mutableStateOf(false) }
    var editingPath by remember(session){mutableStateOf(false)}
    var typedPath by remember(session){mutableStateOf("")}
    var filterQuery by remember(session){mutableStateOf("")}
    var creatingDir by remember(session){mutableStateOf(false)}
    var newDirName by remember(session){mutableStateOf("")}
    var menuEntry by remember(session){mutableStateOf<JSONObject?>(null)}
    var renameEntry by remember(session){mutableStateOf<JSONObject?>(null)}
    var renameText by remember(session){mutableStateOf("")}
    var deleteEntry by remember(session){mutableStateOf<JSONObject?>(null)}
    var localNotice by remember(session){mutableStateOf("")}
    val removals=remember(session) { mutableStateListOf<String>() }
    val languageContext=androidx.compose.ui.platform.LocalContext.current
    fun label(text:String)=NativeLanguage.text(languageContext,text)
    fun sendEvent(obj:JSONObject)=send("picker:"+obj.put("session",session).toString())
    fun action(kind:String,path:String="")=sendEvent(JSONObject().put("kind",kind).put("path",path))

    val selected=state.getJSONArray("selected").let { a -> (0 until a.length()).map{a.getString(it)}.toSet() }
    val entries=state.getJSONArray("entries").let { a -> (0 until a.length()).map{a.getJSONObject(it)} }.filter { state.optBoolean("files") || it.optBoolean("directory") }.distinctBy{it.getString("path")}
    val shortcuts=state.optJSONArray("shortcuts")?.let { a -> (0 until a.length()).map{a.getJSONObject(it)} } ?: emptyList()
    val showHidden=state.optBoolean("showHidden")
    val sortBy=state.optString("sortBy","name")
    val sortDesc=state.optBoolean("sortDesc")
    val loading=state.optBoolean("loading")
    val multi=state.optBoolean("multi")
    val files=state.optBoolean("files")
    val filtered=state.optBoolean("filtered")
    val preventNesting=multi&&!files&&!filtered
    fun canonicalPath(p:String):String{
        val n=p.trimEnd('/').ifEmpty{"/"}
        return when{
            n=="/sdcard" || n=="/storage/self/primary" -> "/storage/emulated/0"
            n.startsWith("/sdcard/") -> "/storage/emulated/0/"+n.removePrefix("/sdcard/")
            n.startsWith("/storage/self/primary/") -> "/storage/emulated/0/"+n.removePrefix("/storage/self/primary/")
            else -> n
        }
    }
    val selectedCanon=remember(selected){selected.map(::canonicalPath).toSet()}
    fun isPathSelected(p:String)=canonicalPath(p) in selectedCanon
    fun isCoveredByAncestor(p:String):Boolean{
        if(!preventNesting)return false
        val c=canonicalPath(p)
        return selectedCanon.any{s->c!=s && (s=="/" || c.startsWith("$s/"))}
    }
    val directory=PickerDirectory(state.optString("path"),state.optString("parent"),entries,!state.isNull("next"))
    val hasParent=directory.parent.isNotEmpty()&&directory.parent!=directory.path
    val ownsDirectoryBack=hasParent||(onBack!=null&&!delegateRootBack)
    var footerHeightPx by remember{mutableIntStateOf(0)}
    val footerPadding=maxOf(100.dp,with(androidx.compose.ui.platform.LocalDensity.current){footerHeightPx.toDp()}+8.dp)
    val loadingHeight=maxOf(32f,22f*androidx.compose.ui.platform.LocalDensity.current.fontScale).dp
    val isMaterial=LocalNativeMaterial.current
    val surfaceInk=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.onSurface else controlForeground
    val isDarkTheme=if(cardColor!=Color.Unspecified)cardColor.luminance()<.5f else surfaceInk.luminance()>.5f
    val card=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.surfaceBright else if(cardColor!=Color.Unspecified)cardColor else if(isDarkTheme)Color(0xFF1F222A) else Color.White
    val isDark=card.luminance()<.5f
    val dockBg=card
    val dockBorder=if(isDark)Color.White.copy(alpha=.12f) else Color.Black.copy(alpha=.07f)
    val confirmEnabled=!loading&&(!filtered||selected.isNotEmpty())
    val confirmBg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.primary else accent
    val confirmFg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.onPrimary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onPrimary
    val hintText=state.optString("selectionHint").ifEmpty{label("已選")+" ${selected.size} "+label("個")}
    val hasWallpaper=NativeUserWallpaper.enabled&&NativeUserWallpaper.rendered!=null
    val shellBgModifier=if(hasWallpaper&&pageBackdrop!=null)pageBackdrop else Modifier.background(background)
    val headerInset=nativeHeaderInset(isMaterial)
    val uiStyleSpec=nativeUiStyle()
    val uiScale=LocalNativeUiScale.current
    val dialogInk=surfaceInk
    val dialogMuted=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else surfaceInk.copy(alpha=.62f)
    val dialogFieldBg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest else if(isDark)Color(0xFF2B2F3A) else Color(0xFFF2F3F5)
    val bannerNotice=localNotice.ifEmpty{state.optString("notice")}

    LaunchedEffect(directory.path) { filterQuery = ""; localNotice = "" }

    @Composable
    fun PickerPageShell(pagePath:String,showManaged:Boolean,body:@Composable ColumnScope.()->Unit) {
        Box(Modifier.fillMaxSize().then(shellBgModifier).clickable(interactionSource=null,indication=null){}) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                // Header
                Column(Modifier.fillMaxWidth().padding(start=nativeListSideMargin+headerInset,end=nativeListSideMargin+headerInset,top=8.dp,bottom=6.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth().offset(x=(-12).dp),verticalAlignment=Alignment.CenterVertically) {
                        NativeBackButton(label("取消路徑選擇"),foreground){action("cancel")}
                        BasicText(label(state.optString("title")),Modifier.weight(1f),style=nativeTextStyle(color=foreground,fontSize=uiStyleSpec.titleSize.sp,fontWeight=uiStyleSpec.titleWeight))
                        if(!filtered&&!showManaged&&pagePath.startsWith("/")){
                            Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if(hasWallpaper)card else accent.copy(alpha=.14f))
                                .clickable(enabled=!loading,role=Role.Button){newDirName="";creatingDir=true}
                                .padding(horizontal=10.dp,vertical=6.dp)){
                                BasicText(label("＋ 新建"),style=nativeTextStyle(color=accent,fontSize=12.sp,fontWeight=FontWeight.SemiBold),maxLines=1)
                            }
                        }
                    }
                }

                // Storage & Quick Shortcuts Strip (scrollable)
                val chipShape=RoundedCornerShape(12.dp)
                val activeBg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer else accent.copy(alpha=.15f)
                val activeFg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer else accent
                val activeBorder=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.primary.copy(alpha=.4f) else accent.copy(alpha=.35f)
                val idleBg=card
                val idleFg=if(isMaterial)androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant else surfaceInk.copy(alpha=.82f)
                @Composable fun quickChip(text:String,active:Boolean,onClick:()->Unit){
                    Box(Modifier.clip(chipShape).background(if(active)activeBg else idleBg)
                        .then(if(active)Modifier.border(1.dp,activeBorder,chipShape) else Modifier)
                        .clickable(enabled=!loading,role=Role.Button,onClick=onClick)
                        .padding(horizontal=11.dp,vertical=7.dp),contentAlignment=Alignment.Center){
                        BasicText(text,style=nativeTextStyle(color=if(active)activeFg else idleFg,fontSize=12.sp,fontWeight=if(active)FontWeight.SemiBold else FontWeight.Medium),maxLines=1)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal=nativeListSideMargin).horizontalScroll(androidx.compose.foundation.rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(shortcuts.isNotEmpty()){
                        for(sc in shortcuts){
                            val sp=sc.optString("path")
                            val sl=sc.optString("label")
                            val isActive=pagePath==sp || (sp!="/" && pagePath.startsWith("$sp/") && shortcuts.none{other->val op=other.optString("path"); op.length>sp.length && (pagePath==op||pagePath.startsWith("$op/"))})
                            quickChip(label(sl),isActive){manageSelected=false;removals.clear();action("open",sp)}
                        }
                    }else{
                        val inInternal=pagePath=="/sdcard"||pagePath.startsWith("/sdcard/")||pagePath.startsWith("/storage/emulated/")
                        quickChip(label("內部儲存"),inInternal){manageSelected=false;removals.clear();action("open","/sdcard")}
                    }
                    quickChip(label("根目錄"),pagePath=="/"){manageSelected=false;removals.clear();action("open","/")}
                    quickChip(label("輸入路徑"),editingPath){if(!editingPath)typedPath=pagePath;editingPath=!editingPath}
                }

                // Friendly Interactive Breadcrumb Bar (shown when 1+ level deep)
                if(pagePath.startsWith("/")&&!showManaged){
                    val internalLabel=label("內部儲存")
                    val crumbs=remember(pagePath,internalLabel){ buildFriendlyCrumbs(pagePath,internalLabel) }
                    if(crumbs.size>1){
                        val crumbScroll=androidx.compose.foundation.rememberScrollState()
                        LaunchedEffect(pagePath){crumbScroll.scrollTo(crumbScroll.maxValue)}
                        Row(Modifier.fillMaxWidth().padding(horizontal=nativeListSideMargin,vertical=6.dp).horizontalScroll(crumbScroll),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
                            crumbs.forEachIndexed { idx,(seg,segPath) ->
                                val isLast=idx==crumbs.lastIndex
                                if(idx>0)BasicText("›",style=nativeTextStyle(color=foreground.copy(alpha=.42f),fontSize=14.sp,fontWeight=FontWeight.Medium,scale=uiScale))
                                Box(Modifier.clip(RoundedCornerShape(8.dp))
                                    .background(if(isLast)activeBg else idleBg)
                                    .clickable(enabled=!loading&&!isLast){manageSelected=false;removals.clear();action("open",segPath)}
                                    .padding(horizontal=9.dp,vertical=4.dp)){
                                    BasicText(seg,style=nativeTextStyle(color=if(isLast)activeFg else idleFg,fontSize=12.sp,fontWeight=if(isLast)FontWeight.SemiBold else FontWeight.Normal,scale=uiScale),maxLines=1)
                                }
                            }
                        }
                    }else{
                        Spacer(Modifier.height(6.dp))
                    }
                }

                // Search + Sort + Hidden Files Toolbar
                if(!filtered&&!showManaged){
                    Row(Modifier.fillMaxWidth().padding(horizontal=nativeListSideMargin,vertical=2.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(idleBg).padding(horizontal=10.dp,vertical=7.dp)){
                            Row(verticalAlignment=Alignment.CenterVertically){
                                BasicTextField(
                                    value=filterQuery,
                                    onValueChange={if(it.length<=128 && it.none(Char::isISOControl))filterQuery=it},
                                    singleLine=true,
                                    textStyle=nativeTextStyle(color=surfaceInk,fontSize=12.sp),
                                    cursorBrush=SolidColor(accent),
                                    modifier=Modifier.weight(1f),
                                    decorationBox={inner->
                                        Box{
                                            if(filterQuery.isEmpty())BasicText(label("篩選目前目錄…"),style=nativeTextStyle(color=surfaceInk.copy(alpha=.48f),fontSize=12.sp),maxLines=1,overflow=TextOverflow.Ellipsis)
                                            inner()
                                        }
                                    }
                                )
                                if(filterQuery.isNotEmpty()){
                                    BasicText("✕",Modifier.clickable(role=Role.Button){filterQuery=""}.semantics{contentDescription=label("清除篩選")}.padding(start=8.dp,end=2.dp,top=4.dp,bottom=4.dp),style=nativeTextStyle(color=surfaceInk.copy(alpha=.6f),fontSize=12.sp))
                                }
                            }
                        }
                        var sortMenuOpen by remember{mutableStateOf(false)}
                        val sortCurrentKey="$sortBy:${if(sortDesc)"desc" else "asc"}"
                        val sortOptions=remember(NativeLanguage.get()){listOf(
                            JSONObject().put("value","name:asc").put("label",label("名稱 A → Z")),
                            JSONObject().put("value","name:desc").put("label",label("名稱 Z → A")),
                            JSONObject().put("value","mtime:desc").put("label",label("修改時間（新 → 舊）")),
                            JSONObject().put("value","mtime:asc").put("label",label("修改時間（舊 → 新）")),
                            JSONObject().put("value","size:desc").put("label",label("大小（大 → 小）")),
                            JSONObject().put("value","size:asc").put("label",label("大小（小 → 大）"))
                        )}
                        val sortLabel=when(sortBy){
                            "mtime"->label("時間")+(if(sortDesc)" ↓" else " ↑")
                            "size"->label("大小")+(if(sortDesc)" ↓" else " ↑")
                            else->label("名稱")+(if(sortDesc)" ↓" else " ↑")
                        }
                        Box{
                            quickChip("$sortLabel ▾",sortBy!="name"||sortDesc){sortMenuOpen=true}
                            NativeSelectionPopup(sortMenuOpen,uiStyle,sortOptions,sortCurrentKey,surfaceInk,card,accent,{sortMenuOpen=false}){ chosen ->
                                val parts=chosen.split(":")
                                val nextBy=parts.getOrElse(0){"name"}
                                val nextDesc=parts.getOrElse(1){"asc"}=="desc"
                                sortMenuOpen=false
                                sendEvent(JSONObject().put("kind","sort").put("sortBy",nextBy).put("sortDesc",nextDesc))
                            }
                        }
                        quickChip(label("隱藏檔"),showHidden){action("toggle-hidden")}
                    }
                }

                if(editingPath){
                    Row(Modifier.fillMaxWidth().padding(horizontal=nativeListSideMargin,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        val hint=label("絕對路徑")
                        BasicTextField(value=typedPath,onValueChange={if(it.length<=4096 && it.none(Char::isISOControl))typedPath=it},
                            singleLine=true,textStyle=nativeTextStyle(color=surfaceInk),cursorBrush=SolidColor(accent),
                            modifier=Modifier.weight(1f).background(card,RoundedCornerShape(12.dp)).padding(12.dp).semantics{contentDescription=hint},
                            decorationBox={inner->Box{if(typedPath.isEmpty())BasicText(hint,style=nativeTextStyle(color=surfaceInk.copy(alpha=.6f)));inner()}})
                        NativeDialogButton(label("開啟"),uiStyle,surfaceInk,card,nativeTextStyle(fontSize=14.sp),!loading&&typedPath.startsWith("/")){
                            manageSelected=false;removals.clear();editingPath=false;action("open-path",typedPath)
                        }
                    }
                }
                if(loading || (filtered&&directory.hasMore)){
                    Box(Modifier.fillMaxWidth().height(loadingHeight).padding(horizontal=16.dp),contentAlignment=Alignment.CenterStart){
                        NativeLoadingStatus(label("讀取資料夾…"),uiStyle,foreground.copy(alpha=.65f),accent,nativeTextStyle(fontSize=13.sp),resumed&&!reducedMotion)
                    }
                }
                if(bannerNotice.isNotEmpty()){
                    Box(Modifier.padding(horizontal=nativeListSideMargin,vertical=3.dp)){
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF10B981).copy(alpha=.16f)).padding(horizontal=12.dp,vertical=8.dp)){
                            BasicText(bannerNotice,style=nativeTextStyle(color=if(isDark)Color(0xFF34D399) else Color(0xFF059669),fontSize=12.sp,fontWeight=FontWeight.Medium),maxLines=2)
                        }
                    }
                }
                if(state.optString("error").isNotEmpty()) Box(Modifier.padding(horizontal=nativeListSideMargin,vertical=4.dp)){
                    NativeComponentCard(uiStyle,card,surfaceInk){
                        BasicText(label("無法讀取：")+state.optString("error"),Modifier.fillMaxWidth().padding(14.dp),style=nativeTextStyle(color=surfaceInk,fontSize=13.sp))
                    }
                }
                if(!filtered)Box(Modifier.padding(horizontal=nativeListSideMargin,vertical=4.dp)){
                    NativeComponentCard(uiStyle,card,surfaceInk){
                        Box(Modifier.padding(horizontal=if(isMaterial)0.dp else 16.dp)){
                            NativeDialogButton(label(if(showManaged) "返回資料夾" else "管理已選路徑")+" (${selected.size})",uiStyle,surfaceInk,card,nativeTextStyle(fontSize=15.sp),modifier=Modifier.fillMaxWidth(),centered=false,navigation=true){manageSelected=!manageSelected;removals.clear()}
                        }
                    }
                }
                body()
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .then(if(hasWallpaper)Modifier else Modifier.background(Brush.verticalGradient(listOf(Color.Transparent,background.copy(alpha=.96f),background))))
                .onSizeChanged{footerHeightPx=it.height}
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start=16.dp,end=16.dp,top=14.dp,bottom=12.dp)) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
                    .background(dockBg)
                    .border(1.dp,dockBorder,RoundedCornerShape(999.dp))
                    .padding(start=18.dp,end=10.dp,top=10.dp,bottom=10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    BasicText(hintText,Modifier.weight(1f),
                        style=nativeTextStyle(color=surfaceInk,fontSize=13.sp,fontWeight=FontWeight.Medium),
                        maxLines=2,overflow=TextOverflow.Ellipsis)
                    Box(Modifier.clip(RoundedCornerShape(999.dp))
                        .background(confirmBg.copy(alpha=if(confirmEnabled)1f else .4f))
                        .clickable(enabled=confirmEnabled,role=Role.Button){action("confirm")}
                        .padding(horizontal=18.dp,vertical=10.dp),contentAlignment=Alignment.Center) {
                        BasicText(label("確認選擇"),style=nativeTextStyle(color=confirmFg.copy(alpha=if(confirmEnabled)1f else .7f),fontSize=14.sp,fontWeight=FontWeight.SemiBold),maxLines=1)
                    }
                }
            }
        }
    }

    // Create Folder Dialog
    NativeComponentDialog(creatingDir,uiStyle,background,surfaceInk,{creatingDir=false},{}){
        Column(Modifier.fillMaxWidth().padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
            BasicText(label("新建資料夾"),style=nativeTextStyle(color=dialogInk,fontSize=18.sp,fontWeight=FontWeight.Bold,scale=uiScale))
            BasicTextField(
                value=newDirName,
                onValueChange={if(it.length<=128 && it.none(Char::isISOControl))newDirName=it},
                singleLine=true,
                textStyle=nativeTextStyle(color=dialogInk,fontSize=15.sp,scale=uiScale),
                cursorBrush=SolidColor(accent),
                modifier=Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(dialogFieldBg).padding(12.dp),
                decorationBox={inner->Box{if(newDirName.isEmpty())BasicText(label("輸入資料夾名稱"),style=nativeTextStyle(color=dialogMuted,fontSize=15.sp,scale=uiScale));inner()}}
            )
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                NativeDialogButton(label("取消"),uiStyle,dialogInk,dialogFieldBg,nativeTextStyle(fontSize=14.sp,scale=uiScale),true,Modifier.weight(1f)){creatingDir=false}
                NativeDialogButton(label("建立"),uiStyle,accent,dialogFieldBg,nativeTextStyle(fontSize=14.sp,fontWeight=FontWeight.SemiBold,scale=uiScale),newDirName.trim().isNotEmpty(),Modifier.weight(1f),primary=true){
                    val n=newDirName.trim();creatingDir=false;sendEvent(JSONObject().put("kind","mkdir").put("name",n))
                }
            }
        }
    }

    // Folder Action Sheet Dialog (Copy path / Rename / Delete empty folder)
    val currentMenu=menuEntry
    NativeComponentDialog(currentMenu!=null,uiStyle,background,surfaceInk,{menuEntry=null},{}){
        if(currentMenu!=null){
            val ep=currentMenu.getString("path")
            val en=currentMenu.getString("name")
            Column(Modifier.fillMaxWidth().padding(24.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                BasicText(en,style=nativeTextStyle(color=dialogInk,fontSize=18.sp,fontWeight=FontWeight.Bold,scale=uiScale),maxLines=2,overflow=TextOverflow.Ellipsis)
                BasicText(ep,style=nativeTextStyle(color=dialogMuted,fontSize=12.sp,scale=uiScale),maxLines=2,overflow=TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                NativeDialogButton(label("複製完整路徑"),uiStyle,dialogInk,dialogFieldBg,nativeTextStyle(fontSize=15.sp,scale=uiScale),true,Modifier.fillMaxWidth()){
                    val cm=languageContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("path",ep))
                    localNotice=label("已複製路徑：")+ep
                    menuEntry=null
                }
                NativeDialogButton(label("重新命名"),uiStyle,dialogInk,dialogFieldBg,nativeTextStyle(fontSize=15.sp,scale=uiScale),true,Modifier.fillMaxWidth()){
                    renameText=en;renameEntry=currentMenu;menuEntry=null
                }
                NativeDialogButton(label("刪除空資料夾"),uiStyle,Color(0xFFEF4444),dialogFieldBg,nativeTextStyle(fontSize=15.sp,scale=uiScale),true,Modifier.fillMaxWidth(),destructive=true){
                    deleteEntry=currentMenu;menuEntry=null
                }
                NativeDialogButton(label("取消"),uiStyle,dialogMuted,dialogFieldBg,nativeTextStyle(fontSize=14.sp,scale=uiScale),true,Modifier.fillMaxWidth()){menuEntry=null}
            }
        }
    }

    // Rename Dialog
    val currentRename=renameEntry
    NativeComponentDialog(currentRename!=null,uiStyle,background,surfaceInk,{renameEntry=null},{}){
        if(currentRename!=null){
            val ep=currentRename.getString("path")
            Column(Modifier.fillMaxWidth().padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                BasicText(label("重新命名"),style=nativeTextStyle(color=dialogInk,fontSize=18.sp,fontWeight=FontWeight.Bold,scale=uiScale))
                BasicTextField(
                    value=renameText,
                    onValueChange={if(it.length<=128 && it.none(Char::isISOControl))renameText=it},
                    singleLine=true,
                    textStyle=nativeTextStyle(color=dialogInk,fontSize=15.sp,scale=uiScale),
                    cursorBrush=SolidColor(accent),
                    modifier=Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(dialogFieldBg).padding(12.dp)
                )
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                    NativeDialogButton(label("取消"),uiStyle,dialogInk,dialogFieldBg,nativeTextStyle(fontSize=14.sp,scale=uiScale),true,Modifier.weight(1f)){renameEntry=null}
                    NativeDialogButton(label("確認"),uiStyle,accent,dialogFieldBg,nativeTextStyle(fontSize=14.sp,fontWeight=FontWeight.SemiBold,scale=uiScale),renameText.trim().isNotEmpty(),Modifier.weight(1f),primary=true){
                        val n=renameText.trim();renameEntry=null;sendEvent(JSONObject().put("kind","rename").put("path",ep).put("name",n))
                    }
                }
            }
        }
    }

    // Confirm Delete Empty Folder Dialog
    val currentDelete=deleteEntry
    NativeComponentDialog(currentDelete!=null,uiStyle,background,surfaceInk,{deleteEntry=null},{}){
        if(currentDelete!=null){
            val ep=currentDelete.getString("path")
            val en=currentDelete.getString("name")
            Column(Modifier.fillMaxWidth().padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                BasicText(label("刪除空資料夾"),style=nativeTextStyle(color=dialogInk,fontSize=18.sp,fontWeight=FontWeight.Bold,scale=uiScale))
                BasicText("${label("確定刪除空資料夾")}「$en」？\n${label("若資料夾非空，系統將安全拒絕刪除。")}",style=nativeTextStyle(color=dialogMuted,fontSize=13.sp,scale=uiScale))
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                    NativeDialogButton(label("取消"),uiStyle,dialogInk,dialogFieldBg,nativeTextStyle(fontSize=14.sp,scale=uiScale),true,Modifier.weight(1f)){deleteEntry=null}
                    NativeDialogButton(label("刪除"),uiStyle,Color(0xFFEF4444),dialogFieldBg,nativeTextStyle(fontSize=14.sp,fontWeight=FontWeight.SemiBold,scale=uiScale),true,Modifier.weight(1f),destructive=true){
                        deleteEntry=null;sendEvent(JSONObject().put("kind","rmdir").put("path",ep))
                    }
                }
            }
        }
    }

    NativeNavHost(if(manageSelected)"selected" else "directory",manageSelected,reducedMotion,
        modifier=Modifier.fillMaxSize(),
        backRoute=if(manageSelected)"directory" else "",previewBack=true,root=!manageSelected,
        boundaryBack=manageSelected,
        onBack={if(manageSelected){manageSelected=false;removals.clear()}else if(onBack!=null)onBack()else send("back")}) { showManaged ->
        if(showManaged) {
            PickerPageShell(directory.path,showManaged=true) {
                LazyColumn(state=rememberResumeList(state.optString("resumeSession"),"picker:selected:"+state.optString("title")),modifier=Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(start=nativeListSideMargin,end=nativeListSideMargin,top=8.dp,bottom=8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    items(selected.toList(),key={it}) { path ->
                        fun toggle(){if(path in removals)removals.remove(path)else removals.add(path)}
                        PickerRow(path.substringAfterLast('/').ifEmpty{path},path,!files,false,path in removals,manageSelected,surfaceInk,card,accent,uiStyle,label("選取"),label("開啟資料夾"),label("備份集"),{toggle()},{toggle()},showArrow=false)
                    }
                    item {
                        val removeSelected={
                            send("picker:"+JSONObject().put("session",session).put("kind","remove").put("revision",state.optInt("selectionRevision")).put("indices",org.json.JSONArray(selected.toList().mapIndexedNotNull { index,path -> if(path in removals)index else null })).toString());removals.clear()
                        }
                        NativeDialogButton(label("移除勾選路徑")+" (${removals.size})",uiStyle,accent,card,nativeTextStyle(fontSize=16.sp),manageSelected&&removals.isNotEmpty(),Modifier.fillMaxWidth(),onClick=removeSelected)
                    }
                    item { Spacer(Modifier.height(footerPadding)) }
                }
            }
        } else NativeNavHost(directory.path,directory,reducedMotion,Modifier.fillMaxSize(),
            backRoute=directory.parent.takeIf{it!=directory.path}.orEmpty(),previewBack=!loading,
            root=!hasParent,boundaryBack=ownsDirectoryBack,
            onBack={if(onBack!=null)onBack()else send("back")}) { listing ->
            val active=!manageSelected&&!loading&&listing.path==directory.path
            val visibleEntries=remember(listing.entries,filterQuery){
                val q=filterQuery.trim()
                if(q.isEmpty()) listing.entries else listing.entries.filter{it.getString("name").contains(q,ignoreCase=true)}
            }
            PickerPageShell(listing.path,showManaged=false) {
                LazyColumn(state=rememberResumeList(state.optString("resumeSession"),"picker:path:"+listing.path,!loading),modifier=Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(start=nativeListSideMargin,end=nativeListSideMargin,top=6.dp,bottom=footerPadding),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    if(!files&&!filtered&&listing.path.isNotEmpty()) item {
                        val curCovered=isCoveredByAncestor(listing.path)
                        val curSelected=isPathSelected(listing.path)
                        val curSub=if(curCovered)"${listing.path} · ${label("已由上層涵蓋")}" else listing.path
                        PickerRow(label("選擇目前資料夾"),curSub,true,false,curSelected||curCovered,active&&!curCovered,surfaceInk,card,accent,uiStyle,label("選取"),label("開啟資料夾"),label("備份集"),{action("select",listing.path)},{action("select",listing.path)},showArrow=false)
                    }
                    if(listing.parent.isNotEmpty()&&listing.parent!=listing.path) item {
                        PickerRow(label("上一層"),listing.parent,true,false,null,active,surfaceInk,card,accent,uiStyle,label("選取"),label("開啟資料夾"),label("備份集"),{action("open",listing.parent)},{},returnArrow=true)
                    }
                    items(visibleEntries,key={it.getString("path")}) { entry ->
                        val path=entry.getString("path")
                        val isDirectory=entry.optBoolean("directory")
                        val isBackupSet=entry.optBoolean("backupSet")
                        val sz=formatPickerSize(entry.optLong("size",0L))
                        val mt=formatPickerTime(entry.optLong("mtime",0L))
                        val entrySelected=isPathSelected(path)
                        val coveredByParent=isDirectory&&isCoveredByAncestor(path)
                        val lockedOpen=preventNesting&&isDirectory&&(entrySelected||coveredByParent)
                        val metaLine=listOf(
                            if(coveredByParent)label("已由上層涵蓋") else if(preventNesting&&entrySelected)label("已整夾選取") else "",
                            sz,mt
                        ).filter{it.isNotEmpty()}.joinToString(" · ")
                        PickerRow(
                            name=entry.getString("name"),
                            subtitle=metaLine,
                            directory=isDirectory,
                            backupSet=isBackupSet,
                            checked=if(isDirectory!=files)(entrySelected||coveredByParent) else null,
                            enabled=active&&(isDirectory||files)&&!coveredByParent,
                            foreground=surfaceInk,
                            card=card,
                            accent=accent,
                            uiStyle=uiStyle,
                            selectLabel=label("選取"),
                            openLabel=label("開啟資料夾"),
                            backupBadgeLabel=label("備份集"),
                            open={
                                if(filtered)action("select",path)
                                else if(lockedOpen)localNotice=label("已選取整個資料夾，取消勾選後即可進入")
                                else if(isDirectory)action("open",path)
                                else if(files)action("select",path)
                            },
                            toggle={action("select",path)},
                            onMore=if(isDirectory&&!filtered&&!coveredByParent)({menuEntry=entry}) else null,
                            showArrow=isDirectory&&!filtered&&!lockedOpen
                        )
                    }
                    if(listing.hasMore&&!filtered) item {NativeDialogButton(label("載入更多"),uiStyle,accent,card,nativeTextStyle(fontSize=16.sp),active,Modifier.fillMaxWidth()){action("more")} }
                    if(visibleEntries.isEmpty()&&!listing.hasMore&&!loading&&state.optString("error").isEmpty()) item {
                        NativeComponentCard(uiStyle,card,surfaceInk){
                            BasicText(label(if(filterQuery.isNotBlank())"沒有符合「$filterQuery」的項目" else if(filtered)"此路徑不含備份資料夾" else "這個資料夾沒有符合的項目"),Modifier.fillMaxWidth().padding(16.dp),style=nativeTextStyle(color=dialogMuted,fontSize=14.sp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerRow(
    name:String,
    subtitle:String,
    directory:Boolean,
    backupSet:Boolean,
    checked:Boolean?,
    enabled:Boolean,
    foreground:Color,
    card:Color,
    accent:Color,
    uiStyle:String,
    selectLabel:String,
    openLabel:String,
    backupBadgeLabel:String,
    open:()->Unit,
    toggle:()->Unit,
    onMore:(()->Unit)?=null,
    showArrow:Boolean=directory,
    returnArrow:Boolean=false
) {
    val isDark=foreground.luminance()>.5f
    val uiScale=LocalNativeUiScale.current
    val badgeBg=if(LocalNativeMaterial.current)androidx.compose.material3.MaterialTheme.colorScheme.tertiaryContainer else Color(0xFF10B981).copy(alpha=.16f)
    val badgeFg=if(LocalNativeMaterial.current)androidx.compose.material3.MaterialTheme.colorScheme.onTertiaryContainer else if(isDark)Color(0xFF34D399) else Color(0xFF059669)
    val iconKey=when{
        backupSet -> "backup"
        directory -> "Output_path"
        else -> "logs"
    }
    val rowClick=if(directory)open else if(checked!=null)toggle else open
    NativeComponentCard(uiStyle,card,foreground) { Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
        CompositionLocalProvider(LocalNativeSettingIcon provides iconKey) {
        if(LocalNativeMaterial.current)androidx.compose.material3.ListItem(
            content={
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    androidx.compose.material3.Text(name,Modifier.weight(1f,fill=false),maxLines=1,overflow=TextOverflow.Ellipsis,style=androidx.compose.material3.MaterialTheme.typography.bodyLarge.copy(fontSize=androidx.compose.material3.MaterialTheme.typography.bodyLarge.fontSize*uiScale))
                    if(backupSet)Box(Modifier.clip(RoundedCornerShape(999.dp)).background(badgeBg).padding(horizontal=7.dp,vertical=2.dp)){
                        BasicText(backupBadgeLabel,style=nativeTextStyle(color=badgeFg,fontSize=10.sp,fontWeight=FontWeight.SemiBold,scale=uiScale),maxLines=1)
                    }
                }
            },
            supportingContent=if(subtitle.isEmpty())null else {{androidx.compose.material3.Text(subtitle,maxLines=1,overflow=TextOverflow.Ellipsis,style=androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(fontSize=androidx.compose.material3.MaterialTheme.typography.bodySmall.fontSize*uiScale))}},
            leadingContent=nativeSettingIconSlot(enabled),
            verticalAlignment=Alignment.CenterVertically,
            colors=androidx.compose.material3.ListItemDefaults.colors(containerColor=Color.Transparent,
                contentColor=androidx.compose.material3.MaterialTheme.colorScheme.onSurface.copy(alpha=if(enabled)1f else .38f),
                supportingContentColor=androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=if(enabled)1f else .38f)),
            modifier=Modifier.weight(1f).clickable(enabled=enabled,onClick=rowClick))
        else Row(Modifier.weight(1f).clickable(enabled=enabled,role=Role.Button,onClick=rowClick).padding(start=14.dp,top=10.dp,bottom=10.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
            nativeSettingIconSlot(enabled)?.invoke()
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    BasicText(name,Modifier.weight(1f,fill=false),style=nativeTextStyle(color=foreground.copy(alpha=if(enabled)1f else .4f),fontSize=15.sp,fontWeight=FontWeight.Medium,scale=uiScale),maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(backupSet)Box(Modifier.clip(RoundedCornerShape(999.dp)).background(badgeBg).padding(horizontal=7.dp,vertical=2.dp)){
                        BasicText(backupBadgeLabel,style=nativeTextStyle(color=badgeFg,fontSize=10.sp,fontWeight=FontWeight.SemiBold,scale=uiScale),maxLines=1)
                    }
                }
                if(subtitle.isNotEmpty()){
                    BasicText(subtitle,style=nativeTextStyle(color=foreground.copy(alpha=if(enabled).58f else .3f),fontSize=12.sp,scale=uiScale),maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        }
        if(onMore!=null){
            val moreCtx=androidx.compose.ui.platform.LocalContext.current
            Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled=enabled,role=Role.Button,onClick=onMore).semantics{contentDescription="${NativeLanguage.text(moreCtx,"更多操作")} $name"}.sizeIn(minWidth=48.dp,minHeight=48.dp),contentAlignment=Alignment.Center){
                BasicText("⋮",style=nativeTextStyle(color=foreground.copy(alpha=if(enabled).65f else .3f),fontSize=18.sp,fontWeight=FontWeight.Bold))
            }
        }
        if(checked!=null)Box(Modifier.toggleable(value=checked,enabled=enabled,role=Role.Checkbox,onValueChange={toggle()}).semantics{contentDescription="$selectLabel $name"}.sizeIn(minWidth=48.dp,minHeight=48.dp).padding(10.dp),contentAlignment=Alignment.Center) {
            if(LocalNativeMaterial.current)androidx.compose.material3.Checkbox(checked=checked,onCheckedChange=null,enabled=enabled,modifier=Modifier.clearAndSetSemantics{})
            else top.yukonga.miuix.kmp.basic.Checkbox(
            state=if(checked)androidx.compose.ui.state.ToggleableState.On else androidx.compose.ui.state.ToggleableState.Off,
            onClick=null,enabled=enabled,modifier=Modifier.drawBehind { if(!checked)drawCircle(foreground.copy(alpha=if(enabled) .6f else .3f),radius=(size.minDimension/2-1.dp.toPx()).coerceAtLeast(0f),style=Stroke(2.dp.toPx())) }.clearAndSetSemantics{},
            colors=top.yukonga.miuix.kmp.basic.CheckboxColors(Color.White,foreground.copy(alpha=.5f),Color.White.copy(alpha=.4f),foreground.copy(alpha=.2f),accent,Color.Transparent,accent.copy(alpha=.4f),Color.Transparent))
        }
        if(showArrow)NativeDialogButton("",uiStyle,foreground,Color.Transparent,nativeTextStyle(fontSize=24.sp),enabled,Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics{contentDescription="$openLabel $name"},navigation=true,returnArrow=returnArrow,onClick=open)
    }
}

}

private data class PickerDirectory(val path:String,val parent:String,val entries:List<JSONObject>,val hasMore:Boolean)
