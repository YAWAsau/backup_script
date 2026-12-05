package io.github.yawasau.speedbackup.webview

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

internal data class Transfer(val status:Int,val downloaded:Long=0,val total:Long=-1,val reason:Int=0)
internal class UpdateDownload(private val context:Context, val release:ApkRelease) {
    private val manager=context.getSystemService(DownloadManager::class.java)
    private val prefs=context.getSharedPreferences("apk-downloads",Context.MODE_PRIVATE)
    private val key=release.url
    val id get()=prefs.getLong(key,-1)
    private val filename="SpeedBackup-v${release.build}.apk"
    private fun file()=File(requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)),filename)
    fun start():Long {
        val current=id
        if(current>=0 && query(current).status in listOf(DownloadManager.STATUS_PENDING,DownloadManager.STATUS_RUNNING,DownloadManager.STATUS_PAUSED,DownloadManager.STATUS_SUCCESSFUL)) return current
        if(current>=0)manager.remove(current)
        val target=file()
        check(!target.exists() || target.delete())
        val request=DownloadManager.Request(Uri.parse(release.url)).setTitle(filename)
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context,Environment.DIRECTORY_DOWNLOADS,filename)
        return manager.enqueue(request).also { prefs.edit().putLong(key,it).apply() }
    }
    fun query(id:Long):Transfer {
        if(id<0)return Transfer(0)
        return manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            fun number(name:String)=cursor.getLong(cursor.getColumnIndexOrThrow(name))
            if(!cursor.moveToFirst())Transfer(0) else Transfer(number(DownloadManager.COLUMN_STATUS).toInt(),
                number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                number(DownloadManager.COLUMN_REASON).toInt())
        } ?: Transfer(0)
    }
    fun validate(target:File=file()) {
        val pm=context.packageManager
        val candidate=pm.getPackageArchiveInfo(target.absolutePath,PackageManager.GET_SIGNING_CERTIFICATES)
        val installed=pm.getPackageInfo(context.packageName,PackageManager.GET_SIGNING_CERTIFICATES)
        require(candidate!=null && candidate.packageName==installed.packageName && candidate.longVersionCode>installed.longVersionCode && candidate.versionName=="v${release.build}")
        val current=requireNotNull(installed.signingInfo).apkContentsSigners.toSet()
        val signer=requireNotNull(candidate.signingInfo)
        val compatible=if(signer.hasMultipleSigners() || current.size!=1) signer.apkContentsSigners.toSet()==current
            else signer.signingCertificateHistory.orEmpty().contains(current.single())
        require(compatible)
    }
    fun discard(id:Long){manager.remove(id);prefs.edit().remove(key).apply()}
    fun stageVerifiedApk(id:Long):File {
        check(id==this.id && query(id).status==DownloadManager.STATUS_SUCCESSFUL)
        val src=file()
        check(src.isFile && src.length()>0L)
        val staged=File(context.cacheDir,"pending-update.apk")
        staged.delete()
        src.inputStream().use { input ->
            staged.outputStream().use { output -> input.copyTo(output, 65536) }
        }
        staged.setReadable(false, false)
        staged.setReadable(true, true)
        staged.setWritable(false, false)
        staged.setWritable(true, true)
        try {
            validate(staged)
        } catch (e: Throwable) {
            staged.delete()
            throw e
        }
        check(staged.isFile && staged.length()>0L)
        return staged
    }
    fun installIntent(context:Context,id:Long):Intent {
        if(!context.packageManager.canRequestPackageInstalls()){
            return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+context.packageName))
        }
        check(id==this.id && query(id).status==DownloadManager.STATUS_SUCCESSFUL)
        validate()
        val uri=requireNotNull(manager.getUriForDownloadedFile(id))
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

