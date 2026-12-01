package io.github.yawasau.speedbackup.webview

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import android.text.format.Formatter
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal data class ApkRelease(val build:Int,val notes:String,val url:String,val sizeBytes:Long=0L)
private const val repo = "YAWAsau/backup_script"
private val apkName = Regex("""SpeedBackup-v([0-9]+)\.apk""", RegexOption.IGNORE_CASE)

internal fun newerApk(release:JSONObject, installed:Int):ApkRelease? {
    if(release.optBoolean("draft") || release.optBoolean("prerelease")) return null
    val tag = release.optString("tag_name")
    val assets = release.optJSONArray("assets") ?: return null
    return (0 until assets.length()).mapNotNull { index ->
        val asset = assets.optJSONObject(index) ?: return@mapNotNull null
        val name = asset.optString("name")
        if(!name.endsWith(".apk",ignoreCase=true) || '/' in name || '\\' in name) return@mapNotNull null
        val version = apkName.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""v([0-9]+)""",RegexOption.IGNORE_CASE).matchEntire(tag)?.groupValues?.get(1)?.toIntOrNull()
            ?: return@mapNotNull null
        val url = asset.optString("browser_download_url")
        val uri = Uri.parse(url)
        val path = listOf("YAWAsau","backup_script","releases","download",tag,name)
        if(version <= installed || uri.scheme!="https" || uri.encodedAuthority!="github.com" || uri.pathSegments!=path || uri.query!=null || uri.fragment!=null) null
        else ApkRelease(version,release.optString("body").take(32768),url,asset.optLong("size",0L).coerceAtLeast(0L))
    }.maxByOrNull { it.build }
}

internal object ApkReleaseFeed {
    private const val CHECK_COOLDOWN_MS = 30L * 1000L
    private val lock=Mutex()
    private val manualChecking=AtomicBoolean(false)
    @Volatile private var lastCheckedAtMs=0L
    val latest=MutableStateFlow<ApkRelease?>(null)
    fun needsCheck():Boolean {
        val last=lastCheckedAtMs
        return last==0L || SystemClock.elapsedRealtime()-last>=CHECK_COOLDOWN_MS
    }
    suspend fun read(context:Context, force:Boolean=false):ApkRelease? = lock.withLock {
        val prefs = context.getSharedPreferences("apk-release-feed",Context.MODE_PRIVATE)
        val cachedValid = prefs.getString("release",null)?.let { raw ->
            runCatching {
                val info=JSONObject(raw)
                require(info.has("assets") && info.has("tag_name"))
                raw
            }.getOrNull()
        }
        if(cachedValid==null && (prefs.contains("release") || prefs.contains("etag"))) {
            prefs.edit().remove("release").remove("etag").apply()
        }
        if(force || needsCheck()) {
            var request:HttpURLConnection?=null
            try {
                val conn = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                request = conn
                conn.connectTimeout=5000
                conn.readTimeout=7000
                conn.setRequestProperty("Accept","application/vnd.github+json")
                if(cachedValid!=null) {
                    prefs.getString("etag",null)?.takeIf{it.isNotBlank()}?.let{
                        conn.setRequestProperty("If-None-Match",it)
                    }
                }
                when(conn.responseCode) {
                    200 -> {
                        val body=conn.inputStream.bufferedReader().use { reader ->
                            val buffer=CharArray(4096)
                            buildString {
                                while(true) {
                                    val count=reader.read(buffer)
                                    if(count<0)break
                                    require(length+count<=512*1024)
                                    append(buffer,0,count)
                                }
                            }
                        }
                        val info=JSONObject(body)
                        require(info.has("assets") && info.has("tag_name"))
                        val edit=prefs.edit().putString("release",body)
                        val etag=conn.getHeaderField("ETag")?.takeIf{it.isNotBlank()}
                        if(etag!=null) edit.putString("etag",etag) else edit.remove("etag")
                        edit.apply()
                        lastCheckedAtMs=SystemClock.elapsedRealtime()
                    }
                    304 -> if(cachedValid!=null) lastCheckedAtMs=SystemClock.elapsedRealtime()
                }
            } catch (_:java.io.IOException) {} catch (_:org.json.JSONException) {} catch (_:IllegalArgumentException) {}
            finally { request?.disconnect() }
        }
        val parsed = prefs.getString("release",null)?.let { cached ->
            try { newerApk(JSONObject(cached), BuildConfig.PROJECT_BUILD) }
            catch (_: org.json.JSONException) {
                prefs.edit().remove("release").remove("etag").apply()
                null
            }
        }
        latest.value = parsed
        parsed
    }
    suspend fun checkNowWithToast(context:Context) {
        if(!manualChecking.compareAndSet(false,true)) return
        val app=context.applicationContext
        try {
            val found=withContext(Dispatchers.IO) { read(app, force=true) }
            val msg=if(found!=null) NativeLanguage.text(app,"發現新版本")+" v${found.build}" else NativeLanguage.text(app,"目前已是最新版本")
            withContext(Dispatchers.Main) {
                Toast.makeText(app,msg,Toast.LENGTH_SHORT).show()
            }
        } finally {
            manualChecking.set(false)
        }
    }
}

@Composable internal fun rememberApkRelease(): ApkRelease? {
    val app=LocalContext.current.applicationContext
    val lifecycleOwner=LocalLifecycleOwner.current
    var trigger by remember { mutableIntStateOf(0) }
    val release by ApkReleaseFeed.latest.collectAsState()

    DisposableEffect(lifecycleOwner) {
        val observer=LifecycleEventObserver { _, event ->
            if(event==Lifecycle.Event.ON_RESUME && ApkReleaseFeed.needsCheck()) {
                trigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(app) {
        val cm=app.getSystemService(ConnectivityManager::class.java)
        val main=android.os.Handler(android.os.Looper.getMainLooper())
        val callback=object:ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network:Network) {
                if(ApkReleaseFeed.needsCheck()) main.post { trigger++ }
            }
        }
        val registered=cm!=null && runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess
        onDispose { if(registered) runCatching { cm?.unregisterNetworkCallback(callback) } }
    }

    LaunchedEffect(app, trigger) {
        withContext(Dispatchers.IO) { ApkReleaseFeed.read(app) }
    }
    return release
}

private fun formatReleaseNotes(raw:String):AnnotatedString = buildAnnotatedString {
    val lines=raw.replace("\r\n","\n").trim().lines()
    var first=true
    for(line in lines) {
        val trimmed=line.trim()
        if(trimmed.isEmpty()) {
            if(!first) append("\n")
            continue
        }
        if(!first) append("\n")
        first=false
        val isHeading=trimmed.startsWith("#")
        val cleaned=when {
            isHeading -> trimmed.trimStart('#').trim()
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> "• " + trimmed.substring(2).trim()
            else -> trimmed
        }.replace("`","")
        if(isHeading) {
            pushStyle(SpanStyle(fontWeight=FontWeight.SemiBold))
            append(cleaned.replace("**",""))
            pop()
        } else {
            var idx=0
            while(idx<cleaned.length) {
                val open=cleaned.indexOf("**",idx)
                if(open<0) {
                    append(cleaned.substring(idx))
                    break
                }
                val close=cleaned.indexOf("**",open+2)
                if(close<0) {
                    append(cleaned.substring(idx))
                    break
                }
                if(open>idx) append(cleaned.substring(idx,open))
                pushStyle(SpanStyle(fontWeight=FontWeight.SemiBold))
                append(cleaned.substring(open+2,close))
                pop()
                idx=close+2
            }
        }
    }
}

@Composable internal fun ApkReleaseNotice(release:ApkRelease?, style:String, background:Color, foreground:Color, accent:Color) {
    val context=LocalContext.current
    val update=release ?: return
    val isMaterial=LocalNativeMaterial.current
    val uiScale=LocalNativeUiScale.current
    var show by remember(update.build){ mutableStateOf(false) }
    fun label(s:String)=NativeLanguage.text(context,s)
    val description=label("有可用更新")+" v"+update.build

    // Resolve colors directly from the active style's color scheme so dialog ink never clashes with its surface.
    val dialogInk=if(isMaterial)MaterialTheme.colorScheme.onSurface else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onBackground
    val dialogMuted=if(isMaterial)MaterialTheme.colorScheme.onSurfaceVariant else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurfaceVariantSummary
    val dialogAccent=if(isMaterial)MaterialTheme.colorScheme.primary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.primary
    val dialogOnAccent=if(isMaterial)MaterialTheme.colorScheme.onPrimary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onPrimary
    val dialogDark=if(isMaterial)MaterialTheme.colorScheme.surface.luminance()<0.5f else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.surface.luminance()<0.5f
    val pillBg=if(isMaterial)MaterialTheme.colorScheme.primaryContainer else dialogAccent.copy(alpha=if(dialogDark)0.20f else 0.12f)
    val pillInk=if(isMaterial)MaterialTheme.colorScheme.onPrimaryContainer else dialogAccent
    val pillBorder=if(isMaterial)Color.Transparent else dialogAccent.copy(alpha=0.35f)
    val noteBg=if(isMaterial)MaterialTheme.colorScheme.surfaceContainer else if(dialogDark)Color.White.copy(alpha=0.05f) else Color.Black.copy(alpha=0.04f)
    val noteBorder=if(isMaterial)MaterialTheme.colorScheme.outlineVariant.copy(alpha=0.5f) else dialogInk.copy(alpha=0.08f)
    val formattedNotes=remember(update.notes){ formatReleaseNotes(update.notes) }
    val sizeText=remember(update.sizeBytes){ if(update.sizeBytes>0L) Formatter.formatShortFileSize(context,update.sizeBytes) else "" }

    Box(
        modifier=Modifier
            .heightIn(min=40.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(role=Role.Button){show=true}
            .semantics{contentDescription=description},
        contentAlignment=Alignment.Center
    ) {
        Row(
            modifier=Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(pillBg)
                .then(if(pillBorder!=Color.Transparent)Modifier.border(1.dp,pillBorder,RoundedCornerShape(999.dp)) else Modifier)
                .padding(horizontal=11.dp,vertical=6.dp),
            verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(6.dp)
        ) {
            Spacer(Modifier.size(7.dp).background(Color(0xFFD93025),CircleShape))
            BasicText(
                text="v${update.build}",
                style=nativeTextStyle(color=pillInk,fontSize=12.sp,fontWeight=FontWeight.SemiBold,scale=uiScale)
            )
        }
    }

    NativeComponentDialog(show,style,background,dialogInk,{show=false},{}) {
        Column(
            modifier=Modifier.fillMaxWidth().padding(horizontal=22.dp,vertical=20.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier=Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(dialogAccent),
                    contentAlignment=Alignment.Center
                ) {
                    Icon(
                        imageVector=Icons.Rounded.ArrowUpward,
                        contentDescription=null,
                        tint=dialogOnAccent,
                        modifier=Modifier.size(22.dp)
                    )
                }
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    BasicText(
                        text=label("發現新版本"),
                        style=nativeTextStyle(color=dialogInk,fontSize=19.sp,fontWeight=FontWeight.Bold,scale=uiScale)
                    )
                    Row(
                        verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(6.dp)
                    ) {
                        BasicText(
                            text="v${BuildConfig.PROJECT_BUILD}",
                            style=nativeTextStyle(color=dialogMuted,fontSize=12.sp,scale=uiScale)
                        )
                        BasicText(
                            text="→",
                            style=nativeTextStyle(color=dialogMuted,fontSize=12.sp,scale=uiScale)
                        )
                        Box(
                            modifier=Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(dialogAccent.copy(alpha=if(dialogDark)0.22f else 0.14f))
                                .padding(horizontal=8.dp,vertical=2.dp)
                        ) {
                            BasicText(
                                text="v${update.build}",
                                style=nativeTextStyle(color=dialogAccent,fontSize=12.sp,fontWeight=FontWeight.SemiBold,scale=uiScale)
                            )
                        }
                        if(sizeText.isNotEmpty()) {
                            BasicText(
                                text="· $sizeText",
                                style=nativeTextStyle(color=dialogMuted,fontSize=12.sp,scale=uiScale)
                            )
                        }
                    }
                }
            }
            if(formattedNotes.isNotEmpty()) {
                Column(
                    modifier=Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(noteBg)
                        .border(1.dp,noteBorder,RoundedCornerShape(14.dp))
                        .padding(horizontal=14.dp,vertical=12.dp),
                    verticalArrangement=Arrangement.spacedBy(6.dp)
                ) {
                    BasicText(
                        text=label("更新內容"),
                        style=nativeTextStyle(color=dialogInk,fontSize=13.sp,fontWeight=FontWeight.SemiBold,scale=uiScale)
                    )
                    BasicText(
                        text=formattedNotes,
                        modifier=Modifier.fillMaxWidth().heightIn(max=220.dp).verticalScroll(rememberScrollState()),
                        style=nativeTextStyle(color=dialogInk.copy(alpha=0.88f),fontSize=13.sp,scale=uiScale)
                    )
                }
            }
            UpdateDownloadControls(
                update=update,
                style=style,
                foreground=dialogInk,
                muted=dialogMuted,
                accent=dialogAccent,
                onDismiss={show=false}
            )
        }
    }
}
