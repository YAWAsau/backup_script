package com.xayah.dex;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.app.AppOpsManagerHidden;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerHidden;
import android.os.Build;
import android.os.IBinder;
import android.os.UserHandleHidden;
import android.net.Uri;
import android.net.LocalSocket;
import android.view.SurfaceControlHidden;

import com.android.server.display.DisplayControlHidden;

import com.xayah.dex.compat.ActivityCompat;
import com.xayah.dex.compat.AppOpsCompat;
import com.xayah.dex.compat.HiddenApiReflection;
import com.xayah.dex.compat.HiddenApiServices;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import dev.rikka.tools.refine.Refine;

public class HiddenApiUtil {
    public static final String VERSION = DexBuildInfo.VERSION;
    /**
     * 單 JVM 批量命令期間的輕量快取。只快取系統層級固定資料或同一輪已讀 package metadata；
     * 不跨 JVM、不落檔，避免一致性風險。
     */
    private static final Map<String, PackageInfo> sPackageInfoCache = new HashMap<>();
    private static final Map<String, Integer> sPackageUidCache = new HashMap<>();
    private static final Map<String, String> sPackageLabelCache = new HashMap<>();

    private static boolean sHumanLog = false;
    private static final String FLAG_USER = "user";
    private static final String FLAG_SYSTEM = "system";
    private static final String FLAG_XPOSED = "xposed";
    private static final String FORMAT_LABEL = "label";
    private static final String FORMAT_PKG_NAME = "pkgName";
    private static final String FORMAT_FLAG = "flag";
    /**
     * 診斷開關: 環境變數 HIDDENAPI_DEBUG 設為 1/true/yes 時, 將被靜默吞掉的反射例外印到 stderr。
     * 預設關閉, stdout 備份資料格式不受影響。
     */
    private static final boolean DEBUG = parseDebugFlag();

