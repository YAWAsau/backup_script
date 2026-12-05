package io.github.yawasau.speedbackup.webview

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/** Uses the same offline appearance snapshot and components as the main menu. */
@Composable internal fun AuthorizationPage(failure: RootAccessFailure, manager: SuManager?, retry: () -> Unit, share: () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val defaultModel = remember(context, configuration) { NativeAppearance(context).apply(JSONObject()) }
    val model by produceState(initialValue = defaultModel, context, configuration) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            NativeAppearance(context).run { loadLocal(); apply(JSONObject()) }
        }
    }
    val uiScale = model.optDouble("scale", 1.0).toFloat().coerceIn(.7f, 1.5f)
    val language = model.getString("uiLanguage")
    fun tr(text: String) = NativeCatalog.get(context).text(text, language)
    fun color(key: String) = Color(model.getLong(key).toInt())
    val user = android.os.Process.myUid() / 100000
    val target = remember(manager) { manager ?: SuManager.onlyInstalledManager(context.packageManager) }
    val managerIntent = remember(target) { target?.pkg?.let(context.packageManager::getLaunchIntentForPackage) }
    val users = remember(user) { Intent("android.settings.USER_SETTINGS").takeIf {
        user != 0 && it.resolveActivity(context.packageManager) != null
    } }
    fun open(intent: Intent) {
        try { context.startActivity(intent) }
        catch (e: RuntimeException) {
            if (e !is android.content.ActivityNotFoundException && e !is SecurityException) throw e
            Toast.makeText(context, tr("此使用者無法開啟此頁面。"), Toast.LENGTH_LONG).show()
        }
    }
    NativeAppTheme(model) {
        CompositionLocalProvider(LocalNativeUiScale provides uiScale) {
        val ink = color("controlForeground")
        val muted = color("controlMuted")
        val style = model.getString("uiStyle")
        val card = color("cardColor")
        val accent = color("accent")
        val isDark = model.optBoolean("controlDark", true)
        val badgeColor = if (failure.denied) (if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)) else (if (isDark) Color(0xFFFB7185) else Color(0xFFDC2626))
        val managerName = manager?.name ?: target?.name ?: tr("Root 管理器")
        Box(Modifier.fillMaxSize().background(color("background")).safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(88.dp).background(accent.copy(alpha = .14f), CircleShape), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(42.dp)) {
                        val w = size.width
                        val h = size.height
                        drawPath(Path().apply {
                            moveTo(w * .5f, 0f)
                            lineTo(w * .92f, h * .17f)
                            lineTo(w * .92f, h * .45f)
                            cubicTo(w * .92f, h * .72f, w * .75f, h * .91f, w * .5f, h)
                            cubicTo(w * .25f, h * .91f, w * .08f, h * .72f, w * .08f, h * .45f)
                            lineTo(w * .08f, h * .17f)
                            close()
                        }, accent)
                    }
                }
                Spacer(Modifier.height(20.dp))
                BasicText(tr("需要 Root 授權"), style = nativeTextStyle(ink, 28.sp, FontWeight.SemiBold, scale = uiScale))
                Spacer(Modifier.height(8.dp))
                BasicText(tr("SpeedBackup 需要超級使用者授權，才能備份與恢復應用程式的私有資料。"),
                    style = nativeTextStyle(muted, 16.sp, scale = uiScale).copy(textAlign = TextAlign.Center))
                Spacer(Modifier.height(24.dp))
                NativeComponentCard(style, card, ink) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            BasicText(tr("Root 授權狀態"), style = nativeTextStyle(ink, 17.sp, FontWeight.Medium, scale = uiScale))
                            BasicText(tr(if (failure.denied) "未授權" else "無法確認"),
                                Modifier.background(badgeColor.copy(alpha = if (isDark) .20f else .13f), RoundedCornerShape(999.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
                                style = nativeTextStyle(badgeColor, 13.sp, FontWeight.SemiBold, scale = uiScale))
                        }
                        BasicText(tr(if (failure.denied) "請在「${managerName}」允許 SpeedBackup 使用 Root。返回後會自動重新檢查。" else failure.message.orEmpty().substringBefore('\n')),
                            style = nativeTextStyle(muted, 15.sp, scale = uiScale))
                        if (user != 0) BasicText(tr("若管理器只支援機主授權，可從機主的「配置選項」選擇此使用者。"),
                            style = nativeTextStyle(muted, 14.sp, scale = uiScale))
                    }
                }
                Spacer(Modifier.height(20.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val button = nativeTextStyle(ink, 16.sp, FontWeight.Medium, scale = uiScale)
                    if (target != null && managerIntent != null)
                        NativeDialogButton(tr("開啟 ${target.name}"),style,ink,card,button,modifier=Modifier.fillMaxWidth(),primary=true) { open(managerIntent) }
                    NativeDialogButton(tr("重新檢查授權"),style,ink,card,button,modifier=Modifier.fillMaxWidth(),primary=managerIntent==null,onClick=retry)
                    NativeDialogButton(tr("分享啟動診斷"),style,ink,card,button,modifier=Modifier.fillMaxWidth(),primary=false,onClick=share)
                    if (users != null) NativeDialogButton(tr("開啟系統使用者設定"),style,ink,card,button,modifier=Modifier.fillMaxWidth()) { open(users) }
                }
            }
        }
        }
    }
}
