-keep class com.xayah.dex.HiddenApiUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.TimelineUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.NotificationUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.NetworkUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.SsaidUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.HttpUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.CCUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.WebDavUtil { public static void main(java.lang.String[]); }

-keep class android.** { *; }
-keep class com.android.** { *; }
-keep class libcore.** { *; }
-keep class dev.rikka.tools.refine.** { *; }

-keep class * implements io.ktor.client.HttpClientEngineContainer { *; }
-keep class io.ktor.client.engine.cio.CIO { *; }
-keep class io.ktor.client.engine.cio.CIOEngineContainer { *; }
-keep class org.slf4j.** { *; }
-keep class org.slf4j.nop.** { *; }
-keep class * implements org.slf4j.spi.SLF4JServiceProvider { *; }
-dontwarn io.ktor.**
-dontwarn kotlinx.coroutines.**
-dontwarn kotlinx.serialization.**
-dontwarn nl.adaptivity.xmlutil.**
-dontwarn org.slf4j.**

-keepattributes *Annotation*,InnerClasses,EnclosingMethod
-dontobfuscate
-keep class com.xayah.dex.GuardLifecycle { public static void main(java.lang.String[]); }
-dontwarn **

-keep class com.xayah.dex.WebDavDiscoveryUtil { public static void main(java.lang.String[]); }
-keep class com.xayah.dex.AppStateUtil { public static void main(java.lang.String[]); }

# LSPosed AndroidHiddenApiBypass 6.1: keep full helper graph.
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class com.xayah.dex.HiddenApiBypassBridge { *; }

# SpeedBackup 464 r3: keep unified root daemon CLI entry and all members.
-keep class com.xayah.dex.SpeedBackupRootDaemon { *; }

# SpeedBackup r501: keep root daemon supervisor CLI entry; R8 may strip it because it is only invoked from tools.sh app_process.
-keep class com.xayah.dex.DaemonSupervisorUtil { *; }

# SpeedBackup r43: keep inventory helper used by HiddenApiUtil/root daemon.
-keep class com.xayah.dex.AppInventoryUtil { *; }

# SpeedBackup r201: durable display-timeout transaction and watchdog must survive R8.

-keep class com.xayah.dex.TelephonyUtil { public static void main(java.lang.String[]); }

-keep class com.xayah.dex.FakeContext** { *; }

-keep class com.xayah.dex.PowerNotifyUtil { public static void main(java.lang.String[]); }

# Preserve isolated protocol conformance entry without exposing another CLI command.
-keepclassmembers class com.xayah.dex.PowerNotifyUtil { static java.lang.String execute(java.lang.String[], java.io.File); }

-keep class com.xayah.dex.AppListIcons { public static void main(java.lang.String[]); }

-keep class com.xayah.dex.AppListReturn { public static void main(java.lang.String[]); }


-keep public class com.xayah.dex.AppListTheme { public static void main(java.lang.String[]); }

# Keep the small completion coordinator inspectable for isolated no-network conformance probes.
-keep class com.xayah.dex.PowerCompletion { *; }
-keep interface com.xayah.dex.PowerCompletion$Calls { *; }

-keep class com.xayah.dex.MulticastGuard { public static void main(java.lang.String[]); }

-keep class com.xayah.dex.WifiConnectionWatch { public static void main(java.lang.String[]); }

-keep class com.xayah.dex.InstallVerification { public static void main(java.lang.String[]); }

-keep class com.xayah.dex.LegacyDeveloperPolicyRestore { public static void main(java.lang.String[]); }
