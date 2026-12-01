package io.github.yawasau.speedbackup.webview

import org.json.JSONObject

/** Presentation only: never replaces catalog keys, labels or selection payloads. */
internal data class NativeSelectionPresentation(val name:String,val detail:String,val icon:String,val friendly:Boolean=false)
private val selectionRowId=Regex("row-[0-9]+")
internal fun nativeSelectionPresentation(row:JSONObject):NativeSelectionPresentation? {
    val id=row.optString("pkg")
    val dp=row.optString("displayPackage")
    val label=row.optString("label")
    when{
        dp=="@manage:calls" -> return NativeSelectionPresentation("通話紀錄","撥出、接聽與未接來電紀錄。","backup_calllogs",true)
        dp=="@manage:messages" -> return NativeSelectionPresentation("訊息（簡訊／多媒體訊息）","簡訊與多媒體訊息紀錄。","backup_messages",true)
        dp=="@manage:wifi" -> return NativeSelectionPresentation("Wi-Fi 設定","已儲存的 Wi-Fi 網路與連線設定。","backup_wifi",true)
        dp.startsWith("@manage:media:") -> {
            val file=dp.removePrefix("@manage:media:")
            val suffix=listOf(".tar.zst",".tar.gz",".tar.bz2",".tar.xz",".tar.lz4",".tar.lzma",".tar.lzo",".tar").firstOrNull{file.endsWith(it)}
            val stem=if(suffix==null) file else file.removeSuffix(suffix)
            val icon=when(stem){"DCIM"->"selection-camera";"Pictures"->"selection-image";"Download"->"cdn";else->"backup_media"}
            return NativeSelectionPresentation(stem,"自定義資料夾備份封存檔。",icon,true)
        }
    }
    when(id){
        "@picker:calls" -> return NativeSelectionPresentation(label,"撥出、接聽與未接來電紀錄。","backup_calllogs",true)
        "@picker:messages" -> return NativeSelectionPresentation(label,"簡訊與多媒體訊息紀錄。","backup_messages",true)
        "@picker:wifi" -> return NativeSelectionPresentation(label,"已儲存的 Wi-Fi 網路與連線設定。","backup_wifi",true)
        "@picker:media" -> return NativeSelectionPresentation(label,"備份已設定的自訂資料夾。","backup_media",true)
    }
    // Selection catalogs use row-N identities; installed/removed apps keep their icons.
    if(!id.matches(selectionRowId)||row.optString("displayPackage").isNotEmpty())return null
    val suffix=listOf(".tar.zst",".tar.gz",".tar.bz2",".tar.xz",".tar.lz4",".tar.lzma",".tar.lzo",".tar").firstOrNull{label.endsWith(it)}
    val token=if(suffix==null)label else label.removeSuffix(suffix)
    return when(token){
        "wifi"->NativeSelectionPresentation("Wi-Fi 設定","已儲存的 Wi-Fi 網路與連線設定。","backup_wifi",true)
        "@telephony:messages"->NativeSelectionPresentation("訊息（簡訊／多媒體訊息）","簡訊與多媒體訊息紀錄。","backup_messages",true)
        "@telephony:calls"->NativeSelectionPresentation("通話紀錄","撥出、接聽與未接來電紀錄。","backup_calllogs",true)
        "DCIM"->NativeSelectionPresentation(label,"相機拍攝的相片與影片。","selection-camera")
        "Pictures"->NativeSelectionPresentation(label,"圖片與螢幕截圖。","selection-image")
        "Download"->NativeSelectionPresentation(label,"下載的檔案。","cdn")
        else->NativeSelectionPresentation(label,if(suffix==null)"資料夾內容。" else "備份封存檔。",if(suffix==null)"backup_media" else "Compression_method")
    }
}
