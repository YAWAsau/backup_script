package io.github.yawasau.speedbackup.webview

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import org.json.JSONObject

@Composable internal fun NativePreferenceScale(content:@Composable ()->Unit){
    val density=LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density,density.fontScale*LocalNativeUiScale.current),
        LocalNativeUiScale provides 1f,content=content)
}

@Composable internal fun NativeMiuixDropdownPreference(title:String,summary:String,options:List<JSONObject>,value:String,
    enabled:Boolean=true,onExpandedChange:(Boolean)->Unit={},onSelect:(String)->Unit){
    var expanded by remember { mutableStateOf(false) }
    val active = enabled && options.isNotEmpty()
    val haptic = LocalHapticFeedback.current
    val colors = MiuixTheme.colorScheme
    val actionColor = if(active) colors.onSurfaceVariantActions else colors.disabledOnSecondaryVariant
    fun setExpanded(open: Boolean) {
        expanded = open
        onExpandedChange(open)
    }
    NativePreferenceScale {
        BasicComponent(title=title,summary=summary.ifBlank{null},enabled=active,
            insideMargin=PaddingValues(vertical=16.dp),startAction=nativeSettingIconSlot(active),
            endActions={
                options.firstOrNull { it.getString("value")==value }?.let { option ->
                    Text(option.getString("label"),modifier=Modifier.padding(end=8.dp).weight(1f,fill=false),
                        fontSize=MiuixTheme.textStyles.body2.fontSize,color=actionColor,textAlign=TextAlign.End)
                }
                NativePreferenceArrow(true,actionColor)
                NativeSelectionPopup(expanded,"miuix",options,value,colors.onBackground,colors.surfaceContainer,
                    colors.primary,{setExpanded(false)}) { next ->
                    setExpanded(false)
                    onSelect(next)
                }
            },
            onClick={
                if(active) {
                    haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                    setExpanded(true)
                }
            })
    }
}