@Composable private fun UpdateActionButton(
    label:String,
    style:String,
    foreground:Color,
    accent:Color,
    uiScale:Float,
    primary:Boolean=false,
    enabled:Boolean=true,
    modifier:Modifier=Modifier,
    onClick:()->Unit
) {
    if(LocalNativeMaterial.current) {
        val shape=RoundedCornerShape(14.dp)
        val textStyle=nativeTextStyle(fontSize=15.sp,fontWeight=if(primary)FontWeight.SemiBold else FontWeight.Medium,scale=uiScale)
        if(primary) {
            Button(onClick=onClick,enabled=enabled,shape=shape,modifier=modifier.heightIn(min=48.dp)) {
                Text(label,style=textStyle)
            }
        } else {
            FilledTonalButton(
                onClick=onClick,
                enabled=enabled,
                shape=shape,
                colors=ButtonDefaults.filledTonalButtonColors(
                    containerColor=MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor=MaterialTheme.colorScheme.onSurface
                ),
                modifier=modifier.heightIn(min=48.dp)
            ) {
                Text(label,style=textStyle)
            }
        }
    } else {
        NativeDialogButton(
            label=label,
            style=style,
            foreground=foreground,
            background=accent,
            textStyle=nativeTextStyle(fontSize=15.sp,fontWeight=if(primary)FontWeight.SemiBold else FontWeight.Medium,scale=uiScale),
            enabled=enabled,
            modifier=modifier,
            primary=primary,
            onClick=onClick
        )
    }
}

