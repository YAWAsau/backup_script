package io.github.yawasau.speedbackup.webview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/** Offline startup UI uses the same selected theme as the working app. */
@Composable internal fun StartupPage(
    details: String, busy: Boolean, canShare: Boolean, confirmRecovery: Boolean,
    retry: () -> Unit, prepareRecovery: () -> Unit, share: () -> Unit,
    dismissRecovery: () -> Unit, recover: () -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val model = remember(context, configuration) { NativeAppearance(context).run { loadLocal(); apply(JSONObject()) } }
    val language = model.getString("uiLanguage")
    fun tr(text: String) = NativeCatalog.get(context).text(text, language)
    fun color(key: String) = Color(model.getLong(key).toInt())
    val density = LocalDensity.current
    val scale = model.optDouble("scale", 1.0).toFloat().coerceIn(.7f, 1.5f)
    var expanded by remember { mutableStateOf(false) }
    val conflict = details.contains("目前工作使用其他後端版本")
    val opening = details.contains("後端已啟動")
    NativeAppTheme(model) {
        CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * scale)) {
            val ink = color("controlForeground")
            val muted = color("controlMuted")
            val card = color("cardColor")
            val accent = color("accent")
            val style = model.getString("uiStyle")
            val button = nativeTextStyle(ink, 16.sp, FontWeight.Medium)
            val title = when { busy -> if (details.contains("正在結束")) "正在結束舊工作" else "正在處理啟動要求"; conflict -> "完成更新前的清理"; opening -> "正在開啟 SpeedBackup"; else -> "暫時無法啟動" }
            val summary = when {
                busy -> "請稍候，正在確認工作狀態與完成必要的清理。"
                conflict -> "舊版本的工作仍在背景執行。結束舊工作後，即可開啟新版。"
                opening -> "若首頁尚未顯示，請解鎖裝置後重試。"
                else -> "請重試。若仍無法開啟，可分享診斷協助排查。"
            }
            Box(Modifier.fillMaxSize().background(color("background")).safeDrawingPadding(), contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    BasicText("SpeedBackup", style = nativeTextStyle(muted, 14.sp, FontWeight.Medium))
                    Spacer(Modifier.height(28.dp))
                    Box(Modifier.size(72.dp).background(accent.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(36.dp), tint = accent)
                    }
                    Spacer(Modifier.height(20.dp))
                    BasicText(tr(title), style = nativeTextStyle(ink, 26.sp, FontWeight.SemiBold).copy(textAlign = TextAlign.Center))
                    Spacer(Modifier.height(12.dp))
                    BasicText(tr(summary), style = nativeTextStyle(muted, 16.sp).copy(textAlign = TextAlign.Center))
                    Spacer(Modifier.height(28.dp))
                    if (busy) {
                        NativeLoadingStatus(tr("請稍候"), style, ink, accent, nativeTextStyle(ink, 16.sp), !model.optBoolean("reducedMotion"))
                        Spacer(Modifier.height(16.dp))
                    }
                    if (conflict) {
                        NativeDialogButton(tr("結束舊工作並開啟新版"), style, ink, card, button,
                            enabled = !busy, modifier = Modifier.fillMaxWidth(), primary = true, onClick = prepareRecovery)
                        Spacer(Modifier.height(8.dp))
                    }
                    NativeDialogButton(tr("重試啟動"), style, ink, card, button,
                        enabled = !busy, modifier = Modifier.fillMaxWidth(), primary = !conflict, onClick = retry)
                    if (canShare) {
                        Spacer(Modifier.height(8.dp))
                        NativeDialogButton(tr("分享啟動診斷"), style, ink, card, button, modifier = Modifier.fillMaxWidth(), onClick = share)
                    }
                    Spacer(Modifier.height(20.dp))
                    NativeDialogButton(tr(if (expanded) "收起詳細資訊" else "查看詳細資訊"), style, muted, card,
                        nativeTextStyle(muted, 14.sp), modifier = Modifier.fillMaxWidth(), onClick = { expanded = !expanded })
                    if (expanded) {
                        Spacer(Modifier.height(8.dp))
                        NativeComponentCard(style, card, ink) {
                            SelectionContainer {
                                BasicText(details, Modifier.fillMaxWidth().padding(16.dp),
                                    style = nativeTextStyle(muted, 12.sp).copy(fontFamily = FontFamily.Monospace))
                            }
                        }
                    }
                }
            }
            NativeComponentDialog(confirmRecovery, style, card, ink, dismissRecovery, {}, dismissible = !busy) {
                CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * scale)) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    BasicText(tr("結束舊工作？"), style = nativeTextStyle(ink, 24.sp, FontWeight.SemiBold))
                    BasicText(tr("尚未提交的選擇將取消，進行中的備份或還原也會中止。"), style = nativeTextStyle(ink, 16.sp))
                    BasicText(tr("先等待正常清理；20 秒後仍未結束才強制停止，完成後開啟新版。"), style = nativeTextStyle(muted, 14.sp))
                    NativeDialogButton(tr("結束並開啟新版"), style, ink, card, button,
                        enabled = !busy, modifier = Modifier.fillMaxWidth(), primary = true, onClick = recover)
                    NativeDialogButton(tr("取消"), style, ink, card, button,
                        enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = dismissRecovery)
                }
                }
            }
        }
    }
}
