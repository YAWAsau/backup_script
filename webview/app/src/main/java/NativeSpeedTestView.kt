package io.github.yawasau.speedbackup.webview

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import org.json.JSONObject
import java.util.Locale

@Composable
internal fun NativeSpeedTestView(
    st: JSONObject,
    data: JSONObject,
    backdrop: Backdrop,
    resumed: Boolean,
    dispatch: NativeChrome.Action
) {
    val context = LocalContext.current
    val epoch = data.optString("epoch")
    val material = LocalNativeMaterial.current
    val uiStyle = if (material) "material" else "miuix"
    val scale = LocalNativeUiScale.current
    val reducedMotion = data.optBoolean("reducedMotion")

    val bg = Color(data.optLong("background", 0xFF101216L).toInt())
    val dark = if (material) androidx.compose.material3.MaterialTheme.colorScheme.background.luminance() < 0.5f else bg.luminance() < 0.5f
    val text = if (material) androidx.compose.material3.MaterialTheme.colorScheme.onBackground else Color(data.optLong("foreground", 0xFFEEEEEE).toInt())
    val cardColor = if (material) androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow else Color(data.optLong("cardColor", if (dark) 0xFF1E2128 else 0xFFFFFFFF).toInt())
    val controlInk = if (material) androidx.compose.material3.MaterialTheme.colorScheme.onSurface else Color(data.optLong("controlForeground", data.optLong("foreground", 0xFFEEEEEE)).toInt())
    val mutedInk = controlInk.copy(alpha = 0.62f)
    val accent = if (material) androidx.compose.material3.MaterialTheme.colorScheme.primary else Color(data.optLong("accent", 0xFF2563EB).toInt())
    val innerTileBg = if (dark) Color.White.copy(alpha = 0.06f) else Color(0xFF0F172A).copy(alpha = 0.045f)

    val phase = st.optString("phase", "idle")
    val isRunning = phase in setOf("preparing", "uploading", "downloading", "cleaning")
    val stopping = st.optBoolean("stopping")
    val finished = st.optBoolean("finished")
    val confirmLeave = st.optBoolean("confirmLeave")
    val statusMsg = st.optString("status")

    val testMode = st.optString("mode", "remote")
    val isLocalMode = testMode == "local"
    val proto = st.optString("protocol", "")
    val protoLabel = if (isLocalMode) {
        NativeLanguage.text(context, "本機儲存 (UFS)")
    } else when (proto) {
        "smb" -> "SMB"
        "webdav" -> "WebDAV"
        "local" -> NativeLanguage.text(context, "本機模式")
        else -> NativeLanguage.text(context, "未設定")
    }
    val url = st.optString("url", "")
    val remoteReady = st.optBoolean("ready", false)
    val targetReady = if (isLocalMode) true else remoteReady
    val sizePreset = st.optString("sizePreset", "5120")
    val customSizeMb = st.optString("customSizeMb", "2048")
    val direction = st.optString("direction", "both")

    val pct = st.optDouble("percent", 0.0).toFloat().coerceIn(0f, 100f)
    val speedMiBs = st.optDouble("speedMiBs", 0.0)
    val speedMbps = st.optDouble("speedMbps", 0.0)
    val bytesDone = st.optLong("bytesDone", 0L)
    val bytesTotal = st.optLong("bytesTotal", 0L)
    val elapsedMs = st.optLong("elapsedMs", 0L)
    val grade = st.optString("grade", "")
    val hasUp = !st.isNull("upMiBs")
    val hasDown = !st.isNull("downMiBs")
    val upMiBs = st.optDouble("upMiBs", 0.0)
    val upMbps = st.optDouble("upMbps", 0.0)
    val downMiBs = st.optDouble("downMiBs", 0.0)
    val downMbps = st.optDouble("downMbps", 0.0)
    val errorText = st.optString("error", "")
    val cleanupWarning = st.optString("cleanupWarning", "")

    val blueColor = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    val greenColor = if (dark) Color(0xFF34D399) else Color(0xFF10B981)
    val cyanColor = if (dark) Color(0xFF38BDF8) else Color(0xFF0EA5E9)
    val amberColor = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
    val roseColor = if (dark) Color(0xFFFB7185) else Color(0xFFE11D48)

    val phaseColorTarget = when {
        phase == "uploading" -> blueColor
        phase == "downloading" -> greenColor
        phase == "preparing" || phase == "cleaning" -> cyanColor
        phase == "error" -> roseColor
        phase == "done" -> when {
            grade.contains("極") || grade.contains("极") || grade.contains("4.") -> greenColor
            grade.contains("高") || grade.contains("3.") || grade.contains("優") || grade.contains("优") -> blueColor
            grade.contains("良好") || grade.contains("2.") -> cyanColor
            grade.contains("普通") || grade.contains("一般") -> amberColor
            else -> roseColor
        }
        targetReady -> accent
        else -> mutedInk
    }
    val phaseColor by animateColorAsState(phaseColorTarget, tween(280), label = "phaseColor")

    val barProgress = remember { Animatable(pct / 100f) }
    val animate = resumed && !reducedMotion
    LaunchedEffect(phase, pct, animate) {
        val target = (pct / 100f).coerceIn(0f, 1f)
        if (!animate || target < barProgress.value) barProgress.snapTo(target)
        else barProgress.animateTo(target, tween(45, easing = LinearEasing))
    }

    fun send(cmd: String) = dispatch.invoke("speedtest:$cmd", epoch)
    // Older running sessions supply only numeric MiB/s fields.
    fun rateText(key: String, mibs: Double): String =
        st.optString(key).ifEmpty { formatBytesShort((mibs * 1048576.0).toLong()) }
    val rate = rateText("speedDisplay", speedMiBs)
    val done = st.optString("doneDisplay").ifEmpty { formatBytesShort(bytesDone) }
    val total = st.optString("totalDisplay").ifEmpty { formatBytesShort(bytesTotal) }
    @Composable fun ts(size: Int, bold: Boolean = false, color: Color = controlInk) =
        nativeTextStyle(color = color, fontSize = size.sp, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, scale = scale)

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            val headerInset = nativeHeaderInset(material)
            val uiStyleSpec = nativeUiStyle()
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = nativeListSideMargin, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header aligned to canonical outer page title standard
                Column(Modifier.padding(horizontal = headerInset, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BasicText(
                        NativeLanguage.text(context, if (isLocalMode) "本機儲存測速" else "遠端串流測速"),
                        style = nativeTextStyle(color = text, fontSize = uiStyleSpec.titleSize.sp, fontWeight = uiStyleSpec.titleWeight, scale = scale)
                    )
                    BasicText(
                        NativeLanguage.text(context, if (isLocalMode) "量測 /data 分區 UFS 順序寫入與繞過快取讀取速度" else "量測目前遠端目標的端到端串流速度"),
                        style = ts(15, false, text.copy(alpha = 0.62f))
                    )
                }

                // 1. Vivid Hero Dashboard Card
                NativeComponentCard(uiStyle, cardColor, controlInk, backdrop = backdrop, miuixRadius = 24.dp) {
                    val wash = Brush.linearGradient(
                        colors = listOf(
                            phaseColor.copy(alpha = if (dark) 0.22f else 0.13f),
                            phaseColor.copy(alpha = if (dark) 0.05f else 0.02f),
                            Color.Transparent
                        )
                    )
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(wash)
                            .padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // Top bar: Protocol + ready pill + optional grade chip
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background((if (targetReady) greenColor else amberColor).copy(alpha = if (dark) 0.18f else 0.13f))
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(if (targetReady) greenColor else amberColor))
                                BasicText(
                                    "$protoLabel · " + NativeLanguage.text(context, if (isLocalMode) "就緒" else if (targetReady) "已連線" else "未就緒"),
                                    style = ts(12, true, if (targetReady) greenColor else amberColor),
                                    maxLines = 1
                                )
                            }
                            if (phase == "done" && grade.isNotEmpty()) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(phaseColor.copy(alpha = if (dark) 0.22f else 0.14f))
                                        .padding(horizontal = 11.dp, vertical = 5.dp)
                                ) {
                                    BasicText(
                                        NativeLanguage.text(context, if (isLocalMode) "儲存等級：$grade" else "連線品質：$grade"),
                                        style = ts(12, true, phaseColor),
                                        maxLines = 1
                                    )
                                }
                            } else if (phase == "uploading" || phase == "downloading") {
                                BasicText(
                                    String.format(Locale.US, "%.1f%%", pct),
                                    style = ts(15, true, phaseColor).copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1
                                )
                            }
                        }

                        // Target URL line
                        BasicText(
                            if (isLocalMode) NativeLanguage.text(context, "/data/local/tmp（UFS 順序讀寫 · 繞過頁面快取）")
                            else if (url.isNotEmpty()) url
                            else NativeLanguage.text(context, "請先於連線設定配置 SMB 或 WebDAV 遠端目標"),
                            style = ts(13, false, mutedInk),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        // Center dynamic display by phase
                        when (phase) {
                            "uploading", "downloading" -> {
                                val phaseTitle = NativeLanguage.text(
                                    context,
                                    if (isLocalMode) {
                                        if (phase == "uploading") "正在寫入 UFS 測速…" else "正在讀取 UFS 測速…"
                                    } else {
                                        if (phase == "uploading") "正在上傳串流測速…" else "正在下載串流測速…"
                                    }
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Box(Modifier.size(8.dp).clip(CircleShape).background(phaseColor))
                                        BasicText(phaseTitle, style = ts(13, true, phaseColor), maxLines = 1)
                                    }
                                    Row(
                                        verticalAlignment = Alignment.Bottom,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        BasicText(
                                            rate.substringBeforeLast(' '),
                                            style = nativeTextStyle(
                                                color = controlInk,
                                                fontSize = 36.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                scale = scale
                                            ).copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1
                                        )
                                        BasicText(
                                            "${rate.substringAfterLast(' ')}/s",
                                            modifier = Modifier.padding(bottom = 5.dp),
                                            style = ts(14, true, mutedInk),
                                            maxLines = 1
                                        )
                                        Spacer(Modifier.weight(1f))
                                        Box(
                                            Modifier
                                                .padding(bottom = 4.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(phaseColor.copy(alpha = if (dark) 0.2f else 0.12f))
                                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            BasicText(
                                                String.format(Locale.US, "%.1f Mbps", speedMbps),
                                                style = ts(12, true, phaseColor).copy(fontFeatureSettings = "tnum"),
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    NativeMiuixProgress(
                                        label = phaseTitle,
                                        progress = { barProgress.value },
                                        accent = phaseColor,
                                        track = controlInk.copy(alpha = 0.14f)
                                    )
                                    // 2-column live metrics tiles
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        MetricTile(
                                            modifier = Modifier.weight(1f),
                                            bg = innerTileBg,
                                            label = NativeLanguage.text(context, "已傳輸"),
                                            value = "$done / $total",
                                            dotColor = phaseColor,
                                            titleStyle = ts(11, false, mutedInk),
                                            valueStyle = ts(13, true, controlInk).copy(fontFeatureSettings = "tnum")
                                        )
                                        MetricTile(
                                            modifier = Modifier.weight(0.65f),
                                            bg = innerTileBg,
                                            label = NativeLanguage.text(context, "已用時間"),
                                            value = String.format(Locale.US, "%.1f 秒", elapsedMs / 1000.0),
                                            dotColor = cyanColor,
                                            titleStyle = ts(11, false, mutedInk),
                                            valueStyle = ts(13, true, controlInk).copy(fontFeatureSettings = "tnum")
                                        )
                                    }
                                }
                            }
                            "preparing", "cleaning" -> {
                                val waitLabel = NativeLanguage.text(
                                    context,
                                    if (phase == "preparing") (if (isLocalMode) "正在準備本機測速暫存…" else "正在準備遠端測速資料…")
                                    else (if (isLocalMode) "正在清理本機測速暫存…" else "正在清理遠端暫存目錄…")
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    NativeLoadingStatus(waitLabel, uiStyle, controlInk, phaseColor, ts(15, true, controlInk), animate, orbit = true)
                                    NativeMiuixWaitingBar(waitLabel, animate, phaseColor, controlInk.copy(alpha = 0.14f))
                                }
                            }
                            "done" -> {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        if (hasUp) {
                                            MetricTile(
                                                modifier = Modifier.weight(1f),
                                                bg = innerTileBg,
                                                label = NativeLanguage.text(context, if (isLocalMode) "寫入均速" else "上傳均速"),
                                                value = rateText("upDisplay", upMiBs) + "/s",
                                                subValue = String.format(Locale.US, "%.1f Mbps", upMbps),
                                                dotColor = blueColor,
                                                titleStyle = ts(12, false, mutedInk),
                                                valueStyle = ts(17, true, controlInk).copy(fontFeatureSettings = "tnum"),
                                                subStyle = ts(12, true, blueColor).copy(fontFeatureSettings = "tnum")
                                            )
                                        }
                                        if (hasDown) {
                                            MetricTile(
                                                modifier = Modifier.weight(1f),
                                                bg = innerTileBg,
                                                label = NativeLanguage.text(context, if (isLocalMode) "讀取均速" else "下載均速"),
                                                value = rateText("downDisplay", downMiBs) + "/s",
                                                subValue = String.format(Locale.US, "%.1f Mbps", downMbps),
                                                dotColor = greenColor,
                                                titleStyle = ts(12, false, mutedInk),
                                                valueStyle = ts(17, true, controlInk).copy(fontFeatureSettings = "tnum"),
                                                subStyle = ts(12, true, greenColor).copy(fontFeatureSettings = "tnum")
                                            )
                                        }
                                    }
                                    BasicText(
                                        NativeLanguage.text(
                                            context,
                                            if (isLocalMode) "寫入含 fsync 落盤、讀取前已驅逐頁面快取，反映實際 UFS 順序讀寫效能。"
                                            else "此為端到端傳輸均速，包含資料產生、協定與遠端儲存／快取影響。"
                                        ),
                                        style = ts(12, false, mutedInk)
                                    )
                                }
                            }
                            "cancelled" -> {
                                BasicText(
                                    NativeLanguage.text(context, if (isLocalMode) "已中止測速並完成本機暫存清理。" else "已中止測速並完成遠端暫存清理。"),
                                    style = ts(14, true, mutedInk)
                                )
                            }
                            "error" -> {
                                BasicText(
                                    NativeLanguage.text(
                                        context,
                                        errorText.ifEmpty { if (isLocalMode) "測速失敗，請檢查本機剩餘空間與權限" else "測速失敗，請檢查遠端連線與寫入權限" }
                                    ),
                                    style = ts(14, true, roseColor)
                                )
                            }
                            else -> {
                                BasicText(
                                    NativeLanguage.text(
                                        context,
                                        if (isLocalMode) "順序寫入並驅逐快取後讀取，反映實際 UFS 儲存效能，測完自動清理暫存檔。"
                                        else if (targetReady) "即時產生隨機串流，不佔用本機儲存空間，測完自動清理遠端暫存。"
                                        else "目前遠端目標尚未就緒，請確認連線狀態後再開始測速。"
                                    ),
                                    style = ts(13, false, mutedInk)
                                )
                            }
                        }
                    }
                }

                // 2. Parameters Card (visible when not running)
                if (!isRunning) {
                    NativeComponentCard(uiStyle, cardColor, controlInk, backdrop = backdrop, miuixRadius = 24.dp) {
                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            // Target mode selector (Remote vs Local UFS)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                BasicText(NativeLanguage.text(context, "測速目標"), style = ts(14, true, controlInk))
                                val modes = listOf(
                                    "remote" to NativeLanguage.text(context, "遠端串流"),
                                    "local" to NativeLanguage.text(context, "本機 UFS")
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    modes.forEach { (key, label) ->
                                        SelectableChip(
                                            modifier = Modifier.weight(1f),
                                            label = label,
                                            selected = testMode == key,
                                            accent = accent,
                                            unselectedBg = innerTileBg,
                                            unselectedInk = controlInk,
                                            dark = dark,
                                            scale = scale
                                        ) { send("mode:$key") }
                                    }
                                }
                            }
                            // Size preset pills
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                BasicText(NativeLanguage.text(context, "測速大小"), style = ts(14, true, controlInk))
                                val sizes = listOf(
                                    "512" to "512 MB",
                                    "1024" to "1 GB",
                                    "5120" to "5 GB",
                                    "custom" to NativeLanguage.text(context, "自訂")
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    sizes.forEach { (key, label) ->
                                        val selected = sizePreset == key
                                        SelectableChip(
                                            modifier = Modifier.weight(1f),
                                            label = label,
                                            selected = selected,
                                            accent = accent,
                                            unselectedBg = innerTileBg,
                                            unselectedInk = controlInk,
                                            dark = dark,
                                            scale = scale
                                        ) { send("size:$key") }
                                    }
                                }
                                if (sizePreset == "custom") {
                                    var localText by remember(customSizeMb) { mutableStateOf(customSizeMb) }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(innerTileBg)
                                            .border(1.dp, accent.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        BasicTextField(
                                            value = localText,
                                            onValueChange = { v ->
                                                val clean = v.filter { it.isDigit() }.take(5)
                                                localText = clean
                                                send("custom:$clean")
                                            },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            textStyle = ts(15, true, controlInk),
                                            cursorBrush = SolidColor(accent),
                                            modifier = Modifier.weight(1f)
                                        )
                                        BasicText("MB (16–65536)", style = ts(12, false, mutedInk))
                                    }
                                }
                            }

                            // Direction pills
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                BasicText(NativeLanguage.text(context, "測速方向"), style = ts(14, true, controlInk))
                                val dirs = listOf(
                                    "both" to NativeLanguage.text(context, "雙向"),
                                    "up" to NativeLanguage.text(context, if (isLocalMode) "僅寫入" else "僅上傳"),
                                    "down" to NativeLanguage.text(context, if (isLocalMode) "僅讀取" else "僅下載")
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    dirs.forEach { (key, label) ->
                                        val selected = direction == key
                                        SelectableChip(
                                            modifier = Modifier.weight(1f),
                                            label = label,
                                            selected = selected,
                                            accent = accent,
                                            unselectedBg = innerTileBg,
                                            unselectedInk = controlInk,
                                            dark = dark,
                                            scale = scale
                                        ) { send("dir:$key") }
                                    }
                                }
                                BasicText(
                                    NativeLanguage.text(context, "僅下載模式會先在遠端準備暫存檔再量測下載速率。"),
                                    style = ts(12, false, mutedInk)
                                )
                            }
                        }
                    }
                }

                // Cleanup warning or inline validation message
                if (cleanupWarning.isNotEmpty() || statusMsg.isNotEmpty()) {
                    NativeComponentCard(uiStyle, cardColor, controlInk, backdrop = backdrop, miuixRadius = 20.dp) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(amberColor.copy(alpha = if (dark) 0.14f else 0.1f))
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            BasicText(
                                NativeLanguage.text(context, if (cleanupWarning.isNotEmpty()) "清理提醒" else "提示"),
                                style = ts(13, true, amberColor)
                            )
                            BasicText(
                                cleanupWarning.ifEmpty { statusMsg },
                                style = ts(13, false, controlInk)
                            )
                        }
                    }
                }
            }

            // Bottom Action Bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = nativeListSideMargin, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (isRunning) {
                    ActionPillButton(
                        modifier = Modifier.fillMaxWidth(),
                        label = NativeLanguage.text(context, if (stopping) "正在停止並清理…" else "停止並清理"),
                        enabled = !stopping,
                        container = roseColor,
                        contentColor = Color.White,
                        scale = scale
                    ) { send("stop") }
                } else {
                    ActionPillButton(
                        modifier = Modifier.weight(0.38f),
                        label = NativeLanguage.text(context, "返回"),
                        enabled = !finished,
                        container = if (dark) Color.White.copy(alpha = 0.10f) else Color(0xFF0F172A).copy(alpha = 0.08f),
                        contentColor = text,
                        scale = scale
                    ) { send("back") }
                    val canStart = targetReady && !finished
                    ActionPillButton(
                        modifier = Modifier.weight(0.62f),
                        label = NativeLanguage.text(context, if (phase == "done") "重新測速" else "開始測速"),
                        enabled = canStart,
                        container = if (canStart) accent else (if (dark) Color.White.copy(alpha = 0.10f) else Color(0xFF0F172A).copy(alpha = 0.09f)),
                        contentColor = if (canStart) (if (accent.luminance() > 0.65f) Color(0xFF0F172A) else Color.White) else text.copy(alpha = 0.38f),
                        scale = scale
                    ) { send("start") }
                }
            }
        }

        // Confirm leave modal when pressing Back while running
        if (confirmLeave) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.52f))
                    .clickable(enabled = true) { send("cancel-leave") }
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                NativeComponentCard(uiStyle, cardColor, controlInk, backdrop = backdrop, miuixRadius = 24.dp) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        BasicText(NativeLanguage.text(context, "確定要中止測速？"), style = ts(18, true, controlInk))
                        BasicText(
                            NativeLanguage.text(context, "測速仍在進行中，返回將會停止傳輸並清理遠端暫存目錄。"),
                            style = ts(14, false, mutedInk)
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ActionPillButton(
                                modifier = Modifier.weight(1f),
                                label = NativeLanguage.text(context, "繼續測速"),
                                enabled = true,
                                container = innerTileBg,
                                contentColor = controlInk,
                                scale = scale
                            ) { send("cancel-leave") }
                            ActionPillButton(
                                modifier = Modifier.weight(1f),
                                label = NativeLanguage.text(context, "停止並返回"),
                                enabled = true,
                                container = roseColor,
                                contentColor = Color.White,
                                scale = scale
                            ) { send("confirm-leave") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    modifier: Modifier,
    bg: Color,
    label: String,
    value: String,
    subValue: String = "",
    dotColor: Color,
    titleStyle: androidx.compose.ui.text.TextStyle,
    valueStyle: androidx.compose.ui.text.TextStyle,
    subStyle: androidx.compose.ui.text.TextStyle = titleStyle
) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            BasicText(label, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        BasicText(value, style = valueStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subValue.isNotEmpty()) {
            BasicText(subValue, style = subStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SelectableChip(
    modifier: Modifier,
    label: String,
    selected: Boolean,
    accent: Color,
    unselectedBg: Color,
    unselectedInk: Color,
    dark: Boolean,
    scale: Float,
    onClick: () -> Unit
) {
    val bg = if (selected) accent else unselectedBg
    val fg = if (selected) (if (accent.luminance() > 0.65f) Color(0xFF0F172A) else Color.White) else unselectedInk.copy(alpha = if (dark) 0.86f else 0.82f)
    Box(
        modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            label,
            style = nativeTextStyle(color = fg, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, scale = scale).copy(textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ActionPillButton(
    modifier: Modifier,
    label: String,
    enabled: Boolean,
    container: Color,
    contentColor: Color,
    scale: Float,
    onClick: () -> Unit
) {
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(container)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            label,
            style = nativeTextStyle(color = contentColor, fontSize = 15.sp, fontWeight = FontWeight.Bold, scale = scale).copy(textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
