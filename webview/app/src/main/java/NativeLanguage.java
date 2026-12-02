package io.github.yawasau.speedbackup.webview;
import android.content.Context;
/** Explicit app language, independent of the device locale. */
public final class NativeLanguage {
    private static volatile String current="zh-Hant";
    public static String normalize(String value){return "zh-Hans".equals(value)?"zh-Hans":"zh-Hant";}
    public static void set(String value){current=normalize(value);}
    public static String get(){return current;}
    // The first Activity frame can draw before the model worker loads OpenCC.
    public static String openingText(){return "zh-Hans".equals(current) ? "正在打开…" : "正在開啟…";}
    public static String text(Context context,String value){return NativeCatalog.Companion.get(context).text(value,current);}
}