    private static boolean parseDebugFlag() {
        try {
            String v = System.getenv("HIDDENAPI_DEBUG");
            if (v == null) {
                return false;
            }
            v = v.trim().toLowerCase(Locale.ROOT);
            return v.equals("1") || v.equals("true") || v.equals("yes");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void debugThrowable(String context, Throwable t) {
        if (DEBUG && t != null) {
            System.err.println("[HiddenApiUtil][DEBUG] " + context + ": " + t.getClass().getName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : ""));
        }
    }

    private static String describeSpecs(CallSpec... specs) {
        if (specs == null || specs.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < specs.length; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(specs[i].methodName).append('/')
                    .append(specs[i].args == null ? 0 : specs[i].args.length);
        }
        return sb.toString();
    }

    private static void onHelp() {
        DaemonOutput.current().println("HiddenApiUtil 指令說明:");
        DaemonOutput.current().println("  help  顯示此說明");
        DaemonOutput.current().println("  version / --version / -v  顯示版本資訊");
        DaemonOutput.current().println("  AppState daemon: app_process /system/bin com.xayah.dex.AppStateUtil daemonunix SOCKET [idleSec] [ownerPid]");
        DaemonOutput.current().println("  HiddenApi daemon: app_process /system/bin com.xayah.dex.HiddenApiUtil daemonunix SOCKET [idleSec] [ownerPid]");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  getPackageLabel USER_ID PACKAGE PACKAGE PACKAGE ...  取得應用名稱");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  getPackageArchiveInfo APK_FILE  讀取 APK 檔案資訊");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  hiddenApiBypassStatus  初始化並顯示 AndroidHiddenApiBypass softgate 狀態（狀態失敗不代表功能失敗）");
        DaemonOutput.current().println("  hiddenApiRuntimeProbe [USER_ID PACKAGE]  依官方 non-SDK 限制邊界做 Hidden API runtime probe；可附 package 檢查 appops/standby shell 行為");
        DaemonOutput.current().println("  cgroupFreezeStart USER_ID PACKAGE [PID|-1] [TIMEOUT_MS] [OWNER]  daemon 內啟動 cgroup freezer lifecycle guard；backup/restore app-scope 會在 Dex 內強制 package-scope，processObserver 仍可用 pid-scope");
        DaemonOutput.current().println("  cgroupFreezeRefreshPrimary USER_ID PACKAGE [REASON] [TIMEOUT_MS]  primary app-scope 活躍時重新掃描/凍結全部目前存活 pid，避免高風險 App 在 payload 期間恢復可互動");
        DaemonOutput.current().println("  cgroupFreezeStop TOKEN [USER_ID PACKAGE]  停止 cgroup freezer guard 並驗證還原原始 frozen 狀態");
        DaemonOutput.current().println("  cgroupFreezeStatus  列出 daemon 內 cgroup freezer guard 狀態");
        DaemonOutput.current().println("  cgroupFreezeDaemonEnsure [REASON]  批次開始前啟動/確認 native cgfreezerd 持久 session；daemon 不隨每 App 關閉，每 App 只快速 SCAN/FREEZE/THAW/KILL");
        DaemonOutput.current().println("  cgroupFreezeRestorePackage USER_ID PACKAGE  依 package 還原 cgroup freezer persistent state");
        DaemonOutput.current().println("  cgroupFreezeRestoreAll [REASON]  還原所有 cgroup freezer persistent state");
        DaemonOutput.current().println("  cgroupFreezeCleanupStale [REASON] [TTL_MS]  還原並清理過期 cgroup freezer persistent state");
        DaemonOutput.current().println("  daemon-only commands: getPackageUid / appInventoryPkgUid / appInventoryPackageStatus / appInventoryPackageStatusBatch / appInventoryPackageFactsBatch / preRestorePackageStateBatch / installerContextFacts / restoreInstallFacts / restoreInstallPlan / restoreInstallPlanBatch / appInventoryPostInstallFactsBatch / appKillGuard / appWakeBlockStart / appWakeBlockStop / appWakeBlockStatus / appWakeBlockHold / appWakeBlockRestoreObserverToken / appWakeBlockRestorePackage / appWakeBlockRestoreAll / appWakeBlockCleanupStale / uidNetBlockStart / uidNetBlockStop / uidNetBlockStatus / uidNetBlockRestorePackage / uidNetBlockRestoreAll / uidNetBlockCleanupStale / uidNetBlockProbe / cgroupFreezeStart / cgroupFreezeRefreshPrimary / cgroupFreezeStop / cgroupFreezeStatus / cgroupFreezeDaemonEnsure / cgroupFreezeRestorePackage / cgroupFreezeRestoreAll / cgroupFreezeCleanupStale / processObserverWatch / processObserverStart / processObserverStop / processObserverBatchStart / processObserverBatchStop / processObserverBatchCleanupStale / processObserverRestoreSessionStart / processObserverStatus / processObserverTop / processObserverForeground / uidLiveState / uidObserverProbe / uidObserverWatch / packageLiveState / packageInstallSnapshot / packageRestrictionSnapshot / forceStopPackageVerify / hiddenApiRuntimeProbe / getInstallSourceInfo / installSessionCreate / installSessionCommit / forceStopPackageBatch");
        DaemonOutput.current().println("    上述熱路徑只能透過 HiddenApi daemon socket 呼叫，不再提供單次 app_process CLI fallback");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  getInstalledPackagesAsUser USER_ID FILTER_FLAG(user|system|xposed) FORMAT(label|pkgName|flag)  取得安裝清單");
        DaemonOutput.current().println("  appInventorySnapshot USER_ID [jsonl|appinfo|pkgName|pkgVerMap|pkgUidMap] [user|system|xposed|all] [refresh]  一次取得 package/label/uid/version/source/flag 與 Xposed module facts inventory");
        DaemonOutput.current().println("  appInventoryGetlist USER_ID [targetPackageCsv] [refresh]  單次輸出 appList 所需 user/xposed + 白名單/system HOME/IME + Xposed framework/module metadata");
        DaemonOutput.current().println("  appInventoryPkgUid USER_ID PACKAGE [refresh]  單包取得 PackageManager 當下 UID，供 restore install 後 chown refresh");
        DaemonOutput.current().println("  appInventoryPackageStatus USER_ID PACKAGE [refresh]  單包取得 PackageManager 當下 installed/uid/version/source/dataDir 狀態");
        DaemonOutput.current().println("  appInventoryPackageStatusBatch USER_ID PACKAGE [PACKAGE...] [refresh]  批量取得 PackageManager packageStatus NDJSON");
        DaemonOutput.current().println("  appInventoryPackageFactsBatch USER_ID PACKAGE [PACKAGE...] [refresh]  批量取得 PackageManager/installer/source/split/dataDir TSV facts");
        DaemonOutput.current().println("  preRestorePackageStateBatch USER_ID PACKAGE [PACKAGE...] [refresh]  恢復前批量取得 user-installed/any-user/hidden/suspended/installer TSV facts");
        DaemonOutput.current().println("  installerContextFacts USER_ID TARGET_PACKAGE INSTALLER_PACKAGE [refresh]  取得 installer package 是否可用、UID、dataDir 與安裝來源 context facts");
        DaemonOutput.current().println("  restoreInstallFacts USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [POLICY] [refresh]  同次安裝 plan/context facts，request-local snapshot");
        DaemonOutput.current().println("  restoreInstallPlan USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [POLICY] [refresh]  Dex install plan facts，session-only policy");
        DaemonOutput.current().println("  restoreInstallPlanBatch USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [PACKAGE APK_KIND BACKUP_INSTALLER...] [POLICY] [refresh]  批量 install plan facts");
        DaemonOutput.current().println("  packageFacts USER_ID PACKAGE [refresh]  單包 PackageManager facts TSV，給 shell 替代 pm path/list/get uid");
        DaemonOutput.current().println("  packageInstalledUsers PACKAGE [MAX_USER_ID] [refresh]  掃描 package 已安裝 user facts TSV");
        DaemonOutput.current().println("  packageVisibleAfterInstall USER_ID PACKAGE [refresh]  安裝後 bounded 可見性 facts TSV");
        DaemonOutput.current().println("  appInventoryPostInstallFactsBatch USER_ID PACKAGE [PACKAGE...] [refresh]  安裝提交後批量重新取得 PackageManager facts TSV");
        DaemonOutput.current().println("  defaultRoleFacts USER_ID  批量輸出 HOME/DIALER/SMS/BROWSER/ASSISTANT role holders facts TSV");
        DaemonOutput.current().println("  storageMediaFacts USER_ID  輸出 emulated/data/media/storage facts TSV");
        DaemonOutput.current().println("  storageVolumeFacts USER_ID [PATH]  輸出 File/StorageManager volume facts TSV");
        DaemonOutput.current().println("  homeImeLauncherFacts USER_ID [refresh]  輸出 default HOME/IME 與 launcher candidates facts TSV");
        DaemonOutput.current().println("  uidNetBlockStart USER_ID PACKAGE [netpolicy|auto|netd|none] [LOG_PATH]  daemon 內啟動高風險 App per-UID 網路封鎖；優先 INetworkPolicyManager direct，netd 為手動 hard mode");
        DaemonOutput.current().println("  uidNetBlockStop TOKEN [USER_ID PACKAGE]  停止 per-UID 網路封鎖並驗證還原");
        DaemonOutput.current().println("  uidNetBlockStatus  列出 daemon 內 UID 網路封鎖狀態");
        DaemonOutput.current().println("  uidNetBlockRestorePackage USER_ID PACKAGE  從 Dex persistent snapshot 依 package 還原 UID 網路封鎖");
        DaemonOutput.current().println("  uidNetBlockRestoreAll [REASON]  還原所有 UID 網路封鎖 snapshot");
        DaemonOutput.current().println("  uidNetBlockCleanupStale [REASON] [TTL_MS]  清理超過 TTL 的 UID 網路封鎖 snapshot，清理前先嘗試還原");
        DaemonOutput.current().println("  uidNetBlockProbe USER_ID PACKAGE  診斷 netpolicy/netd direct Binder 能力與實際 policy 常數");
        DaemonOutput.current().println("  processObserverWatch USER_ID PACKAGE DURATION_MS [monitor|cgroup-freeze|stop-app|guard-stop|guard-stop-appops|guard-stop-restricted|kill|kill-stop|guard-kill|guard-kill-restricted] [LOG_PATH]  debug only：限時阻塞測試；tools 主流程請用 Start/Stop token lifecycle");
        DaemonOutput.current().println("  processObserverStart USER_ID PACKAGE [monitor|cgroup-freeze|stop-app|guard-stop|guard-stop-appops|guard-stop-restricted|kill|kill-stop|guard-kill|guard-kill-restricted] [LOG_PATH]  daemon 內新增 global observer target；正式 tools app lifecycle 使用，Stop 時自動恢復 wake-block");
        DaemonOutput.current().println("  processObserverStop TOKEN  停止 daemon 內 process observer");
        DaemonOutput.current().println("  processObserverBatchStart USER_ID SPEC_FILE  從 tab spec 一次新增多個 process observer target，降低 per-app root/unixsock round-trip");
        DaemonOutput.current().println("  processObserverBatchStop STATE_FILE [USER_ID] [SUMMARY_OUT]  依 tools 保存的 batch token state 一次停止多個 observer target，可輸出每 package summary TSV");
        DaemonOutput.current().println("  processObserverBatchCleanupStale [REASON] [TTL_MS]  還原並清理過期 batch persistent safety state，TTL=0 可在正常收尾時全清");
        DaemonOutput.current().println("  processObserverRestoreSessionStart USER_ID COMPARE_MAP PKGS_OUT [POLICY] [LOG_PATH] [HOME_PKG] [IME_PKG] [FACTS_OUT]  Dex 直接從恢復 compare map 建立 restore guard session，輸出 facts cache，跳過 shell 逐 App spec builder");
        DaemonOutput.current().println("  processObserverStatus  列出 daemon 內 process observer 狀態");
        DaemonOutput.current().println("  processObserverTop USER_ID  直接查 IActivityTaskManager TOP，不跑 dumpsys，不接管 planner");
        DaemonOutput.current().println("  processObserverForeground USER_ID PACKAGE [PACKAGE...]  輸出 top/alive/active 狀態，不接管 backup/restore decision");
        DaemonOutput.current().println("  packageLiveState USER_ID PACKAGE [PACKAGE...]  合併 PM installed/uid/version 與 ProcessObserver top/alive，facts-only，不算 hash");
        DaemonOutput.current().println("  packageInstallSnapshot USER_ID PACKAGE [PACKAGE...]  讀取 installer/sourceDir/dataDir/MATCH_UNINSTALLED/packagesForUid，facts-only，不算 hash");
        DaemonOutput.current().println("  packageRestrictionSnapshot USER_ID PACKAGE [PACKAGE...]  讀取 standby/hibernation/auto-revoke/AppOps 限制狀態，facts-only，不算 hash");
        DaemonOutput.current().println("  deviceFacts  輸出 Dex 內建機型映射後的設備 facts JSON；Device_List 不再外置");
        DaemonOutput.current().println("  uidLiveState USER_ID PACKAGE [PACKAGE...]  以 IUidObserver API probe + running process snapshot 輸出 UID active/procState，facts-only，不算 hash");
        DaemonOutput.current().println("  uidObserverProbe  探測 IActivityManager.registerUidObserver hidden API 是否存在，不註冊長駐 observer");
        DaemonOutput.current().println("  uidObserverWatch USER_ID PACKAGE [DURATION_MS]  短時間註冊 IUidObserver 收集 UID 事件，debug only，planner=0");
        DaemonOutput.current().println("  forceStopPackageVerify USER_ID PACKAGE [TIMEOUT_MS]  force-stop 後直接驗證 alive/top 狀態，失敗交 native kill fallback");
        DaemonOutput.current().println("  appKillGuard USER_ID PACKAGE [stop-app|guard-stop|kill-stop|guard-kill]  單次執行 force-stop/killUid/killProcessGroup 並輸出 top-check/verify/killState");
        DaemonOutput.current().println("  appWakeBlockStart USER_ID PACKAGE [normal|appops|restricted] [LOG_PATH]  daemon 內啟動短窗口喚醒阻擋，保存 AppOps/standby 原狀態");
        DaemonOutput.current().println("  appWakeBlockStop TOKEN  恢復 appWakeBlockStart 保存的 AppOps/standby 狀態");
        DaemonOutput.current().println("  appWakeBlockStatus  列出 daemon 內 wake-block 狀態");
        DaemonOutput.current().println("  appWakeBlockHold USER_ID PACKAGE DURATION_MS [normal|appops|restricted] [LOG_PATH]  單次測試：套 wake-block、等待、再自動恢復");
        DaemonOutput.current().println("  appWakeBlockRestoreObserverToken TOKEN  從 Dex persistent snapshot 依 processObserver token 還原 wake-block");
        DaemonOutput.current().println("  appWakeBlockRestorePackage USER_ID PACKAGE  從 Dex persistent snapshot 依 package 還原 wake-block");
        DaemonOutput.current().println("  appWakeBlockRestoreAll  還原所有 Dex persistent wake-block snapshot");
        DaemonOutput.current().println("  appWakeBlockCleanupStale [REASON] [TTL_MS]  清理超過 TTL 的 Dex persistent wake-block snapshot，清理前先嘗試還原");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  forceStopPackage USER_ID PACKAGE PACKAGE PACKAGE ...  透過 ActivityManager hidden API 批量停止套件，用於備份前 soft freeze");
        DaemonOutput.current().println("  forceStopPackageBatch USER_ID --stdin  從 stdin 批量讀取套件名稱並停止");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  appOpsScopeDetail USER_ID [PACKAGE OP OP ...] ...  單次 JVM 讀取 package/uid/effective AppOps scope 診斷");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  setDisplayPowerMode MODE(POWER_MODE_OFF: 0, POWER_MODE_NORMAL: 2)  設定螢幕電源模式");
        DaemonOutput.current().println();
    }

    private static void printVersion() {
        DaemonOutput.current().println(DexBuildInfo.VERSION_DISPLAY);
    }

    private static void onCommand(String cmd, String[] args) {
        switch (cmd) {
            case "getPackageLabel":
                getPackageLabel(args);
                break;
            case "restoreInternalClearQuiet":
            case "restoreInternalClear":
            case "restoreInternalPermissions":
                internalFileOperation(args);
                break;
            case "getAppRestorePolicy":
                getAppRestorePolicy(args);
                break;
            case "externalRestorePolicy":
                ExternalRestorePolicy.command(args);
                break;
            case "getPackageArchiveInfo":
                getPackageArchiveInfo(args);
                break;
            case "getInstalledPackagesAsUser":
                getInstalledPackagesAsUser(args);
                break;
            case "appInventorySnapshot":
                appInventorySnapshot(args);
                break;
            case "appInventoryGetlist":
                appInventoryGetlist(args);
                break;
            case "appInventoryPkgUid":
                appInventoryPkgUid(args);
                break;
            case "appInventoryPackageStatus":
                appInventoryPackageStatus(args);
                break;
            case "appInventoryPackageStatusBatch":
                appInventoryPackageStatusBatch(args);
                break;
            case "appInventoryPackageFactsBatch":
                appInventoryPackageFactsBatch(args);
                break;
            case "preRestorePackageStateBatch":
                preRestorePackageStateBatch(args);
                break;
            case "installerContextFacts":
                installerContextFacts(args);
                break;
            case "restoreInstallFacts":
                restoreInstallFacts(args);
                break;
            case "restoreInstallPlan":
                restoreInstallPlan(args);
                break;
            case "restoreInstallPlanBatch":
                restoreInstallPlanBatch(args);
                break;
            case "packageFacts":
                packageFacts(args);
                break;
            case "packageInstalledUsers":
                packageInstalledUsers(args);
                break;
            case "packageVisibleAfterInstall":
                packageVisibleAfterInstall(args);
                break;
            case "appInventoryPostInstallFactsBatch":
                appInventoryPostInstallFactsBatch(args);
                break;
            case "defaultRoleFacts":
                defaultRoleFacts(args);
                break;
            case "storageMediaFacts":
                storageMediaFacts(args);
                break;
            case "storageVolumeFacts":
                storageVolumeFacts(args);
                break;
            case "homeImeLauncherFacts":
                homeImeLauncherFacts(args);
                break;
            case "deviceFacts":
                deviceFacts();
                break;
            case "processObserverWatch":
                processObserverWatch(args);
                break;
            case "processObserverStart":
                processObserverStart(args);
                break;
            case "processObserverStop":
                processObserverStop(args);
                break;
            case "processObserverBatchStart":
                processObserverBatchStart(args);
                break;
            case "processObserverBatchStop":
                processObserverBatchStop(args);
                break;
            case "processObserverBatchCleanupStale":
                processObserverBatchCleanupStale(args);
                break;
            case "processObserverRestoreSessionStart":
                processObserverRestoreSessionStart(args);
                break;
            case "processObserverStatus":
                processObserverStatus();
                break;
            case "processObserverTop":
                processObserverTop(args);
                break;
            case "audioPlaybackState":
                DaemonOutput.current().print(AudioPlaybackGuard.status(parseIntArg(args, 1, 0), args.length > 2 ? args[2] : ""));
                break;
            case "processObserverForeground":
                processObserverForeground(args);
                break;
            case "packageLiveState":
                packageLiveState(args);
                break;
            case "packageInstallSnapshot":
                packageInstallSnapshot(args);
                break;
            case "packageRestrictionSnapshot":
                packageRestrictionSnapshot(args);
                break;
            case "uidLiveState":
            case "uidObserverState":
                uidLiveState(args);
                break;
            case "uidObserverProbe":
                uidObserverProbe();
                break;
            case "uidObserverWatch":
                uidObserverWatch(args);
                break;
            case "forceStopPackageVerify":
                forceStopPackageVerify(args);
                break;
            case "appKillGuard":
                appKillGuard(args);
                break;
            case "appWakeBlockStart":
                appWakeBlockStart(args);
                break;
            case "appWakeBlockStop":
                appWakeBlockStop(args);
                break;
            case "appWakeBlockStatus":
                appWakeBlockStatus();
                break;
            case "appWakeBlockHold":
                appWakeBlockHold(args);
                break;
            case "appWakeBlockRestoreObserverToken":
                appWakeBlockRestoreObserverToken(args);
                break;
            case "appWakeBlockRestorePackage":
                appWakeBlockRestorePackage(args);
                break;
            case "appWakeBlockRestoreAll":
                appWakeBlockRestoreAll(args);
                break;
            case "appWakeBlockCleanupStale":
                appWakeBlockCleanupStale(args);
                break;
            case "uidNetBlockStart":
                uidNetBlockStart(args);
                break;
            case "uidNetBlockStop":
                uidNetBlockStop(args);
                break;
            case "uidNetBlockStatus":
                uidNetBlockStatus();
                break;
            case "uidNetBlockRestorePackage":
                uidNetBlockRestorePackage(args);
                break;
            case "uidNetBlockRestoreAll":
                uidNetBlockRestoreAll(args);
                break;
            case "uidNetBlockCleanupStale":
                uidNetBlockCleanupStale(args);
                break;
            case "uidNetBlockProbe":
                uidNetBlockProbe(args);
                break;
            case "cgroupFreezeStart":
                cgroupFreezeStart(args);
                break;
            case "cgroupFreezeRefreshPrimary":
                cgroupFreezeRefreshPrimary(args);
                break;
            case "cgroupFreezeStop":
                cgroupFreezeStop(args);
                break;
            case "cgroupFreezeStatus":
                cgroupFreezeStatus();
                break;
            case "cgroupFreezeDaemonEnsure":
                cgroupFreezeDaemonEnsure(args);
                break;
            case "cgroupFreezeRestorePackage":
                cgroupFreezeRestorePackage(args);
                break;
            case "cgroupFreezeRestoreAll":
                cgroupFreezeRestoreAll(args);
                break;
            case "cgroupFreezeCleanupStale":
                cgroupFreezeCleanupStale(args);
                break;
            case "forceStopPackage":
                forceStopPackage(args);
                break;
            case "forceStopPackageBatch":
                forceStopPackageBatch(args);
                break;
            case "appOpsScopeDetail":
                appOpsScopeDetail(args);
                break;
            case "setDisplayPowerMode":
                setDisplayPowerMode(args);
                break;
            case "hiddenApiBypassStatus":
                HiddenApiBypassBridge.printStatus();
                break;
            case "hiddenApiRuntimeProbe":
                hiddenApiRuntimeProbe(args);
                break;
            case "daemonunix":
                cmdDaemonUnix(args);
                break;
            case "version":
            case "--version":
            case "--Version":
            case "-v":
                printVersion();
                break;
            case "help":
                onHelp();
                break;
            default:
                DaemonOutput.current().println("UNKNOWN_COMMAND " + sanitizeDiagValue(cmd));
                System.exit(1);
        }
    }

    public static void main(String[] args) {
        String cmd;
        if (args != null && args.length > 0) {
            cmd = args[0];
            if (!isColdInfoCommand(cmd)) {
                HiddenApiBypassBridge.installExemptionsOnce();
            }
            onCommand(cmd, args);
        } else {
            onHelp();
        }
        System.exit(0);
    }

    private static boolean isColdInfoCommand(String cmd) {
        return "version".equals(cmd) || "--version".equals(cmd) || "--Version".equals(cmd)
                || "-v".equals(cmd) || "help".equals(cmd);
    }

    private static void deviceFacts() {
        DaemonOutput.current().print(DeviceFactsUtil.json());
    }

    private static final int DAEMON_PROTOCOL_VERSION = 1;

    private static void cmdDaemonUnix(String[] args) {
        if (args == null || args.length < 2) {
            System.err.println("HIDDENAPI_DAEMON_BAD_ARGS daemonunix <socketPath> [idleTimeoutSec] [ownerPid]");
            System.exit(2);
        }
        String socketPath = args[1];
        long idleTimeoutMs = 1800_000L;
        if (args.length >= 3) {
            try { idleTimeoutMs = Math.max(1L, Long.parseLong(args[2])) * 1000L; } catch (Throwable ignored) {}
        }
        final int ownerPid = args.length >= 4 ? parsePositiveInt(args[3], -1) : -1;
        DaemonBootstrap.runUnixDaemon(
                "HIDDENAPI",
                socketPath,
                idleTimeoutMs,
                ownerPid,
                "HIDDENAPI_DAEMON_READY_UNIX " + socketPath,
                false,
                HiddenApiUtil::handleDaemonClient);
    }

    private static void handleDaemonClient(LocalSocket client) {
        try (LocalSocket c = client) {
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            DaemonBootstrap.RequestHeader header=DaemonBootstrap.readRequestHeader(in);
            String command=header.command;
            byte[] bodyBytes;
            int rc;
            String name;
            String body;
            if (!header.valid(DAEMON_PROTOCOL_VERSION)) {
                rc = 2;
                name = "BAD_REQUEST";
                body = "HIDDENAPI_DAEMON_BAD_REQUEST\n";
            } else {
                bodyBytes = header.readBody(in);
                DaemonRunResult result = runDaemonCommand(command, bodyBytes);
                rc = result.rc;
                name = rc == 0 ? "OK" : "FAIL";
                body = result.stdout;
            }
            DaemonBootstrap.writeResult(out,rc,name,body);
        } catch (Throwable t) {
            System.err.println("[hiddenapi-daemon] " + t.getClass().getName() + ": " + sanitizeMachineValue(t.getMessage()));
        }
    }

    static synchronized DaemonRunResult runDaemonCommand(String command, byte[] bodyBytes) {
        AppInventoryUtil.clearCache(); // Inventory is shared only within this request.
        sPackageInfoCache.clear();
        sPackageUidCache.clear();
        sPackageLabelCache.clear();
        if (command == null) command = "";
        command = command.trim();
        String body = new String(bodyBytes == null ? new byte[0] : bodyBytes, StandardCharsets.UTF_8);
        List<String> argsList = new ArrayList<>();
        argsList.add(command);
        if (!body.isEmpty()) {
            String[] lines = body.split("\\n", -1);
            for (int i = 0; i < lines.length - (body.endsWith("\n") ? 1 : 0); i++) {
                String line = lines[i];
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                argsList.add(line);
            }
        }
        String[] cmdArgs = argsList.toArray(new String[0]);
        if ("ping".equals(command)) {
            return new DaemonRunResult(0, "PONG\n");
        }
        if ("forceStopPackageBatch".equals(command)) {
            return forceStopPackageBatchDaemonCommand(cmdArgs);
        }
        if ("appInventorySnapshot".equals(command)) {
            return appInventorySnapshotDaemonCommand(cmdArgs);
        }
        if ("appInventoryGetlist".equals(command)) {
            return appInventoryGetlistDaemonCommand(cmdArgs);
        }
        if ("appInventoryPkgUid".equals(command)) {
            return appInventoryPkgUidDaemonCommand(cmdArgs);
        }
        if ("appInventoryPackageStatus".equals(command)) {
            return appInventoryPackageStatusDaemonCommand(cmdArgs);
        }
        if ("appInventoryPackageStatusBatch".equals(command)) {
            return appInventoryPackageStatusBatchDaemonCommand(cmdArgs);
        }
        if ("appInventoryPackageFactsBatch".equals(command)) {
            return appInventoryPackageFactsBatchDaemonCommand(cmdArgs);
        }
        if ("preRestorePackageStateBatch".equals(command)) {
            return preRestorePackageStateBatchDaemonCommand(cmdArgs);
        }
        if ("installerContextFacts".equals(command)) {
            return installerContextFactsDaemonCommand(cmdArgs);
        }
        if ("restoreInstallFacts".equals(command)) {
            return restoreInstallFactsDaemonCommand(cmdArgs);
        }
        if ("restoreInstallPlan".equals(command)) {
            return restoreInstallPlanDaemonCommand(cmdArgs);
        }
        if ("restoreInstallPlanBatch".equals(command)) {
            return restoreInstallPlanBatchDaemonCommand(cmdArgs);
        }
        if ("packageFacts".equals(command)) {
            return packageFactsDaemonCommand(cmdArgs);
        }
        if ("packageInstalledUsers".equals(command)) {
            return packageInstalledUsersDaemonCommand(cmdArgs);
        }
        if ("restorePackageVisible".equals(command)) {
            try { return restorePackageVisible(cmdArgs); }
            catch (Throwable e) {
                return new DaemonRunResult(125, "RESTORE_PACKAGE_MAPS_UNSAFE retry=false exception="
                        + sanitizeMachineValue(e.getClass().getName()) + " reason="
                        + sanitizeMachineValue(e.getMessage()) + "\n");
            }
        }
        if ("packageVisibleAfterInstall".equals(command)) {
            return packageVisibleAfterInstallDaemonCommand(cmdArgs);
        }
        if ("appInventoryPostInstallFactsBatch".equals(command)) {
            return appInventoryPostInstallFactsBatchDaemonCommand(cmdArgs);
        }
        if ("defaultRoleFacts".equals(command)) {
            return defaultRoleFactsDaemonCommand(cmdArgs);
        }
        if ("storageMediaFacts".equals(command)) {
            return storageMediaFactsDaemonCommand(cmdArgs);
        }
        if ("storageVolumeFacts".equals(command)) {
            return storageVolumeFactsDaemonCommand(cmdArgs);
        }
        if ("homeImeLauncherFacts".equals(command)) {
            return homeImeLauncherFactsDaemonCommand(cmdArgs);
        }
        if ("processObserverWatch".equals(command)) {
            return processObserverWatchDaemonCommand(cmdArgs);
        }
        if ("processObserverStart".equals(command)) {
            return processObserverStartDaemonCommand(cmdArgs);
        }
        if ("processObserverStop".equals(command)) {
            return processObserverStopDaemonCommand(cmdArgs);
        }
        if ("processObserverBatchStart".equals(command)) {
            return processObserverBatchStartDaemonCommand(cmdArgs);
        }
        if ("processObserverBatchStop".equals(command)) {
            return processObserverBatchStopDaemonCommand(cmdArgs);
        }
        if ("processObserverBatchCleanupStale".equals(command)) {
            return processObserverBatchCleanupStaleDaemonCommand(cmdArgs);
        }
        if ("processObserverRestoreSessionStart".equals(command)) {
            return processObserverRestoreSessionStartDaemonCommand(cmdArgs);
        }
        if ("processObserverStatus".equals(command)) {
            return new DaemonRunResult(0, ProcessObserverUtil.status());
        }
        if ("processObserverTop".equals(command)) {
            return processObserverTopDaemonCommand(cmdArgs);
        }
        if ("audioPlaybackWatch".equals(command)) {
            return new DaemonRunResult(0, AudioPlaybackGuard.start(parseIntArg(cmdArgs, 1, 0), cmdArgs.length > 2 ? cmdArgs[2] : ""));
        }
        if ("audioPlaybackState".equals(command)) {
            return new DaemonRunResult(0, AudioPlaybackGuard.status(parseIntArg(cmdArgs, 1, 0), cmdArgs.length > 2 ? cmdArgs[2] : ""));
        }
        if ("processObserverForeground".equals(command)) {
            return processObserverForegroundDaemonCommand(cmdArgs);
        }
        if ("processObserverWchan".equals(command)) {
            return new DaemonRunResult(0, ProcessObserverUtil.wchanStatus(parseIntArg(cmdArgs, 1, -1),
                    cmdArgs.length > 2 ? cmdArgs[2] : "", cmdArgs.length > 3 ? cmdArgs[3] : ""));
        }
        if ("backupGuardRelease".equals(command)) {
            String result = BackupGuardRelease.release(cmdArgs);
            return new DaemonRunResult(OperationResult.exitCode(result, "backup-guard-release"), result);
        }
        if ("developerVerificationStatus".equals(command)) {
            return new DaemonRunResult(0, InstallVerification.status(parseIntArg(cmdArgs, 1, -1)) + "\n");
        }

        if ("installAutoRestoreBegin".equals(command) || "installAutoRestoreEnd".equals(command)) {
            String result=InstallAutoRestoreGuard.daemon(cmdArgs);
            return new DaemonRunResult(OperationResult.exitCode(result,"install-auto-restore"),result);
        }
        if ("guardLifecycle".equals(command)) {
            String result=GuardLifecycle.run(cmdArgs.length==2?cmdArgs[1]:"");
            return new DaemonRunResult(OperationResult.exitCode(result,"guard-lifecycle"),result);
        }
        if ("runStateCleanup".equals(command)) {
            String result=RunStateCleanup.run(cmdArgs.length==2?cmdArgs[1]:"exit_cleanup");
            return new DaemonRunResult(OperationResult.exitCode(result,"run-state-cleanup"),result);
        }
        if ("powerJob".equals(command)) {
            try {return new DaemonRunResult(0,PowerNotifyUtil.localJob(java.util.Arrays.copyOfRange(cmdArgs,1,cmdArgs.length))+"\n");}
            catch(Exception e){return new DaemonRunResult(1,"POWER_JOB_FAILED\n");}
        }
        if ("appstatePublishMaps".equals(command)) {
            String result=GuardLifecycle.publishMaps(cmdArgs);
            return new DaemonRunResult(OperationResult.exitCode(result,"snapshot-map-publish"),result);
        }
        if ("packageLiveState".equals(command)) {
            return packageLiveStateDaemonCommand(cmdArgs);
        }
        if ("packageInstallSnapshot".equals(command)) {
            return packageInstallSnapshotDaemonCommand(cmdArgs);
        }
        if ("packageRestrictionSnapshot".equals(command)) {
            return packageRestrictionSnapshotDaemonCommand(cmdArgs);
        }
        if ("uidLiveState".equals(command) || "uidObserverState".equals(command)) {
            return uidLiveStateDaemonCommand(cmdArgs);
        }
        if ("uidObserverProbe".equals(command)) {
            return new DaemonRunResult(0, ProcessObserverUtil.uidObserverProbe());
        }
        if ("uidObserverWatch".equals(command)) {
            return uidObserverWatchDaemonCommand(cmdArgs);
        }
        if ("forceStopPackageVerify".equals(command)) {
            return forceStopPackageVerifyDaemonCommand(cmdArgs);
        }
        if ("appKillGuard".equals(command)) {
            return appKillGuardDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockStart".equals(command)) {
            return appWakeBlockStartDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockStop".equals(command)) {
            return appWakeBlockStopDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockStatus".equals(command)) {
            return new DaemonRunResult(0, AppWakeBlockUtil.status());
        }
        if ("appWakeBlockHold".equals(command)) {
            return appWakeBlockHoldDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockRestoreObserverToken".equals(command)) {
            return appWakeBlockRestoreObserverTokenDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockRestorePackage".equals(command)) {
            return appWakeBlockRestorePackageDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockRestoreAll".equals(command)) {
            return appWakeBlockRestoreAllDaemonCommand(cmdArgs);
        }
        if ("appWakeBlockCleanupStale".equals(command)) {
            return appWakeBlockCleanupStaleDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockStart".equals(command)) {
            return uidNetBlockStartDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockStop".equals(command)) {
            return uidNetBlockStopDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockStatus".equals(command)) {
            return new DaemonRunResult(0, UidNetworkBlockUtil.status());
        }
        if ("uidNetBlockRestorePackage".equals(command)) {
            return uidNetBlockRestorePackageDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockRestoreAll".equals(command)) {
            return uidNetBlockRestoreAllDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockCleanupStale".equals(command)) {
            return uidNetBlockCleanupStaleDaemonCommand(cmdArgs);
        }
        if ("uidNetBlockProbe".equals(command)) {
            return uidNetBlockProbeDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeStart".equals(command)) {
            return cgroupFreezeStartDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeRefreshPrimary".equals(command)) {
            return cgroupFreezeRefreshPrimaryDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeStop".equals(command)) {
            return cgroupFreezeStopDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeIntegrity".equals(command)) {
            boolean failed = CgroupFreezeUtil.primaryIntegrityFailed();
            return new DaemonRunResult(failed ? 74 : 0, CgroupFreezeUtil.primaryIntegrityReceipt());
        }
        if ("cgroupFreezeStatus".equals(command)) {
            return new DaemonRunResult(0, CgroupFreezeUtil.status());
        }
        if ("cgroupFreezeDaemonEnsure".equals(command)) {
            String reason = cmdArgs != null && cmdArgs.length > 1 ? argAt(cmdArgs, 1) : "daemon-batch";
            String out = CgroupFreezeUtil.ensureNativeDaemonForBatch(reason);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-daemon-ensure"), out);
        }
        if ("cgroupFreezeRestorePackage".equals(command)) {
            return cgroupFreezeRestorePackageDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeRestoreAll".equals(command)) {
            return cgroupFreezeRestoreAllDaemonCommand(cmdArgs);
        }
        if ("cgroupFreezeCleanupStale".equals(command)) {
            return cgroupFreezeCleanupStaleDaemonCommand(cmdArgs);
        }
        if ("setDisplayPowerMode".equals(command)) {
            return setDisplayPowerModeDaemonCommand(cmdArgs);
        }
        if ("hiddenApiRuntimeProbe".equals(command)) {
            return hiddenApiRuntimeProbeDaemonCommand(cmdArgs);
        }

        PrintStream oldOut = null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int rc = 1;
        try {
            oldOut = DaemonOutput.begin(baos);
            if ("getPackageUid".equals(command)) {
                rc = getPackageUidCommand(cmdArgs);
            } else if ("restoreInternalClearQuiet".equals(command) || "restoreInternalClear".equals(command) || "restoreInternalPermissions".equals(command)) {
                internalFileOperation(cmdArgs);
                rc = 0;
            } else if ("getAppRestorePolicy".equals(command)) {
                getAppRestorePolicy(cmdArgs);
                rc = 0;
            } else if ("externalRestorePolicy".equals(command)) {
                ExternalRestorePolicy.command(cmdArgs);
                rc = 0;
            } else if ("installSessionCreate".equals(command)) {
                rc = installSessionCreateCommand(cmdArgs);
            } else if ("installSessionCommit".equals(command)) {
                rc = installSessionCommitCommand(cmdArgs);
            } else if ("getInstallSourceInfo".equals(command)) {
                rc = getInstallSourceInfoCommand(cmdArgs);
            } else {
                DaemonOutput.current().println("UNKNOWN_COMMAND " + sanitizeDiagValue(command));
                rc = 2;
            }
        } catch (Throwable t) {
            DaemonOutput.current().println("HIDDENAPI_DAEMON_COMMAND_FAILED command=" + sanitizeDiagValue(command)
                    + " exception=" + t.getClass().getName() + " message=" + sanitizeDiagValue(t.getMessage()));
            t.printStackTrace(System.err);
            rc = 1;
        } finally {
            DaemonOutput.current().flush();
            DaemonOutput.end(oldOut);
        }
        return new DaemonRunResult(rc, baos.toString());
    }

    static final class DaemonRunResult {
        final int rc;
        final String stdout;
        DaemonRunResult(int rc, String stdout) { this.rc = rc; this.stdout = stdout == null ? "" : stdout; }
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int v = Integer.parseInt(raw == null ? "" : raw.trim());
            return v > 0 ? v : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        try { return Long.parseLong(raw == null ? "" : raw.trim()); } catch (Throwable ignored) { return fallback; }
    }

    private static int getPackageUidCommand(String[] args) {
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManager pm = PackageManagerUtil.getPackageManager(ctx).packageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(pm);
            int userId = Integer.parseInt(args[1]);
            for (String packageName : collectPackageNames(args, 2)) {
                try {
                    DaemonOutput.current().println(getPackageUidCached(pmHidden, packageName, userId));
                } catch (Exception e) {
                    DaemonOutput.current().println("PACKAGE_UID_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " reason=" + failureReason(e));
                }
            }
            return 0;
        } catch (Exception e) {
            e.printStackTrace(System.err);
            return 1;
        }
    }

    private static void getPackageLabel(String[] args) {
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManager pm = PackageManagerUtil.getPackageManager(ctx).packageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(pm);
            int userId = Integer.parseInt(args[1]);
            for (String packageName : collectPackageNames(args, 2)) {
                try {
                    DaemonOutput.current().println(getPackageLabelCached(pm, pmHidden, packageName, userId));
                } catch (Exception e) {
                    DaemonOutput.current().println("PACKAGE_LABEL_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " reason=" + failureReason(e));
                }
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static String[] appRestorePolicy(String[] args) {
        try {
            if (args.length != 3 && args.length != 4) throw new IllegalArgumentException("getAppRestorePolicy USER PACKAGE [user|user_de]");
            int user = Integer.parseInt(args[1]);
            if (user < 0) throw new IllegalArgumentException("negative user");
            PackageManager pm = PackageManagerUtil.getPackageManager(HiddenApiHelper.getContext()).packageManager();
            PackageManagerHidden hidden = Refine.unsafeCast(pm);
            PackageInfo info = hidden.getPackageInfoAsUser(args[2], 0, user);
            if (info == null || info.applicationInfo == null) throw new IllegalStateException("package unavailable");
            ApplicationInfo app = info.applicationInfo;
            if (args.length == 4) {
                if (!"user".equals(args[3]) && !"user_de".equals(args[3])) throw new IllegalArgumentException("invalid internal kind");
                if (app.uid % 100000 < 10000 || app.uid % 100000 >= 90000) throw new IllegalStateException("unsupported app UID");
                // A legacy sharedUserId declaration is safe here only when this is
                // the sole installed package for the full per-user UID.
                String[] peers = pm.getPackagesForUid(app.uid);
                if (peers == null || peers.length != 1 || !args[2].equals(peers[0]))
                    throw new IllegalStateException("shared UID internal clear refused");
                android.os.UserManager users = (android.os.UserManager)HiddenApiHelper.getContext().getSystemService(Context.USER_SERVICE);
                if ("user".equals(args[3]) && !users.isUserUnlocked(android.os.UserHandleHidden.of(user)))
                    throw new IllegalStateException("CE user locked or stopped");
            }

            java.lang.reflect.Field base = ApplicationInfo.class.getDeclaredField("seInfo");
            base.setAccessible(true);
            String seinfo = (String)base.get(app);
            if (seinfo == null || seinfo.isEmpty()) throw new IllegalStateException("seInfo unavailable");
            // Match the full per-user seinfo passed by PackageManager to installd.
            java.lang.reflect.Field extra = ApplicationInfo.class.getDeclaredField("seInfoUser");
            extra.setAccessible(true);
            String suffix = (String)extra.get(app);
            if (suffix != null) seinfo += suffix;
            if (app.uid < 0 || app.uid / 100000 != user || seinfo.indexOf('\t') >= 0 || seinfo.indexOf('\n') >= 0 || seinfo.indexOf('\r') >= 0)
                throw new IllegalStateException("invalid package policy");
            return new String[]{Integer.toString(app.uid),seinfo};
        } catch (Throwable e) {
            System.err.println("APP_RESTORE_POLICY_FAILED " + e.getClass().getSimpleName());
            throw new IllegalStateException("Cannot obtain live app restore policy", e);
        }
    }

    private static void getAppRestorePolicy(String[] args) {
        String[] policy = appRestorePolicy(args);
        DaemonOutput.current().println(policy[0] + "\t" + policy[1]);
    }

    /** Combines the live PackageManager gate and the native mutation in one Dex request. */
    private static void internalFileOperation(String[] args) {
        try {
            if ("restoreInternalClear".equals(args[0]) || "restoreInternalClearQuiet".equals(args[0])) {
                boolean conditional="restoreInternalClearQuiet".equals(args[0]) && args.length==6 && "if-gone".equals(args[5]);
                if (args.length != 5 && !conditional) throw new IllegalArgumentException("restoreInternalClear USER PACKAGE KIND TARGET");
                String[] policy=appRestorePolicy(new String[]{"getAppRestorePolicy",args[1],args[2],args[3]});
                String target="/data/"+args[3]+"/"+Integer.parseInt(args[1])+"/"+args[2];
                if (!target.equals(args[4])) throw new IllegalArgumentException("internal target mismatch");
                if (conditional) {
                    boolean cleared=NativeFileClient.run("internal-tree-clear-if-gone",target,policy[0],args[3],args[2]);
                    DaemonOutput.current().println(cleared ? "INTERNAL_CLEAR_COMPLETE" : "INTERNAL_CLEAR_GUARD_REQUIRED");
                    return;
                }
                NativeFileClient.run("restoreInternalClearQuiet".equals(args[0]) ? "internal-tree-clear-quiet" : "internal-tree-clear",target,policy[0],args[3],args[2]);
            } else {
                if (args.length != 6) throw new IllegalArgumentException("restoreInternalPermissions USER PACKAGE UID OLD_UID TARGET");
                String[] policy=appRestorePolicy(new String[]{"getAppRestorePolicy",args[1],args[2]});
                if (!policy[0].equals(args[3])) throw new IllegalStateException("live UID changed");
                String suffix="/"+Integer.parseInt(args[1])+"/"+args[2];
                if (!("/data/user"+suffix).equals(args[5]) && !("/data/user_de"+suffix).equals(args[5]))
                    throw new IllegalArgumentException("internal target mismatch");
                boolean autoOwner="auto".equals(args[4]);
                String previous=args[4];
                if (autoOwner) {
                    android.system.StructStat st=android.system.Os.lstat(args[5]);
                    if (!android.system.OsConstants.S_ISDIR(st.st_mode))
                        throw new IllegalArgumentException("internal root is not a directory");
                    previous=Integer.toString(st.st_uid);
                }
                NativeFileClient.run("app-permissions",policy[0],previous,args[5],policy[1]);
                if (autoOwner) DaemonOutput.current().println(previous);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Internal file operation incomplete; do not retry",e);
        }
    }

    private static void getPackageArchiveInfo(String[] args) {
        String file = args != null && args.length > 1 ? args[1] : "";
        try {
            if (file.isEmpty()) throw new IllegalArgumentException("APK_FILE is required");
            Context ctx = HiddenApiHelper.getContext();
            PackageManager pm = PackageManagerUtil.getPackageManager(ctx).packageManager();
            PackageInfo packageInfo = pm.getPackageArchiveInfo(file, 0);
            if (packageInfo != null && packageInfo.applicationInfo != null) {
                packageInfo.applicationInfo.sourceDir = file;
                packageInfo.applicationInfo.publicSourceDir = file;
                DaemonOutput.current().println(removeSpaces(packageInfo.applicationInfo.loadLabel(pm).toString()) + " " + packageInfo.packageName);
            } else {
                throw new PackageManager.NameNotFoundException("unable to parse APK package info");
            }
            System.exit(0);
        } catch (Exception e) {
            System.err.println("PACKAGE_ARCHIVE_INFO_FAILED path=" + sanitizeMachineValue(file)
                    + " reason=" + sanitizeMachineValue(e.getClass().getSimpleName()));
            if (sHumanLog) e.printStackTrace(System.err);
            System.exit(1);
        }
    }


    // APK install-session commands remain available to the authenticated root daemon.
    // APK restore execution is intentionally back on shell pm session for source fidelity and speed; Dex only supplies facts.

    private static int installSessionCreateCommand(String[] args) {
        try {
            if (args == null || args.length < 4) {
                throw new IllegalArgumentException("usage: installSessionCreate USER_ID PACKAGE TOTAL_BYTES [OPTIONS]");
            }
            Context ctx = HiddenApiHelper.getContext();
            int userId = Integer.parseInt(args[1]);
            String packageName = args[2];
            long totalBytes = parseLong(args[3], 0L);
            if (totalBytes < 0L) totalBytes = 0L;
            InstallSessionOptions options = parseInstallSessionOptions(args, 4);
            sHumanLog = options.humanLog;
            Context installerCtx = createPackageContextForUser(ctx, "com.android.vending", userId);
            PackageManager realPm = installerCtx.getPackageManager();
            PackageInstaller packageInstaller = realPm.getPackageInstaller();
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_CREATE options " + options.toSummaryString());
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_CREATE totalBytes " + totalBytes);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_CREATE installerContext " + installerCtx.getPackageName());
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(options.mode);
            params.setAppPackageName(packageName);
            applyInstallSessionOptions(params, packageName, totalBytes, options);
            int sessionId = packageInstaller.createSession(params);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_CREATE sessionId " + sessionId);
            human(packageName, "已由 Play UID 建立安裝 session: " + sessionId);
            return 0;
        } catch (Exception e) {
            String pkg = args != null && args.length > 2 ? args[2] : "unknown";
            DaemonOutput.current().println(pkg + " INSTALL_SESSION_CREATE failed " + e.getClass().getName()
                    + " " + sanitizeDiagValue(e.getMessage()));
            human(pkg, "建立安裝 session 失敗: " + e.getClass().getSimpleName() + " " + sanitizeDiagValue(e.getMessage()));
            printInstallFailureTranslation(pkg, e, e.getMessage());
            e.printStackTrace(System.err);
            return 1;
        }
    }

    private static int installSessionCommitCommand(String[] args) {
        PackageInstaller.Session session = null;
        try {
            if (args == null || args.length < 4) {
                throw new IllegalArgumentException("usage: installSessionCommit USER_ID PACKAGE SESSION_ID [OPTIONS]");
            }
            Context ctx = HiddenApiHelper.getContext();
            int userId = Integer.parseInt(args[1]);
            String packageName = args[2];
            int sessionId = Integer.parseInt(args[3]);
            InstallSessionOptions options = parseInstallSessionOptions(args, 4);
            sHumanLog = options.humanLog;
            Context installerCtx = createPackageContextForUser(ctx, "com.android.vending", userId);
            PackageManager realPm = installerCtx.getPackageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(realPm);
            PackageInstaller packageInstaller = realPm.getPackageInstaller();
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT options " + options.toSummaryString());
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT installerContext " + installerCtx.getPackageName());
            session = packageInstaller.openSession(sessionId);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    flags |= PendingIntent.class.getField("FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT").getInt(null);
                } catch (Throwable ignored) {
                }
            }
            Intent statusIntent = new Intent("com.xayah.dex.INSTALL_SESSION_STATUS." + sessionId);
            statusIntent.setPackage("com.android.vending");
            PendingIntent pendingIntent = PendingIntent.getBroadcast(installerCtx, sessionId, statusIntent, flags);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT statusReceiver flags " + flags);
            PackageInfo beforeCommit = null;
            try { beforeCommit = pmHidden.getPackageInfoAsUser(packageName, 0, userId); }
            catch (Throwable ignored) { }
            final long beforeUpdate = beforeCommit == null ? -1L : beforeCommit.lastUpdateTime;
            session.commit(pendingIntent.getIntentSender());
            session.close();
            session = null;
            DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT committed " + sessionId);
            human(packageName, "已由 Play UID 提交安裝 session，等待系統完成安裝");

            long waitStart = System.currentTimeMillis();
            long deadline = waitStart + 60000L;
            boolean found = false;
            long sessionGoneAt = 0L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (packageInstaller.getSessionInfo(sessionId) == null) {
                        if (sessionGoneAt == 0L) sessionGoneAt = android.os.SystemClock.elapsedRealtime();
                        else if (android.os.SystemClock.elapsedRealtime() - sessionGoneAt >= 2000L) break;
                    } else sessionGoneAt = 0L;
                } catch (Throwable ignored) { }
                try {
                    PackageInfo info = pmHidden.getPackageInfoAsUser(packageName, 0, userId);
                    // Existing packages are not evidence that this install succeeded.
                    // Query uncached state and wait until the submitted session is gone.
                    if (info != null && packageInstaller.getSessionInfo(sessionId) == null
                            && (beforeUpdate < 0L || info.lastUpdateTime > beforeUpdate)) {
                        found = true;
                        DaemonOutput.current().println(packageName + " INSTALL_SESSION packageFound versionCode "
                                + getLongVersionCodeCompat(info));
                        DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT packageFound versionCode "
                                + getLongVersionCodeCompat(info));
                        human(packageName, "安裝完成: 已找到套件，versionCode=" + getLongVersionCodeCompat(info));
                        try {
                            AppOpsManagerHidden appOpsManager = (AppOpsManagerHidden) installerCtx.getSystemService(Context.APP_OPS_SERVICE);
                            Set<String> idleWhitelist = getDeviceIdleWhitelist();
                            GooglePackageSnapshot playStoreSnapshot = getGooglePackageSnapshot(realPm, pmHidden, appOpsManager, idleWhitelist, userId, "com.android.vending");
                            GooglePackageSnapshot playServicesSnapshot = getGooglePackageSnapshot(realPm, pmHidden, appOpsManager, idleWhitelist, userId, "com.google.android.gms");
                            printInstallSourceDiagnostics(realPm, pmHidden, userId, packageName, playStoreSnapshot, playServicesSnapshot);
                        } catch (Throwable diagError) {
                            debugThrowable("installSessionCommit post-verify getInstallSourceInfo " + packageName, diagError);
                            DaemonOutput.current().println(packageName + " INSTALL_SESSION sourceVerifyFailed "
                                    + diagError.getClass().getName() + " " + sanitizeDiagValue(diagError.getMessage()));
                        }
                        break;
                    }
                } catch (Throwable ignored) {
                }
                try {
                    long elapsed = System.currentTimeMillis() - waitStart;
                    Thread.sleep(elapsed < 5000L ? 200L : 500L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
            if (!found) {
                DaemonOutput.current().println(packageName + " INSTALL_SESSION packageNotFoundAfterWait");
                DaemonOutput.current().println(packageName + " INSTALL_SESSION_COMMIT packageNotFoundAfterWait");
                human(packageName, "安裝提交後逾時仍找不到套件，請查看失敗原因與 PackageInstaller/logcat");
                try {
                    printSessionInfoDiagnostics(packageInstaller, sessionId, packageName);
                } catch (Throwable sessionInfoError) {
                    debugThrowable("installSessionCommit sessionInfo after wait " + packageName, sessionInfoError);
                }
                printInstallFailureTranslation(packageName, null, "packageNotFoundAfterWait");
                return 1;
            }
            return 0;
        } catch (Exception e) {
            if (session != null) {
                try { session.abandon(); } catch (Throwable ignored) {}
                try { session.close(); } catch (Throwable ignored) {}
            }
            String pkg = args != null && args.length > 2 ? args[2] : "unknown";
            DaemonOutput.current().println(pkg + " INSTALL_SESSION_COMMIT failed " + e.getClass().getName()
                    + " " + sanitizeDiagValue(e.getMessage()));
            human(pkg, "提交安裝 session 失敗: " + e.getClass().getSimpleName() + " " + sanitizeDiagValue(e.getMessage()));
            printInstallFailureTranslation(pkg, e, e.getMessage());
            e.printStackTrace(System.err);
            return 1;
        }
    }


    private static class InstallSessionOptions {
        int mode = PackageInstaller.SessionParams.MODE_FULL_INSTALL;
        String installerPackageName = "com.android.vending";
        String packageSource = "store";
        String installReason = "user";
        String requireUserAction = "not_required";
        String installLocation = "auto";
        String installScenario = "";
        String volumeUuid = "";
        String abiOverride = "";
        String originatingUri = "";
        String referrerUri = "";
        boolean instantApp = false;
        boolean dontKillApp = false;
        boolean staged = false;
        boolean enableRollback = false;
        boolean humanLog = false;
        List<String> installFlagTokens = new ArrayList<>();
        List<String> clearInstallFlagTokens = new ArrayList<>();
        List<String> permissionStateTokens = new ArrayList<>();
        List<String> apkPaths = new ArrayList<>();

        String toSummaryString() {
            return "mode=" + mode
                    + " installer=" + sanitizeDiagValue(installerPackageName)
                    + " packageSource=" + sanitizeDiagValue(packageSource)
                    + " installReason=" + sanitizeDiagValue(installReason)
                    + " requireUserAction=" + sanitizeDiagValue(requireUserAction)
                    + " installLocation=" + sanitizeDiagValue(installLocation)
                    + " flags=" + sanitizeDiagValue(String.valueOf(installFlagTokens))
                    + " clearFlags=" + sanitizeDiagValue(String.valueOf(clearInstallFlagTokens))
                    + " dontKill=" + dontKillApp
                    + " instant=" + instantApp
                    + " staged=" + staged
                    + " rollback=" + enableRollback
                    + " humanLog=" + humanLog
                    + " apkCount=" + apkPaths.size();
        }
    }

    private static InstallSessionOptions parseInstallSessionOptions(String[] args, int start) {
        InstallSessionOptions options = new InstallSessionOptions();
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if (arg == null || arg.trim().isEmpty()) {
                continue;
            }
            if (!arg.startsWith("--")) {
                options.apkPaths.add(arg);
                continue;
            }
            String key;
            String value;
            int eq = arg.indexOf('=');
            if (eq >= 0) {
                key = arg.substring(2, eq).trim().toLowerCase(Locale.ROOT).replace('_', '-');
                value = arg.substring(eq + 1).trim();
            } else {
                key = arg.substring(2).trim().toLowerCase(Locale.ROOT).replace('_', '-');
                value = "1";
            }
            if (key.equals("install-flags") || key.equals("flags")) {
                addCsvTokens(options.installFlagTokens, value);
            } else if (key.equals("clear-install-flags") || key.equals("clear-flags")) {
                addCsvTokens(options.clearInstallFlagTokens, value);
            } else if (key.equals("allow-downgrade")) {
                if (parseBoolean(value)) {
                    options.installFlagTokens.add("INSTALL_ALLOW_DOWNGRADE");
                    options.installFlagTokens.add("INSTALL_REQUEST_DOWNGRADE");
                }
            } else if (key.equals("allow-test")) {
                if (parseBoolean(value)) options.installFlagTokens.add("INSTALL_ALLOW_TEST");
            } else if (key.equals("grant-runtime-permissions")) {
                if (parseBoolean(value)) options.installFlagTokens.add("INSTALL_GRANT_RUNTIME_PERMISSIONS");
            } else if (key.equals("bypass-low-target-sdk-block")) {
                if (parseBoolean(value)) options.installFlagTokens.add("INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK");
            } else if (key.equals("replace-existing")) {
                if (parseBoolean(value)) options.installFlagTokens.add("INSTALL_REPLACE_EXISTING");
            } else if (key.equals("installer")) {
                options.installerPackageName = value;
            } else if (key.equals("package-source") || key.equals("source")) {
                options.packageSource = value;
            } else if (key.equals("install-reason") || key.equals("reason")) {
                options.installReason = value;
            } else if (key.equals("require-user-action") || key.equals("user-action")) {
                options.requireUserAction = value;
            } else if (key.equals("install-location") || key.equals("location")) {
                options.installLocation = value;
            } else if (key.equals("install-scenario") || key.equals("scenario")) {
                options.installScenario = value;
            } else if (key.equals("volume-uuid")) {
                options.volumeUuid = value;
            } else if (key.equals("abi") || key.equals("abi-override")) {
                options.abiOverride = value;
            } else if (key.equals("originating-uri")) {
                options.originatingUri = value;
            } else if (key.equals("referrer-uri")) {
                options.referrerUri = value;
            } else if (key.equals("instant") || key.equals("instant-app")) {
                options.instantApp = parseBoolean(value);
            } else if (key.equals("dont-kill") || key.equals("dont-kill-app")) {
                options.dontKillApp = parseBoolean(value);
            } else if (key.equals("staged")) {
                options.staged = parseBoolean(value);
            } else if (key.equals("enable-rollback") || key.equals("rollback")) {
                options.enableRollback = parseBoolean(value);
            } else if (key.equals("mode")) {
                options.mode = parseInstallMode(value);
            } else if (key.equals("permission-state") || key.equals("perm-state")) {
                addCsvTokens(options.permissionStateTokens, value);
            } else if (key.equals("human-log") || key.equals("human") || key.equals("zh-log")) {
                options.humanLog = parseBoolean(value);
            } else {
                DaemonOutput.current().println("unknown INSTALL_SESSION warnUnknownOption " + sanitizeDiagValue(arg));
            }
        }
        return options;
    }

    private static void human(String packageName, String message) {
        // 保守策略：HUMAN 中文提示不進 stdout，避免污染腳本用英文 key 解析的資料流。
        // 預設 sHumanLog=false；即使手動開啟，也只寫 stderr，stdout 只保留 INSTALL_*/APP_OP/PERMISSION 等機器 key。
        if (!sHumanLog) return;
        if (packageName == null || packageName.isEmpty()) packageName = "unknown";
        System.err.println(packageName + " HUMAN " + sanitizeDiagValue(message));
    }

    private static String valueOrDash(String value) {
        return value == null || value.isEmpty() ? "-" : sanitizeDiagValue(value);
    }

    private static String humanizeException(Throwable e) {
        if (e == null) return "未知錯誤";
        String name = e.getClass().getSimpleName();
        String msg = sanitizeDiagValue(e.getMessage());
        if (msg == null || msg.isEmpty() || msg.equals("null")) msg = "無詳細訊息";
        if (name.contains("Security")) return "權限不足 / 系統拒絕: " + msg;
        if (name.contains("NameNotFound")) return "找不到套件或使用者下未安裝: " + msg;
        if (name.contains("IllegalArgument")) return "參數格式或值不正確: " + msg;
        if (name.contains("InvocationTarget")) return "隱藏 API 呼叫失敗: " + msg;
        if (name.contains("NoSuchMethod") || name.contains("NoSuchField")) return "此 Android 版本或 ROM 不支援對應隱藏 API: " + msg;
        return name + ": " + msg;
    }

    private static void addCsvTokens(List<String> out, String csv) {
        if (csv == null) return;
        for (String token : csv.split(",")) {
            String t = token.trim();
            if (!t.isEmpty()) out.add(t);
        }
    }

    private static boolean parseBoolean(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on") || v.equals("y");
    }

    private static int parseInstallMode(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (v.equals("inherit") || v.equals("inherit_existing") || v.equals("inherit-existing")) {
            return getSessionParamsConstant("MODE_INHERIT_EXISTING", PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        }
        if (v.matches("^-?\\d+$")) {
            try { return Integer.parseInt(v); } catch (Throwable ignored) {}
        }
        return PackageInstaller.SessionParams.MODE_FULL_INSTALL;
    }

    private static void applyInstallSessionOptions(PackageInstaller.SessionParams params, String packageName, long totalBytes, InstallSessionOptions options) {
        tryCall(params, "setSize", totalBytes, packageName);
        if (options.installerPackageName != null && !options.installerPackageName.isEmpty()) {
            tryCall(params, "setInstallerPackageName", options.installerPackageName, packageName);
        }
        tryCall(params, "setPackageSource", parsePackageSource(options.packageSource), packageName);
        tryCall(params, "setInstallReason", parseInstallReason(options.installReason), packageName);
        tryCall(params, "setRequireUserAction", parseRequireUserAction(options.requireUserAction), packageName);
        tryCall(params, "setInstallAsInstantApp", options.instantApp, packageName);
        tryCall(params, "setDontKillApp", options.dontKillApp, packageName);
        if (options.staged) tryCall(params, "setStaged", true, packageName);
        if (options.enableRollback) tryCall(params, "setEnableRollback", true, packageName);
        int installLocation = parseInstallLocation(options.installLocation);
        if (installLocation != Integer.MIN_VALUE) {
            tryCall(params, "setInstallLocation", installLocation, packageName);
        }
        int scenario = parseInstallScenario(options.installScenario);
        if (scenario != Integer.MIN_VALUE) {
            tryCall(params, "setInstallScenario", scenario, packageName);
        }
        if (options.volumeUuid != null && !options.volumeUuid.isEmpty()) {
            tryCall(params, "setVolumeUuid", options.volumeUuid, packageName);
        }
        if (options.abiOverride != null && !options.abiOverride.isEmpty()) {
            tryCall(params, "setAbiOverride", options.abiOverride, packageName);
        }
        if (options.originatingUri != null && !options.originatingUri.isEmpty()) {
            tryCall(params, "setOriginatingUri", Uri.parse(options.originatingUri), packageName);
        }
        if (options.referrerUri != null && !options.referrerUri.isEmpty()) {
            tryCall(params, "setReferrerUri", Uri.parse(options.referrerUri), packageName);
        }
        applyInstallFlags(params, packageName, options);
        applyPermissionStates(params, packageName, options.permissionStateTokens);
        printSessionParamsDiagnostics(params, packageName);
    }

    private static void tryCall(Object target, String methodName, Object value, String packageName) {
        try {
            invokeFlexible(target, methodName, value);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION param " + methodName + "=" + sanitizeDiagValue(String.valueOf(value)));
        } catch (Throwable e) {
            DaemonOutput.current().println(packageName + " INSTALL_SESSION warnParamUnsupported " + methodName + " " + sanitizeDiagValue(e.getClass().getSimpleName()));
            debugThrowable("SessionParams." + methodName, e);
        }
    }

    private static void applyInstallFlags(PackageInstaller.SessionParams params, String packageName, InstallSessionOptions options) {
        try {
            java.lang.reflect.Field field = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
            field.setAccessible(true);
            int flags = field.getInt(params);
            int original = flags;
            for (String token : options.installFlagTokens) {
                Integer bit = resolveInstallFlag(token);
                if (bit == null) {
                    DaemonOutput.current().println(packageName + " INSTALL_SESSION warnUnknownInstallFlag " + sanitizeDiagValue(token));
                    continue;
                }
                flags |= bit;
                DaemonOutput.current().println(packageName + " INSTALL_SESSION installFlagAdd " + sanitizeDiagValue(token) + "=" + bit);
            }
            for (String token : options.clearInstallFlagTokens) {
                Integer bit = resolveInstallFlag(token);
                if (bit == null) {
                    DaemonOutput.current().println(packageName + " INSTALL_SESSION warnUnknownClearInstallFlag " + sanitizeDiagValue(token));
                    continue;
                }
                flags &= ~bit;
                DaemonOutput.current().println(packageName + " INSTALL_SESSION installFlagClear " + sanitizeDiagValue(token) + "=" + bit);
            }
            field.setInt(params, flags);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION installFlags original=" + original + " final=" + flags);
        } catch (Throwable e) {
            DaemonOutput.current().println(packageName + " INSTALL_SESSION warnInstallFlagsUnsupported " + sanitizeDiagValue(e.getClass().getName()));
            debugThrowable("SessionParams.installFlags", e);
        }
    }

    private static Integer resolveInstallFlag(String token) {
        if (token == null || token.trim().isEmpty()) return null;
        String raw = token.trim();
        if (raw.matches("^-?\\d+$")) {
            try { return Integer.parseInt(raw); } catch (Throwable ignored) { return null; }
        }
        String name = raw.toUpperCase(Locale.ROOT).replace('-', '_');
        if (!name.startsWith("INSTALL_")) name = "INSTALL_" + name;
        Integer v = reflectIntField(PackageManager.class, name);
        if (v != null) return v;
        // 某些 ROM/API 使用不同命名；只在常見別名上做映射，不硬塞不確定數值。
        if (name.equals("INSTALL_DOWNGRADE")) return reflectIntField(PackageManager.class, "INSTALL_ALLOW_DOWNGRADE");
        if (name.equals("INSTALL_BYPASS_LOW_TARGET") || name.equals("INSTALL_BYPASS_LOW_TARGET_SDK")) return reflectIntField(PackageManager.class, "INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK");
        return null;
    }

    private static Integer reflectIntField(Class<?> clazz, String fieldName) {
        try {
            java.lang.reflect.Field f;
            try {
                f = clazz.getField(fieldName);
            } catch (NoSuchFieldException e) {
                f = clazz.getDeclaredField(fieldName);
            }
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int parsePackageSource(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (v.matches("^-?\\d+$")) return Integer.parseInt(v);
        if (v.equals("store") || v.equals("play")) return getPackageInstallerConstant("PACKAGE_SOURCE_STORE", 2);
        if (v.equals("local") || v.equals("local_file")) return getPackageInstallerConstant("PACKAGE_SOURCE_LOCAL_FILE", 3);
        if (v.equals("download") || v.equals("downloaded") || v.equals("downloaded_file")) return getPackageInstallerConstant("PACKAGE_SOURCE_DOWNLOADED_FILE", 4);
        if (v.equals("other")) return getPackageInstallerConstant("PACKAGE_SOURCE_OTHER", 1);
        return getPackageInstallerConstant("PACKAGE_SOURCE_UNSPECIFIED", 0);
    }

    private static int parseInstallReason(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (v.matches("^-?\\d+$")) return Integer.parseInt(v);
        if (v.equals("user")) return getPackageManagerConstant("INSTALL_REASON_USER", 4);
        if (v.equals("policy")) return getPackageManagerConstant("INSTALL_REASON_POLICY", 1);
        if (v.equals("device_restore") || v.equals("restore")) return getPackageManagerConstant("INSTALL_REASON_DEVICE_RESTORE", 2);
        if (v.equals("device_setup") || v.equals("setup")) return getPackageManagerConstant("INSTALL_REASON_DEVICE_SETUP", 3);
        if (v.equals("package_manager") || v.equals("pm")) return getPackageManagerConstant("INSTALL_REASON_PACKAGE_MANAGER", 5);
        return getPackageManagerConstant("INSTALL_REASON_UNKNOWN", 0);
    }

    private static int parseRequireUserAction(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (v.matches("^-?\\d+$")) return Integer.parseInt(v);
        if (v.equals("required") || v.equals("require")) return getSessionParamsConstant("USER_ACTION_REQUIRED", 1);
        if (v.equals("not_required") || v.equals("none") || v.equals("silent")) return getSessionParamsConstant("USER_ACTION_NOT_REQUIRED", 2);
        return getSessionParamsConstant("USER_ACTION_UNSPECIFIED", 0);
    }

    private static int parseInstallLocation(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (v.isEmpty() || v.equals("auto") || v.equals("default")) return Integer.MIN_VALUE;
        if (v.matches("^-?\\d+$")) return Integer.parseInt(v);
        if (v.equals("internal") || v.equals("internal_only")) return PackageInfo.INSTALL_LOCATION_INTERNAL_ONLY;
        if (v.equals("prefer_external") || v.equals("external")) return PackageInfo.INSTALL_LOCATION_PREFER_EXTERNAL;
        return Integer.MIN_VALUE;
    }

    private static int parseInstallScenario(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (v.isEmpty() || v.equals("default")) return Integer.MIN_VALUE;
        if (v.matches("^-?\\d+$")) return Integer.parseInt(v);
        if (v.equals("fast")) return getSessionParamsConstant("INSTALL_SCENARIO_FAST", Integer.MIN_VALUE);
        if (v.equals("bulk")) return getSessionParamsConstant("INSTALL_SCENARIO_BULK", Integer.MIN_VALUE);
        if (v.equals("bulk_secondary")) return getSessionParamsConstant("INSTALL_SCENARIO_BULK_SECONDARY", Integer.MIN_VALUE);
        return Integer.MIN_VALUE;
    }

    private static void applyPermissionStates(PackageInstaller.SessionParams params, String packageName, List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) return;
        for (String token : tokens) {
            try {
                String[] parts = token.split(":", 2);
                String perm = parts[0].trim();
                String stateName = parts.length > 1 ? parts[1].trim().toLowerCase(Locale.ROOT) : "granted";
                int state;
                if (stateName.equals("granted") || stateName.equals("grant") || stateName.equals("1")) {
                    state = getPackageInstallerConstant("PERMISSION_STATE_GRANTED", 1);
                } else if (stateName.equals("denied") || stateName.equals("deny") || stateName.equals("2")) {
                    state = getPackageInstallerConstant("PERMISSION_STATE_DENIED", 2);
                } else {
                    state = getPackageInstallerConstant("PERMISSION_STATE_DEFAULT", 0);
                }
                invokeFlexible(params, "setPermissionState", perm, state);
                DaemonOutput.current().println(packageName + " INSTALL_SESSION permissionState " + sanitizeDiagValue(perm) + "=" + state);
            } catch (Throwable e) {
                DaemonOutput.current().println(packageName + " INSTALL_SESSION warnPermissionStateUnsupported " + sanitizeDiagValue(token));
                debugThrowable("SessionParams.setPermissionState", e);
            }
        }
    }

    private static void printSessionParamsDiagnostics(PackageInstaller.SessionParams params, String packageName) {
        printObjectIntField(params, packageName, "SessionParams", "installFlags");
        printObjectIntField(params, packageName, "SessionParams", "installLocation");
        printObjectIntField(params, packageName, "SessionParams", "installReason");
        printObjectStringField(params, packageName, "SessionParams", "installerPackageName");
        printObjectStringField(params, packageName, "SessionParams", "volumeUuid");
    }

    private static void printObjectIntField(Object object, String packageName, String prefix, String fieldName) {
        try {
            java.lang.reflect.Field f = object.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION " + prefix + "." + fieldName + "=" + f.getInt(object));
        } catch (Throwable ignored) {
        }
    }

    private static void printObjectStringField(Object object, String packageName, String prefix, String fieldName) {
        try {
            java.lang.reflect.Field f = object.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            Object v = f.get(object);
            DaemonOutput.current().println(packageName + " INSTALL_SESSION " + prefix + "." + fieldName + "=" + sanitizeDiagValue(String.valueOf(v)));
        } catch (Throwable ignored) {
        }
    }

    private static void printSessionInfoDiagnostics(PackageInstaller packageInstaller, int sessionId, String packageName) {
        if (sessionId < 0) return;
        try {
            Object info = invokeFlexible(packageInstaller, "getSessionInfo", sessionId);
            if (info == null) {
                DaemonOutput.current().println(packageName + " INSTALL_SESSION sessionInfo null");
                return;
            }
            String[] getters = new String[] {
                    "getSessionId", "getAppPackageName", "getInstallerPackageName", "getProgress",
                    "isCommitted", "isStaged", "isSessionReady", "isSessionApplied", "isSessionFailed",
                    "getInstallReason", "getPackageSource", "getInstallScenario", "getRequireUserAction"
            };
            for (String getter : getters) {
                try {
                    Object v = invokeFlexible(info, getter);
                    DaemonOutput.current().println(packageName + " INSTALL_SESSION sessionInfo." + getter + "=" + sanitizeDiagValue(String.valueOf(v)));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable e) {
            debugThrowable("PackageInstaller.getSessionInfo", e);
        }
    }

    private static void printInstallFailureTranslation(String packageName, Throwable throwable, String rawMessage) {
        String text = ((throwable == null ? "" : throwable.getClass().getName()) + " " + String.valueOf(rawMessage)).toLowerCase(Locale.ROOT);
        String code = "UNKNOWN";
        String hint = "UNKNOWN_ERROR_CHECK_INSTALL_SESSION_FAILED_LOGCAT_PACKAGEINSTALLER_PM_INSTALL";
        if (text.contains("version downgrade") || text.contains("downgrade")) {
            code = "VERSION_DOWNGRADE";
            hint = "VERSION_CODE_LOWER_THAN_INSTALLED_ENABLE_ALLOW_DOWNGRADE_IF_ROM_ALLOWS";
        } else if (text.contains("signatures do not match") || text.contains("inconsistent certificates") || text.contains("update incompatible")) {
            code = "UPDATE_INCOMPATIBLE";
            hint = "INSTALLED_APP_SIGNATURE_DIFFERS_UNINSTALL_OR_USE_SAME_SIGNATURE_APK";
        } else if (text.contains("missing split") || text.contains("split") && text.contains("missing")) {
            code = "MISSING_SPLIT";
            hint = "MISSING_REQUIRED_SPLIT_INSTALL_BASE_AND_REQUIRED_CONFIG_SPLITS_TOGETHER";
        } else if (text.contains("no matching abis") || text.contains("abi")) {
            code = "NO_MATCHING_ABIS";
            hint = "ABI_SPLIT_NOT_MATCH_DEVICE_OR_REQUIRED_ABI_SPLIT_MISSING";
        } else if (text.contains("insufficient storage") || text.contains("no space")) {
            code = "INSUFFICIENT_STORAGE";
            hint = "INSUFFICIENT_STORAGE";
        } else if (text.contains("parse") || text.contains("invalid apk") || text.contains("failed to parse")) {
            code = "INVALID_APK";
            hint = "INVALID_OR_CORRUPT_APK_CHECK_ARCHIVE_AND_SPLITS";
        } else if (text.contains("test-only") || text.contains("test only")) {
            code = "TEST_ONLY_BLOCKED";
            hint = "TEST_ONLY_APK_BLOCKED_ENABLE_ALLOW_TEST";
        } else if (text.contains("blocked") && text.contains("target")) {
            code = "LOW_TARGET_SDK_BLOCKED";
            hint = "LOW_TARGET_SDK_BLOCKED_ENABLE_BYPASS_LOW_TARGET_IF_ROM_SUPPORTS";
        } else if (text.contains("verification") || text.contains("verifier")) {
            code = "VERIFICATION_FAILED";
            hint = "SYSTEM_VERIFIER_REJECTED_CHECK_LOGCAT_VERIFIER_PACKAGEINSTALLER";
        }
        DaemonOutput.current().println(packageName + " INSTALL_SESSION failureCode " + code);
        DaemonOutput.current().println(packageName + " INSTALL_ERROR_CLASS pkg=" + sanitizeDiagValue(packageName) + " class=" + code + " hint=" + sanitizeDiagValue(hint));
        DaemonOutput.current().println(packageName + " INSTALL_SESSION failureHint " + sanitizeDiagValue(hint));
        human(packageName, "安裝失敗原因: " + hint + " (" + code + ")");
    }


    private static Context createPackageContextForUser(Context base, String packageName, int userId) throws Exception {
        try {
            Object userHandle = UserHandleHidden.of(userId);
            Object result = invokeFlexible(base, "createPackageContextAsUser",
                    packageName, Context.CONTEXT_IGNORE_SECURITY, userHandle);
            if (result instanceof Context) {
                return (Context) result;
            }
        } catch (Throwable e) {
            debugThrowable("createPackageContextAsUser " + packageName + " user=" + userId, e);
        }
        Object contextUser = invokeFlexible(base, "getUserId");
        if (!(contextUser instanceof Number) || ((Number) contextUser).intValue() != userId)
            throw new IllegalStateException("Cannot create context for user " + userId);
        return base.createPackageContext(packageName, Context.CONTEXT_IGNORE_SECURITY);
    }


    private static int getSessionParamsConstant(String fieldName, int fallback) {
        try {
            java.lang.reflect.Field field = PackageInstaller.SessionParams.class.getField(fieldName);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int getPackageInstallerConstant(String fieldName, int fallback) {
        try {
            java.lang.reflect.Field field = PackageInstaller.class.getField(fieldName);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int getPackageManagerConstant(String fieldName, int fallback) {
        try {
            java.lang.reflect.Field field = PackageManager.class.getField(fieldName);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int getInstallSourceInfoCommand(String[] args) {
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManager realPm = PackageManagerUtil.getPackageManager(ctx).packageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(realPm);
            AppOpsManagerHidden appOpsManager = (AppOpsManagerHidden) ctx.getSystemService(Context.APP_OPS_SERVICE);
            int userId = Integer.parseInt(args[1]);
            Set<String> idleWhitelist = getDeviceIdleWhitelist();
            // Play Store / Play services 的快照與當前 target package 無關, 對整批只需算一次,
            // 提到迴圈外避免每個 app 重複 getPackageInfoAsUser + getOpMode + getApplicationEnabledSetting。
            GooglePackageSnapshot playStoreSnapshot = getGooglePackageSnapshot(realPm, pmHidden, appOpsManager, idleWhitelist, userId, "com.android.vending");
            GooglePackageSnapshot playServicesSnapshot = getGooglePackageSnapshot(realPm, pmHidden, appOpsManager, idleWhitelist, userId, "com.google.android.gms");
            for (String packageName : collectPackageNames(args, 2)) {
                try {
                    printInstallSourceDiagnostics(realPm, pmHidden, userId, packageName, playStoreSnapshot, playServicesSnapshot);
                } catch (Exception e) {
                    DaemonOutput.current().println("INSTALL_SOURCE_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " reason=" + failureReason(e));
                    human(packageName, "讀取安裝來源失敗: " + humanizeException(e));
                }
            }
            return 0;
        } catch (Exception e) {
            e.printStackTrace(System.err);
            return 1;
        }
    }

    private static void printInstallSourceDiagnostics(
            PackageManager realPm,
            PackageManagerHidden pmHidden,
            int userId,
            String packageName,
            GooglePackageSnapshot playStore,
            GooglePackageSnapshot playServices
    ) throws Exception {
        int flags = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        } else {
            flags |= PackageManager.GET_SIGNATURES;
        }
        PackageInfo packageInfo = pmHidden.getPackageInfoAsUser(packageName, flags, userId);
        String installer = null;
        try {
            installer = realPm.getInstallerPackageName(packageName);
        } catch (Throwable e) {
            debugThrowable("getInstallerPackageName " + packageName, e);
        }
        InstallSourceSnapshot source = readInstallSourceInfo(realPm, packageName, installer);
        String installing = firstNonEmpty(source.installingPackageName, installer);
        long versionCode = getLongVersionCodeCompat(packageInfo);
        int splitCount = packageInfo.splitNames == null ? 0 : packageInfo.splitNames.length;
        String signingSha256 = getSigningSha256(packageInfo);

        printInstallDiag(packageName, "installer", installer);
        printInstallDiag(packageName, "installing", installing);
        printInstallDiag(packageName, "initiating", source.initiatingPackageName);
        printInstallDiag(packageName, "originating", source.originatingPackageName);
        printInstallDiag(packageName, "updateOwner", source.updateOwnerPackageName);
        printInstallDiag(packageName, "updateOwnerApi", source.updateOwnerApi);
        printInstallDiag(packageName, "packageSource", source.packageSource);
        printInstallDiag(packageName, "packageSourceName", source.packageSourceName);
        printInstallDiag(packageName, "versionCode", String.valueOf(versionCode));
        printInstallDiag(packageName, "versionName", packageInfo.versionName);
        printInstallDiag(packageName, "signingSha256", signingSha256);
        printInstallDiag(packageName, "splitCount", String.valueOf(splitCount));
        printInstallDiag(packageName, "sourceDir", packageInfo.applicationInfo != null ? packageInfo.applicationInfo.sourceDir : null);
        printGooglePackageDiag(packageName, "playStore", playStore);
        printGooglePackageDiag(packageName, "playServices", playServices);
        human(packageName, "安裝來源: installer=" + valueOrDash(installer)
                + ", installing=" + valueOrDash(installing)
                + ", initiating=" + valueOrDash(source.initiatingPackageName)
                + ", source=" + valueOrDash(source.packageSourceName));

    }

    private static void printInstallDiag(String packageName, String key, String value) {
        DaemonOutput.current().println(packageName + " INSTALL_DIAG " + key + " " + sanitizeDiagValue(value));
    }

    private static String sanitizeDiagValue(String value) {
        if (value == null || value.isEmpty()) {
            return "null";
        }
        return value.replace('\n', '_').replace('\r', '_').replace(' ', '_').replace('\t', '_');
    }

    private static String failureReason(Throwable e) {
        if (e == null) {
            return "unknown";
        }
        String cls = e.getClass().getSimpleName();
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) {
            return sanitizeMachineValue(cls);
        }
        return sanitizeMachineValue(cls + ":" + msg);
    }

    private static String sanitizeMachineValue(String value) {
        String v = sanitizeDiagValue(value);
        StringBuilder out = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c >= 0x21 && c <= 0x7e) {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        return out.toString();
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.isEmpty()) {
            return a;
        }
        return b;
    }

    private static long getLongVersionCodeCompat(PackageInfo packageInfo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return packageInfo.getLongVersionCode();
            }
        } catch (Throwable ignored) {
        }
        return packageInfo.versionCode;
    }

    private static GooglePackageSnapshot getGooglePackageSnapshot(
            PackageManager realPm,
            PackageManagerHidden pmHidden,
            AppOpsManagerHidden appOpsManager,
            Set<String> idleWhitelist,
            int userId,
            String packageName
    ) {
        return GooglePackageSnapshot.collect(
                realPm,
                pmHidden,
                appOpsManager,
                idleWhitelist,
                userId,
                packageName,
                new GooglePackageSnapshot.PackageInfoReader() {
                    @Override
                    public PackageInfo get(PackageManagerHidden hidden, String pkg, int flags, int user)
                            throws Throwable {
                        return getPackageInfoAsUserCached(hidden, pkg, flags, user);
                    }
                });
    }

    private static void printGooglePackageDiag(String targetPackageName, String prefix, GooglePackageSnapshot snapshot) {
        if (snapshot == null) {
            printInstallDiag(targetPackageName, prefix, "missing");
            return;
        }
        printInstallDiag(targetPackageName, prefix, snapshot.state);
        printInstallDiag(targetPackageName, prefix + "EnabledState", snapshot.enabledState);
        printInstallDiag(targetPackageName, prefix + "Uid", snapshot.uid);
        printInstallDiag(targetPackageName, prefix + "VersionCode", snapshot.versionCode);
        printInstallDiag(targetPackageName, prefix + "RunInBackgroundMode", snapshot.runInBackgroundMode);
        printInstallDiag(targetPackageName, prefix + "RunAnyInBackgroundMode", snapshot.runAnyInBackgroundMode);
        printInstallDiag(targetPackageName, prefix + "DeviceIdleWhitelist", snapshot.deviceIdleWhitelist);
    }

    private static InstallSourceSnapshot readInstallSourceInfo(PackageManager pm, String packageName, String installerFallback) {
        InstallSourceSnapshot out = new InstallSourceSnapshot();
        out.packageSource = "null";
        out.packageSourceName = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? "UNKNOWN" : "UNAVAILABLE_API_LT_30";
        out.updateOwnerApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ? "api34_plus" : "unsupported_pre34";
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Android 9/10 沒有 getInstallSourceInfo(String)，明確 fallback 到 getInstallerPackageName。
            out.installingPackageName = installerFallback;
            return out;
        }
        try {
            // 透過共用 HiddenApiReflection 快取反射方法。
            // 只解析一次, 跨 package 命中快取; API<30 無此方法時負結果亦被快取為 MISS, 不重複全掃。
            Object info = invokeFlexible(pm, "getInstallSourceInfo", packageName);
            out.installingPackageName = firstNonEmpty(safeString(invokeNoArg(info, "getInstallingPackageName")), installerFallback);
            out.initiatingPackageName = safeString(invokeNoArg(info, "getInitiatingPackageName"));
            out.originatingPackageName = safeString(invokeNoArg(info, "getOriginatingPackageName"));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                out.updateOwnerPackageName = safeString(invokeNoArg(info, "getUpdateOwnerPackageName"));
            }
            Object source = invokeNoArg(info, "getPackageSource");
            if (source instanceof Number) {
                int sourceValue = ((Number) source).intValue();
                out.packageSource = String.valueOf(sourceValue);
                out.packageSourceName = packageSourceToName(sourceValue);
            }
        } catch (Throwable e) {
            out.installingPackageName = installerFallback;
            debugThrowable("getInstallSourceInfo " + packageName, e);
        }
        return out;
    }

    private static volatile Map<Integer, String> PACKAGE_SOURCE_NAMES;

    private static String packageSourceToName(int source) {
        Map<Integer, String> map = PACKAGE_SOURCE_NAMES;
        if (map == null) {
            map = new java.util.HashMap<>();
            try {
                Class<?> clazz = classForNameCached("android.content.pm.PackageInstaller");
                for (java.lang.reflect.Field field : clazz.getFields()) {
                    if (!field.getName().startsWith("PACKAGE_SOURCE_")) {
                        continue;
                    }
                    if (field.getType() == int.class) {
                        map.put(field.getInt(null), field.getName());
                    }
                }
            } catch (Throwable ignored) {
            }
            PACKAGE_SOURCE_NAMES = map;
        }
        String name = map.get(source);
        return name != null ? name : "UNKNOWN_" + source;
    }

    private static String getSigningSha256(PackageInfo packageInfo) {
        try {
            android.content.pm.Signature[] signatures = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && packageInfo.signingInfo != null) {
                if (packageInfo.signingInfo.hasMultipleSigners()) {
                    signatures = packageInfo.signingInfo.getApkContentsSigners();
                } else {
                    signatures = packageInfo.signingInfo.getSigningCertificateHistory();
                }
            }
            if ((signatures == null || signatures.length == 0) && packageInfo.signatures != null) {
                signatures = packageInfo.signatures;
            }
            if (signatures == null || signatures.length == 0) {
                return "null";
            }
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            List<String> result = new ArrayList<>();
            for (android.content.pm.Signature signature : signatures) {
                if (signature == null) {
                    continue;
                }
                result.add(bytesToHex(digest.digest(signature.toByteArray())));
            }
            return result.isEmpty() ? "null" : String.join(",", result);
        } catch (Throwable e) {
            debugThrowable("getSigningSha256", e);
            return "null";
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hexArray = "0123456789abcdef".toCharArray();
        char[] hexChars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            hexChars[i * 2] = hexArray[v >>> 4];
            hexChars[i * 2 + 1] = hexArray[v & 0x0f];
        }
        return new String(hexChars);
    }

    private static final class InstallSourceSnapshot {
        String installingPackageName;
        String initiatingPackageName;
        String originatingPackageName;
        String updateOwnerPackageName;
        String updateOwnerApi;
        String packageSource;
        String packageSourceName;
    }


    private static void appInventoryPkgUid(String[] args) {
        try {
            DaemonOutput.current().print(AppInventoryUtil.pkgUidSingle(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryPkgUidDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, AppInventoryUtil.pkgUidSingle(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args)));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_PKG_UID_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }


    private static void hiddenApiRuntimeProbe(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = args != null && args.length > 2 ? argAt(args, 2) : "";
        DaemonOutput.current().print(HiddenApiRuntimeProbe.run(userId, pkg));
        System.exit(0);
    }

    private static DaemonRunResult hiddenApiRuntimeProbeDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = args != null && args.length > 2 ? argAt(args, 2) : "";
        return new DaemonRunResult(0, HiddenApiRuntimeProbe.run(userId, pkg));
    }

    private static void appKillGuard(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String action = args != null && args.length > 3 ? argAt(args, 3) : "guard-stop";
        DaemonOutput.current().print(ProcessObserverUtil.killGuardOnce(userId, pkg, action));
        System.exit(0);
    }

    private static DaemonRunResult appKillGuardDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String action = args != null && args.length > 3 ? argAt(args, 3) : "guard-stop";
        return new DaemonRunResult(0, ProcessObserverUtil.killGuardOnce(userId, pkg, action));
    }

    private static void appWakeBlockStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String mode = args != null && args.length > 3 ? argAt(args, 3) : "normal";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        DaemonOutput.current().print(AppWakeBlockUtil.start(userId, pkg, mode, logPath));
        System.exit(0);
    }

    private static void appWakeBlockStop(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String result = AppWakeBlockUtil.stop(token, expectedUser, expectedPkg);
        DaemonOutput.current().print(result);
        System.exit(OperationResult.exitCode(result, "wake-stop"));
    }

    private static void appWakeBlockStatus() {
        DaemonOutput.current().print(AppWakeBlockUtil.status());
        System.exit(0);
    }

    private static void appWakeBlockHold(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        long durationMs = parseLongArg(args, 3, 60000L);
        String mode = args != null && args.length > 4 ? argAt(args, 4) : "normal";
        String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
        DaemonOutput.current().print(AppWakeBlockUtil.hold(userId, pkg, durationMs, mode, logPath));
        System.exit(0);
    }

    private static void appWakeBlockRestoreObserverToken(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        DaemonOutput.current().print(AppWakeBlockUtil.restorePersistedObserverToken(token, "cli-observer-token-" + token, expectedUser, expectedPkg));
        System.exit(0);
    }

    private static void appWakeBlockRestorePackage(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = AppWakeBlockUtil.restorePersistedPackage(userId, pkg, "cli-package");
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "wake-restore-package"));
    }

    private static void appWakeBlockRestoreAll(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-all";
        String out = AppWakeBlockUtil.restorePersistedAll(reason);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "wake-restore-all"));
    }

    private static void appWakeBlockCleanupStale(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = AppWakeBlockUtil.cleanupStalePersistentStates(reason, ttlMs);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "wake-cleanup"));
    }

    private static DaemonRunResult appWakeBlockStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String mode = args != null && args.length > 3 ? argAt(args, 3) : "normal";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        return new DaemonRunResult(0, AppWakeBlockUtil.start(userId, pkg, mode, logPath));
    }

    private static DaemonRunResult appWakeBlockStopDaemonCommand(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String result = AppWakeBlockUtil.stop(token, expectedUser, expectedPkg);
        return new DaemonRunResult(OperationResult.exitCode(result, "wake-stop"), result);
    }

    private static DaemonRunResult appWakeBlockHoldDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        long durationMs = parseLongArg(args, 3, 60000L);
        String mode = args != null && args.length > 4 ? argAt(args, 4) : "normal";
        String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
        return new DaemonRunResult(0, AppWakeBlockUtil.hold(userId, pkg, durationMs, mode, logPath));
    }

    private static DaemonRunResult appWakeBlockRestoreObserverTokenDaemonCommand(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        return new DaemonRunResult(0, AppWakeBlockUtil.restorePersistedObserverToken(token, "daemon-observer-token-" + token, expectedUser, expectedPkg));
    }

    private static DaemonRunResult appWakeBlockRestorePackageDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = AppWakeBlockUtil.restorePersistedPackage(userId, pkg, "daemon-package");
        return new DaemonRunResult(OperationResult.exitCode(out, "wake-restore-package"), out);
    }

    private static DaemonRunResult appWakeBlockRestoreAllDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-all";
        String out = AppWakeBlockUtil.restorePersistedAll(reason);
        return new DaemonRunResult(OperationResult.exitCode(out, "wake-restore-all"), out);
    }

    private static DaemonRunResult appWakeBlockCleanupStaleDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = AppWakeBlockUtil.cleanupStalePersistentStates(reason, ttlMs);
        return new DaemonRunResult(OperationResult.exitCode(out, "wake-cleanup"), out);
    }

    private static void uidNetBlockStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String mode = args != null && args.length > 3 ? argAt(args, 3) : "netpolicy";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        String out = UidNetworkBlockUtil.start(userId, pkg, mode, logPath);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "uidnet-start"));
    }

    private static void uidNetBlockStop(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = UidNetworkBlockUtil.stop(token, expectedUser, expectedPkg);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "uidnet-stop"));
    }

    private static void uidNetBlockStatus() {
        DaemonOutput.current().print(UidNetworkBlockUtil.status());
        System.exit(0);
    }

    private static void uidNetBlockRestorePackage(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = UidNetworkBlockUtil.restorePersistedPackage(userId, pkg, "cli-package");
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "uidnet-stop"));
    }

    private static void uidNetBlockRestoreAll(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-all";
        String out = UidNetworkBlockUtil.restorePersistedAll(reason);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "uidnet-restore-all"));
    }

    private static void uidNetBlockCleanupStale(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = UidNetworkBlockUtil.cleanupStalePersistentStates(reason, ttlMs);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "uidnet-cleanup"));
    }

    private static void uidNetBlockProbe(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        DaemonOutput.current().print(UidNetworkBlockUtil.probe(userId, pkg));
        System.exit(0);
    }

    private static DaemonRunResult uidNetBlockStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String mode = args != null && args.length > 3 ? argAt(args, 3) : "netpolicy";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        String out = UidNetworkBlockUtil.start(userId, pkg, mode, logPath);
        return new DaemonRunResult(OperationResult.exitCode(out, "uidnet-start"), out);
    }

    private static DaemonRunResult uidNetBlockStopDaemonCommand(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = UidNetworkBlockUtil.stop(token, expectedUser, expectedPkg);
        return new DaemonRunResult(OperationResult.exitCode(out, "uidnet-stop"), out);
    }

    private static DaemonRunResult uidNetBlockRestorePackageDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = UidNetworkBlockUtil.restorePersistedPackage(userId, pkg, "daemon-package");
        return new DaemonRunResult(OperationResult.exitCode(out, "uidnet-stop"), out);
    }

    private static DaemonRunResult uidNetBlockRestoreAllDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-all";
        String out = UidNetworkBlockUtil.restorePersistedAll(reason);
        return new DaemonRunResult(OperationResult.exitCode(out, "uidnet-restore-all"), out);
    }

    private static DaemonRunResult uidNetBlockCleanupStaleDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = UidNetworkBlockUtil.cleanupStalePersistentStates(reason, ttlMs);
        return new DaemonRunResult(OperationResult.exitCode(out, "uidnet-cleanup"), out);
    }

    private static DaemonRunResult uidNetBlockProbeDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        return new DaemonRunResult(0, UidNetworkBlockUtil.probe(userId, pkg));
    }

    private static void cgroupFreezeStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        int pid = parseIntArg(args, 3, -1);
        int timeoutMs = parseIntArg(args, 4, 1500);
        String owner = args != null && args.length > 5 ? argAt(args, 5) : "manual";
        String out = CgroupFreezeUtil.start(userId, pkg, pid, timeoutMs, owner);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-start"));
    }

    private static void cgroupFreezeRefreshPrimary(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String reason = args != null && args.length > 3 ? argAt(args, 3) : "cli-refresh";
        int timeoutMs = parseIntArg(args, 4, 1000);
        String out = CgroupFreezeUtil.refreshPrimaryAppScopePackageFreeze(userId, pkg, reason, timeoutMs);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-refresh"));
    }

    private static void cgroupFreezeStop(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = CgroupFreezeUtil.stop(token, expectedUser, expectedPkg);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-stop"));
    }

    private static void cgroupFreezeStatus() {
        DaemonOutput.current().print(CgroupFreezeUtil.status());
        System.exit(0);
    }

    private static void cgroupFreezeDaemonEnsure(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-batch";
        String out = CgroupFreezeUtil.ensureNativeDaemonForBatch(reason);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-daemon-ensure"));
    }

    private static void cgroupFreezeRestorePackage(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = CgroupFreezeUtil.restorePersistedPackage(userId, pkg, "cli-package");
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-restore-package"));
    }

    private static void cgroupFreezeRestoreAll(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-all";
        String out = CgroupFreezeUtil.restorePersistedAll(reason);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-restore-all"));
    }

    private static void cgroupFreezeCleanupStale(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = CgroupFreezeUtil.cleanupStalePersistentStates(reason, ttlMs);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "cgroup-cleanup"));
    }

    private static DaemonRunResult cgroupFreezeStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        int pid = parseIntArg(args, 3, -1);
        int timeoutMs = parseIntArg(args, 4, 1500);
        String owner = args != null && args.length > 5 ? argAt(args, 5) : "daemon";
        String out = CgroupFreezeUtil.start(userId, pkg, pid, timeoutMs, owner);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-start"), out);
    }

    private static DaemonRunResult cgroupFreezeRefreshPrimaryDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String reason = args != null && args.length > 3 ? argAt(args, 3) : "daemon-refresh";
        int timeoutMs = parseIntArg(args, 4, 1000);
        String out = CgroupFreezeUtil.refreshPrimaryAppScopePackageFreeze(userId, pkg, reason, timeoutMs);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-refresh"), out);
    }

    private static DaemonRunResult cgroupFreezeStopDaemonCommand(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = CgroupFreezeUtil.stop(token, expectedUser, expectedPkg);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-stop"), out);
    }

    private static DaemonRunResult cgroupFreezeRestorePackageDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String out = CgroupFreezeUtil.restorePersistedPackage(userId, pkg, "daemon-package");
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-restore-package"), out);
    }

    private static DaemonRunResult cgroupFreezeRestoreAllDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-all";
        String out = CgroupFreezeUtil.restorePersistedAll(reason);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-restore-all"), out);
    }

    private static DaemonRunResult cgroupFreezeCleanupStaleDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = CgroupFreezeUtil.cleanupStalePersistentStates(reason, ttlMs);
        return new DaemonRunResult(OperationResult.exitCode(out, "cgroup-cleanup"), out);
    }

    private static void processObserverStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String action = args != null && args.length > 3 ? argAt(args, 3) : "monitor";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        String out = ProcessObserverUtil.startAsync(userId, pkg, action, logPath);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "observer-start"));
    }

    private static void processObserverStop(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        DaemonOutput.current().print(ProcessObserverUtil.stopAsync(token, expectedUser, expectedPkg));
        System.exit(0);
    }


    private static void processObserverBatchStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String specPath = argAt(args, 2);
        String out = ProcessObserverUtil.startBatchAsync(userId, specPath);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "observer-batch-start"));
    }

    private static void processObserverBatchStop(String[] args) {
        String statePath = argAt(args, 1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String summaryPath = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = ProcessObserverUtil.stopBatchAsync(statePath, expectedUser, summaryPath);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "observer-batch-stop"));
    }


    private static void processObserverBatchCleanupStale(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "cli-batch-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = ProcessObserverUtil.cleanupStalePersistentStates(reason, ttlMs);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "observer-cleanup"));
    }


    private static void processObserverRestoreSessionStart(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String compareMap = argAt(args, 2);
        String pkgsOut = argAt(args, 3);
        String policy = args != null && args.length > 4 ? argAt(args, 4) : "smart";
        String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
        String homePkg = args != null && args.length > 6 ? argAt(args, 6) : "";
        String imePkg = args != null && args.length > 7 ? argAt(args, 7) : "";
        String factsOut = args != null && args.length > 8 ? argAt(args, 8) : "";
        String out = ProcessObserverUtil.startRestoreSessionFromCompareMap(userId, compareMap, pkgsOut, policy, logPath, homePkg, imePkg, factsOut);
        DaemonOutput.current().print(out);
        System.exit(OperationResult.exitCode(out, "observer-restore-start"));
    }

    private static void processObserverStatus() {
        DaemonOutput.current().print(ProcessObserverUtil.status());
        System.exit(0);
    }

    private static void processObserverTop(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.topStatus(userId));
        System.exit(0);
    }

    private static void processObserverForeground(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.foregroundStatus(userId, args, 2));
        System.exit(0);
    }
    private static void packageLiveState(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.packageLiveState(userId, args, 2));
        System.exit(0);
    }

    private static void uidLiveState(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.uidLiveState(userId, args, 2));
        System.exit(0);
    }

    private static void packageInstallSnapshot(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.packageInstallSnapshot(userId, args, 2));
        System.exit(0);
    }

    private static void packageRestrictionSnapshot(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.packageRestrictionSnapshot(userId, args, 2));
        System.exit(0);
    }

    private static void uidObserverProbe() {
        DaemonOutput.current().print(ProcessObserverUtil.uidObserverProbe());
        System.exit(0);
    }

    private static void uidObserverWatch(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.uidObserverWatch(userId, args, 2));
        System.exit(0);
    }

    private static void forceStopPackageVerify(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(ProcessObserverUtil.forceStopPackageVerify(userId, args, 2));
        System.exit(0);
    }


    private static DaemonRunResult processObserverTopDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.topStatus(userId));
    }

    private static DaemonRunResult processObserverForegroundDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.foregroundStatus(userId, args, 2));
    }
    private static DaemonRunResult packageLiveStateDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.packageLiveState(userId, args, 2));
    }

    private static DaemonRunResult uidLiveStateDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.uidLiveState(userId, args, 2));
    }

    private static DaemonRunResult packageInstallSnapshotDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.packageInstallSnapshot(userId, args, 2));
    }

    private static DaemonRunResult packageRestrictionSnapshotDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.packageRestrictionSnapshot(userId, args, 2));
    }

    private static DaemonRunResult uidObserverWatchDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.uidObserverWatch(userId, args, 2));
    }

    private static DaemonRunResult forceStopPackageVerifyDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        return new DaemonRunResult(0, ProcessObserverUtil.forceStopPackageVerify(userId, args, 2));
    }


    private static DaemonRunResult processObserverStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String pkg = argAt(args, 2);
        String action = args != null && args.length > 3 ? argAt(args, 3) : "monitor";
        String logPath = args != null && args.length > 4 ? argAt(args, 4) : "-";
        String out = ProcessObserverUtil.startAsync(userId, pkg, action, logPath);
        return new DaemonRunResult(OperationResult.exitCode(out, "observer-start"), out);
    }

    private static DaemonRunResult processObserverStopDaemonCommand(String[] args) {
        int token = parseIntArg(args, 1, -1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String expectedPkg = args != null && args.length > 3 ? argAt(args, 3) : "";
        return new DaemonRunResult(0, ProcessObserverUtil.stopAsync(token, expectedUser, expectedPkg));
    }


    private static DaemonRunResult processObserverBatchStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String specPath = argAt(args, 2);
        String out = ProcessObserverUtil.startBatchAsync(userId, specPath);
        return new DaemonRunResult(OperationResult.exitCode(out, "observer-batch-start"), out);
    }

    private static DaemonRunResult processObserverBatchStopDaemonCommand(String[] args) {
        String statePath = argAt(args, 1);
        int expectedUser = args != null && args.length > 2 ? parseIntArg(args, 2, -1) : -1;
        String summaryPath = args != null && args.length > 3 ? argAt(args, 3) : "";
        String out = ProcessObserverUtil.stopBatchAsync(statePath, expectedUser, summaryPath);
        int rc = OperationResult.exitCode(out, "observer-batch-stop");
        return new DaemonRunResult(rc, out);
    }


    private static DaemonRunResult processObserverBatchCleanupStaleDaemonCommand(String[] args) {
        String reason = args != null && args.length > 1 ? argAt(args, 1) : "daemon-batch-cleanup-stale";
        long ttlMs = args != null && args.length > 2 ? parseLongArg(args, 2, 24L * 60L * 60L * 1000L) : 24L * 60L * 60L * 1000L;
        String out = ProcessObserverUtil.cleanupStalePersistentStates(reason, ttlMs);
        return new DaemonRunResult(OperationResult.exitCode(out, "observer-cleanup"), out);
    }


    private static DaemonRunResult processObserverRestoreSessionStartDaemonCommand(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String compareMap = argAt(args, 2);
        String pkgsOut = argAt(args, 3);
        String policy = args != null && args.length > 4 ? argAt(args, 4) : "smart";
        String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
        String homePkg = args != null && args.length > 6 ? argAt(args, 6) : "";
        String imePkg = args != null && args.length > 7 ? argAt(args, 7) : "";
        String factsOut = args != null && args.length > 8 ? argAt(args, 8) : "";
        String out = ProcessObserverUtil.startRestoreSessionFromCompareMap(userId, compareMap, pkgsOut, policy, logPath, homePkg, imePkg, factsOut);
        int rc = OperationResult.exitCode(out, "observer-restore-start");
        return new DaemonRunResult(rc, out);
    }

    private static void processObserverWatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String pkg = argAt(args, 2);
            long durationMs = parseLongArg(args, 3, 60000L);
            String action = args != null && args.length > 4 ? argAt(args, 4) : "monitor";
            String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
            DaemonOutput.current().print(ProcessObserverUtil.watchBlocking(userId, pkg, durationMs, action, logPath));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult processObserverWatchDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String pkg = argAt(args, 2);
            long durationMs = parseLongArg(args, 3, 60000L);
            String action = args != null && args.length > 4 ? argAt(args, 4) : "monitor";
            String logPath = args != null && args.length > 5 ? argAt(args, 5) : "-";
            return new DaemonRunResult(0, ProcessObserverUtil.watchBlocking(userId, pkg, durationMs, action, logPath));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "PROCESS_OBSERVER_WATCH_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static long parseLongArg(String[] args, int index, long fallback) {
        try {
            if (args == null || args.length <= index) return fallback;
            return Long.parseLong(args[index]);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void appInventoryPackageStatus(String[] args) {
        try {
            DaemonOutput.current().print((java.util.Arrays.asList(args).contains("enabled") ? AppInventoryUtil.packageEnabledSingle(parseIntArg(args, 1, 0), argAt(args, 2)) : java.util.Arrays.asList(args).contains("fields") ? AppInventoryUtil.packageStatusFields(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args)) : AppInventoryUtil.packageStatusSingle(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args))));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryPackageStatusDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, (java.util.Arrays.asList(args).contains("enabled") ? AppInventoryUtil.packageEnabledSingle(parseIntArg(args, 1, 0), argAt(args, 2)) : java.util.Arrays.asList(args).contains("fields") ? AppInventoryUtil.packageStatusFields(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args)) : AppInventoryUtil.packageStatusSingle(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args))));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_PACKAGE_STATUS_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static void appInventoryPackageStatusBatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = args == null || args.length <= 2 ? new String[0] : java.util.Arrays.copyOfRange(args, 2, args.length);
            DaemonOutput.current().print(AppInventoryUtil.packageStatusBatch(userId, pkgs, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryPackageStatusBatchDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = args == null || args.length <= 2 ? new String[0] : java.util.Arrays.copyOfRange(args, 2, args.length);
            return new DaemonRunResult(0, AppInventoryUtil.packageStatusBatch(userId, pkgs, hasRefreshArg(args)));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_PACKAGE_STATUS_BATCH_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static void appInventoryPackageFactsBatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = args == null || args.length <= 2 ? new String[0] : java.util.Arrays.copyOfRange(args, 2, args.length);
            DaemonOutput.current().print(AppInventoryUtil.packageFactsBatch(userId, pkgs, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryPackageFactsBatchDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = args == null || args.length <= 2 ? new String[0] : java.util.Arrays.copyOfRange(args, 2, args.length);
            return new DaemonRunResult(0, AppInventoryUtil.packageFactsBatch(userId, pkgs, hasRefreshArg(args)));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_PACKAGE_FACTS_BATCH_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }


    private static void preRestorePackageStateBatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = packageArgsWithoutRefresh(args, 2);
            DaemonOutput.current().print(AppInventoryUtil.preRestorePackageStateBatch(userId, pkgs, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult preRestorePackageStateBatchDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = packageArgsWithoutRefresh(args, 2);
            return new DaemonRunResult(0, AppInventoryUtil.preRestorePackageStateBatch(userId, pkgs, hasRefreshArg(args)));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "PRE_RESTORE_PACKAGE_STATE_BATCH_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static void installerContextFacts(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            if (args == null || args.length < 4) throw new IllegalArgumentException("installerContextFacts USER_ID TARGET_PACKAGE INSTALLER_PACKAGE [refresh]");
            DaemonOutput.current().print(AppInventoryUtil.installerContextFacts(userId, args[2], args[3], hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("INSTALLER_CONTEXT_FACTS_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult installerContextFactsDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, AppInventoryUtil.installerContextFacts(parseIntArg(args, 1, 0), argAt(args, 2), argAt(args, 3), hasRefreshArg(args)));
        } catch (Throwable t) {
            return new DaemonRunResult(1, "INSTALLER_CONTEXT_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n");
        }
    }


    private static void restoreInstallFacts(String[] args) {
        DaemonRunResult result = restoreInstallFactsDaemonCommand(args);
        DaemonOutput.current().print(result.stdout);
        System.exit(result.rc);
    }

    private static DaemonRunResult restoreInstallFactsDaemonCommand(String[] args) {
        try {
            if (args == null || args.length < 5) throw new IllegalArgumentException("restoreInstallFacts USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [POLICY] [refresh]");
            return new DaemonRunResult(0, AppInventoryUtil.restoreInstallFacts(parseIntArg(args, 1, 0), argAt(args, 2), argAt(args, 3), argAt(args, 4), argAt(args, 5), hasRefreshArg(args)));
        } catch (Throwable t) {
            return new DaemonRunResult(1, "RESTORE_INSTALL_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n");
        }
    }

    private static void restoreInstallPlan(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            if (args == null || args.length < 5) throw new IllegalArgumentException("restoreInstallPlan USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [POLICY] [refresh]");
            DaemonOutput.current().print(AppInventoryUtil.restoreInstallPlan(userId, args[2], args[3], args[4], argAt(args, 5), hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("RESTORE_INSTALL_PLAN_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult restoreInstallPlanDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, AppInventoryUtil.restoreInstallPlan(parseIntArg(args, 1, 0), argAt(args, 2), argAt(args, 3), argAt(args, 4), argAt(args, 5), hasRefreshArg(args)));
        } catch (Throwable t) {
            return new DaemonRunResult(1, "RESTORE_INSTALL_PLAN_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n");
        }
    }

    private static void restoreInstallPlanBatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            if (args == null || args.length < 5) throw new IllegalArgumentException("restoreInstallPlanBatch USER_ID PACKAGE APK_KIND BACKUP_INSTALLER [PACKAGE APK_KIND BACKUP_INSTALLER...] [POLICY] [refresh]");
            String policy = "auto";
            ArrayList<String> specs = new ArrayList<>();
            for (int i = 2; i < args.length; i++) {
                String v = args[i];
                if (v == null || v.length() == 0) continue;
                if ("refresh".equalsIgnoreCase(v) || "--refresh".equalsIgnoreCase(v)) continue;
                if ("auto".equalsIgnoreCase(v) || "session".equalsIgnoreCase(v) || "session-only".equalsIgnoreCase(v)) { policy = v; continue; }
                specs.add(v);
            }
            DaemonOutput.current().print(AppInventoryUtil.restoreInstallPlanBatch(userId, specs.toArray(new String[0]), policy, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("RESTORE_INSTALL_PLAN_BATCH_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult restoreInstallPlanBatchDaemonCommand(String[] args) {
        try {
            if (args == null || args.length < 5) return new DaemonRunResult(1, "RESTORE_INSTALL_PLAN_BATCH_FAILED\tBAD_ARGS\n");
            int userId = parseIntArg(args, 1, 0);
            String policy = "auto";
            ArrayList<String> specs = new ArrayList<>();
            for (int i = 2; i < args.length; i++) {
                String v = args[i];
                if (v == null || v.length() == 0) continue;
                if ("refresh".equalsIgnoreCase(v) || "--refresh".equalsIgnoreCase(v)) continue;
                if ("auto".equalsIgnoreCase(v) || "session".equalsIgnoreCase(v) || "session-only".equalsIgnoreCase(v)) { policy = v; continue; }
                specs.add(v);
            }
            return new DaemonRunResult(0, AppInventoryUtil.restoreInstallPlanBatch(userId, specs.toArray(new String[0]), policy, hasRefreshArg(args)));
        } catch (Throwable t) {
            return new DaemonRunResult(1, "RESTORE_INSTALL_PLAN_BATCH_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n");
        }
    }

    private static String[] packageArgsWithoutRefresh(String[] args, int start) {
        if (args == null || args.length <= start) return new String[0];
        ArrayList<String> out = new ArrayList<>();
        for (int i = start; i < args.length; i++) {
            String v = args[i];
            if (v == null) continue;
            v = v.trim();
            if (v.length() == 0) continue;
            if ("refresh".equalsIgnoreCase(v) || "--refresh".equalsIgnoreCase(v)) continue;
            out.add(v);
        }
        return out.toArray(new String[0]);
    }

    private static void appInventoryPostInstallFactsBatch(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = packageArgsWithoutRefresh(args, 2);
            DaemonOutput.current().print(AppInventoryUtil.packageFactsBatch(userId, pkgs, true));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryPostInstallFactsBatchDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String[] pkgs = packageArgsWithoutRefresh(args, 2);
            return new DaemonRunResult(0, AppInventoryUtil.packageFactsBatch(userId, pkgs, true));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_POST_INSTALL_FACTS_BATCH_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }


    private static String defaultRoleFactsOutput(int userId) {
        StringBuilder out = new StringBuilder();
        out.append("#schema\tspeedbackup.default_role_facts.v1\n");
        out.append("#fields\trole\tpackage\tuserId\tsource\tinstalled\tuid\tlabel\treason\n");
        String[][] roles = new String[][] {
                {"HOME", "android.app.role.HOME"},
                {"DIALER", "android.app.role.DIALER"},
                {"SMS", "android.app.role.SMS"},
                {"BROWSER", "android.app.role.BROWSER"},
                {"ASSISTANT", "android.app.role.ASSISTANT"}
        };
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManager pm = PackageManagerUtil.getPackageManager(ctx).packageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(pm);
            Object roleManager = ctx.getSystemService("role");
            Method m = null;
            if (roleManager != null) {
                try { m = roleManager.getClass().getMethod("getRoleHoldersAsUser", String.class, android.os.UserHandle.class); }
                catch (Throwable ignored) { m = null; }
            }
            for (String[] r : roles) {
                boolean any = false;
                if (roleManager != null && m != null) {
                    try {
                        Object holders = m.invoke(roleManager, r[1], UserHandleHidden.of(userId));
                        if (holders instanceof List) {
                            for (Object h : (List<?>) holders) {
                                String pkg = String.valueOf(h == null ? "" : h);
                                if (pkg.length() == 0) continue;
                                any = true;
                                appendRoleFact(out, pm, pmHidden, userId, r[0], pkg, "RoleManager", "ok");
                            }
                        }
                    } catch (Throwable t) {
                        out.append("ERR\t").append(r[0]).append("\t-\t").append(userId).append("\tRoleManager\tfalse\t-1\t-\t")
                                .append(sanitizeMachineValue(t.getClass().getSimpleName())).append('\n');
                        any = true;
                    }
                }
                if (!any) {
                    out.append("MISS\t").append(r[0]).append("\t-\t").append(userId).append("\tRoleManager\tfalse\t-1\t-\tno_holder\n");
                }
            }
        } catch (Throwable t) {
            out.append("FAILED\tALL\t-\t").append(userId).append("\tRoleManager\tfalse\t-1\t-\t")
                    .append(sanitizeMachineValue(t.getClass().getName())).append('\n');
        }
        return out.toString();
    }

    private static void appendRoleFact(StringBuilder out, PackageManager pm, PackageManagerHidden pmHidden, int userId, String role, String pkg, String source, String reason) {
        boolean installed = false;
        int uid = -1;
        String label = "-";
        try { uid = getPackageUidCached(pmHidden, pkg, userId); installed = uid >= 0; } catch (Throwable ignored) { installed = false; }
        try { label = getPackageLabelCached(pm, pmHidden, pkg, userId); } catch (Throwable ignored) { label = "-"; }
        out.append("OK\t").append(role).append('\t').append(sanitizeMachineValue(pkg)).append('\t').append(userId).append('\t')
                .append(source).append('\t').append(installed ? "true" : "false").append('\t').append(uid).append('\t')
                .append(sanitizeDiagValue(label)).append('\t').append(reason).append('\n');
    }

    private static void defaultRoleFacts(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(defaultRoleFactsOutput(userId));
        System.exit(0);
    }

    private static DaemonRunResult defaultRoleFactsDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, defaultRoleFactsOutput(parseIntArg(args, 1, 0))); }
        catch (Throwable t) { return new DaemonRunResult(1, "DEFAULT_ROLE_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }


    private static void packageFacts(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            if (args == null || args.length < 3) throw new IllegalArgumentException("packageFacts USER_ID PACKAGE [refresh]");
            DaemonOutput.current().print(AppInventoryUtil.packageFactsSingle(userId, args[2], hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("PACKAGE_FACTS_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult packageFactsDaemonCommand(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            String pkg = argAt(args, 2);
            return new DaemonRunResult(0, AppInventoryUtil.packageFactsSingle(userId, pkg, hasRefreshArg(args)));
        } catch (Throwable t) {
            return new DaemonRunResult(1, "PACKAGE_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n");
        }
    }

    private static void packageInstalledUsers(String[] args) {
        try {
            if (args == null || args.length < 2) throw new IllegalArgumentException("packageInstalledUsers PACKAGE [MAX_USER_ID] [refresh]");
            int maxUser = parseIntArg(args, 2, 15);
            DaemonOutput.current().print(AppInventoryUtil.packageInstalledUsersFacts(args[1], maxUser, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("PACKAGE_INSTALLED_USERS_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult packageInstalledUsersDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, AppInventoryUtil.packageInstalledUsersFacts(argAt(args, 1), parseIntArg(args, 2, 15), hasRefreshArg(args))); }
        catch (Throwable t) { return new DaemonRunResult(1, "PACKAGE_INSTALLED_USERS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }

    private static DaemonRunResult restorePackageVisible(String[] args) throws Exception {
        if (args.length!=5 || !"refresh".equals(args[3])) throw new IllegalArgumentException("restorePackageVisible USER PACKAGE refresh MAP_ROOT");
        String run=System.getenv("SPEEDBACKUP_RUN_TMPDIR");
        if (run==null || !run.equals(args[4])) throw new IllegalArgumentException("package map root mismatch");
        int user=Integer.parseInt(args[1]);
        String facts;
        try { facts=AppInventoryUtil.packageVisibleAfterInstallFacts(user,args[2],true); }
        catch(Exception e){return new DaemonRunResult(1,"RESTORE_PACKAGE_VISIBLE_MISS\n");}
        for (String line:facts.split("\n")) {
            String[] f=line.split("\t",-1);
            if (f.length==11 && "OK".equals(f[0]) && args[2].equals(f[1])
                    && Integer.toString(user).equals(f[2]) && "true".equals(f[3]) && "true".equals(f[4])) {
                try {NativeFileClient.run("restore-package-maps",run,args[2],f[5],f[7]);}
                catch(NativeFileClient.OperationFailure e){
                    if(e.code==3)return new DaemonRunResult(3,facts);
                    throw e;
                }
                break;
            }
        }
        return new DaemonRunResult(0,facts);
    }

    private static void packageVisibleAfterInstall(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            if (args == null || args.length < 3) throw new IllegalArgumentException("packageVisibleAfterInstall USER_ID PACKAGE [refresh]");
            DaemonOutput.current().print(AppInventoryUtil.packageVisibleAfterInstallFacts(userId, args[2], hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("PACKAGE_VISIBLE_AFTER_INSTALL_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult packageVisibleAfterInstallDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, AppInventoryUtil.packageVisibleAfterInstallFacts(parseIntArg(args, 1, 0), argAt(args, 2), hasRefreshArg(args))); }
        catch (Throwable t) { return new DaemonRunResult(1, "PACKAGE_VISIBLE_AFTER_INSTALL_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }


    private static String storageMediaFactsOutput(int userId) {
        StringBuilder out = new StringBuilder();
        out.append("#schema\tspeedbackup.storage_media_facts.v1\n");
        out.append("#fields\tkey\tpath\texists\tisDirectory\tcanRead\tcanWrite\tbytes\tuserId\n");
        appendPathFact(out, "data_user", "/data/user/" + userId, userId);
        appendPathFact(out, "data_user_de", "/data/user_de/" + userId, userId);
        appendPathFact(out, "media_user", "/data/media/" + userId, userId);
        appendPathFact(out, "storage_emulated", "/storage/emulated/" + userId, userId);
        appendPathFact(out, "android_data", "/storage/emulated/" + userId + "/Android/data", userId);
        appendPathFact(out, "android_obb", "/storage/emulated/" + userId + "/Android/obb", userId);
        return out.toString();
    }

    private static void appendPathFact(StringBuilder out, String key, String path, int userId) {
        File f = new File(path);
        long bytes = f.exists() && f.isFile() ? f.length() : 0L;
        out.append("OK\t").append(key).append('\t').append(sanitizeDiagValue(path)).append('\t')
                .append(f.exists() ? "true" : "false").append('\t').append(f.isDirectory() ? "true" : "false").append('\t')
                .append(f.canRead() ? "true" : "false").append('\t').append(f.canWrite() ? "true" : "false").append('\t')
                .append(bytes).append('\t').append(userId).append('\n');
    }


    private static void storageVolumeFacts(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        String path = argAt(args, 2);
        DaemonOutput.current().print(AppInventoryUtil.storageVolumeFactsOutput(userId, path));
        System.exit(0);
    }

    private static DaemonRunResult storageVolumeFactsDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, AppInventoryUtil.storageVolumeFactsOutput(parseIntArg(args, 1, 0), argAt(args, 2))); }
        catch (Throwable t) { return new DaemonRunResult(1, "STORAGE_VOLUME_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }

    private static void homeImeLauncherFacts(String[] args) {
        try {
            int userId = parseIntArg(args, 1, 0);
            DaemonOutput.current().print(AppInventoryUtil.homeImeLauncherFactsOutput(userId, hasRefreshArg(args)));
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("HOME_IME_LAUNCHER_FACTS_FAILED\texception=" + sanitizeMachineValue(t.getClass().getName())
                    + "\tmessage=" + sanitizeMachineValue(t.getMessage()));
            System.exit(1);
        }
    }

    private static DaemonRunResult homeImeLauncherFactsDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, AppInventoryUtil.homeImeLauncherFactsOutput(parseIntArg(args, 1, 0), hasRefreshArg(args))); }
        catch (Throwable t) { return new DaemonRunResult(1, "HOME_IME_LAUNCHER_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }

    private static void storageMediaFacts(String[] args) {
        int userId = parseIntArg(args, 1, 0);
        DaemonOutput.current().print(storageMediaFactsOutput(userId));
        System.exit(0);
    }

    private static DaemonRunResult storageMediaFactsDaemonCommand(String[] args) {
        try { return new DaemonRunResult(0, storageMediaFactsOutput(parseIntArg(args, 1, 0))); }
        catch (Throwable t) { return new DaemonRunResult(1, "STORAGE_MEDIA_FACTS_FAILED\t" + sanitizeMachineValue(t.getClass().getName()) + "\n"); }
    }

    private static int parseIntArg(String[] args, int index, int fallback) {
        try {
            if (args == null || args.length <= index) return fallback;
            return Integer.parseInt(args[index]);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String argAt(String[] args, int index) {
        return args != null && args.length > index && args[index] != null ? args[index] : "";
    }

    private static boolean hasRefreshArg(String[] args) {
        if (args == null) return false;
        for (String a : args) {
            if ("refresh".equalsIgnoreCase(a) || "--refresh".equalsIgnoreCase(a)) return true;
        }
        return false;
    }

    private static void appInventoryGetlist(String[] args) {
        try {
            DaemonOutput.current().print(AppInventoryUtil.runGetlistCommand(args));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventoryGetlistDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, AppInventoryUtil.runGetlistCommand(args));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_GETLIST_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static void appInventorySnapshot(String[] args) {
        try {
            DaemonOutput.current().print(AppInventoryUtil.runCommand(args));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static DaemonRunResult appInventorySnapshotDaemonCommand(String[] args) {
        try {
            return new DaemonRunResult(0, AppInventoryUtil.runCommand(args));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            return new DaemonRunResult(1, "APP_INVENTORY_FAILED exception=" + sanitizeDiagValue(t.getClass().getName())
                    + " message=" + sanitizeDiagValue(t.getMessage()) + "\n");
        }
    }

    private static void getInstalledPackagesAsUser(String[] args) {
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManagerUtil.PackageManagerWithLocale packageManagerWithLocale = PackageManagerUtil.getPackageManager(ctx);
            Locale locale = packageManagerWithLocale.locale();
            PackageManager pm = packageManagerWithLocale.packageManager();
            PackageManagerHidden pmHidden = Refine.unsafeCast(pm);
            int userId = Integer.parseInt(args[1]);
            List<String> filterFlags = new ArrayList<>();
            List<String> formatList = new ArrayList<>();
            try {
                filterFlags = Arrays.asList(args[2].split("\\|"));
            } catch (Exception ignored) {
            }
            if (filterFlags.isEmpty()) {
                filterFlags.add(FLAG_USER);
                filterFlags.add(FLAG_SYSTEM);
            }
            try {
                formatList = Arrays.asList(args[3].split("\\|"));
            } catch (Exception ignored) {
            }
            if (formatList.isEmpty()) {
                formatList.add(FORMAT_LABEL);
                formatList.add(FORMAT_PKG_NAME);
                formatList.add(FORMAT_FLAG);
            }
            boolean userFlag = filterFlags.contains(FLAG_USER);
            boolean systemFlag = filterFlags.contains(FLAG_SYSTEM);
            boolean xposedFlag = filterFlags.contains(FLAG_XPOSED);
            List<PackageInfo> packages = pmHidden.getInstalledPackagesAsUser(PackageManager.GET_META_DATA, userId);
            Collator collator = Collator.getInstance(locale != null ? locale : ctx.getResources().getConfiguration().getLocales().get(0));
            packages.sort((p1, p2) -> {
                if (p1 != null && p2 != null) {
                    return collator.getCollationKey(p1.applicationInfo.loadLabel(pm).toString())
                            .compareTo(collator.getCollationKey(p2.applicationInfo.loadLabel(pm).toString()));
                }
                return 0;
            });
            for (PackageInfo pkg : packages) {
                boolean isSystemApp = (pkg.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean isUserApp = !isSystemApp;
                boolean isXposedApp = AppInventoryUtil.xposedFacts(pkg.applicationInfo).module;
                if ((userFlag && isUserApp) || (systemFlag && isSystemApp) || (xposedFlag && isXposedApp)) {
                    StringBuilder out = new StringBuilder();
                    for (String format : formatList) {
                        switch (format) {
                            case FORMAT_LABEL ->
                                    out.append(" ").append(removeSpaces(pkg.applicationInfo.loadLabel(pm).toString().replaceAll("\n", "")));
                            case FORMAT_PKG_NAME -> out.append(" ").append(pkg.packageName);
                            case FORMAT_FLAG -> {
                                List<String> flags = new ArrayList<>();
                                if (isUserApp) {
                                    flags.add(FLAG_USER);
                                }
                                if (isSystemApp) {
                                    flags.add(FLAG_SYSTEM);
                                }
                                if (isXposedApp) {
                                    flags.add(FLAG_XPOSED);
                                }
                                out.append(" ").append(String.join("|", flags));
                            }
                        }
                    }
                    String item = out.toString().trim();
                    if (!item.isEmpty()) {
                        DaemonOutput.current().println(item);
                    }
                }
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static String getPublicName(int op) {
        try {
            String publicName = AppOpsManagerHidden.opToPublicName(op);
            if (publicName != null && !publicName.isEmpty()) {
                return publicName;
            }
        } catch (Throwable ignored) {
        }
        try {
            String name = AppOpsManagerHidden.opToName(op);
            if (name != null && !name.isEmpty()) {
                return "android:" + name.toLowerCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {
        }
        return "android:op_" + op;
    }

    private static byte[] readAllStdinBytes() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = System.in.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    private static String packageInfoCacheKey(String packageName, int flags, int userId) {
        return userId + "|" + flags + "|" + packageName;
    }

    private static PackageInfo getPackageInfoAsUserCached(PackageManagerHidden pm, String packageName, int flags, int userId) throws Exception {
        String key = packageInfoCacheKey(packageName, flags, userId);
        PackageInfo cached = sPackageInfoCache.get(key);
        if (cached != null) {
            return cached;
        }
        PackageInfo info = pm.getPackageInfoAsUser(packageName, flags, userId);
        if (info != null) {
            sPackageInfoCache.put(key, info);
            if ((flags & PackageManager.GET_PERMISSIONS) == 0) {
                // 不主動覆蓋 GET_PERMISSIONS 版本；但 uid/label/installed 快取可共用 PackageInfo 的 applicationInfo。
            }
        }
        return info;
    }

    private static String packageBasicCacheKey(String packageName, int userId) {
        return userId + "|" + packageName;
    }

    private static int getPackageUidCached(PackageManagerHidden pm, String packageName, int userId) throws Exception {
        String key = packageBasicCacheKey(packageName, userId);
        Integer cached = sPackageUidCache.get(key);
        if (cached != null) {
            return cached;
        }
        PackageInfo info = getPackageInfoAsUserCached(pm, packageName, 0, userId);
        int uid = info.applicationInfo.uid;
        sPackageUidCache.put(key, uid);
        return uid;
    }

    private static String getPackageLabelCached(PackageManager pm, PackageManagerHidden pmHidden, String packageName, int userId) throws Exception {
        String key = packageBasicCacheKey(packageName, userId);
        String cached = sPackageLabelCache.get(key);
        if (cached != null) {
            return cached;
        }
        PackageInfo info = getPackageInfoAsUserCached(pmHidden, packageName, 0, userId);
        String label = removeSpaces(info.applicationInfo.loadLabel(pm).toString());
        sPackageLabelCache.put(key, label);
        if (info.applicationInfo != null) {
            sPackageUidCache.put(key, info.applicationInfo.uid);
        }
        return label;
    }

    /**
     * 判斷 op 是否為 runtime(dangerous)權限背書。透過 AppOpsManager.opToPermission(int) 反查權限名,
     * 再用 PackageManager 確認其 protectionLevel 是否為 DANGEROUS。
     * opToPermission 為長期存在的 @hide 靜態方法 (Android 9-16 穩定)。
     * 任何反射或查詢失敗一律回 false (不略過), 確保 fail-open 不弄丟還原。
     */
    @SuppressLint("ServiceCast")
    private static void appOpsScopeDetail(String[] args) {
        try {
            Context ctx = HiddenApiHelper.getContext();
            PackageManagerHidden packageManager = Refine.unsafeCast(PackageManagerUtil.getPackageManager(ctx).packageManager());
            AppOpsManagerHidden appOpsManager = (AppOpsManagerHidden) ctx.getSystemService(Context.APP_OPS_SERVICE);
            int userId = Integer.parseInt(args[1]);
            int packages = 0;
            int ops = 0;
            for (List<String> tokens : parseBracketGroups(args, 2)) {
                if (tokens.size() < 2) {
                    throw new IllegalArgumentException("invalid appOpsScopeDetail group; expected [PACKAGE OP OP ...]");
                }
                String packageName = tokens.get(0);
                packages++;
                try {
                    PackageInfo packageInfo = getPackageInfoAsUserCached(packageManager, packageName, 0, userId);
                    int uid = packageInfo.applicationInfo.uid;
                    for (int i = 1; i < tokens.size(); i++) {
                        int op = Integer.parseInt(tokens.get(i));
                        int packageMode = AppOpsCompat.getPackageModeRaw(appOpsManager, op, uid, packageName, getOpMode(appOpsManager, op, uid, packageName));
                        int uidMode = AppOpsCompat.getUidModeRaw(appOpsManager, op, uid, HiddenApiUtil::getPublicName);
                        int effectiveMode = getOpMode(appOpsManager, op, uid, packageName);
                        String note = classifyScopeNote(op, packageMode, uidMode, effectiveMode);
                        DaemonOutput.current().println("APPOPS_SCOPE package=" + sanitizeDiagValue(packageName)
                                + " op=" + op
                                + " name=" + sanitizeDiagValue(getPublicName(op))
                                + " package_mode=" + packageMode
                                + " uid_mode=" + uidMode
                                + " effective_mode=" + effectiveMode
                                + " note=" + note);
                        ops++;
                    }
                } catch (Exception e) {
                    DaemonOutput.current().println("APPOPS_SCOPE_PACKAGE_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " reason=" + failureReason(e));
                }
            }
            DaemonOutput.current().println("APPOPS_SCOPE_DETAIL_OK packages=" + packages + " ops=" + ops);
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static String classifyScopeNote(int op, int packageMode, int uidMode, int effectiveMode) {
        if (uidMode == -999) return "UID_MODE_UNAVAILABLE";
        if (packageMode == uidMode) return "OK";
        if (uidMode == AppOpsManagerHidden.MODE_FOREGROUND || effectiveMode == AppOpsManagerHidden.MODE_FOREGROUND) return "FOREGROUND_OK";
        if (packageMode == AppOpsManagerHidden.MODE_ALLOWED && uidMode == AppOpsManagerHidden.MODE_IGNORED) return "ASK_EVERY_TIME_OK";
        return "SCOPE_MISMATCH_WARN";
    }


    private static void forceStopPackage(String[] args) {
        try {
            int userId = Integer.parseInt(args[1]);
            List<String> packages = collectPackageNames(args, 2);
            for (String packageName : packages) {
                if (packageName == null || packageName.isEmpty()) {
                    continue;
                }
                if (ActivityCompat.forceStopPackageNoThrow(packageName, userId)) {
                    DaemonOutput.current().println("FORCE_STOP_OK package=" + sanitizeDiagValue(packageName) + " user=" + userId);
                    human(packageName, "備份前停止完成");
                } else {
                    DaemonOutput.current().println("FORCE_STOP_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " user=" + userId);
                    human(packageName, "備份前停止失敗，已略過");
                }
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }


    private static DaemonRunResult forceStopPackageBatchDaemonCommand(String[] args) {
        StringBuilder out = new StringBuilder();
        try {
            int userId = Integer.parseInt(args[1]);
            List<String> packages;
            if (args.length > 2 && "--stdin".equals(args[2])) {
                packages = new ArrayList<>();
                for (int i = 3; i < args.length; i++) {
                    String pkg = args[i] == null ? "" : args[i].trim();
                    if (!pkg.isEmpty() && !pkg.startsWith("#")) {
                        packages.add(pkg);
                    }
                }
            } else {
                packages = collectPackageNames(args, 2);
            }
            int failed = 0;
            for (String packageName : packages) {
                if (AudioPlaybackGuard.blocks(userId, packageName)) {
                    out.append("FORCE_STOP_FAILED_SKIP reason=audio_playback_guard package=").append(sanitizeDiagValue(packageName)).append('\n');
                    failed++;
                    continue;
                }
                if (ActivityCompat.forceStopPackageNoThrow(packageName, userId)) {
                    out.append("FORCE_STOP_OK package=").append(sanitizeDiagValue(packageName)).append(" user=").append(userId).append('\n');
                } else {
                    out.append("FORCE_STOP_FAILED_SKIP package=").append(sanitizeDiagValue(packageName)).append(" user=").append(userId).append('\n');
                    failed++;
                }
            }
            if (packages.isEmpty()) {
                out.append("FORCE_STOP_EMPTY user=").append(userId).append('\n');
                return new DaemonRunResult(2, new OperationResult("force-stop", false).counts(0, 0, 0, 0, 0).appendTo(out));
            }
            return new DaemonRunResult(failed == 0 ? 0 : 1, new OperationResult("force-stop", failed == 0)
                    .counts(packages.size(), packages.size() - failed, 0, failed, 0).identity(userId, packages.size() == 1 ? packages.get(0) : "-").appendTo(out));
        } catch (Throwable e) {
            out.append("FORCE_STOP_DAEMON_FAILED exception=").append(e.getClass().getName())
                    .append(" message=").append(sanitizeDiagValue(e.getMessage())).append('\n');
            return new DaemonRunResult(1, new OperationResult("force-stop", false).appendTo(out));
        }
    }

    private static int forceStopPackageBatchCommand(String[] args) {
        try {
            int userId = Integer.parseInt(args[1]);
            List<String> packages;
            if (args.length > 2 && "--stdin".equals(args[2])) {
                packages = new ArrayList<>();
                byte[] data = readAllStdinBytes();
                String text = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                for (String line : text.split("\\r?\\n")) {
                    String pkg = line.trim();
                    if (!pkg.isEmpty() && !pkg.startsWith("#")) {
                        packages.add(pkg);
                    }
                }
            } else {
                packages = collectPackageNames(args, 2);
            }
            int failed = 0;
            for (String packageName : packages) {
                if (AudioPlaybackGuard.blocks(userId, packageName)) {
                    DaemonOutput.current().println("FORCE_STOP_FAILED_SKIP reason=audio_playback_guard package=" + sanitizeDiagValue(packageName));
                    failed++;
                    continue;
                }
                if (ActivityCompat.forceStopPackageNoThrow(packageName, userId)) {
                    DaemonOutput.current().println("FORCE_STOP_OK package=" + sanitizeDiagValue(packageName) + " user=" + userId);
                } else {
                    DaemonOutput.current().println("FORCE_STOP_FAILED_SKIP package=" + sanitizeDiagValue(packageName) + " user=" + userId);
                    failed++;
                }
            }
            boolean ok = !packages.isEmpty() && failed == 0;
            DaemonOutput.current().print(new OperationResult("force-stop", ok)
                    .counts(packages.size(), packages.size() - failed, 0, failed, 0)
                    .identity(userId, packages.size() == 1 ? packages.get(0) : "-").line());
            return ok ? 0 : 1;
        } catch (Exception e) {
            e.printStackTrace(System.err);
            DaemonOutput.current().print(new OperationResult("force-stop", false).line());
            return 1;
        }
    }

    private static void forceStopPackageBatch(String[] args) {
        System.exit(forceStopPackageBatchCommand(args));
    }

    public static void setDisplayPowerMode(String[] args) {
        DaemonRunResult result = setDisplayPowerModeCommand(args, false);
        DaemonOutput.current().print(result.stdout);
        System.exit(result.rc);
    }

    private static DaemonRunResult setDisplayPowerModeDaemonCommand(String[] args) {
        return setDisplayPowerModeCommand(args, true);
    }

    private static DaemonRunResult setDisplayPowerModeCommand(String[] args, boolean viaRootDaemon) {
        try {
            int mode = parseIntArg(args, 1, -1);
            if (mode != 0 && mode != 2) {
                return new DaemonRunResult(2,
                        "DISPLAY_POWER_MODE ok=false reason=bad_mode mode=" + mode
                                + " viaRootDaemon=" + viaRootDaemon + "\n");
            }
            // klimt can acknowledge a compositor ON request while the panel stays dark.
            if (mode == 2 && "klimt".equals(Build.DEVICE) && Build.VERSION.SDK_INT >= 35) {
                try {
                    Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
                    Object manager = global.getMethod("getInstance").invoke(null);
                    java.lang.reflect.Method power = global.getMethod("requestDisplayPower", int.class, boolean.class);
                    boolean on = Boolean.TRUE.equals(power.invoke(manager, 0, true));
                    boolean resync = !on;
                    if (resync) {
                        // After compositor blanking the framework may still consider the panel ON.
                        // Reapply both transitions through the same service to restore visible output.
                        try {
                            power.invoke(manager, 0, false);
                        } finally {
                            on = Boolean.TRUE.equals(power.invoke(manager, 0, true));
                        }
                    }
                    return new DaemonRunResult(on ? 0 : 1, "DISPLAY_POWER_MODE ok=" + on
                        + " mode=2 via=DisplayManagerGlobal resync=" + resync + "\n");
                } catch (NoSuchMethodException | ClassNotFoundException unavailable) {
                    // A different system build may only implement the compositor API.
                }
            }
            long[] physicalDisplayIds;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                physicalDisplayIds = DisplayControlHidden.getPhysicalDisplayIds();
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                physicalDisplayIds = SurfaceControlHidden.getPhysicalDisplayIds();
            } else {
                physicalDisplayIds = new long[]{0L};
            }
            int changed = 0;
            for (long id : physicalDisplayIds) {
                IBinder token;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    token = DisplayControlHidden.getPhysicalDisplayToken(id);
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    token = SurfaceControlHidden.getPhysicalDisplayToken(id);
                } else {
                    token = SurfaceControlHidden.getBuiltInDisplay((int) id);
                }
                if (token == null) continue;
                SurfaceControlHidden.setDisplayPowerMode(token, mode);
                changed++;
            }
            return new DaemonRunResult(changed > 0 ? 0 : 1,
                    "DISPLAY_POWER_MODE ok=" + (changed > 0)
                            + " mode=" + mode + " displays=" + changed
                            + " viaRootDaemon=" + viaRootDaemon + "\n");
        } catch (Throwable e) {
            return new DaemonRunResult(1,
                    "DISPLAY_POWER_MODE ok=false reason=" + e.getClass().getSimpleName()
                            + " message=" + sanitizeDiagValue(e.getMessage())
                            + " viaRootDaemon=" + viaRootDaemon + "\n");
        }
    }

    private static String removeSpaces(String string) {
        return safePathLabel(string, "app");
    }

    private static String safePathLabel(String string, String fallback) {
        String value = string == null ? "" : string.replaceAll("\\s+", "").replace('/', '_').replace('\\', '_').replace("..", "__");
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            value = fallback == null ? "" : fallback.replaceAll("[^A-Za-z0-9._-]", "_").replace("..", "__");
        }
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) value = "app";
        return value;
    }

    private static List<String> collectPackageNames(String[] args, int start) {
        return flattenArgs(args, start);
    }

    private static int getOpMode(AppOpsManagerHidden appOpsManager, int op, int uid, String packageName) {
        if (op == AppOpsManagerHidden.OP_NONE) {
            return AppOpsManagerHidden.MODE_DEFAULT;
        }
        try {
            return appOpsManager.unsafeCheckOpRawNoThrow(op, uid, packageName);
        } catch (Throwable ignored) {
        }
        try {
            return appOpsManager.checkOpNoThrow(op, uid, packageName);
        } catch (Throwable ignored) {
        }
        return AppOpsManagerHidden.MODE_DEFAULT;
    }

    private static Object getDeviceIdleService() throws Exception {
        return HiddenApiServices.deviceIdle();
    }

    private static Set<String> getDeviceIdleWhitelist() {
        Set<String> result = new HashSet<>();
        try {
            Object service = getDeviceIdleService();
            // Compatibility / fallback handling.
            Object names = callRequired(service,
                    new CallSpec("getFullPowerWhitelist"),
                    new CallSpec("getFullPowerWhitelistExceptIdle")
            );
            if (names instanceof String[]) {
                for (String name : (String[]) names) {
                    if (name != null && !name.isEmpty()) result.add(name);
                }
                return result;
            }
        } catch (Throwable ignored) {
            // Compatibility / fallback handling.
        }
        return getDeviceIdleWhitelistViaShell();
    }

    // Compatibility / fallback handling.
    private static Set<String> getDeviceIdleWhitelistViaShell() {
        Set<String> result = new HashSet<>();
        String output = execShellCapture("dumpsys deviceidle whitelist");
        for (String line : output.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("Added:") || line.startsWith("Removed:")) {
                int colon = line.indexOf(':');
                if (colon >= 0 && colon + 1 < line.length()) {
                    String pkg = line.substring(colon + 1).trim();
                    if (pkg.contains(".")) result.add(pkg);
                }
                continue;
            }
            if (line.contains(",")) {
                String[] commaParts = line.split(",");
                for (String part : commaParts) {
                    String pkg = part.trim();
                    if (pkg.contains(".") && !pkg.matches("^[0-9]+$")) {
                        result.add(pkg);
                    }
                }
                continue;
            }
            String[] parts = line.split("\\s+");
            for (String part : parts) {
                String pkg = part.trim();
                if (pkg.contains(".")) result.add(pkg);
            }
        }
        return result;
    }

    private static String execShellCapture(String command) {
        try {
            BoundedShell.Result result = BoundedShell.run(command, 5000);
            return result.code == 0 ? result.output : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception e) { return ""; }
    }

    private static Class<?> classForNameCached(String name) throws ClassNotFoundException {
        return HiddenApiReflection.classForNameCached(name);
    }

    private static Object callRequired(Object target, CallSpec... specs) throws Exception {
        Throwable last = null;
        for (CallSpec spec : specs) {
            try {
                return invokeFlexible(target, spec.methodName, spec.args);
            } catch (Throwable e) {
                last = e;
            }
        }
        if (last != null) {
            debugThrowable("callRequired signatures failed (" + describeSpecs(specs) + ")", last);
        }
        throw new IllegalStateException(last != null ? last.getMessage() : "no matching method");
    }

    private static Object invokeNoArg(Object target, String methodName) {
        try {
            return invokeFlexible(target, methodName);
        } catch (Throwable e) {
            debugThrowable("invokeNoArg " + methodName, e);
            return null;
        }
    }

    private static Object invokeFlexible(Object target, String methodName, Object... args) throws Exception {
        return HiddenApiReflection.invokeFlexible(target, methodName, args);
    }

    private static String safeString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static final class CallSpec {
        final String methodName;
        final Object[] args;

        CallSpec(String methodName, Object... args) {
            this.methodName = methodName;
            this.args = args;
        }
    }

    private static List<String> flattenArgs(String[] args, int start) {
        List<String> tokens = new ArrayList<>();
        for (int i = start; i < args.length; i++) {
            for (String token : args[i].trim().split("\\s+")) {
                if (!token.isEmpty()) {
                    tokens.add(token);
                }
            }
        }
        return tokens;
    }

    private static List<List<String>> parseBracketGroups(String[] args, int start) {
        List<List<String>> groups = new ArrayList<>();
        List<String> current = null;
        for (int i = start; i < args.length; i++) {
            for (String rawToken : args[i].trim().split("\\s+")) {
                if (rawToken.isEmpty()) {
                    continue;
                }
                boolean startsGroup = rawToken.startsWith("[");
                boolean endsGroup = rawToken.endsWith("]");
                if (startsGroup) {
                    if (current != null) {
                        throw new IllegalArgumentException("nested groups are not supported: " + rawToken);
                    }
                    current = new ArrayList<>();
                    rawToken = rawToken.substring(1);
                }
                if (current == null) {
                    throw new IllegalArgumentException("missing group start marker [: " + rawToken);
                }
                if (endsGroup) {
                    rawToken = rawToken.substring(0, rawToken.length() - 1);
                }
                if (!rawToken.isEmpty()) {
                    current.add(rawToken);
                }
                if (endsGroup) {
                    if (current.isEmpty()) {
                        throw new IllegalArgumentException("empty group");
                    }
                    groups.add(current);
                    current = null;
                }
            }
        }
        if (current != null) {
            throw new IllegalArgumentException("missing group end marker ]");
        }
        return groups;
    }
}