@Composable internal fun UpdateDownloadControls(
    update:ApkRelease,
    style:String,
    foreground:Color,
    muted:Color=foreground.copy(alpha=0.65f),
    accent:Color,
    onDismiss:()->Unit={}
) {
    val context=LocalContext.current
    val host=androidx.activity.compose.LocalActivity.current as? MainActivity
    val uiScale=LocalNativeUiScale.current
    val isDark=foreground.luminance()>0.5f
    val errorColor=if(isDark)Color(0xFFFCA5A5) else Color(0xFFDC2626)
    val okColor=if(isDark)Color(0xFF86EFAC) else Color(0xFF15803D)
    fun label(s:String)=NativeLanguage.text(context,s)
    val download=remember(update){UpdateDownload(context.applicationContext,update)}
    var id by remember(download){mutableLongStateOf(download.id)}
    var transfer by remember(download){mutableStateOf(Transfer(-1))}
    val scope=rememberCoroutineScope()
    var submitting by remember(download){mutableStateOf(false)}
    var error by remember(download){mutableStateOf("")}
    LaunchedEffect(download,id){
        try {
            while(true){
                val state=withContext(Dispatchers.IO){download.query(id)}
                if(state.status==DownloadManager.STATUS_SUCCESSFUL){
                    val valid=withContext(Dispatchers.IO){runCatching{download.validate()}.isSuccess}
                    if(!valid){
                        withContext(Dispatchers.IO){download.discard(id)}
                        transfer=Transfer(0);error=label("下載的 APK 無法驗證套件、版本或簽章");id=-1;break
                    }
                }
                transfer=state
                if(state.status !in listOf(DownloadManager.STATUS_PENDING,DownloadManager.STATUS_RUNNING,DownloadManager.STATUS_PAUSED))break
                delay(500)
            }
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:Exception){error=e.localizedMessage.orEmpty();transfer=Transfer(0)}
    }
    if(error.isNotEmpty())BasicText(error,style=nativeTextStyle(color=errorColor,fontSize=13.sp,scale=uiScale))
    when(transfer.status){
        DownloadManager.STATUS_PENDING,DownloadManager.STATUS_RUNNING,DownloadManager.STATUS_PAUSED->{
            val bytes=Formatter.formatShortFileSize(context,transfer.downloaded.coerceAtLeast(0))
            val track=foreground.copy(alpha=0.12f)
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(transfer.total>0){
                    val fraction=(transfer.downloaded.toDouble()/transfer.total).coerceIn(0.0,1.0).toFloat()
                    LinearProgressIndicator(
                        progress={fraction},
                        modifier=Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp)),
                        color=accent,
                        trackColor=track
                    )
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        BasicText("${(fraction*100).toInt()}%",style=nativeTextStyle(color=foreground,fontSize=13.sp,fontWeight=FontWeight.SemiBold,scale=uiScale))
                        BasicText("$bytes / ${Formatter.formatShortFileSize(context,transfer.total)}",style=nativeTextStyle(color=muted,fontSize=13.sp,scale=uiScale))
                    }
                }else{
                    LinearProgressIndicator(
                        modifier=Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp)),
                        color=accent,
                        trackColor=track
                    )
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        BasicText(label("正在下載…"),style=nativeTextStyle(color=foreground,fontSize=13.sp,scale=uiScale))
                        BasicText(bytes,style=nativeTextStyle(color=muted,fontSize=13.sp,scale=uiScale))
                    }
                }
                if(transfer.status==DownloadManager.STATUS_PAUSED){
                    BasicText(label("下載已暫停，等待系統繼續"),style=nativeTextStyle(color=muted,fontSize=13.sp,scale=uiScale))
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    UpdateActionButton(
                        label=label("取消下載"),
                        style=style,
                        foreground=errorColor,
                        accent=errorColor,
                        uiScale=uiScale,
                        enabled=!submitting,
                        modifier=Modifier.weight(1f)
                    ){
                        if(!submitting && id>=0L){
                            submitting=true
                            val currentId=id
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO){ download.discard(currentId) }
                                    id=-1L
                                    transfer=Transfer(0)
                                } finally { submitting=false }
                            }
                        }
                    }
                    UpdateActionButton(
                        label=label("背景下載"),
                        style=style,
                        foreground=foreground,
                        accent=accent,
                        uiScale=uiScale,
                        modifier=Modifier.weight(1f),
                        onClick=onDismiss
                    )
                }
            }
        }
        DownloadManager.STATUS_SUCCESSFUL->{
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                BasicText(
                    text=label("簽章驗證通過，將自動安全結束後端並安裝"),
                    style=nativeTextStyle(color=okColor,fontSize=13.sp,fontWeight=FontWeight.Medium,scale=uiScale)
                )
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    UpdateActionButton(
                        label=label("稍後安裝"),
                        style=style,
                        foreground=foreground,
                        accent=accent,
                        uiScale=uiScale,
                        modifier=Modifier.weight(1f),
                        onClick=onDismiss
                    )
                    UpdateActionButton(
                        label=label("立即安裝"),
                        style=style,
                        foreground=foreground,
                        accent=accent,
                        uiScale=uiScale,
                        enabled=!submitting,
                        modifier=Modifier.weight(1.35f),
                        primary=true
                    ){
                        if(!submitting){
                            submitting=true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO){ download.validate() }
                                    val address=checkNotNull(host?.currentDocumentAddress()){label("請從首頁安裝更新")}
                                    context.startActivity(Intent(context,ApkInstallActivity::class.java)
                                        .putExtra("address",address).putExtra("url",update.url).putExtra("build",update.build)
                                        .putExtra("download",id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                                catch(e:kotlinx.coroutines.CancellationException){ throw e }
                                catch(e:Exception){ error=e.localizedMessage?:label("無法開啟安裝程式") }
                                finally { submitting=false }
                            }
                        }
                    }
                }
            }
        }
        0,DownloadManager.STATUS_FAILED->{
            val failed=transfer.status==DownloadManager.STATUS_FAILED
            val reasonText=when(transfer.reason){
                DownloadManager.ERROR_INSUFFICIENT_SPACE -> label("儲存空間不足")
                DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> label("網路傳輸異常")
                DownloadManager.ERROR_TOO_MANY_REDIRECTS -> label("重新導向次數過多")
                DownloadManager.ERROR_CANNOT_RESUME -> label("無法續傳，請重新下載")
                DownloadManager.ERROR_FILE_ERROR -> label("檔案寫入失敗")
                in 400..599 -> "HTTP ${transfer.reason}"
                else -> "${transfer.reason}"
            }
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if(failed)BasicText("${label("下載失敗")}（$reasonText）",style=nativeTextStyle(color=errorColor,fontSize=13.sp,scale=uiScale))
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    UpdateActionButton(
                        label=label("稍後再說"),
                        style=style,
                        foreground=foreground,
                        accent=accent,
                        uiScale=uiScale,
                        modifier=Modifier.weight(1f),
                        onClick=onDismiss
                    )
                    UpdateActionButton(
                        label=label(if(failed)"重新下載" else "下載更新"),
                        style=style,
                        foreground=foreground,
                        accent=accent,
                        uiScale=uiScale,
                        enabled=!submitting,
                        modifier=Modifier.weight(1.35f),
                        primary=true
                    ){
                        if(!submitting){
                            submitting=true
                            scope.launch {
                                try { error="";id=withContext(Dispatchers.IO){ download.start() } }
                                catch(e:kotlinx.coroutines.CancellationException){ throw e }
                                catch(e:Exception){ error=e.localizedMessage?:label("無法開始下載") }
                                finally { submitting=false }
                            }
                        }
                    }
                }
            }
        }
        else->{
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                LinearProgressIndicator(
                    modifier=Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp)),
                    color=accent,
                    trackColor=foreground.copy(alpha=0.12f)
                )
                UpdateActionButton(
                    label=label("稍後再說"),
                    style=style,
                    foreground=foreground,
                    accent=accent,
                    uiScale=uiScale,
                    modifier=Modifier.fillMaxWidth(),
                    onClick=onDismiss
                )
            }
        }
    }
}
