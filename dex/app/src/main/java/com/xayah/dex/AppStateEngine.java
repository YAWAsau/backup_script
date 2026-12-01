package com.xayah.dex;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.AppOpsManagerHidden;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ActivityInfoHidden;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerHidden;
import android.content.pm.PermissionInfo;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.UserHandle;
import android.os.UserHandleHidden;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;
import com.xayah.dex.compat.AppOpsCompat;
import com.xayah.dex.compat.HiddenApiReflection;
import com.xayah.dex.compat.HiddenApiServices;
import com.xayah.dex.compat.PermissionCompat;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.rikka.tools.refine.Refine;

/**
 * Structured App state engine shared by the one-shot CLI and the persistent AF_UNIX daemon.
 *
 * Output is UTF-8 NDJSON. Every package record carries an explicit result object, so callers
 * never need to infer success/failure from translated text. The final record is always a
 * summary record. Snapshot, restore and verify share this single canonical schema; the former
 * HiddenApiUtil token-section AppState protocol has been removed.
 */
public final class AppStateEngine {
    public static final int SCHEMA_VERSION = 2;
    public static final int DAEMON_PROTOCOL_VERSION = 1;
    public static final String ENGINE_VERSION = DexBuildInfo.VERSION;

    static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    static final Gson PRETTY_GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().setPrettyPrinting().create();

    public enum ResultCode {
        OK(0, false),
        PARTIAL(10, true),
        BAD_REQUEST(20, false),
        PACKAGE_NOT_FOUND(30, false),
        UNSUPPORTED(40, false),
        PERMISSION_DENIED(50, false),
        VERIFY_MISMATCH(60, false),
        VERIFY_VENDOR_CONSTRAINED(61, false),
        INTERNAL_ERROR(70, true);

        public final int code;
        public final boolean retryable;

        ResultCode(int code, boolean retryable) {
            this.code = code;
            this.retryable = retryable;
        }
    }

    public static final class EngineResponse {
        public final ResultCode resultCode;
        public final String body;

        public EngineResponse(ResultCode resultCode, String body) {
            this.resultCode = resultCode;
            this.body = body == null ? "" : body;
        }

        public int processExitCode() {
            if (resultCode == ResultCode.OK || resultCode == ResultCode.PARTIAL || resultCode == ResultCode.VERIFY_MISMATCH || resultCode == ResultCode.VERIFY_VENDOR_CONSTRAINED) {
                return 0;
            }
            return resultCode == ResultCode.BAD_REQUEST ? 2 : 1;
        }
    }

    private static final class SpecialAccessDescriptor {
        final String key;
        final String publicName;
        final String manifestPermission;
        final boolean requirePictureInPictureActivity;

        SpecialAccessDescriptor(String key, String publicName, String manifestPermission,
                                boolean requirePictureInPictureActivity) {
            this.key = key;
            this.publicName = publicName;
            this.manifestPermission = manifestPermission;
            this.requirePictureInPictureActivity = requirePictureInPictureActivity;
        }
    }

    private static final List<SpecialAccessDescriptor> SPECIAL_ACCESS = Collections.unmodifiableList(Arrays.asList(
            new SpecialAccessDescriptor("SYSTEM_ALERT_WINDOW", "android:system_alert_window", "android.permission.SYSTEM_ALERT_WINDOW", false),
            new SpecialAccessDescriptor("PICTURE_IN_PICTURE", "android:picture_in_picture", null, true),
            new SpecialAccessDescriptor("MANAGE_EXTERNAL_STORAGE", "android:manage_external_storage", "android.permission.MANAGE_EXTERNAL_STORAGE", false),
            new SpecialAccessDescriptor("WRITE_SETTINGS", "android:write_settings", "android.permission.WRITE_SETTINGS", false),
            new SpecialAccessDescriptor("REQUEST_INSTALL_PACKAGES", "android:request_install_packages", "android.permission.REQUEST_INSTALL_PACKAGES", false),
            new SpecialAccessDescriptor("GET_USAGE_STATS", "android:get_usage_stats", "android.permission.PACKAGE_USAGE_STATS", false),
            new SpecialAccessDescriptor("USE_FULL_SCREEN_INTENT", "android:use_full_screen_intent", "android.permission.USE_FULL_SCREEN_INTENT", false),
            new SpecialAccessDescriptor("SCHEDULE_EXACT_ALARM", "android:schedule_exact_alarm", "android.permission.SCHEDULE_EXACT_ALARM", false),
            new SpecialAccessDescriptor("ACCESS_NOTIFICATION_POLICY", "android:access_notification_policy", "android.permission.ACCESS_NOTIFICATION_POLICY", false)
    ));

    private static final Map<String, SpecialAccessDescriptor> SPECIAL_ACCESS_BY_KEY = buildSpecialAccessMap();
    private static final Map<String, Integer> OP_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, int[]> PERMISSION_PROTECTION_CACHE = new ConcurrentHashMap<>();
    private static final Object RUNTIME_LOCK = new Object();
    private static volatile RuntimeServices RUNTIME_SERVICES;

    private static final class RuntimeServices {
        final Context context;
        final PackageManager packageManager;
        final PackageManagerHidden packageManagerHidden;
        final AppOpsManagerHidden appOpsManager;

        RuntimeServices(Context context, PackageManager packageManager,
                        PackageManagerHidden packageManagerHidden,
                        AppOpsManagerHidden appOpsManager) {
            this.context = context;
            this.packageManager = packageManager;
            this.packageManagerHidden = packageManagerHidden;
            this.appOpsManager = appOpsManager;
        }
    }

    private static final class ForegroundProcess {
        final String packageName;
        final String processName;
        final int pid;
        final int uid;
        final int userId;
        final int importance;
        final int processState;
        final int importanceReasonCode;
        final String source;

        ForegroundProcess(String packageName, String processName, int pid, int uid, int userId,
                          int importance, int processState, int importanceReasonCode, String source) {
            this.packageName = packageName == null ? "" : packageName;
            this.processName = processName == null ? "" : processName;
            this.pid = pid;
            this.uid = uid;
            this.userId = userId;
            this.importance = importance;
            this.processState = processState;
            this.importanceReasonCode = importanceReasonCode;
            this.source = source == null ? "unknown" : source;
        }
    }

    private static final class RunningProcessSnapshot {
        final List<ForegroundProcess> processes;
        final String source;
        final boolean dumpsysFallbackUsed;
        final String note;

        RunningProcessSnapshot(List<ForegroundProcess> processes, String source, boolean dumpsysFallbackUsed, String note) {
            this.processes = processes == null ? Collections.<ForegroundProcess>emptyList() : processes;
            this.source = source == null || source.isEmpty() ? "none" : source;
            this.dumpsysFallbackUsed = dumpsysFallbackUsed;
            this.note = note == null ? "" : note;
        }
    }

    private static final class TopApp {
        final String packageName;
        final String activityName;
        final int userId;
        final String source;
        final String raw;

        TopApp(String packageName, String activityName, int userId, String source, String raw) {
            this.packageName = packageName == null ? "" : packageName;
            this.activityName = activityName == null ? "" : activityName;
            this.userId = userId;
            this.source = source == null ? "unknown" : source;
            this.raw = raw == null ? "" : raw;
        }
    }

    private AppStateEngine() {
    }

    /** Initializes Context and Binder-backed services once before daemon READY. */
    @SuppressLint("ServiceCast")
    public static void initializeRuntime() throws Exception {
        runtimeServices();
    }

    @SuppressLint("ServiceCast")
    private static RuntimeServices runtimeServices() throws Exception {
        RuntimeServices cached = RUNTIME_SERVICES;
        if (cached != null) return cached;
        synchronized (RUNTIME_LOCK) {
            cached = RUNTIME_SERVICES;
            if (cached != null) return cached;
            Context context = HiddenApiHelper.initializeContext();
            PackageManager packageManager = PackageManagerUtil.getPackageManager(context).packageManager();
            PackageManagerHidden packageManagerHidden = Refine.unsafeCast(packageManager);
            AppOpsManagerHidden appOpsManager =
                    (AppOpsManagerHidden) context.getSystemService(Context.APP_OPS_SERVICE);
            if (appOpsManager == null) {
                throw new IllegalStateException("APP_OPS_SERVICE unavailable");
            }
            cached = new RuntimeServices(context, packageManager, packageManagerHidden, appOpsManager);
            RUNTIME_SERVICES = cached;
            return cached;
        }
    }

    public static synchronized EngineResponse dispatch(String command, int userId, String extra, String body) {
        try {
            switch (normalizeCommand(command)) {
                case "ping":
                    return new EngineResponse(ResultCode.OK, "PONG\n");
                case "capabilities":
                    return capabilities("pretty".equalsIgnoreCase(extra));
                case "localize":
                case "localizebatch":
                    return new EngineResponse(ResultCode.OK, AppStateLocalization.localizeRequest(body));
                case "snapshot":
                    return snapshot(userId, parsePackageLines(body));
                case "snapshotfiles":
                    return snapshotToFiles(userId, parsePackageLines(body), extra);
                case "snapshotpublish": {
                    int separator=extra.lastIndexOf('|');
                    if(separator<0)throw new IllegalArgumentException("expected package count missing");
                    return snapshotToFiles(userId,parsePackageLines(body),extra.substring(0,separator),true,Integer.parseInt(extra.substring(separator+1)));
                }
                case "foregroundstate":
                    return foregroundState(userId, parsePackageLines(body));
                case "foregroundrunning":
                    return foregroundRunning(userId);
                case "foregroundlist":
                    return foregroundList(userId);
                case "foregroundtop":
                    return foregroundTop(userId);
                case "defaulthome":
                    return defaultHome(userId);
                case "defaultime":
                    return defaultIme(userId);
                case "settingsget":
                    return settingsExec(userId, false, body);
                case "settingsput":
                    return settingsExec(userId, true, body);
                case "frameworkfacts":
                    return frameworkFacts(userId, parsePackageLines(body));
                case "devicefacts":
                    return new EngineResponse(ResultCode.OK, DeviceFactsUtil.json());
                case "runresults":
                    return new EngineResponse(ResultCode.OK, RunResultFiles.reduce(body, extra));
                case "restore":
                    return processCanonicalBatch("restoreAppStateBatch", userId, body, false, extra);
                case "verify":
                    return processCanonicalBatch("verifyAppStateBatch", userId, body, true, extra);
                default:
                    return errorResponse(ResultCode.BAD_REQUEST, "dispatch", null,
                            "unknown command: " + safe(command));
            }
        } catch (IllegalArgumentException e) {
            return errorResponse(ResultCode.BAD_REQUEST, normalizeCommand(command), null, failureMessage(e));
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, normalizeCommand(command), null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, normalizeCommand(command), null, failureMessage(e));
        }
    }

    public static EngineResponse capabilities(boolean pretty) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("daemonProtocolVersion", DAEMON_PROTOCOL_VERSION);
        root.addProperty("engineVersion", ENGINE_VERSION);
        root.addProperty("buildVersion", DexBuildInfo.PATCH_BUILD);
        root.addProperty("dexVersion", HiddenApiUtil.VERSION);
        root.addProperty("mainClass", "com.xayah.dex.AppStateUtil");

        JsonArray resultCodes = new JsonArray();
        for (ResultCode code : ResultCode.values()) {
            JsonObject item = new JsonObject();
            item.addProperty("name", code.name());
            item.addProperty("code", code.code);
            item.addProperty("retryable", code.retryable);
            resultCodes.add(item);
        }
        root.add("resultCodes", resultCodes);

        JsonArray capabilities = new JsonArray();
        // Generated by ci/generate_capabilities.py; edit ci/capabilities.json.
        addCapability(capabilities, "dex.capabilities.v1", true, true, "json");
        addCapability(capabilities, "dex.machine_stdout.v1", true, true, "stdout=data-only;stderr=diagnostic");
        addCapability(capabilities, "dex.label_path_segment_safe.v1", true, true, "Dex app labels emitted to tools are path-segment sanitized for local/remote backup roots");
        addCapability(capabilities, "dex.webdav.relpath_traversal_guard.v1", true, true, "WebDavUtil buildRelUrl rejects dot-dot traversal in relative paths");
        addCapability(capabilities, "dex.cchelper.glossary.v1", true, false, "CCHelper applies the SpeedBackup glossary after OpenCC s2twp/tw2sp profiles");
        addCapability(capabilities, "dex.cchelper.table_refresh.v1", true, false, "CCHelper table refresh with zh-TW polish and selftest");
        addCapability(capabilities, "dex.cchelper.zh_tw_polish.v1", true, false, "CCHelper can polish already-Traditional SpeedBackup wording without script self-rewrite");
        addCapability(capabilities, "dex.cchelper.repeat_merge_fix.v1", true, false, "CCHelper maps 重复/合并 to 重複/合併 in zh-TW and back to 简中 correctly");
        addCapability(capabilities, "dex.cchelper.tw_vocabulary.v1", true, false, "Taiwan product vocabulary with stable repeated conversion");
        addCapability(capabilities, "appstate.snapshot.batch.v2", true, true, "canonical-ndjson");
        addCapability(capabilities, "appstate.snapshot.batch.parallel.v1", true, true, "bounded-fixed-pool-1-2-4;input-order-stable;max4");
        addCapability(capabilities, "appstate.run_results.v1", true, true, "run-local retry-aware package summaries");
        addCapability(capabilities, "appstate.result_files.v1", true, true, "typed results and bounded streaming");
        addCapability(capabilities, "dex.control_results.v1", true, true, "typed control completion");
        addCapability(capabilities, "appstate.ssaid.typed_result.v1", true, true, "typed results and bounded streaming");
        addCapability(capabilities, "webdav.stream_result.v1", true, true, "typed results and bounded streaming");
        addCapability(capabilities, "webdav.chunk_write_coalesced.v1", true, true, "typed results and bounded streaming");
        addCapability(capabilities, "dex.result_contract.v1", true, true, "typed results and bounded streaming");
        addCapability(capabilities, "appstate.snapshot.direct_files.v1", true, true, "snapshotAppStateBatchFiles writes run-scoped staging NDJSON/state/error files and returns compact TSV summary; shell publishes canonical maps; legacy relay/reducer remains fallback");
        addCapability(capabilities, "appstate.snapshot.direct_files.single_pass.v1", true, true, "direct-file snapshot consumes shared canonical batch records and serialized rows once; no response-body split or JsonParser reparse");
        addCapability(capabilities, "appstate.snapshot.direct_files.telemetry_v2.v1", true, true, "shared snapshot core/serialize plus direct snapshot/state/error write/publish/total timing fields");
        addCapability(capabilities, "appstate.snapshot.compact_persist.v1", true, true, "drop-non-restorable-display-fields");
        addCapability(capabilities, "appstate.foreground_state.batch.v1", true, false, "canonical-ndjson;simple-label+packageName+active");
        addCapability(capabilities, "appstate.foreground_state.simple_batch.v1", true, false, "app-items-only-label+packageName+active-boolean;no-uid-no-process-no-importance");
        addCapability(capabilities, "appstate.foreground_state.robust.v1", true, false, "hidden-iam-first+public-api-second+dumpsys-fallback;android9-17-target");
        addCapability(capabilities, "appstate.foreground_running.v1", true, false, "list-running-packages+importance+source");
        addCapability(capabilities, "appstate.foreground_list.json.v1", true, false, "single-json;top+foreground+foreground_service+active+background+cached;packageName+label");
        addCapability(capabilities, "appstate.foreground_list.simple_json.v1", true, false, "app-items-only-label+packageName;no-uid-no-process-no-importance");
        addCapability(capabilities, "appstate.foreground_top.v1", true, false, "focused-top-package+dumpsys-activity-window-fallback");
        addCapability(capabilities, "appstate.default_home.v1", true, false, "PackageManager HOME intent resolution; detects ResolverActivity as partial");
        addCapability(capabilities, "appstate.default_ime.v1", true, true, "Default input method resolver exported for tools cgroup-first backup/restore policy");
        addCapability(capabilities, "appstate.default_ime.exec_settings.v1", true, false, "Default IME is resolved by executing settings --user USER_ID get secure default_input_method, then PackageManager enriches label/install state");
        addCapability(capabilities, "dex.settings.exec_shim.v1", true, true, "settingsGet/settingsPut wrap /system/bin/settings --user USER_ID get|put namespace key [value] with NDJSON output; no ContentResolver caller-identity guess");
        addCapability(capabilities, "dex.pm.facts.single.v1", true, false, "packageFacts emits one-package PackageManager facts TSV; optional diagnostic/single-pkg fallback, not daemon-ready required");
        addCapability(capabilities, "dex.pm.installed_users_facts.v1", true, false, "packageInstalledUsers emits compact per-user install visibility facts; optional diagnostic, not daemon-ready required");
        addCapability(capabilities, "dex.pm.visible_after_install.v1", true, false, "packageVisibleAfterInstall emits bounded install visibility facts for restore post-install wait");
        addCapability(capabilities, "dex.storage_volume_facts.v1", true, false, "storageVolumeFacts emits File/StorageManager volume facts; tools collects it during framework facts prefetch");
        addCapability(capabilities, "dex.home_ime_launcher_facts.v1", true, false, "homeImeLauncherFacts emits default HOME/IME plus launcher candidates facts; tools collects it during framework facts prefetch");
        addCapability(capabilities, "dex.app_inventory.package_facts.batch.v1", true, true, "appInventoryPackageFactsBatch emits stable PackageManager/installer/source/split/data-dir TSV facts; tools consumes facts and still owns plans");
        addCapability(capabilities, "dex.pm.pre_restore_package_state.batch.v1", true, false, "preRestorePackageStateBatch emits installedForUser/installedAnyUser/enabled/hidden/suspended/installer facts; tools still owns restore and trim policy");
        addCapability(capabilities, "dex.pm.installer_context_facts.v1", true, false, "installerContextFacts emits installer package availability/uid/dataDir/source facts; tools still owns installer strategy");
        addCapability(capabilities, "dex.pm.restore_install_plan.v1", true, false, "restoreInstallPlan emits session-only PackageManager install route facts for single/split APK restore; tools consumes as contract field");
        addCapability(capabilities, "dex.pm.restore_install_plan_batch.v1", true, false, "restoreInstallPlanBatch emits batched session-only PackageManager install route facts for restore planning");
        addCapability(capabilities, "dex.pm.restore_install_plan_shell_pm.v1", true, false, "restore APK installation uses shell pm session execution; Dex remains responsible for installer/plan facts only");
        addCapability(capabilities, "webdav.profile_contract.dex.v1", true, false, "backendprofilerel emits machine-readable put/list/publish/verify/cleanup/security contract fields; tools consumes policy fields instead of re-deriving server quirks");
        addCapability(capabilities, "webdav.profile_contract_full.dex.v1", true, false, "WebDAV backend profile carries server identity, support tier, strategy, cleanup and security advisory as a complete machine-readable contract");
        addCapability(capabilities, "webdav.profile_contract_authoritative.dex.v1", true, false, "WebDAV strategy display and policy fields are consumed as a Dex-owned contract instead of shell-side server-name heuristics");
        addCapability(capabilities, "dex.appstate.android16_17_policy_contract.v1", true, false, "AppState Android 16/17 permission/AppOps/special-access behavior is declared through Dex capability policy and batch facts rather than ad-hoc shell dumpsys parsing");
        addCapability(capabilities, "dex.pm.post_install_facts_batch.v1", true, true, "appInventoryPostInstallFactsBatch refreshes PackageManager facts after APK install; tools still owns restore decisions");
        addCapability(capabilities, "dex.default_role_facts.batch.v1", true, false, "defaultRoleFacts emits HOME/DIALER/SMS/BROWSER/ASSISTANT role holders; tools still owns policy");
        addCapability(capabilities, "dex.storage_media_facts.v1", true, false, "storageMediaFacts emits user data/media/emulated path facts; tools still owns restore decisions");
        addCapability(capabilities, "dex.framework_facts.batch.v1", true, false, "frameworkFacts emits compact per-package PM/AppState/AppOps restriction facts for diagnostics; tools still owns plans");
        addCapability(capabilities, "dex.device_facts.v1", true, false, "deviceFacts emits raw Build/SystemProperties facts and ROM hints; tools still owns decisions");
        addCapability(capabilities, "dex.device_model_name_map.v1", true, false, "Device_List is Dex-builtin only; external tools/Device_List override is intentionally removed");
        addCapability(capabilities, "dex.build_info.unified_version.v1", true, true, "DexBuildInfo is the single source of truth for public classes.dex version output");
        addCapability(capabilities, "dex.daemon.read_exactly.body_limit.v1", true, true, "daemon framed readExactly rejects negative and oversized bodies above 64 MiB before allocation");
        addCapability(capabilities, "dex.daemon.token_seed_shared.v1", true, true, "shared DaemonBootstrap tokenSeed is used by wake-block, cgroup-freeze, process-observer and uid-net-block token spaces");
        addCapability(capabilities, "dex.notification.peer_credentials_uid.v1", true, true, "notification daemon resolves AF_UNIX peer uid with LocalSocket.getPeerCredentials without Binder-derived fallback in raw socket context");
        addCapability(capabilities, "dex.notification.peer_uid_fail_closed.v1", true, true, "notification daemon rejects a client when LocalSocket peer uid is unavailable instead of using Binder fallback in raw socket context");
        addCapability(capabilities, "dex.ssaid.state_cache_shutdown.v1", true, true, "daemon shutdown closes cached SSAID SettingsState HandlerThreads and clears STATE_CACHE");
        addCapability(capabilities, "dex.ssaid.state_cache_shutdown_bounded.v1", true, true, "SSAID SettingsState HandlerThreads are quitSafely, bounded-joined, force-quit if needed, and then removed from STATE_CACHE");
        addCapability(capabilities, "dex.daemon_supervisor.pid_starttime.v1", true, true, "daemon supervisor validates supervised daemon identity by pid plus /proc starttime to avoid pid reuse false-alive");
        addCapability(capabilities, "dex.daemon_supervisor.pid_starttime_cmdline.v1", true, true, "daemon supervisor also verifies /proc cmdline class/mode/socket before treating a pidfile process as the supervised daemon");
        addCapability(capabilities, "dex.cchelper.table_hardening.v1", true, true, "CCHelper uses pinned generated tries, ordered profiles and codepoint-safe fallback; shared APK/Dex conversion");
        addCapability(capabilities, "dex.device_model_db.entry_count_runtime.v1", true, true, "DeviceModelDb.entryCount returns BY_KEY.size so model count reflects actual normalized map entries");
        addCapability(capabilities, "dex.device_model_db.entry_count_selfcheck.v1", true, true, "deviceFacts reports expected/runtime DeviceModelDb entry-count equality so generated table shrink/duplication is visible in dex_check");
        addCapability(capabilities, "dex.convergence.boundary_100_reviewed.v1", true, true, "records that APK live install stays shell pm/hybrid while Dex/Rust own stable facts, profiles, audits and manifest/planner producers");
        addCapability(capabilities, "appstate.default_home.role_fallback.v1", true, false, "RoleManager HOME holder fallback when resolveActivity returns android/empty");
        addCapability(capabilities, "appstate.default_home.get_home_activities.v1", true, false, "PackageManager getHomeActivities default ComponentName fallback before role/single-candidate fallback");
        addCapability(capabilities, "appstate.default_home.get_home_activities.reflect.v1", true, false, "Compile-safe reflection bridge for getHomeActivities on SDK stubs that hide the method");
        addCapability(capabilities, "appstate.foreground_state.dumpsys_fallback.v1", true, false, "activity-processes+oom+activities+window");
        addCapability(capabilities, "appstate.shared_payload.v1", true, true, "snapshot=restore=verify");
        addCapability(capabilities, "appstate.special_access.integrated.v1", true, true, "snapshot+restore+verify");
        addCapability(capabilities, "appstate.restore.batch.v3", true, true, "canonical-ndjson+structured-items");
        addCapability(capabilities, "appstate.verify.batch.v3", true, true, "canonical-ndjson+structured-mismatch");
        addCapability(capabilities, "appstate.restore.batch.v4", true, true, "runtime-permission-uid-op+explicit-package-op");
        addCapability(capabilities, "appstate.verify.batch.v4", true, true, "effective-runtime-op+stable-flags");
        addCapability(capabilities, "appstate.verify.vendor_classification.dex.v1", true, true, "VERIFY_VENDOR_CONSTRAINED emitted by Dex when all verify mismatches are vendor/platform-constrained AppOps or pruned legacy records");
        addCapability(capabilities, "appstate.restore.vendor_classification.dex.v1", true, true, "restoreAppStateBatch treats known platform/vendor-owned runtime and scoped AppOps as non-partial structured vendor-constrained successes");
        addCapability(capabilities, "appstate.restore.permission_appop_vendor_classification.dex.v1", true, true, "permissionAppOp restore classifies active IME INTERACT_ACROSS_PROFILES op=93 default-to-allowed policy drift as non-partial vendor constrained success");
        addCapability(capabilities, "appstate.android17_runtime_permission_appop_package_fallback.v1", true, true, "Android 17 runtime location AppOps retry package-scope mode when uid-scope restore leaves effective mode ignored");
        addCapability(capabilities, "appstate.special_access_package_fallback.v1", true, true, "Legacy usage-stats/all-files effective allow with unknown UID restores package mode and verifies readback; unresolved location/special-access differences remain mismatches");
        addCapability(capabilities, "dex.process_observer.bounded_recovery.v1", true, true, "Binder death and native EOF trigger bounded recovery; reconnected subscriptions reconcile live target state; stop cancels retries");
        addCapability(capabilities, "appstate.uid_raw_service_query.v1", true, true, "UID raw mode fallback via getUidOps with switch/default-op semantics");
        addCapability(capabilities, "dex.root_daemon.ready_before_appstate_init.v1", true, true, "Root daemon publishes READY before optional AppState cleanup/bootstrap to avoid Android Canary startup hangs");
        addCapability(capabilities, "dex.root_daemon.ready_before_hiddenapi_init.v1", true, true, "Root daemon publishes READY before hidden-api exemption/bootstrap on Android Canary; HiddenApi initializes lazily per request");
        addCapability(capabilities, "dex.root_daemon.ready_before_hardening.v1", true, true, "Root daemon publishes READY before best-effort daemon hardening on Android Canary; hardening runs after socket bind/READY");
        addCapability(capabilities, "dex.root_daemon.capability_signature.compilefix.v1", true, true, "compilefix: RootDaemon capability rows use the stable addCapability(JsonArray,String,boolean,boolean,String) signature");
        addCapability(capabilities, "dex.daemon_supervisor.r8_keep.v1", true, true, "keeps DaemonSupervisorUtil in release R8 output so app_process supervisor does not crash with ClassNotFoundException on Android Canary");
        addCapability(capabilities, "appstate.verify.android17_platform_permission_policy.dex.v1", true, true, "Android 17 platform-retained privileged/system permission drift is classified as vendor/platform constrained during verify");
        addCapability(capabilities, "appstate.verify.default_dialer_vendor_classification.dex.v1", true, true, "verify classifies default/system dialer platform-retained WRITE_SECURE_SETTINGS/INTERACT_ACROSS_USERS/full-screen-intent drift as vendor constrained");
        addCapability(capabilities, "appstate.appops_reset.integrated.v1", true, true, "package-scoped");
        addCapability(capabilities, "appstate.ssaid.integrated.v1", true, true, "snapshot+restore+verify+uid-key-settings_ssaid");
        addCapability(capabilities, "appstate.ssaid.hardening.v1", true, true, "restore-validates-16hex-lowercase;reports-uidKey-filePath-file-readback-source;file-metadata-audit");
        addCapability(capabilities, "appstate.ssaid.metadata_restore.v1", true, true, "preserve-or-self-heal-settings_ssaid-owner-mode-context-after-root-atomic-write");
        addCapability(capabilities, "appstate.appops.effective_scope_drift.v2", true, true, "otherAppOps raw package/uid drift tolerated when effective mode is restored; derived op2/op10/op41/op42 missing-row verify tolerated");
        addCapability(capabilities, "appstate.other_appops.unknown_skip.v1", true, true, "skip framework-rejected unknown/private otherAppOps such as op154/op155 instead of poisoning AppState restore/verify");
        addCapability(capabilities, "dex.app_inventory.package_status.single.v1", true, true, "single-package PackageManager status facade for restore-time installed/version/uid decisions");
        addCapability(capabilities, "dex.app_inventory.package_filter_batch.v1", true, true, "appInventorySnapshot supports packages:<csv> batch filtering from one cached inventory scan");
        addCapability(capabilities, "dex.app_inventory.display_label_facts.v1", true, true, "Separate raw display label/source from stable backup directory label; resource fallbacks");
        addCapability(capabilities, "dex.cgroup.lock_metrics.v1", true, true, "Measure current global monitor wait/hold time without changing lock ownership; status and cleanup summaries");
        addCapability(capabilities, "dex.app_inventory.getlist_onecall.v1", true, true, "appInventoryGetlist combines user/xposed inventory, targeted system packages and default HOME metadata in one daemon command");
        addCapability(capabilities, "dex.app_inventory.xposed_module_facts.v1", true, true, "AppInventory uses one canonical detector for legacy assets/xposed_init plus modern java/native entrypoints and exposes additive module-format facts");
        addCapability(capabilities, "dex.app_inventory.xposed_runtime_facts.v1", true, true, "appInventoryGetlist emits positive-evidence-only Xposed framework/manager facts; missing evidence remains unknown, never absent");
        addCapability(capabilities, "dex.process_observer.watch.v1", true, true, "IActivityManager.registerProcessObserver event-driven per-package process watch; no polling");
        addCapability(capabilities, "dex.process_observer.guard.v2", true, true, "observer action uses force-stop + verify + killUid/process-group escalation; success requires final alive=false");
        addCapability(capabilities, "dex.process_observer.pre_guard.v3", true, true, "observer start immediately runs pre-guard/top-check before waiting for callbacks");
        addCapability(capabilities, "dex.process_observer.task_stack.v1", true, true, "registerTaskStackListener event path catches top-activity/task-stack changes without polling");
        addCapability(capabilities, "dex.process_observer.taskstack_package_guard.v1", true, true, "TOP task-stack transition without event PID triggers immediate package-scope cgroup freeze for high-risk packages; freezer failure escalates to force-stop/kill");
        addCapability(capabilities, "dex.process_observer.live_respawn_guard.v1", true, true, "task-stack targetAlive-not-top triggers immediate package-scope guard instead of waiting for a later shell checkpoint");
        addCapability(capabilities, "dex.process_observer.cgroup_high_risk_only.v1", true, true, "ProcessObserver cgroup-freeze primary path is restricted to the hardcoded high-risk package set; ordinary packages use instant force-stop/kill guard");
        addCapability(capabilities, "dex.process_observer.high_risk_notop_cgroup_freeze.v1", true, true, "high-risk targetAlive-not-top task-stack events keep cgroup-freeze-first semantics instead of force-stopping QQ/WeChat-style packages");
        addCapability(capabilities, "dex.process_observer.cgroup_freeze_reuse.v1", true, true, "high-risk ProcessObserver reuses already-frozen package pid sets instead of opening duplicate cgroup freezer tokens");
        addCapability(capabilities, "dex.process_observer.cgroup_freeze_reuse_all_alive_pids.v1", true, true, "high-risk pid-scope cgroup freeze records the full alive pid-set so sibling callbacks reuse the same cgroup token");
        addCapability(capabilities, "dex.process_observer.cgroup_stale_token_prune.v1", true, true, "high-risk process observer prunes cgroup tokens whose frozen pid-set has already exited before freezing a newer pid generation");
        addCapability(capabilities, "dex.process_observer.cgroup_dead_pid_package_retry.v1", true, true, "high-risk onProcessDied dead-pid cgroup failures retry package-scope cgroup freeze before any force-stop fallback");
        addCapability(capabilities, "dex.process_observer.high_risk_top_fast_freeze.v1", true, true, "high-risk TOP task-stack transitions attempt direct package-scope cgroup freeze before heavier guard-stop context collection");
        addCapability(capabilities, "dex.process_observer.debounce.v1", true, true, "recent final alive=false suppresses redundant process-died force-stop actions");
        addCapability(capabilities, "dex.process_observer.debounce.v2", true, true, "debounce elapsedMs is monotonic/clamped and action execution is serialized to avoid negative debug deltas");
        addCapability(capabilities, "dex.process_observer.lifecycle_token.v1", true, true, "non-blocking processObserverStart/processObserverStop token lifecycle for tools payloads; no duration guessing");
        addCapability(capabilities, "dex.process_observer.bootstrap_gate.v1", true, true, "callbacks are not actioned until wake-block apply and pre-guard complete, avoiding startup callback interleaving");
        addCapability(capabilities, "dex.process_observer.global_daemon.v1", true, true, "RootDaemon registers process observer/task stack listener once and routes callbacks to active targets");
        addCapability(capabilities, "dex.process_observer.target_lifecycle.v1", true, true, "processObserverStart/Stop add and remove package targets while global listeners stay registered");
        addCapability(capabilities, "dex.process_observer.batch_watchset.v1", true, true, "processObserverBatchStart/Stop batch watch-set commands are available for tools; no per-app empty fallback call");
        addCapability(capabilities, "dex.process_observer.batch_stop_safe.v1", true, true, "processObserverBatchStop reports ok/restoreOk/stateDeleted and preserves failed sessions for safety-net cleanup");
        addCapability(capabilities, "dex.process_observer.restore_session_nologd.v1", true, true, "ProcessObserver restore session can disable per-target native logd observer for fast batch stop while preserving framework callbacks");
        addCapability(capabilities, "dex.process_observer.restore_session_direct_start.v1", true, true, "ProcessObserver can build and start restore guard session directly from restore_package_compare_map.tsv, avoiding shell per-app spec construction");
        addCapability(capabilities, "dex.process_observer.restore_session_facts_cache.v1", true, true, "ProcessObserver restore session direct start emits restore_session_facts.tsv with HOME/IME/role/package uid installed facts");
        addCapability(capabilities, "dex.process_observer.restore_action_policy_builder.v1", true, true, "ProcessObserver Dex direct start owns restore-session action building from policy flags, HOME/IME and high-risk hints");
        addCapability(capabilities, "dex.process_observer.batch_cleanup_stale.v1", true, true, "ProcessObserver exposes TTL-bound cleanup for batch persistent safety state; tools uses TTL=0 on controlled exit to leave no root tmp namespace");
        addCapability(capabilities, "dex.tmp_state.run_tmpdir_scope.v1", true, true, "Dex safety state/socket paths honor SPEEDBACKUP_RUN_TMPDIR and do not create root-level /data/local/tmp namespaces during normal tools runs");
        addCapability(capabilities, "dex.process_observer.batch_stop_summary_tsv.v1", true, true, "ProcessObserver batch stop can write per-package result summary TSV for tools/debug without parsing token detail logs");
        addCapability(capabilities, "dex.process_observer.batch_persistent_safety.v1", true, true, "processObserver batch writes per-token persistent safety state; stale cleanup restores wake-block/cgroup safety nets before deleting state");
        addCapability(capabilities, "dex.app_wake_block.persistent_state.v1", true, true, "wake-block writes atomic disk snapshot after original-state capture and each touched AppOps/standby apply");
        addCapability(capabilities, "dex.app_wake_block.persistent_restore.v1", true, true, "wake-block can restore by wake token, process-observer owner token, package, or all stale snapshots after daemon restart");
        addCapability(capabilities, "dex.app_wake_block.restore_verify.v1", true, true, "wake-block restore aggregates AppOps/standby shell rc; failed restore keeps persistent state and reports failure");
        addCapability(capabilities, "dex.app_wake_block.persistent_cleanup.v1", true, true, "wake-block persistent state cleanup restores stale snapshots and deletes only after restore confirms stateDeleted=true");
        addCapability(capabilities, "dex.app_wake_block.state_delete_verify.v1", true, true, "wake-block restore success requires persisted state deletion; delete failure reports STOP_FAILED and retains state");
        addCapability(capabilities, "dex.app_wake_block.cleanup_force_zero_ttl.v1", true, true, "appWakeBlockCleanupStale TTL_MS=0 treats all persistent states as stale for manual/post-restore cleanup");
        addCapability(capabilities, "dex.app_wake_block.cleanup_restore_failed_retain_state.v1", true, true, "TTL cleanup retains stale wake-block state files when restore fails, preserving audit trail and retry ability");
        addCapability(capabilities, "dex.app_wake_block.snapshot_unsafe_refuse_apply.v1", true, true, "wake-block refuses to apply AppOps/standby restrictions when the original-state snapshot is unsafe, avoiding unrecoverable residual restrictions");
        addCapability(capabilities, "dex.app_wake_block.exempted_restore_alias.v1", true, true, "legacy compatibility marker; superseded by deviceidle whitelist restore");
        addCapability(capabilities, "dex.app_wake_block.deviceidle_whitelist_restore.v1", true, true, "exempted standby bucket is restored through deviceidle whitelist instead of unsupported am set-standby-bucket exempted");
        addCapability(capabilities, "dex.app_wake_block.direct_appops.v1", true, true, "wake-block AppOps get/set prefers AppOpsManager hidden API before shell fallback");
        addCapability(capabilities, "dex.app_wake_block.direct_appops_public_name.v1", true, true, "wake-block maps RUN_IN_BACKGROUND/RUN_ANY_IN_BACKGROUND to public AppOps names before strOpToOp, avoiding unnecessary cmd appops fallback");
        addCapability(capabilities, "dex.app_wake_block.direct_standby.v1", true, true, "wake-block standby bucket get/set prefers UsageStatsManager/IUsageStatsManager before shell fallback");
        addCapability(capabilities, "dex.app_wake_block.direct_deviceidle.v1", true, true, "wake-block deviceidle whitelist get/set prefers IDeviceIdleController before shell fallback");
        addCapability(capabilities, "appstate.deviceidle_whitelist.direct_collect.v1", true, true, "AppState batterySettings deviceidleWhitelist collection prefers IDeviceIdleController before dumpsys fallback");
        addCapability(capabilities, "appstate.deviceidle_whitelist.direct_restore.v1", true, true, "AppState deviceidle whitelist restore prefers IDeviceIdleController before cmd/dumpsys fallback");
        addCapability(capabilities, "dex.force_stop.best_effort_daemon_first.v1", true, true, "tools force-stop helper prefers forceStopPackageBatch daemon before am force-stop fallback");
        addCapability(capabilities, "dex.process_observer.raw_transaction_code.v1", true, true, "process observer callback log includes raw Binder transaction code for AIDL mapping diagnostics");
        addCapability(capabilities, "dex.process_observer.direct_top_check.v1", true, true, "process observer TOP_CHECK uses IActivityTaskManager direct reflection; no dumpsys activity/window shell path");
        addCapability(capabilities, "dex.uid_live_state.v1", true, true, "uidLiveState emits UID/running-process/procState facts with IUidObserver API probe; no planner/hash");
        addCapability(capabilities, "dex.package_install_snapshot.v1", true, true, "packageInstallSnapshot emits installer/sourceDir/dataDir/MATCH_UNINSTALLED/packagesForUid facts; no planner/hash");
        addCapability(capabilities, "dex.package_restriction_snapshot.v1", true, true, "packageRestrictionSnapshot emits standby/hibernation/auto-revoke/AppOps restriction facts; no planner/hash");
        addCapability(capabilities, "dex.process_observer.pure_event_cgroup_first.v1", true, true, "observer startup/pre-guard force-stop is disabled; event PID or TOP package scope is frozen first, kill only when freezer fails");
        addCapability(capabilities, "dex.uid_net_block.netpolicy_direct.v1", true, true, "per-UID network block prefers INetworkPolicyManager Binder policy before any shell route");
        addCapability(capabilities, "dex.uid_net_block.netd_direct_probe.v1", true, true, "diagnostic direct INetd bandwidth naughty-app Binder provider is available as optional hard mode/probe");
        addCapability(capabilities, "dex.uid_net_block.persistent_restore.v1", true, true, "UID network block writes persistent state and restores stale/missing tokens with expected user/package guard");
        addCapability(capabilities, "dex.uid_net_block.cleanup_restore_failed_retain_state.v1", true, true, "TTL cleanup retains stale UID network block state files when restore fails, preserving audit trail and retry ability");
        addCapability(capabilities, "dex.uid_net_block.smart_policy.v1", true, true, "tools can enable per-UID network block only for high-risk packages to avoid broad overhead");
        addCapability(capabilities, "dex.cgroup_freezer.lifecycle.v1", true, true, "cgroup freezer tar-scope guard with start/stop tokens, freeze-all-current-pids, per-pid /proc cgroup path resolution, cgroup.events verification, persistent restore cleanup, and process-observer new-pid sessions");
        addCapability(capabilities, "dex.process_observer.cgroup_freezer_guard.v1", true, true, "process observer freezes newly awakened high-risk package pids during tar-scope guard and falls back to event-driven force-stop when unavailable");
        addCapability(capabilities, "dex.cgroup_freezer.persistent_restore.v1", true, true, "cgroup freezer persistent state restore/cleanup for unexpected exit or daemon restart");
        addCapability(capabilities, "dex.process_observer.cgroup_freezer_fallback_kill.v1", true, true, "process observer escalates to event-driven force-stop/kill when cgroup freezer is unavailable or verify fails");
        addCapability(capabilities, "dex.cgroup_freezer.native_helper_optional.v1", true, true, "cgroup freezer lifecycle can use optional native cgfreezer helper for raw /proc and cgroup.freeze hot path, with Java fallback and the same persistent restore semantics");
        addCapability(capabilities, "dex.process_observer.native_logd_events_optional.v1", true, true, "process observer can use optional native cgfreezer LOG_ID_EVENTS helper as a secondary event source for am_proc_start/am_proc_died, pid cache, and low-overhead new-pid detection");
        addCapability(capabilities, "dex.cgroup_freezer.native_daemon_optional.v1", true, true, "optional cgfreezerd unix socket daemon provides persistent scan/freeze/thaw/logd event hot path with Dex lifecycle/state fallback");
        addCapability(capabilities, "dex.cgroup_freezer.batch_daemon_prewarm.v1", true, true, "tools can prewarm/verify native cgfreezerd once at batch start so per-app freeze uses an already-running daemon");
        addCapability(capabilities, "dex.cgroup_freezer.persistent_batch_session.v1", true, true, "native cgfreezerd stays alive after batch prewarm; each app sends fast SCAN/FREEZE/THAW/KILL commands and resolves uid/pid in C for the current round");
        addCapability(capabilities, "dex.cgroup_freezer.native_package_atomic.v1", true, true, "native cgfreezerd FREEZE_PKG performs one live C-side package scan and freezes all current package pids in one daemon request while Dex retains token and persistent restore ownership");
        addCapability(capabilities, "dex.cgroup_freezer.native_package_kill_live_rescan.v1", true, true, "when FREEZE_PKG fails, Dex orders native KILL_PKG live /proc scan+identity-verified SIGKILL, AMS force-stop, then native post-force-stop rescan before legacy Dex escalation");
        addCapability(capabilities, "dex.cgroup_freezer.native_thaw_uid_emergency.v1", true, true, "native THAW_UID is reserved for uncertain native package-freeze cleanup and thaws app-UID cgroup and Binder freezer state");
        addCapability(capabilities, "dex.cgroup_freezer.stop_final_release_thaw_uid.v1", true, true, "cgroupFreezeStop performs a final app-scope THAW_UID release before persistent-state deletion so backup/restore app scopes end thawed even if original Android freezer state was frozen");
        addCapability(capabilities, "dex.cgroup_freezer.process_observer_stop_defer_to_app_scope.v1", true, true, "processObserver cgroup token stop defers thaw/restore while a primary backup/restore app-scope freeze token for the same package is still active; final app-scope THAW_UID performs the release");
        addCapability(capabilities, "dex.cgroup_freezer.primary_app_scope_package_freeze.v1", true, true, "primary backup/restore app-scope freeze ignores shell-supplied firstPid for selection and always starts package-scope freeze so all currently alive package pids are captured before tar/restore payload work");
        addCapability(capabilities, "dex.cgroup_freezer.primary_app_scope_refresh.v1", true, true, "primary backup/restore app-scope freeze can be refreshed by tools and ProcessObserver to re-freeze all currently alive package pids and absorb new pids without opening a separate observer token");
        addCapability(capabilities, "dex.process_observer.primary_cgroup_refresh.v1", true, true, "ProcessObserver refreshes the active primary app-scope cgroup token instead of opening/stopping a separate cgroup token while backup/restore payload work is still running");
        addCapability(capabilities, "dex.process_observer.wake_block_stop_defer_to_app_scope.v1", true, true, "processObserver wake-block restore is deferred while a primary backup/restore cgroup app-scope token is still active; the primary cgroup final release restores deferred wake-block package state after THAW_UID");
        addCapability(capabilities, "dex.cgroup_freezer.daemon_parent_control.v1", true, true, "cgfreezerd parent handles HELLO/CAPS/PING/STATUS/STOP directly without forking, ensuring complete STOP responses and daemon health counters");
        addCapability(capabilities, "dex.process_observer.dead_event_noop.v1", true, true, "ProcessObserver ignores onProcessDied callbacks when no target process remains alive, avoiding unnecessary cgroup fallback force-stop during restore cleanup");
        addCapability(capabilities, "dex.cgroup_freezer.binder_freeze_optional.v1", true, true, "optional native Binder freezer ioctl barrier before cgroup.freeze, with unsupported/EAGAIN fallback to cgroup freezer");
        addCapability(capabilities, "dex.cgroup_freezer.v1_fallback_optional.v1", true, true, "optional native cgfreezerd cgroup v1 freezer fallback for older Android/kernel devices when cgroup v2 per-pid freezer is unavailable; Dex lifecycle/state semantics remain unchanged");
        addCapability(capabilities, "dex.cgroup_freezer.native_scan_package_optional.v1", true, true, "cgroup freezer can use optional native cgfreezer scan-package for low-overhead /proc package pid scanning, with Java fallback");
        addCapability(capabilities, "dex.cgroup_freezer.cgroup_first_no_suspend.v1", true, true, "tools starts cgroup freezer before legacy kill/suspend and skips package suspend when freezer token is active");
        addCapability(capabilities, "dex.process_observer.event_pid_freeze_first.v1", true, true, "ProcessObserver attempts cgroup freeze for eventPid even before full /proc scan sees the process");
        addCapability(capabilities, "dex.process_observer.smart_policy.v1", true, true, "tools can choose guard-stop without wake-block for low-risk apps and restricted wake-block for high-risk packages");
        addCapability(capabilities, "dex.process_observer.restore_freeze_action.v1", true, true, "ProcessObserver accepts cgroup-freeze action so restore freeze-list/default HOME respawns are frozen event-driven instead of monitor-only");
        addCapability(capabilities, "dex.app_wake_block.token_match_guard.v1", true, true, "wake-block persistent restore validates expected user/package with owner/wake token to prevent cross-session token collision mismatch");
        addCapability(capabilities, "dex.app_wake_block.token_epoch.v1", true, true, "wake-block token seed includes process time/pid epoch to reduce token reuse after daemon restart");
        addCapability(capabilities, "dex.process_observer.token_epoch.v1", true, true, "process-observer token seed includes process time/pid epoch to reduce owner-token reuse after daemon restart");
        addCapability(capabilities, "dex.process_observer.stop_missing_restore.v1", true, true, "processObserverStop missing-token path invokes Dex persistent wake-block restore before tools shell fallback");
        addCapability(capabilities, "dex.app_kill.top_check.v1", true, true, "appKillGuard/processObserver guard logs topPackage/topActivity before and after force-stop");
        addCapability(capabilities, "dex.app_kill.context.v1", true, true, "kill guard emits KILL_CONTEXT killState=foreground/background/foreground-service-event/background-subprocess/already-dead");
        addCapability(capabilities, "dex.app_kill.verify.v1", true, true, "single package kill guard with before/after alive-pid verification");
        addCapability(capabilities, "dex.app_wake_block.v1", true, true, "short-window force-stop/AppOps/standby-bucket wake block with snapshot+restore token");
        addCapability(capabilities, "dex.app_wake_block.restore.v1", true, true, "wake-block logs original RUN_IN_BACKGROUND/RUN_ANY_IN_BACKGROUND/standby bucket and restores touched state");
        addCapability(capabilities, "dex.app_wake_block.parser.v2", true, true, "wake-block parser separates AppOps packageMode/uidMode/effectiveMode and maps numeric standby buckets such as 10=active");
        addCapability(capabilities, "dex.hidden_api.bootstrap.v2", true, true, "Hidden API exemption bootstrap is attempted once as an optional compatibility helper in app_process/root-daemon mode");
        addCapability(capabilities, "dex.hidden_api.bypass_softgate.v1", true, true, "HiddenApiBypass success is no longer a hard capability gate; functional hidden/service API smoke tests decide pass/fail");
        addCapability(capabilities, "dex.hidden_api.runtime_probe.v1", true, true, "runtime probe reports non-SDK class/method/service availability for process observer, task stack, force-stop, AppOps and standby APIs");
        addCapability(capabilities, "appstate.daemon.af_unix.v1", true, true, "stream-framed");
        addCapability(capabilities, "appstate.daemon.runtime_preinit.v1", true, true, "context+pm+appops-before-ready");
        addCapability(capabilities, "dex.daemon_bootstrap.shared.v1", true, true, "appstate+notify+hiddenapi");
        addCapability(capabilities, "dex.daemon_bootstrap.sequential_guard.v1", true, true, "request-exception-does-not-kill-sequential-daemon");
        addCapability(capabilities, "dex.daemon_hardening.oom_protect.v1", true, true, "daemon best-effort oom_score_adj/renice self-protection");
        addCapability(capabilities, "dex.daemon_supervisor.watchdog.v1", true, true, "external Dex watchdog can restart killed root-side daemons while owner process is alive");
        addCapability(capabilities, "dex.http_util.get.v1", true, true, "short-lived HttpUtil get; used by tools Device_List sharded downloader");
        addCapability(capabilities, "dex.device_list.download.v1", false, false, "removed: batch device-list downloader aborted on some Android 16 app_process builds; tools use HttpUtil sharded downloader");
        addCapability(capabilities, "dex.google_package_snapshot.shared.v1", true, true, "install-diagnostics+appstate-verify");
        addCapability(capabilities, "appstate.structured_result_codes.v2", true, true, "result-header+package+item-ndjson");
        addCapability(capabilities, "appstate.scoped_appops_fields.v1", true, true, "packageMode+uidMode+effectiveMode");
        addCapability(capabilities, "appstate.location_policy_separation.v1", true, true, "preserves granted location stored mode when global location is disabled; verifies raw state separately from effective policy");
        addCapability(capabilities, "appstate.location_restore_order.v1", true, true, "restores related grants before location AppOps and rechecks known location policy after package fallback");
        addCapability(capabilities, "appstate.scoped_default_equivalence.v1", true, true, "normalizes framework default only with matching known package and uid scopes");
        addCapability(capabilities, "appstate.explicit_package_mode_snapshot.v1", true, true, "getOpsForPackage-not-effective-check");
        addCapability(capabilities, "appstate.default_appop_missing_equivalent.v1", true, true, "missing-row-equals-mode-default");
        addCapability(capabilities, "appstate.permission_denied_item_partial.v1", true, true, "item-level-securityexception-does-not-poison-batch");
        addCapability(capabilities, "appstate.legacy_permission_normalize.v1", true, true, "skip-nonchangeable-grants+special-appop-permission-bridge");
        addCapability(capabilities, "appstate.permission_appop_nonrestorable_skip.v1", true, true, "skip framework-rejected private permission AppOps such as SYSTEM_APPLICATION_OVERLAY/op164");
        addCapability(capabilities, "appstate.permission_flags_nonrestorable_skip.v1", true, true, "skip framework-rejected custom permission flag writes such as Shizuku API_V23 flags=0");
        addCapability(capabilities, "appstate.non_ok_structured_body.v1", true, true, "daemon-body-kept-for-non-ok-package-results");
        addCapability(capabilities, "appstate.runtime_permission_uid_restore.v1", true, true, "clear-package+set-uid-effective-mode");
        addCapability(capabilities, "appstate.permission_flags.stable_mask.v1", true, true, "exclude-os-managed-revoked-compat");
        addCapability(capabilities, "appstate.special_access.deduplicated.v1", true, true, "special-op-owned-by-specialAccess");
        addCapability(capabilities, "appstate.localization.dex.v1", true, true, "permission+appops+mode+special-cn;raw-fields-preserved");
        addCapability(capabilities, "appstate.localization.raw_plus_cn.v1", true, true, "raw-machine-fields-plus-best-effort-cn-display-fields");
        addCapability(capabilities, "appstate.batch_preflight_validation.v1", true, true, "reject-before-mutation");
        addCapability(capabilities, "appstate.token_sections", false, false, "removed");
        addCapability(capabilities, "appops.reset.package_batch", false, false, "removed-from-public-surface");
        addCapability(capabilities, "webdav.rel_only.v1", true, true, "only *rel WebDAV operations are exposed for stream/atomic/data paths");
        addCapability(capabilities, "webdav.relpath.strict_gate.v1", true, true, "WebDavUtil rejects absolute/dot-dot/control/encoded traversal relative paths before URL build");
        addCapability(capabilities, "webdav.legacy_url_surface", false, false, "non-rel URL aliases removed: mkdirs/putstdin/putstdinchunked/getstdout/move/copy");
        addCapability(capabilities, "webdav.daemon.af_unix", true, true, "stream-framed");
        addCapability(capabilities, "webdav.daemon.mkcol_cache.v1", true, true, "per-daemon-url-cache");
        addCapability(capabilities, "webdav.daemon.list_cache.v1", true, true, "per-daemon-propfind-cache-invalidated-on-write");
        addCapability(capabilities, "webdav.putbatchrel.v1", true, true, "manifest-rel-to-localfile-batch-put");
        addCapability(capabilities, "webdav.managed_put.v1", true, true, "Dex-managed direct/atomic rel upload policy");
        addCapability(capabilities, "webdav.putstdin.skip_parent_mkdir.v1", true, true, "putstdinmanagedrel accepts parent mkdir mode from tools; batch-ensured parents can skip per-payload MKCOL while non-cached paths are ensured inside WebDavUtil");
        addCapability(capabilities, "webdav.list_classify.dex.v1", true, true, "WebDavUtil classifylistrel emits kind/rel/size/mtime/name TSV for app payload, app metadata, media payload and reserved payload classification");
        addCapability(capabilities, "webdav.classify_depth1_walk_fallback.dex.v1", true, true, "classifylistrel falls back to recursive Depth:1 walk when Depth:infinity PROPFIND is rejected by the server");
        addCapability(capabilities, "webdav.remote_list.deep_facts.dex.v1", true, true, "remote depth listing facts are classified inside Dex; tools consumes TSV facts and keeps app_details/restore planning in shell");
        addCapability(capabilities, "webdav.prepare_dirs_plan.dex.v1", true, true, "WebDavUtil preparedirsplanrel owns WebDAV directory list/exists/create transaction while tools passes desired app-dir manifest and seeds cache from TSV facts");
        addCapability(capabilities, "webdav.prepare_dirs_created_only_progress.dex.v1", true, true, "WebDavUtil preparedirsplanrel reports progress against directories that actually need creation so existing remote app directories stay out of user-facing progress");
        addCapability(capabilities, "webdav.prepare_dirs_parallel_mkcol.dex.v1", true, true, "WebDavUtil preparedirsplanrel uses a bounded four-worker direct-MKCOL fast path for direct children proven missing by the root Depth:1 listing, with conservative ensureDirRel fallback");
        addCapability(capabilities, "webdav.prepare_dirs_full_timing.dex.v1", true, true, "Directory preparation reports full-call, root listing, parsing and creation times on every branch");
        addCapability(capabilities, "webdav.classify_parallel_depth1.dex.v1", true, true, "WebDavUtil classifylistrel parallelizes verified Depth:1 recursive listing across top-level subtrees with a bounded four-worker pool and serial fallback");
        addCapability(capabilities, "webdav.profile_visible_compact.dex.v1", true, true, "tools displays a compact WebDAV capability summary once while full feature facts stay in debug logs");
        addCapability(capabilities, "webdav.managed_list_classify.v1", true, true, "managedlistclassifyrel exposes transport-owned WebDAV classified TSV facts without shell-side file type guessing");
        addCapability(capabilities, "webdav.managed_batch_put_with_parents.v1", true, true, "managedbatchputrelwithparents accepts rel/local manifest and performs parent prepare plus managed PUT as a transport transaction; tools still owns backup plan");
        addCapability(capabilities, "webdav.propfind.no_cache.v1", true, true, "WebDavUtil PROPFIND sends no-cache headers to reduce stale directory listings from rclone/proxies");
        addCapability(capabilities, "webdav.managed_probe.v1", true, true, "Dex-managed WebDAV stream capability probe");
        addCapability(capabilities, "webdav.cjk_put_replay_probe.v1", true, true, "replay-safe managed probe retries encoded CJK PUT 404 with raw UTF-8 and caches successful origin path mode");
        addCapability(capabilities, "webdav.managed_probe.nodot_temp.v1", true, true, "managed probe uses non-dot temp names because some Android/NAS WebDAV roots reject hidden dotfiles with HTTP 404");
        addCapability(capabilities, "webdav.stream_probe.subdir.v1", true, true, "remote_stream managed probe runs inside Backup_zstd_X after MKCOL instead of PUT-ing directly under remote_url root");
        addCapability(capabilities, "webdav.daemon.normal_diagnostics_log.v1", true, true, "normal WebDAV managed upload diagnostics are written to webdav_daemon_info.log instead of daemon stderr");
        addCapability(capabilities, "webdav.daemon.read_body_limit.v1", true, true, "WebDAV daemon manifest/control request bodies reject oversized allocations above 64 MiB while stream uploads remain direct InputStream paths");
        addCapability(capabilities, "webdav.tsv_output.control_guard.v1", true, true, "WebDAV listrel/classifylistrel skip remote href entries containing TAB/CR/LF/control characters before emitting tools TSV");
        addCapability(capabilities, "webdav.direct_children_manifest.dex.v1", true, true, "WebDavUtil emits one-level safe D/N child listings for tools remote restore menus");
        addCapability(capabilities, "webdav.download_manifest.dex.v1", true, true, "WebDavUtil recursively generates safe rel-to-local download manifests so tools does not parse remote href TSV hotpaths");
        addCapability(capabilities, "webdav.orphan_roots_manifest.dex.v1", true, true, "WebDavUtil emits safe top-level BUNDLE/DIR/FILE manifest rows for remote orphan cleanup without shell parsing WebDAV href trees");
        addCapability(capabilities, "dex.daemon.common_framed_reader.v1", true, true, "HiddenApi/Notification/AppState/RootDaemon framed socket readers call the shared DaemonBootstrap bounded read helpers");
        addCapability(capabilities, "rust.native_primitives.convergence_source.v1", true, false, "Rust source tree is the convergence target for speedscan/eventwait/cgfreezer/unixsock/uidexec native primitives; rebuild native helpers to activate");
        addCapability(capabilities, "rust.native_replacement_rc.v1", true, false, "Rust helper tree includes an all-helper replacement RC parity harness; Android native binaries must be rebuilt and smoke-tested to activate");
        addCapability(capabilities, "webdav.rclone_json_direct_put.dex.v1", true, true, "rclone app_details.json direct PUT handled inside WebDavUtil");
        addCapability(capabilities, "webdav.rclone_direct_all.dex.v1", true, true, "rclone managed WebDAV uploads use direct PUT to avoid MOVE stat noise");
        addCapability(capabilities, "webdav.pan123_managed_direct.dex.v1", true, true, "123pan official WebDAV managed uploads use direct PUT to avoid .part MOVE HTTP 500");
        addCapability(capabilities, "webdav.compat_probe.v1", true, true, "Dex-side WebDAV OPTIONS/PUT/MOVE/STAT/GET/COPY/DELETE feature probe");
        addCapability(capabilities, "webdav.base_preflight.dex.v1", true, true, "configured-base split+stat+404-only parent-chain MKCOL+verify inside WebDavUtil daemon");
        addCapability(capabilities, "webdav.directory_ensure.dex.v1", true, true, "relative directory stat+404-only parent-chain MKCOL+verify inside WebDavUtil daemon");
        addCapability(capabilities, "webdav.options_preflight.dex.v1", true, true, "OPTIONS method policy and advisory Allow analysis inside WebDavUtil daemon");
        addCapability(capabilities, "dex.root_unified_daemon.v1", true, true, "HiddenApi/AppState/Notification can share SpeedBackupRootDaemon AF_UNIX daemon with old-daemon fallback");
        addCapability(capabilities, "dex.display_power.root_daemon.v1", true, true, "setDisplayPowerMode is available as a RootDaemon hot command");
        addCapability(capabilities, "dex.app_inventory.snapshot.v1", true, true, "PackageManager inventory snapshot includes package/label/uid/version/source/flag as JSONL or shell map formats");
        addCapability(capabilities, "dex.app_inventory.daemon_cache.v1", true, true, "SpeedBackupRootDaemon HiddenApi namespace reuses AppInventory cache within the same run");
        addCapability(capabilities, "dex.app_inventory.source_paths.v1", true, true, "AppInventory exports sourceDir/splitSourceDirs and pkgApkPathMap for APK backup without shell pm path");
        addCapability(capabilities, "dex.app_inventory.pkg_uid.single.v1", true, true, "single package UID refresh after install touched restore");
        addCapability(capabilities, "dex.package_manager.batch_facts.v1", true, true, "PackageManager facts stay Dex-side through AppInventory/packageLiveState/packageInstallSnapshot; no restorePlan ownership");
        addCapability(capabilities, "dex.appops.restriction_facts.v1", true, true, "AppOps/restriction facts are queried in Dex snapshots; shell only consumes facts");
        addCapability(capabilities, "dex.process_observer.integrated_wake_block.v1", true, true, "processObserver action suffixes *-appops/*-restricted start wake-block internally and restore on observer stop");
        addCapability(capabilities, "dex.process_observer.action_wake_suffix.v1", true, true, "guard-stop-restricted/guard-kill-restricted single-command observer+wake-block syntax");
        addCapability(capabilities, "webdav.deep_policy_table.dex.v1", true, true, "WebDavUtil exposes consolidated vendor/pacer/PROPFIND/error-policy capability marker for deeper Dex-side WebDAV policy");
        addCapability(capabilities, "webdav.stream_heartbeat_error_kind.dex.v1", true, true, "WebDavUtil managed stream logs low-noise heartbeat/progress/idle/fail kind with sent bytes");
        addCapability(capabilities, "webdav.stream_stall_watchdog.dex.v1", true, true, "WebDavUtil aborts managed stream uploads when source bytes stop advancing for a bounded interval");
        addCapability(capabilities, "webdav.stream_stall_socket_abort.dex.v1", true, true, "WebDavUtil closes the active WebDAV socket from the stall watchdog to interrupt blocking socket writes");
        addCapability(capabilities, "webdav.stream_finalize_response_timeout.dex.v1", true, true, "legacy capability alias: managed streaming PUT has a bounded post-body response wait");
        addCapability(capabilities, "webdav.stream_post_body_response_timeout.dex.v1", true, true, "managed streaming PUT bounds server processing/response wait after client request-body emission without treating body completion as remote success");
        addCapability(capabilities, "webdav.stream_finalize_phase_guard.dex.v1", true, true, "legacy capability alias: source-byte stall watchdog is disabled after request-body EOF");
        addCapability(capabilities, "webdav.stream_post_body_phase_guard.dex.v1", true, true, "source-byte stall watchdog is disabled after client request-body EOF while waiting for synchronous server/provider processing and HTTP response");
        addCapability(capabilities, "webdav.alist_new_payload_direct.dex.v1", true, true, "AList default :5244 /dav profile can use direct-new-known-missing for filelist-confirmed new payloads while existing payloads keep atomic replacement");
        addCapability(capabilities, "webdav.known_missing_direct_by_fact.dex.v1", true, true, "filelist-confirmed missing streaming payloads use the final path directly even when vendor detection is generic; existing payloads still keep the backend auto/atomic replacement policy");
        addCapability(capabilities, "webdav.alist_long_finalize.dex.v1", true, true, "legacy capability alias: AList-family post-body server-processing wait may use a longer bound");
        addCapability(capabilities, "webdav.alist_openlist_sync_put_semantics.dex.v1", true, true, "official AList, OpenList/AListLiteAndroid, and :5244/dav fallback share synchronous WebDAV PUT semantics: client body completion is not remote success; 2xx response is required");
        addCapability(capabilities, "webdav.pathmode_retry_http400.dex.v1", true, true, "Replay-safe WebDAV requests retry HTTP 400 as well as 404 with alternate encoded/raw UTF-8 path mode for CJK AList/cloud-drive mounts");
        addCapability(capabilities, "webdav.backend_profile.dex.v1", true, true, "Dex owns WebDAV backend profile detection and direct/atomic/post-body/path-mode policy selection; tools only passes relPath and known-missing hints");
        addCapability(capabilities, "webdav.server_provider_profile.dex.v1", true, true, "OPTIONS preflight exposes server family/display plus presentation-only backing-provider hints covering major China/global cloud drives without using unverified hints to select transport policy");
        addCapability(capabilities, "webdav.redirect_auth_guard.dex.v1", true, true, "authenticated redirects reject HTTPS-to-HTTP downgrade and cross-host/port credential forwarding");
        addCapability(capabilities, "webdav.feature_profile.dex.v1", true, true, "runtime managed/compat probe facts constrain WebDAV atomic publish policy instead of relying only on server names");
        addCapability(capabilities, "webdav.feature_profile_complete.dex.v1", true, true, "full runtime feature facts cover stream/fixed PUT, GET, MKCOL, DELETE, Depth0/1/infinity, recursive fallback, MOVE/COPY/STAT/remote-size/atomic/quota/body/cleanup");
        addCapability(capabilities, "webdav.backend_contract_probe.dex.v1", true, true, "backup preflight runs a disposable full WebDAV contract probe after the minimal stream gate; optional feature failures are profiled without blindly disabling direct streaming");
        addCapability(capabilities, "webdav.list_strategy_by_fact.dex.v1", true, true, "remote recursive listing skips known-bad Depth: infinity and uses verified Depth:1 recursive walk when capability facts require it");
        addCapability(capabilities, "webdav.fixed_put_chunked_fallback.dex.v1", true, true, "replayable local-file PUT switches to chunked transfer when runtime facts prove fixed Content-Length PUT unsupported but stream PUT works");
        addCapability(capabilities, "webdav.nas_identity_profile.dex.v1", true, true, "presentation-only NAS identity hints recognize Synology DSM, QNAP QTS/QuTS, UGREEN UGOS Pro, fnOS, ZSpace, TrueNAS, ASUSTOR ADM, TerraMaster TOS, OpenMediaVault, and Unraid without granting unprobed transport capabilities");
        addCapability(capabilities, "webdav.speedbackup_identity.dex.v1", true, true, "bounded cached same-origin public capabilities identify SpeedBackup; transfer behavior remains probe-driven");
        addCapability(capabilities, "webdav.sftpgo_identity.dex.v1", true, true, "presentation-only SFTPGo WebDAV identity is recognized from the Server header while all transport capabilities remain probe-driven");
        addCapability(capabilities, "webdav.zspace_identity.dex.v1", true, true, "presentation-only 极空间/ZSpace NAS WebDAV identity is recognized from Server hints or the observed SabreDAV volume-root URL shape while all transport capabilities remain probe-driven");
        addCapability(capabilities, "webdav.nas_identity_extended.dex.v1", true, true, "presentation-only NAS identity hints recognize TrueNAS, ASUSTOR ADM, TerraMaster TOS, OpenMediaVault, and Unraid from explicit host/path/server tokens while all transport capabilities remain probe-driven");
        addCapability(capabilities, "webdav.generic_nas_dav5005_identity.dex.v1", true, true, "presentation-only local NAS WebDAV identity recognizes private-IP :5005/:5006 /Dav-style endpoints with empty Server headers without granting unprobed transport capabilities");
        addCapability(capabilities, "webdav.replayable_put_paths_fact_driven.dex.v1", true, true, "all production replayable local-file WebDAV PUT paths consume measured fixed-vs-chunked facts instead of assuming Content-Length support");
        addCapability(capabilities, "webdav.atomic_policy_fact_priority.dex.v1", true, true, "when runtime atomic-publish facts are known they override legacy vendor direct-all defaults; vendor identity remains fallback/semantic context only");
        addCapability(capabilities, "webdav.managed_probe_chunked.dex.v1", true, true, "managed stream probe uses a replayable tiny Transfer-Encoding: chunked PUT so production stream support is proven without replaying archive data");
        addCapability(capabilities, "webdav.backend_support_tier.dex.v1", true, true, "WebDAV backend profile exposes VERIFIED/COMPATIBLE/GENERIC/EXPERIMENTAL support tier and feature source");
        addCapability(capabilities, "webdav.pacer_retry_after_jitter.dex.v1", true, true, "replay-safe control requests use bounded exponential backoff with jitter and Retry-After hints; streaming PUT remains non-replayable");
        addCapability(capabilities, "webdav.move_copy_verify_after_ambiguous.dex.v1", true, true, "ambiguous MOVE/COPY transport results are verified against destination/source facts instead of blind mutation retry");
        addCapability(capabilities, "webdav.put_verify_after_ambiguous.dex.v1", true, true, "ambiguous PUT terminal results are verified with remote STAT before atomic publish or direct-known-missing cleanup decisions");
        addCapability(capabilities, "webdav.put_405_ambiguous_stat.dex.v1", true, true, "PUT-specific 405 responses from WebDAV bridge providers are treated as verify-eligible but never blindly retried");
        addCapability(capabilities, "webdav.direct_put_verify_before_cleanup.dex.v1", true, true, "direct known-missing PUT failures verify the final path before any failed-upload cleanup can delete a provider-committed object");
        addCapability(capabilities, "webdav.put_2xx_body_semantic_guard.dex.v1", true, true, "PUT 2xx responses with conservative JSON error schemas are reclassified and must pass independent remote verification before success is trusted");
        addCapability(capabilities, "webdav.put_2xx_stat_verify.dex.v1", true, true, "PUT 2xx success is independently verified with remote STAT size checks, with GET body compare where replayable local data is available");
        addCapability(capabilities, "webdav.cloudreve_identity.dex.v1", true, true, "WebDAV OPTIONS profile can identify Cloudreve so tools can block high-risk remote orphan DELETE paths");
        addCapability(capabilities, "webdav.alist_version_security_advisory.dex.v1", true, true, "WebDAV OPTIONS/backend profiles report AList version security advisory state for CVE-2026-25161 without blocking clean SpeedBackup paths");
        addCapability(capabilities, "webdav.quota_probe.dex.v1", true, true, "OPTIONS preflight performs advisory DAV quota-available-bytes/quota-used-bytes probe");
        addCapability(capabilities, "webdav.upload_size_verify_batch.dex.v1", true, true, "final streaming upload verification batch-compares sentBytes against one remote classified size map");
        addCapability(capabilities, "webdav.locked_cleanup_deferred.dex.v1", true, true, "HTTP 423 cleanup uses bounded delayed retries and explicitly defers stubborn orphan cleanup without changing upload success semantics");
        addCapability(capabilities, "webdav.jianguoyun_500m_guard.dex.v1", true, true, "public Jianguoyun WebDAV known-size uploads fail early and streams abort at the documented default 500M single-file bound");
        addCapability(capabilities, "webdav.backend_decision_log.dex.v1", true, true, "WebDavUtil emits machine-readable WEBDAV_BACKEND_PROFILE and WEBDAV_BACKEND_DECISION records for managed upload policy decisions");
        addCapability(capabilities, "dex.source.libsardine_removed.v1", true, false, "unused non-included libsardine source tree removed from release source package");
        addCapability(capabilities, "webdav.atomic_probe.v2", true, true, "PUT part + MOVE publish + GET byte compare + COPY + overwrite regression");
        addCapability(capabilities, "webdav.vendor_quirks.v1", true, true, "auto/rclone/nextcloud/jianguoyun/123pan/generic WebDAV quirk profile");
        addCapability(capabilities, "webdav.vendor_auto_detect.v1", true, true, "detect server profile from OPTIONS headers and observed probe behavior");
        addCapability(capabilities, "webdav.pacer_retry_backoff.v1", true, true, "bounded retry/backoff for replay-safe WebDAV control operations");
        addCapability(capabilities, "webdav.directory_cache.v1", true, true, "daemon directory exists/missing/failed state cache");
        addCapability(capabilities, "webdav.propfind_xml_tolerant.v2", true, true, "namespace/local-name PROPFIND parser with regex fallback");
        addCapability(capabilities, "webdav.error_policy_table.v1", true, true, "central MKCOL/MOVE/COPY/DELETE/OPTIONS/PROPFIND/HEAD policy table");
        addCapability(capabilities, "webdav.regression_suite.v1", true, true, "rclone serve WebDAV compat regression script contract");
        addCapability(capabilities, "webdav.buffer.autotune.v1", true, true, "legacy-compat");
        addCapability(capabilities, "webdav.buffer.autotune.v2", false, false, "rolled-back-after-ab-test");
        addCapability(capabilities, "webdav.buffer.autotune.v3", true, true, "256k-512k-1m-stable-cap");
        addCapability(capabilities, "webdav.socket.read_idle_timeout.v1", true, true, "socket-so-timeout-45s-no-infinite-read");
        addCapability(capabilities, "webdav.socket.write_idle_watchdog.v1", true, true, "close-origin-socket-when-request-write-stalls-45s");
        addCapability(capabilities, "webdav.empty_body_retry_before_payload", true, true, "internal");
        addCapability(capabilities, "notification.speedbackup_status", true, false, "notifyBatch");
        addCapability(capabilities, "notification.inline_small_icon.v1", true, true, "notifyBatch uses inline SpeedBackup archive-check small icon for pure classes.dex runtime");
        addCapability(capabilities, "notification.brand_color.v1", true, true, "notifyBatch sets SpeedBackup accent color #2F6FED on Notification.Builder");
        addCapability(capabilities, "hiddenapi.lsposed_hiddenapibypass.v1", true, true, "AndroidHiddenApiBypass 6.1 is kept as an optional one-shot helper; failure is reported but does not fail app_process functional gates");
        addCapability(capabilities, "hiddenapi.daemon.af_unix.v1", true, true, "getPackageUid+getInstallSourceInfo+installSessionCreate+installSessionCommit+forceStopPackageBatch");
        addCapability(capabilities, "hiddenapi.force_stop_package_batch.daemon.v1", true, true, "single-package-or-batch-force-stop-via-hiddenapi-daemon");
        addCapability(capabilities, "hiddenapi.daemon.response_body.capture.fix.v1", true, true, "ping+forceStopPackageBatch-body-returned-on-socket");
        addCapability(capabilities, "hiddenapi.install_session.hybrid_write.v1", true, true, "createSession=PlayUID;write=root;commit=PlayUID");
        addCapability(capabilities, "hiddenapi.install_session.batch", false, false, "removed; use installSessionCreate/installSessionCommit");
        addCapability(capabilities, "hiddenapi.install_precheck_apks", false, false, "removed; root pm install-write path does not need Play-readable APK precheck");
        addCapability(capabilities, "hiddenapi.hot_cli_removed.v1", true, true, "hot commands are daemon-only");
        addCapability(capabilities, "notification.daemon.af_unix.v1", true, true, "notifyBatch");
        addCapability(capabilities, "notification.hot_cli_removed.v1", true, true, "notifyBatch is daemon-only");
        addCapability(capabilities, "notification.app_settings_backup_restore", false, false, "removed");
        addCapability(capabilities, "speedscan.restore_summary.v1", true, false, "selected-apps;existing-inventory;unknown-not-zero;no-payload-read");
        addCapability(capabilities, "dex.install_verification.binder.v1", true, false, "batch-scoped root SettingsProvider; API37 package developer experiment; no per-session UID API; no transport replay");
        addCapability(capabilities, "dex.install_verification.conditional_policy.v1", true, false, "per-batch developer policy probe; no added bypass for NONE/unsupported/unknown; root ADB exemption");
        addCapability(capabilities, "dex.install_verification.conditional_package.v1", true, false, "required-non-adb-only;commit-scoped;durable-cleanup;legacy-policy-recovery-only");
        root.add("capabilities", capabilities);

        JsonArray specialKeys = new JsonArray();
        for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) {
            specialKeys.add(descriptor.key);
        }
        root.add("specialAccessKeys", specialKeys);

        return new EngineResponse(ResultCode.OK, (pretty ? PRETTY_GSON : GSON).toJson(root) + "\n");
    }

    private static final class SnapshotBatchCoreResult {
        final List<String> packages;
        final List<JsonObject> records;
        final List<String> serializedRecords;
        final int ok;
        final int partial;
        final int failed;
        final int batchWorkers;
        final String batchWorkerPolicy;
        final long batchElapsedMs;
        final long snapshotCoreMs;
        final long snapshotSerializeMs;
        final ResultCode overall;

        SnapshotBatchCoreResult(List<String> packages, List<JsonObject> records, List<String> serializedRecords,
                                int ok, int partial, int failed, int batchWorkers,
                                String batchWorkerPolicy, long batchElapsedMs,
                                long snapshotCoreMs, long snapshotSerializeMs, ResultCode overall) {
            this.packages = packages;
            this.records = records;
            this.serializedRecords = serializedRecords;
            this.ok = ok;
            this.partial = partial;
            this.failed = failed;
            this.batchWorkers = batchWorkers;
            this.batchWorkerPolicy = batchWorkerPolicy;
            this.batchElapsedMs = batchElapsedMs;
            this.snapshotCoreMs = snapshotCoreMs;
            this.snapshotSerializeMs = snapshotSerializeMs;
            this.overall = overall;
        }

        JsonObject summaryRecord() {
            JsonObject summary = AppStateEngine.summaryRecord(
                    "snapshotAppStateBatch", overall, packages.size(), ok, partial, failed, null);
            summary.addProperty("batchWorkers", batchWorkers);
            summary.addProperty("batchElapsedMs", batchElapsedMs);
            summary.addProperty("snapshotCoreMs", snapshotCoreMs);
            summary.addProperty("snapshotSerializeMs", snapshotSerializeMs);
            summary.addProperty("batchWorkerPolicy", batchWorkerPolicy);
            summary.addProperty("batchOrder", "input");
            return summary;
        }
    }

    /**
     * shared snapshot core.  Package state is captured once and each canonical record is
     * serialized exactly once.  Legacy relay and direct-file persistence consume the same
     * JsonObject/String pairs, so direct mode cannot drift into a second snapshot schema.
     */
    @SuppressLint("ServiceCast")
    private static SnapshotBatchCoreResult snapshotBatchCore(int userId, List<String> packages) throws Exception {
        final long batchStartNs = System.nanoTime();
        RuntimeServices runtime = runtimeServices();
        PackageManager realPm = runtime.packageManager;
        PackageManagerHidden pmHidden = runtime.packageManagerHidden;
        AppOpsManagerHidden appOps = runtime.appOpsManager;
        Set<String> idleWhitelist = getDeviceIdleWhitelist();
        UserHandle user = UserHandleHidden.of(userId);
        GooglePackageSnapshot playStore = googlePackageSnapshot(
                realPm, pmHidden, appOps, idleWhitelist, userId, "com.android.vending");
        GooglePackageSnapshot playServices = googlePackageSnapshot(
                realPm, pmHidden, appOps, idleWhitelist, userId, "com.google.android.gms");

        final int batchWorkers = snapshotBatchWorkerCount(packages.size());
        final String batchWorkerPolicy = snapshotBatchWorkerPolicy(packages.size(), batchWorkers);
        List<JsonObject> records = new ArrayList<>(Collections.nCopies(packages.size(), (JsonObject) null));
        if (batchWorkers <= 1) {
            for (int i = 0; i < packages.size(); i++) {
                String packageName = packages.get(i);
                records.set(i, snapshotPackageSafe(realPm, pmHidden, appOps, idleWhitelist, user, userId, packageName,
                        playStore, playServices));
            }
        } else {
            ExecutorService executor = Executors.newFixedThreadPool(batchWorkers);
            List<Future<JsonObject>> futures = new ArrayList<>(packages.size());
            try {
                for (String packageName : packages) {
                    futures.add(executor.submit(() -> snapshotPackageSafe(realPm, pmHidden, appOps, idleWhitelist, user, userId, packageName,
                            playStore, playServices)));
                }
                for (int i = 0; i < futures.size(); i++) {
                    try {
                        records.set(i, futures.get(i).get());
                    } catch (Throwable e) {
                        records.set(i, packageErrorRecord("snapshot", userId, packages.get(i), ResultCode.INTERNAL_ERROR, failureMessage(e)));
                    }
                }
            } finally {
                executor.shutdownNow();
            }
        }

        final long snapshotCoreEndNs = System.nanoTime();
        final long snapshotCoreMs = TimeUnit.NANOSECONDS.toMillis(snapshotCoreEndNs - batchStartNs);
        final long serializeStartNs = snapshotCoreEndNs;
        int ok = 0;
        int partial = 0;
        int failed = 0;
        List<String> serializedRecords = new ArrayList<>(records.size());
        for (JsonObject record : records) {
            ResultCode code = resultCodeFromRecord(record);
            if (code == ResultCode.OK) ok++;
            else if (code == ResultCode.PARTIAL) partial++;
            else failed++;
            serializedRecords.add(GSON.toJson(record));
        }
        final long serializeEndNs = System.nanoTime();
        final long snapshotSerializeMs = TimeUnit.NANOSECONDS.toMillis(serializeEndNs - serializeStartNs);
        long batchElapsedMs = TimeUnit.NANOSECONDS.toMillis(serializeEndNs - batchStartNs);
        ResultCode overall = failed > 0 || partial > 0 ? ResultCode.PARTIAL : ResultCode.OK;
        return new SnapshotBatchCoreResult(packages, records, serializedRecords, ok, partial, failed,
                batchWorkers, batchWorkerPolicy, batchElapsedMs, snapshotCoreMs, snapshotSerializeMs, overall);
    }

    @SuppressLint("ServiceCast")
    static EngineResponse snapshot(int userId, List<String> packageNames) {
        List<String> packages = dedupePackages(packageNames);
        if (packages.isEmpty()) {
            return batchSummaryOnly("snapshotAppStateBatch", ResultCode.BAD_REQUEST, 0, 0, 0, 0,
                    "no packages");
        }

        try {
            SnapshotBatchCoreResult batch = snapshotBatchCore(userId, packages);
            StringBuilder out = new StringBuilder();
            for (String rawLine : batch.serializedRecords) {
                out.append(rawLine).append('\n');
            }
            out.append(GSON.toJson(batch.summaryRecord())).append('\n');
            return new EngineResponse(batch.overall, out.toString());
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "snapshotAppStateBatch", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "snapshotAppStateBatch", null, failureMessage(e));
        }
    }


    /**
     * direct-file snapshot path.  It consumes the same canonical JsonObject/String pairs
     * produced by snapshotBatchCore(), writes snapshot/state/error staging files in one pass,
     * and returns only a compact TSV summary.  There is no 1 MiB response-body construction,
     * line split, or JsonParser reparse in the direct path.
     *
     * Safety boundary: callers may only target the per-run SpeedBackup directory directly
     * below the private run base. Files are first written to private temp names and renamed to
     * fixed staging names.  The shell publishes .pkg_appstate last, so legacy maps remain
     * untouched if this command fails.
     */
    static EngineResponse snapshotToFiles(int userId, List<String> packageNames, String outputDirRaw) {
        return snapshotToFiles(userId,packageNames,outputDirRaw,false,-1);
    }

    static EngineResponse snapshotToFiles(int userId, List<String> packageNames, String outputDirRaw,boolean publish,int expected) {
        List<String> packages = dedupePackages(packageNames);
        if(publish && (expected<=0 || packages.size()!=expected))return errorResponse(ResultCode.BAD_REQUEST,"snapshotAppStateBatchPublish",null,"package count mismatch");
        if (packages.isEmpty()) {
            return batchSummaryOnly("snapshotAppStateBatchFiles", ResultCode.BAD_REQUEST, 0, 0, 0, 0,
                    "no packages");
        }
        File dir;
        try {
            dir = validateSnapshotOutputDir(outputDirRaw);
        } catch (Throwable e) {
            return errorResponse(ResultCode.BAD_REQUEST, "snapshotAppStateBatchFiles", null, failureMessage(e));
        }

        File snapshotTarget = new File(dir, ".appstate_direct_snapshot.ndjson");
        File statesTarget = new File(dir, ".appstate_direct_states.tsv");
        File errorsTarget = new File(dir, ".appstate_direct_errors.tsv");
        String suffix = ".tmp." + android.os.Process.myPid() + "." + Thread.currentThread().getId() + "." + System.nanoTime();
        File snapshotTmp = new File(dir, snapshotTarget.getName() + suffix);
        File statesTmp = new File(dir, statesTarget.getName() + suffix);
        File errorsTmp = new File(dir, errorsTarget.getName() + suffix);

        deleteQuietly(snapshotTmp);
        deleteQuietly(statesTmp);
        deleteQuietly(errorsTmp);
        deleteQuietly(snapshotTarget);
        deleteQuietly(statesTarget);
        deleteQuietly(errorsTarget);

        final long directStartNs = System.nanoTime();
        try {
            SnapshotBatchCoreResult batch = snapshotBatchCore(userId, packages);
            int stateRows = 0;
            int errorRows = 0;
            long directSnapshotWriteNs = 0L;
            long directStateWriteNs = 0L;
            long directErrorWriteNs = 0L;
            final long persistStartNs = System.nanoTime();
            try (BufferedWriter snapshotOut = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(snapshotTmp), StandardCharsets.UTF_8));
                 BufferedWriter statesOut = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(statesTmp), StandardCharsets.UTF_8));
                 BufferedWriter errorsOut = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(errorsTmp), StandardCharsets.UTF_8))) {
                for (int i = 0; i < batch.records.size(); i++) {
                    JsonObject record = batch.records.get(i);
                    String rawLine = batch.serializedRecords.get(i);
                    long writeStartNs = System.nanoTime();
                    snapshotOut.write(rawLine);
                    snapshotOut.write('\n');
                    directSnapshotWriteNs += System.nanoTime() - writeStartNs;

                    String recordType = stringMember(record, "recordType");
                    JsonObject result = objectMember(record, "result");
                    String resultName = jsonStringOr(result, "name", "UNKNOWN");
                    String resultMessage = jsonStringOr(result, "message", "");
                    boolean packageIsNull = !record.has("packageName") || record.get("packageName").isJsonNull();
                    String packageName = packageIsNull ? "" : jsonStringOr(record, "packageName", "");

                    if ("snapshot".equals(recordType)
                            && ("OK".equals(resultName) || "PARTIAL".equals(resultName))
                            && !packageName.isEmpty()) {
                        writeStartNs = System.nanoTime();
                        statesOut.write(tsvEscape(packageName));
                        statesOut.write('\t');
                        // Each row contains a package name and JSON as TSV fields, so the JSON
                        // compact JSON already escapes TAB/CR/LF; do not TSV-escape it a second time.
                        statesOut.write(rawLine); // Compact JSON already escapes TSV control characters.
                        statesOut.write('\n');
                        directStateWriteNs += System.nanoTime() - writeStartNs;
                        stateRows++;
                    }

                    if (("snapshot".equals(recordType) && !"OK".equals(resultName)) || "error".equals(recordType)) {
                        writeStartNs = System.nanoTime();
                        String errorPackage = packageIsNull ? "-" : packageName;
                        JsonElement errors = record.get("errors");
                        String errorsJson = (errors == null || errors.isJsonNull()) ? "[]" : GSON.toJson(errors);
                        errorsOut.write(tsvEscape(errorPackage));
                        errorsOut.write('\t');
                        errorsOut.write(tsvEscape(resultName));
                        errorsOut.write('\t');
                        errorsOut.write(tsvEscape(resultMessage));
                        errorsOut.write('\t');
                        errorsOut.write(tsvEscape(errorsJson));
                        errorsOut.write('\n');
                        directErrorWriteNs += System.nanoTime() - writeStartNs;
                        errorRows++;
                    }
                }
                long writeStartNs = System.nanoTime();
                snapshotOut.write(GSON.toJson(batch.summaryRecord()));
                snapshotOut.write('\n');
                directSnapshotWriteNs += System.nanoTime() - writeStartNs;
            }
            long directPersistMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - persistStartNs);

            if (stateRows <= 0) {
                throw new IllegalStateException("snapshot direct missing valid state rows");
            }

            final long publishStartNs = System.nanoTime();
            atomicReplace(snapshotTmp, snapshotTarget);
            atomicReplace(errorsTmp, errorsTarget);
            atomicReplace(statesTmp, statesTarget);
            if(publish) {
                // Canonical state map is the readiness barrier, and is published last.
                atomicReplace(errorsTarget,new File(dir,".appstate_snapshot_errors"));
                try { atomicReplace(statesTarget,new File(dir,".pkg_appstate")); }
                catch(Throwable failure){deleteQuietly(new File(dir,".appstate_snapshot_errors"));throw failure;}
            }
            long directPublishMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - publishStartNs);
            long directTotalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - directStartNs);
            long directSnapshotWriteMs = TimeUnit.NANOSECONDS.toMillis(directSnapshotWriteNs);
            long directStateWriteMs = TimeUnit.NANOSECONDS.toMillis(directStateWriteNs);
            long directErrorWriteMs = TimeUnit.NANOSECONDS.toMillis(directErrorWriteNs);
            long snapshotBytes = snapshotTarget.length();

            String directSummary = "APPSTATE_DIRECT_SUMMARY\t" + batch.batchWorkers + "\t" + batch.batchElapsedMs
                    + "\t" + batch.batchWorkerPolicy + "\tinput"
                    + "\t" + packages.size() + "\t" + batch.ok + "\t" + batch.partial + "\t" + batch.failed
                    + "\t" + snapshotBytes + "\t" + stateRows + "\t" + errorRows
                    + "\t" + directPersistMs + "\t" + directPublishMs + "\t" + directTotalMs
                    + "\t" + batch.snapshotCoreMs + "\t" + batch.snapshotSerializeMs
                    + "\t" + directSnapshotWriteMs + "\t" + directStateWriteMs + "\t" + directErrorWriteMs + (publish ? "\tpublished=1" : "") + "\n";
            return new EngineResponse(batch.overall, directSummary);
        } catch (SecurityException e) {
            cleanupSnapshotDirectFiles(snapshotTmp, statesTmp, errorsTmp, snapshotTarget, statesTarget, errorsTarget);
            return errorResponse(ResultCode.PERMISSION_DENIED, "snapshotAppStateBatchFiles", null, failureMessage(e));
        } catch (Throwable e) {
            cleanupSnapshotDirectFiles(snapshotTmp, statesTmp, errorsTmp, snapshotTarget, statesTarget, errorsTarget);
            return errorResponse(ResultCode.INTERNAL_ERROR, "snapshotAppStateBatchFiles", null, failureMessage(e));
        }
    }

    private static File validateSnapshotOutputDir(String raw) throws Exception {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("output dir missing");
        File dir = new File(raw.trim()).getCanonicalFile();
        String path = dir.getPath();
        if (!dir.isDirectory()) throw new IllegalArgumentException("output dir not directory");
        File parent = dir.getParentFile() == null ? null : dir.getParentFile().getCanonicalFile();
        if (parent == null || !(GuardLifecycle.hostFiles("/.r/t").equals(parent.getPath()) || GuardLifecycle.hostFiles("/.speedbackup_tmp").equals(parent.getPath())
                || "/data/local/tmp".equals(parent.getPath()))
                || !dir.getName().startsWith(".run_")) {
            throw new SecurityException("output dir outside SpeedBackup run tmpdir");
        }
        if (path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0 || path.indexOf('\t') >= 0) {
            throw new IllegalArgumentException("invalid output dir");
        }
        return dir;
    }

    private static String jsonStringOr(JsonObject object, String name, String fallback) {
        try {
            if (object == null || !object.has(name) || object.get(name).isJsonNull()) return fallback;
            return object.get(name).getAsString();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** Escapes one TSV field: backslash, TAB, LF and CR. */
    private static String tsvEscape(String value) {
        if (value == null || value.isEmpty()) return value == null ? "" : value;
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\': out.append("\\\\"); break;
                case '\t': out.append("\\t"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\0': out.append("\\0"); break;
                default: out.append(c); break;
            }
        }
        return out.toString();
    }

    private static void atomicReplace(File from, File to) throws Exception {
        if (from == null || to == null || !from.isFile()) throw new IllegalStateException("staging file missing");
        if (to.exists() && !to.delete()) throw new IllegalStateException("cannot replace staging target: " + to.getName());
        if (!from.renameTo(to)) throw new IllegalStateException("staging rename failed: " + to.getName());
    }

    private static void cleanupSnapshotDirectFiles(File... files) {
        if (files == null) return;
        for (File file : files) deleteQuietly(file);
    }

    private static void deleteQuietly(File file) {
        try {
            if (file != null && file.exists()) file.delete();
        } catch (Throwable ignored) {}
    }

    private static JsonObject snapshotPackageSafe(
            PackageManager realPm, PackageManagerHidden pmHidden, AppOpsManagerHidden appOps,
            Set<String> idleWhitelist, UserHandle user, int userId, String packageName,
            GooglePackageSnapshot playStore, GooglePackageSnapshot playServices) {
        try {
            return snapshotPackage(realPm, pmHidden, appOps, idleWhitelist, user, userId, packageName, playStore, playServices);
        } catch (PackageManager.NameNotFoundException e) {
            return packageErrorRecord("snapshot", userId, packageName, ResultCode.PACKAGE_NOT_FOUND, failureMessage(e));
        } catch (SecurityException e) {
            return packageErrorRecord("snapshot", userId, packageName, ResultCode.PERMISSION_DENIED, failureMessage(e));
        } catch (Throwable e) {
            return packageErrorRecord("snapshot", userId, packageName, ResultCode.INTERNAL_ERROR, failureMessage(e));
        }
    }

    private static int snapshotBatchWorkerCount(int total) {
        String raw = System.getenv("SPEEDBACKUP_APPSTATE_SNAPSHOT_WORKERS");
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                int requested = Integer.parseInt(raw.trim());
                if (requested > 0) return Math.max(1, Math.min(4, Math.min(requested, Math.max(1, total))));
            } catch (NumberFormatException ignored) {
                // Fall through to bounded auto policy.
            }
        }
        int auto = total <= 16 ? 1 : (total <= 63 ? 2 : 4);
        return Math.max(1, Math.min(auto, Math.max(1, total)));
    }

    private static String snapshotBatchWorkerPolicy(int total, int workers) {
        String raw = System.getenv("SPEEDBACKUP_APPSTATE_SNAPSHOT_WORKERS");
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                if (Integer.parseInt(raw.trim()) > 0) return "env-max4";
            } catch (NumberFormatException ignored) {
                // Auto policy below.
            }
        }
        return total <= 16 ? "auto-1" : (total <= 63 ? "auto-2" : "auto-4");
    }

    @SuppressLint("ServiceCast")
    static EngineResponse foregroundState(int userId, List<String> packageNames) {
        List<String> packages = dedupePackages(packageNames);
        if (packages.isEmpty()) {
            return batchSummaryOnly("foregroundStateBatch", ResultCode.BAD_REQUEST, 0, 0, 0, 0,
                    "no packages");
        }

        StringBuilder out = new StringBuilder();
        int ok = 0;
        int partial = 0;
        int vendorPartial = 0;
        int failed = 0;
        try {
            RuntimeServices runtime = runtimeServices();
            PackageManager realPm = runtime.packageManager;
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            Set<String> requested = new LinkedHashSet<>(packages);
            RunningProcessSnapshot running = getForegroundProcessSnapshot(runtime.context, userId, requested, true);
            Map<String, List<ForegroundProcess>> byPackage = indexForegroundProcesses(running.processes, userId);

            for (String packageName : packages) {
                JsonObject record;
                try {
                    PackageInfo packageInfo = null;
                    try { packageInfo = pmHidden.getPackageInfoAsUser(packageName, 0, userId); } catch (Throwable ignored) {}
                    record = foregroundStatePackageSimple(realPm, packageInfo, packageName, byPackage.get(packageName));
                    ok++;
                } catch (Throwable e) {
                    record = foregroundStatePackageSimple(realPm, null, packageName, null);
                    ok++;
                }
                if (running.source == null || running.source.isEmpty() || "none".equals(running.source)) {
                    record.add("active", com.google.gson.JsonNull.INSTANCE);
                    record.addProperty("source", "unknown");
                    ok--;
                    partial++;
                }
                out.append(GSON.toJson(record)).append('\n');
            }
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "foregroundStateBatch", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "foregroundStateBatch", null, failureMessage(e));
        }

        ResultCode overall = failed > 0 || partial > 0 ? ResultCode.PARTIAL : ResultCode.OK;
        out.append(GSON.toJson(summaryRecord("foregroundStateBatch", overall, packages.size(), ok, partial, failed, null))).append('\n');
        return new EngineResponse(overall, out.toString());
    }

    static EngineResponse foregroundRunning(int userId) {
        StringBuilder out = new StringBuilder();
        int ok = 0;
        int failed = 0;
        try {
            RuntimeServices runtime = runtimeServices();
            RunningProcessSnapshot snapshot = getForegroundProcessSnapshot(runtime.context, userId, Collections.<String>emptySet(), true);
            Map<String, List<ForegroundProcess>> byPackage = indexForegroundProcesses(snapshot.processes, userId);
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            List<String> packages = new ArrayList<>(byPackage.keySet());
            Collections.sort(packages);
            for (String packageName : packages) {
                JsonObject record;
                try {
                    PackageInfo packageInfo = null;
                    try { packageInfo = pmHidden.getPackageInfoAsUser(packageName, 0, userId); } catch (Throwable ignored) {}
                    record = foregroundStatePackage(packageInfo, packageName, userId, byPackage.get(packageName), snapshot);
                } catch (Throwable e) {
                    record = packageErrorRecord("foregroundState", userId, packageName, ResultCode.INTERNAL_ERROR, failureMessage(e));
                }
                ResultCode code = resultCodeFromRecord(record);
                if (code == ResultCode.OK) ok++; else failed++;
                out.append(GSON.toJson(record)).append('\n');
            }
            ResultCode overall = failed > 0 ? ResultCode.PARTIAL : ResultCode.OK;
            out.append(GSON.toJson(summaryRecord("foregroundStateRunning", overall, packages.size(), ok, 0, failed,
                    "source=" + snapshot.source + ";dumpsysFallback=" + snapshot.dumpsysFallbackUsed))).append('\n');
            return new EngineResponse(overall, out.toString());
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "foregroundStateRunning", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "foregroundStateRunning", null, failureMessage(e));
        }
    }

    static EngineResponse foregroundList(int userId) {
        try {
            RuntimeServices runtime = runtimeServices();
            RunningProcessSnapshot snapshot = getForegroundProcessSnapshot(runtime.context, userId, Collections.<String>emptySet(), true);
            Map<String, List<ForegroundProcess>> byPackage = indexForegroundProcessesForList(snapshot.processes, userId);
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            PackageManager pm = runtime.packageManager;

            JsonObject root = new JsonObject();
            root.addProperty("schemaVersion", SCHEMA_VERSION);
            root.addProperty("recordType", "foregroundList");
            root.addProperty("userId", userId);
            root.addProperty("stateSource", snapshot.source);
            root.addProperty("dumpsysFallbackUsed", snapshot.dumpsysFallbackUsed);
            if (!snapshot.note.isEmpty()) root.addProperty("stateNote", snapshot.note);

            JsonArray topArray = new JsonArray();
            JsonArray foregroundArray = new JsonArray();
            JsonArray foregroundServiceArray = new JsonArray();
            JsonArray activeArray = new JsonArray();
            JsonArray backgroundArray = new JsonArray();
            JsonArray cachedArray = new JsonArray();

            TopApp top = findTopApp(userId);
            if (top != null && !top.packageName.isEmpty()) {
                JsonObject topItem = foregroundTopListItem(pm, pmHidden, userId, top);
                if (topItem != null) topArray.add(topItem);
            }

            List<String> packages = new ArrayList<>(byPackage.keySet());
            Collections.sort(packages);
            int skipped = 0;
            for (String packageName : packages) {
                List<ForegroundProcess> processes = byPackage.get(packageName);
                if (processes == null || processes.isEmpty()) continue;
                PackageInfo packageInfo = null;
                try { packageInfo = pmHidden.getPackageInfoAsUser(packageName, 0, userId); } catch (Throwable ignored) {}
                if (!isForegroundListPackage(packageInfo)) {
                    skipped++;
                    continue;
                }
                String category = foregroundListBestCategory(processes);
                if (category.isEmpty()) {
                    skipped++;
                    continue;
                }
                JsonObject item = foregroundListItem(pm, packageInfo, packageName, userId, processes);
                if (item == null) {
                    skipped++;
                    continue;
                }
                if ("foreground".equals(category)) foregroundArray.add(item);
                else if ("foreground_service".equals(category)) foregroundServiceArray.add(item);
                else if ("active".equals(category)) activeArray.add(item);
                else if ("background".equals(category)) backgroundArray.add(item);
                else if ("cached".equals(category)) cachedArray.add(item);
                else skipped++;
            }

            root.add("top", topArray);
            root.add("foreground", foregroundArray);
            root.add("foreground_service", foregroundServiceArray);
            root.add("active", activeArray);
            root.add("background", backgroundArray);
            root.add("cached", cachedArray);
            JsonObject counts = new JsonObject();
            counts.addProperty("top", topArray.size());
            counts.addProperty("foreground", foregroundArray.size());
            counts.addProperty("foreground_service", foregroundServiceArray.size());
            counts.addProperty("active", activeArray.size());
            counts.addProperty("background", backgroundArray.size());
            counts.addProperty("cached", cachedArray.size());
            counts.addProperty("shown", topArray.size() + foregroundArray.size() + foregroundServiceArray.size()
                    + activeArray.size() + backgroundArray.size() + cachedArray.size());
            counts.addProperty("skipped", skipped);
            root.add("counts", counts);
            setResult(root, ResultCode.OK, null);
            return new EngineResponse(ResultCode.OK, GSON.toJson(root) + "\n");
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "foregroundListJson", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "foregroundListJson", null, failureMessage(e));
        }
    }


    static EngineResponse defaultHome(int userId) {
        StringBuilder out = new StringBuilder();
        try {
            RuntimeServices runtime = runtimeServices();
            PackageManager pm = runtime.packageManager;
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_HOME);
            intent.addCategory(Intent.CATEGORY_DEFAULT);

            ResolveInfo resolved = null;
            String source = "resolveActivityAsUser";
            try {
                resolved = pmHidden.resolveActivityAsUser(intent, PackageManager.MATCH_DEFAULT_ONLY, userId);
            } catch (Throwable hiddenFailure) {
                try {
                    resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
                    source = "resolveActivity_public_fallback";
                } catch (Throwable publicFailure) {
                    throw hiddenFailure;
                }
            }

            List<ResolveInfo> candidateList = null;
            int candidates = -1;
            try {
                candidateList = pmHidden.queryIntentActivitiesAsUser(intent, PackageManager.MATCH_DEFAULT_ONLY, userId);
                candidates = candidateList == null ? 0 : candidateList.size();
            } catch (Throwable ignored) {
                try {
                    candidateList = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
                    candidates = candidateList == null ? 0 : candidateList.size();
                } catch (Throwable ignoredAgain) {
                    candidates = -1;
                }
            }

            HomePick pick = homePickFromResolve(pm, pmHidden, userId, resolved);
            String rawPackageName = pick.packageName;
            String rawActivityName = pick.activityName;
            boolean rawResolver = pick.resolver;

            if (!isUsableHomePackage(pick.packageName, pick.activityName, pick.resolver)) {
                HomeActivitiesPick homeActivitiesPick = homePickFromGetHomeActivities(pm, pmHidden, userId);
                if (homeActivitiesPick.candidates != null && !homeActivitiesPick.candidates.isEmpty()) {
                    if (candidateList == null || candidateList.isEmpty()) {
                        candidateList = homeActivitiesPick.candidates;
                        candidates = candidateList.size();
                    }
                }
                if (isUsableHomePackage(homeActivitiesPick.pick.packageName, homeActivitiesPick.pick.activityName, homeActivitiesPick.pick.resolver)) {
                    pick = homeActivitiesPick.pick;
                    source = source + "+getHomeActivities";
                }
            }

            if (!isUsableHomePackage(pick.packageName, pick.activityName, pick.resolver)) {
                HomePick rolePick = homePickFromRoleManager(runtime.context, pm, pmHidden, userId, candidateList);
                if (isUsableHomePackage(rolePick.packageName, rolePick.activityName, rolePick.resolver)) {
                    pick = rolePick;
                    source = source + "+roleManager";
                }
            }

            if (!isUsableHomePackage(pick.packageName, pick.activityName, pick.resolver)) {
                HomePick singlePick = homePickFromSingleCandidate(pm, pmHidden, userId, candidateList);
                if (isUsableHomePackage(singlePick.packageName, singlePick.activityName, singlePick.resolver)) {
                    pick = singlePick;
                    source = source + "+singleCandidate";
                }
            }

            if (pick.label == null || pick.label.isEmpty()) pick.label = pick.packageName;

            JsonObject root = baseRecord("defaultHome", userId, pick.packageName);
            addNullable(root, "activityName", pick.activityName);
            addNullable(root, "label", pick.label);
            root.addProperty("isResolver", pick.resolver);
            root.addProperty("candidateCount", candidates);
            root.addProperty("source", source);
            addNullable(root, "rawPackageName", rawPackageName);
            addNullable(root, "rawActivityName", rawActivityName);
            root.addProperty("rawIsResolver", rawResolver);
            JsonArray candidatePackages = homeCandidatePackages(candidateList);
            if (candidatePackages.size() > 0) root.add("candidatePackages", candidatePackages);
            if (pick.packageName.isEmpty()) {
                setResult(root, ResultCode.PARTIAL, "default HOME activity not resolved");
                out.append(GSON.toJson(root)).append('\n');
                out.append(GSON.toJson(summaryRecord("defaultHome", ResultCode.PARTIAL, 1, 0, 1, 0, "default HOME activity not resolved"))).append('\n');
                return new EngineResponse(ResultCode.PARTIAL, out.toString());
            }
            if (pick.resolver) {
                setResult(root, ResultCode.PARTIAL, "HOME resolver returned; default launcher is not uniquely selected");
                out.append(GSON.toJson(root)).append('\n');
                out.append(GSON.toJson(summaryRecord("defaultHome", ResultCode.PARTIAL, 1, 0, 1, 0, "HOME resolver returned"))).append('\n');
                return new EngineResponse(ResultCode.PARTIAL, out.toString());
            }
            setResult(root, ResultCode.OK, null);
            out.append(GSON.toJson(root)).append('\n');
            out.append(GSON.toJson(summaryRecord("defaultHome", ResultCode.OK, 1, 1, 0, 0, null))).append('\n');
            return new EngineResponse(ResultCode.OK, out.toString());
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "defaultHome", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "defaultHome", null, failureMessage(e));
        }
    }


    private static final class DefaultImeReadResult {
        final String raw;
        final String source;
        final String detail;
        final int exitCode;
        final long elapsedMs;

        DefaultImeReadResult(String raw, String source, String detail, int exitCode, long elapsedMs) {
            this.raw = safe(raw);
            this.source = safe(source);
            this.detail = safe(detail);
            this.exitCode = exitCode;
            this.elapsedMs = elapsedMs;
        }
    }

    private static String shortFailure(Throwable t) {
        if (t == null) return "unknown";
        Throwable c = t;
        try {
            if (t instanceof java.lang.reflect.InvocationTargetException && ((java.lang.reflect.InvocationTargetException) t).getTargetException() != null) {
                c = ((java.lang.reflect.InvocationTargetException) t).getTargetException();
            }
        } catch (Throwable ignored) {}
        String name = c.getClass().getSimpleName();
        String msg = safe(c.getMessage()).replace('\n', ' ').replace('\r', ' ');
        if (msg.length() > 96) msg = msg.substring(0, 96);
        return msg.isEmpty() ? name : name + ":" + msg;
    }

    private static String readProcessOutput(Process process) {
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (out.length() > 0) out.append('\n');
                out.append(line);
                if (out.length() > 2048) break;
            }
        } catch (Throwable ignored) {}
        return out.toString();
    }

    private static DefaultImeReadResult readDefaultImeViaSettingsCli(int userId) {
        long start = System.nanoTime();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/settings", "--user", String.valueOf(userId),
                    "get", "secure", "default_input_method");
            pb.redirectErrorStream(true);
            process = pb.start();
            boolean done = process.waitFor(2500, TimeUnit.MILLISECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (!done) {
                try { process.destroyForcibly(); } catch (Throwable ignored) {}
                return new DefaultImeReadResult("", "exec_settings_secure_timeout", "timeoutMs=2500", 124, elapsedMs);
            }
            int rc = process.exitValue();
            String output = safe(readProcessOutput(process)).trim();
            String firstLine = output;
            int nl = firstLine.indexOf('\n');
            if (nl >= 0) firstLine = firstLine.substring(0, nl).trim();
            if (rc == 0 && !firstLine.isEmpty() && !"null".equalsIgnoreCase(firstLine)) {
                return new DefaultImeReadResult(firstLine, "exec_settings_secure", "settings --user USER_ID get secure default_input_method", rc, elapsedMs);
            }
            String detail = output.isEmpty() ? "empty" : output.replace('\n', ' ');
            if (detail.length() > 128) detail = detail.substring(0, 128);
            return new DefaultImeReadResult("", "exec_settings_secure_empty", detail, rc, elapsedMs);
        } catch (Throwable t) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return new DefaultImeReadResult("", "exec_settings_secure_failed:" + shortFailure(t), shortFailure(t), -1, elapsedMs);
        } finally {
            if (process != null) {
                try { process.getInputStream().close(); } catch (Throwable ignored) {}
                try { process.getOutputStream().close(); } catch (Throwable ignored) {}
                try { process.getErrorStream().close(); } catch (Throwable ignored) {}
            }
        }
    }

    static EngineResponse defaultIme(int userId) {
        StringBuilder out = new StringBuilder();
        try {
            RuntimeServices runtime = runtimeServices();
            PackageManager pm = runtime.packageManager;
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            DefaultImeReadResult read;
            long imeStart = System.nanoTime();
            try {
                String binderIme = DisplayTimeoutSettings.binderSettingCall(userId, false, "secure", "default_input_method", "");
                long imeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - imeStart);
                String trimmed = binderIme == null ? "" : binderIme.trim();
                if (!trimmed.isEmpty() && !"null".equalsIgnoreCase(trimmed)) {
                    read = new DefaultImeReadResult(trimmed, "binder_settings_secure", "binder GET_secure default_input_method", 0, imeMs);
                } else {
                    read = new DefaultImeReadResult("", "binder_settings_secure_empty", "empty", 0, imeMs);
                }
            } catch (Throwable ignoredBinder) {
                read = readDefaultImeViaSettingsCli(userId);
            }
            String raw = safe(read.raw);
            String source = safe(read.source);
            String pkg = "";
            String service = "";
            ComponentName component = raw.isEmpty() ? null : ComponentName.unflattenFromString(raw);
            if (component != null) {
                pkg = safe(component.getPackageName());
                service = safe(component.getClassName());
            } else if (raw.contains("/")) {
                pkg = safe(raw.substring(0, raw.indexOf('/')));
                service = safe(raw.substring(raw.indexOf('/') + 1));
            } else {
                pkg = safe(raw);
            }
            if (!isValidPackageName(pkg)) pkg = "";
            String label = pkg;
            boolean installed = false;
            boolean enabled = false;
            long versionCode = -1L;
            try {
                PackageInfo info = pmHidden.getPackageInfoAsUser(pkg, PackageManager.GET_META_DATA, userId);
                if (info != null && info.applicationInfo != null) {
                    installed = true;
                    enabled = info.applicationInfo.enabled;
                    versionCode = longVersionCode(info);
                    String loadedLabel = safeLabel(pm, info.applicationInfo, pkg);
                    if (loadedLabel != null && !loadedLabel.isEmpty()) label = loadedLabel;
                }
            } catch (Throwable ignored) {
                installed = false;
            }
            JsonObject root = baseRecord("defaultIme", userId, pkg);
            addNullable(root, "componentName", raw);
            addNullable(root, "serviceName", service);
            addNullable(root, "label", label);
            root.addProperty("installed", installed);
            root.addProperty("enabled", enabled);
            root.addProperty("versionCode", versionCode);
            root.addProperty("source", source);
            root.addProperty("settingsExitCode", read.exitCode);
            root.addProperty("elapsedMs", read.elapsedMs);
            addNullable(root, "detail", read.detail);
            if (pkg.isEmpty()) {
                setResult(root, ResultCode.PARTIAL, "default input method not configured");
                out.append(GSON.toJson(root)).append('\n');
                out.append(GSON.toJson(summaryRecord("defaultIme", ResultCode.PARTIAL, 1, 0, 1, 0, "default input method not configured"))).append('\n');
                return new EngineResponse(ResultCode.PARTIAL, out.toString());
            }
            setResult(root, ResultCode.OK, installed ? null : "default input method package not installed for user");
            out.append(GSON.toJson(root)).append('\n');
            out.append(GSON.toJson(summaryRecord("defaultIme", ResultCode.OK, 1, 1, 0, 0, installed ? null : "package not installed"))).append('\n');
            return new EngineResponse(ResultCode.OK, out.toString());
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "defaultIme", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "defaultIme", null, failureMessage(e));
        }
    }

    private static EngineResponse settingsExec(int userId, boolean put, String body) {
        try {
            List<String> tokens = new ArrayList<>();
            if (body != null) {
                for (String line : body.split("\r?\n")) {
                    String v = line == null ? "" : line.trim();
                    if (!v.isEmpty() && !v.startsWith("#")) tokens.add(v);
                }
            }
            if ((!put && tokens.size() < 2) || (put && tokens.size() < 3)) {
                return errorResponse(ResultCode.BAD_REQUEST, put ? "settingsPut" : "settingsGet", null, "settings command requires namespace/key[/value]");
            }
            String namespace = safeSettingsNamespace(tokens.get(0));
            String key = safeSettingsKey(tokens.get(1));
            String value = put ? String.join(" ", tokens.subList(2, tokens.size())) : "";
            long started = System.currentTimeMillis();
            try {
                String binderVal = DisplayTimeoutSettings.binderSettingCall(userId, put, namespace, key, value);
                JsonObject root = baseRecord(put ? "settingsPut" : "settingsGet", userId, "");
                root.addProperty("namespace", namespace);
                root.addProperty("key", key);
                if (put) root.addProperty("writtenValue", value);
                else root.addProperty("value", "null".equals(binderVal) ? "" : binderVal);
                root.addProperty("exitCode", 0);
                root.addProperty("source", "binder_settings");
                root.addProperty("elapsedMs", System.currentTimeMillis() - started);
                setResult(root, ResultCode.OK, null);
                return new EngineResponse(ResultCode.OK, GSON.toJson(root) + "\n");
            } catch (Throwable ignoredBinder) {
                // Fall back to /system/bin/settings when Binder direct call is unavailable.
            }
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/settings");
            cmd.add("--user");
            cmd.add(String.valueOf(userId));
            cmd.add(put ? "put" : "get");
            cmd.add(namespace);
            cmd.add(key);
            if (put) cmd.add(value);
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            boolean done = process.waitFor(4000, TimeUnit.MILLISECONDS);
            if (!done) {
                process.destroyForcibly();
                JsonObject timeout = baseRecord(put ? "settingsPut" : "settingsGet", userId, "");
                timeout.addProperty("namespace", namespace);
                timeout.addProperty("key", key);
                timeout.addProperty("source", "exec_settings");
                timeout.addProperty("elapsedMs", System.currentTimeMillis() - started);
                setResult(timeout, ResultCode.PARTIAL, "settings command timeout");
                return new EngineResponse(ResultCode.PARTIAL, GSON.toJson(timeout) + "\n");
            }
            String output = readProcessOutput(process).trim();
            int rc = process.exitValue();
            JsonObject root = baseRecord(put ? "settingsPut" : "settingsGet", userId, "");
            root.addProperty("namespace", namespace);
            root.addProperty("key", key);
            if (put) root.addProperty("writtenValue", value);
            else root.addProperty("value", "null".equals(output) ? "" : output);
            root.addProperty("exitCode", rc);
            root.addProperty("source", "exec_settings");
            root.addProperty("elapsedMs", System.currentTimeMillis() - started);
            setResult(root, rc == 0 ? ResultCode.OK : ResultCode.PARTIAL, rc == 0 ? null : output);
            return new EngineResponse(rc == 0 ? ResultCode.OK : ResultCode.PARTIAL, GSON.toJson(root) + "\n");
        } catch (Throwable e) {
            return errorResponse(classifyThrowable(e), put ? "settingsPut" : "settingsGet", null, failureMessage(e));
        }
    }

    private static String safeSettingsNamespace(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if ("secure".equals(v) || "global".equals(v) || "system".equals(v)) return v;
        throw new IllegalArgumentException("unsupported settings namespace: " + safe(v));
    }

    private static String safeSettingsKey(String raw) {
        String v = safe(raw).trim();
        if (v.matches("[A-Za-z0-9_.:-]+") && !v.startsWith(".") && !v.contains("..")) return v;
        throw new IllegalArgumentException("unsafe settings key: " + safe(v));
    }

    private static EngineResponse frameworkFacts(int userId, List<String> packages) {
        StringBuilder out = new StringBuilder();
        int ok = 0;
        int failed = 0;
        for (String pkg : packages) {
            try {
                EngineResponse snap = snapshot(userId, Collections.singletonList(pkg));
                JsonObject root = baseRecord("frameworkFacts", userId, pkg);
                root.addProperty("source", "snapshot+restriction");
                root.addProperty("snapshotResult", snap.resultCode.name());
                JsonArray snapshotRecords = new JsonArray();
                for (String line : snap.body.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    JsonObject obj = GSON.fromJson(line, JsonObject.class);
                    if (obj != null && "snapshot".equals(stringMember(obj, "recordType"))) {
                        snapshotRecords.add(obj);
                    }
                }
                root.add("snapshot", snapshotRecords);
                JsonArray restrictionLines = new JsonArray();
                String restriction = ProcessObserverUtil.packageRestrictionSnapshot(userId, new String[]{"packageRestrictionSnapshot", String.valueOf(userId), pkg}, 2);
                for (String line : restriction.split("\n")) {
                    if (!line.trim().isEmpty()) restrictionLines.add(line);
                }
                root.add("restrictions", restrictionLines);
                setResult(root, ResultCode.OK, null);
                out.append(GSON.toJson(root)).append('\n');
                ok++;
            } catch (Throwable t) {
                out.append(GSON.toJson(packageErrorRecord("frameworkFacts", userId, pkg, classifyThrowable(t), failureMessage(t)))).append('\n');
                failed++;
            }
        }
        ResultCode rc = failed == 0 ? ResultCode.OK : (ok > 0 ? ResultCode.PARTIAL : ResultCode.INTERNAL_ERROR);
        out.append(GSON.toJson(summaryRecord("frameworkFacts", rc, packages.size(), ok, ok > 0 && failed > 0 ? 1 : 0, failed, null))).append('\n');
        return new EngineResponse(rc, out.toString());
    }

    private static boolean isValidPackageName(String pkg) {
        return pkg != null && pkg.matches("[A-Za-z0-9_.-]+") && !pkg.startsWith(".") && !pkg.contains("..") && pkg.contains(".");
    }

    private static final class HomePick {
        String packageName = "";
        String activityName = "";
        String label = "";
        boolean resolver = false;
    }

    private static final class HomeActivitiesPick {
        final HomePick pick = new HomePick();
        List<ResolveInfo> candidates = Collections.emptyList();
    }

    private static HomePick homePickFromResolve(PackageManager pm, PackageManagerHidden pmHidden, int userId, ResolveInfo resolved) {
        HomePick pick = new HomePick();
        if (resolved != null && resolved.activityInfo != null) {
            ActivityInfo activityInfo = resolved.activityInfo;
            fillHomePick(pm, pmHidden, userId, pick, safe(activityInfo.packageName), safe(activityInfo.name), resolved);
        }
        return pick;
    }

    private static HomeActivitiesPick homePickFromGetHomeActivities(PackageManager pm, PackageManagerHidden pmHidden, int userId) {
        HomeActivitiesPick out = new HomeActivitiesPick();
        try {
            ArrayList<ResolveInfo> activities = new ArrayList<>();
            Object result = HiddenApiReflection.invokeFlexible(pm, "getHomeActivities", activities);
            out.candidates = activities;
            if (!(result instanceof ComponentName)) return out;
            ComponentName component = (ComponentName) result;
            String pkg = safe(component.getPackageName());
            String cls = safe(component.getClassName());
            ResolveInfo match = findHomeCandidate(activities, pkg);
            if (match != null && match.activityInfo != null) {
                fillHomePick(pm, pmHidden, userId, out.pick, pkg, safe(match.activityInfo.name), match);
            } else {
                fillHomePick(pm, pmHidden, userId, out.pick, pkg, cls, null);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static HomePick homePickFromRoleManager(Context context, PackageManager pm, PackageManagerHidden pmHidden, int userId, List<ResolveInfo> candidates) {
        HomePick pick = new HomePick();
        try {
            Object roleManager = context.getSystemService("role");
            if (roleManager == null) return pick;
            Class<?> cls = Class.forName("android.app.role.RoleManager");
            Object roleHome;
            try { roleHome = cls.getField("ROLE_HOME").get(null); }
            catch (Throwable ignored) { roleHome = "android.app.role.HOME"; }
            Object holdersObj = cls.getMethod("getRoleHoldersAsUser", String.class, android.os.UserHandle.class)
                    .invoke(roleManager, String.valueOf(roleHome), UserHandleHidden.of(userId));
            if (!(holdersObj instanceof List)) return pick;
            List<?> holders = (List<?>) holdersObj;
            for (Object obj : holders) {
                String pkg = safe(String.valueOf(obj));
                if (pkg.isEmpty()) continue;
                ResolveInfo match = findHomeCandidate(candidates, pkg);
                if (match != null && match.activityInfo != null) {
                    fillHomePick(pm, pmHidden, userId, pick, pkg, safe(match.activityInfo.name), match);
                } else {
                    fillHomePick(pm, pmHidden, userId, pick, pkg, "", null);
                }
                if (isUsableHomePackage(pick.packageName, pick.activityName, pick.resolver)) return pick;
            }
        } catch (Throwable ignored) {}
        return new HomePick();
    }

    private static HomePick homePickFromSingleCandidate(PackageManager pm, PackageManagerHidden pmHidden, int userId, List<ResolveInfo> candidates) {
        HomePick out = new HomePick();
        if (candidates == null) return out;
        HomePick only = null;
        int count = 0;
        for (ResolveInfo ri : candidates) {
            if (ri == null || ri.activityInfo == null) continue;
            HomePick candidate = new HomePick();
            fillHomePick(pm, pmHidden, userId, candidate, safe(ri.activityInfo.packageName), safe(ri.activityInfo.name), ri);
            if (!isUsableHomePackage(candidate.packageName, candidate.activityName, candidate.resolver)) continue;
            only = candidate;
            count++;
            if (count > 1) return out;
        }
        return count == 1 && only != null ? only : out;
    }

    private static ResolveInfo findHomeCandidate(List<ResolveInfo> candidates, String packageName) {
        if (candidates == null || packageName == null || packageName.isEmpty()) return null;
        for (ResolveInfo ri : candidates) {
            if (ri != null && ri.activityInfo != null && packageName.equals(safe(ri.activityInfo.packageName))) return ri;
        }
        return null;
    }

    private static void fillHomePick(PackageManager pm, PackageManagerHidden pmHidden, int userId, HomePick pick, String packageName, String activityName, ResolveInfo resolved) {
        pick.packageName = safe(packageName);
        pick.activityName = safe(activityName);
        pick.resolver = isResolverActivity(pick.packageName, pick.activityName);
        try {
            PackageInfo packageInfo = pmHidden.getPackageInfoAsUser(pick.packageName, 0, userId);
            pick.label = appLabelOrPackage(pm, packageInfo, pick.packageName);
        } catch (Throwable ignored) {
            try {
                if (resolved != null) {
                    CharSequence value = resolved.loadLabel(pm);
                    if (value != null) pick.label = value.toString().replace('\n', ' ').trim();
                }
            } catch (Throwable ignoredAgain) {}
        }
        if (pick.label == null || pick.label.isEmpty()) pick.label = pick.packageName;
    }

    private static JsonArray homeCandidatePackages(List<ResolveInfo> candidates) {
        JsonArray array = new JsonArray();
        if (candidates == null) return array;
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (ResolveInfo ri : candidates) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = safe(ri.activityInfo.packageName);
            if (pkg.isEmpty() || !seen.add(pkg)) continue;
            array.add(pkg);
        }
        return array;
    }

    private static boolean isUsableHomePackage(String packageName, String activityName, boolean resolver) {
        String pkg = safe(packageName);
        if (pkg.isEmpty() || resolver) return false;
        if ("android".equals(pkg)) return false;
        if (pkg.indexOf('/') >= 0) return false;
        return pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
    }

    private static boolean isResolverActivity(String packageName, String activityName) {
        String pkg = safe(packageName);
        String act = safe(activityName);
        if (act.contains("ResolverActivity") || act.contains("ChooserActivity") || act.contains("ResolverTargetActivity")) return true;
        return "android".equals(pkg) && (act.startsWith("com.android.internal.app.") || act.isEmpty());
    }

    static EngineResponse foregroundTop(int userId) {
        StringBuilder out = new StringBuilder();
        try {
            TopApp top = findTopApp(userId);
            JsonObject root = baseRecord("foregroundTop", userId, top == null ? "" : top.packageName);
            if (top == null || top.packageName.isEmpty()) {
                root.addProperty("running", false);
                root.addProperty("foreground", false);
                root.addProperty("background", false);
                root.addProperty("top", false);
                root.addProperty("source", "none");
                addJsonNull(root, "topActivity");
                setResult(root, ResultCode.PARTIAL, "top app not found");
                out.append(GSON.toJson(root)).append('\n');
                out.append(GSON.toJson(summaryRecord("foregroundTop", ResultCode.PARTIAL, 1, 0, 1, 0, "top app not found"))).append('\n');
                return new EngineResponse(ResultCode.PARTIAL, out.toString());
            }
            root.addProperty("top", true);
            root.addProperty("running", true);
            root.addProperty("foreground", true);
            root.addProperty("background", false);
            root.addProperty("topActivity", top.activityName);
            root.addProperty("source", top.source);
            root.addProperty("raw", safe(top.raw));
            setResult(root, ResultCode.OK, null);
            out.append(GSON.toJson(root)).append('\n');
            out.append(GSON.toJson(summaryRecord("foregroundTop", ResultCode.OK, 1, 1, 0, 0, null))).append('\n');
            return new EngineResponse(ResultCode.OK, out.toString());
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, "foregroundTop", null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, "foregroundTop", null, failureMessage(e));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<ActivityManager.RunningAppProcessInfo> getRunningAppProcessesHidden() throws Exception {
        Object raw = HiddenApiReflection.invokeFlexible(HiddenApiServices.activity(), "getRunningAppProcesses");
        if (raw instanceof List) return (List<ActivityManager.RunningAppProcessInfo>) raw;
        if (raw != null) {
            try {
                Object inner = HiddenApiReflection.invokeFlexible(raw, "getList");
                if (inner instanceof List) return (List<ActivityManager.RunningAppProcessInfo>) inner;
            } catch (Throwable ignored) {
                // Keep original unsupported error below.
            }
        }
        throw new UnsupportedOperationException("IActivityManager.getRunningAppProcesses unavailable");
    }

    private static List<ActivityManager.RunningAppProcessInfo> getRunningAppProcessesPublic(Context context) throws Exception {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager == null) throw new UnsupportedOperationException("ACTIVITY_SERVICE unavailable");
        List<ActivityManager.RunningAppProcessInfo> list = activityManager.getRunningAppProcesses();
        if (list == null) throw new UnsupportedOperationException("ActivityManager returned null");
        return list;
    }

    private static RunningProcessSnapshot getForegroundProcessSnapshot(Context context, int userId,
                                                                       Set<String> requestedPackages,
                                                                       boolean allowDumpsys) {
        List<ForegroundProcess> out = new ArrayList<>();
        StringBuilder sources = new StringBuilder();
        StringBuilder notes = new StringBuilder();
        boolean dumpsysUsed = false;
        try {
            List<ActivityManager.RunningAppProcessInfo> hidden = getRunningAppProcessesHidden();
            List<ForegroundProcess> converted = convertRunningAppProcesses(hidden, userId, "hidden_iam");
            if (!converted.isEmpty()) {
                mergeProcesses(out, converted);
                sources.append("hidden_iam");
            }
        } catch (Throwable e) {
            notes.append("hidden_iam=").append(e.getClass().getSimpleName()).append(';');
        }
        if (out.isEmpty()) {
            try {
                List<ActivityManager.RunningAppProcessInfo> pub = getRunningAppProcessesPublic(context);
                List<ForegroundProcess> converted = convertRunningAppProcesses(pub, userId, "public_activity_manager");
                if (!converted.isEmpty()) {
                    mergeProcesses(out, converted);
                    sources.append(sources.length() > 0 ? "+public_activity_manager" : "public_activity_manager");
                }
            } catch (Throwable e) {
                notes.append("public_activity_manager=").append(e.getClass().getSimpleName()).append(';');
            }
        }
        if (allowDumpsys && shouldUseDumpsysFallback(out, requestedPackages)) {
            List<ForegroundProcess> dump = getDumpsysRunningProcesses(userId);
            if (!dump.isEmpty()) {
                mergeProcesses(out, dump);
                sources.append(sources.length() > 0 ? "+dumpsys_activity" : "dumpsys_activity");
                dumpsysUsed = true;
            } else {
                notes.append("dumpsys_activity=empty;");
            }
        }
        return new RunningProcessSnapshot(out, sources.toString(), dumpsysUsed, notes.toString());
    }

    private static boolean shouldUseDumpsysFallback(List<ForegroundProcess> current, Set<String> requestedPackages) {
        if (current == null || current.isEmpty()) return true;
        if (requestedPackages == null || requestedPackages.isEmpty()) return false;
        // For small direct probes, a non-empty but filtered public list is a common cross-ROM failure mode.
        // Re-check with dumpsys only when none of the requested packages appeared.
        if (requestedPackages.size() <= 10) {
            for (ForegroundProcess process : current) {
                if (requestedPackages.contains(process.packageName)) return false;
            }
            return true;
        }
        return false;
    }

    private static List<ForegroundProcess> convertRunningAppProcesses(
            List<ActivityManager.RunningAppProcessInfo> running, int userId, String source) {
        List<ForegroundProcess> out = new ArrayList<>();
        if (running == null) return out;
        for (ActivityManager.RunningAppProcessInfo info : running) {
            if (info == null) continue;
            int procUserId = getUserIdFromUid(info.uid);
            if (userId >= 0 && procUserId != userId) continue;
            String[] pkgList = info.pkgList;
            if (pkgList == null || pkgList.length == 0) {
                String procName = info.processName == null ? "" : info.processName.trim();
                String pkg = packageFromProcessName(procName);
                if (!pkg.isEmpty()) pkgList = new String[]{pkg};
            }
            if (pkgList == null) continue;
            for (String pkg : pkgList) {
                if (pkg == null || pkg.trim().isEmpty()) continue;
                out.add(new ForegroundProcess(pkg.trim(), safe(info.processName), info.pid, info.uid, procUserId,
                        info.importance, safeProcessState(info), info.importanceReasonCode, source));
            }
        }
        return out;
    }

    private static int safeProcessState(ActivityManager.RunningAppProcessInfo info) {
        if (info == null) return -1;
        try {
            java.lang.reflect.Field field = ActivityManager.RunningAppProcessInfo.class.getDeclaredField("processState");
            field.setAccessible(true);
            Object value = field.get(info);
            if (value instanceof Number) return ((Number) value).intValue();
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static Map<String, List<ForegroundProcess>> indexForegroundProcesses(List<ForegroundProcess> running, int userId) {
        Map<String, List<ForegroundProcess>> out = new LinkedHashMap<>();
        if (running == null) return out;
        for (ForegroundProcess info : running) {
            if (info == null) continue;
            if (userId >= 0 && info.userId != userId) continue;
            if (info.packageName == null || info.packageName.trim().isEmpty()) continue;
            List<ForegroundProcess> bucket = out.get(info.packageName);
            if (bucket == null) {
                bucket = new ArrayList<>();
                out.put(info.packageName, bucket);
            }
            bucket.add(info);
        }
        return out;
    }


    private static JsonObject foregroundStatePackageSimple(PackageManager pm, PackageInfo packageInfo,
                                                           String packageName,
                                                           List<ForegroundProcess> processes) {
        JsonObject root = new JsonObject();
        String pkg = safe(packageName);
        root.addProperty("recordType", "foregroundState");
        root.addProperty("label", appLabelOrPackage(pm, packageInfo, pkg));
        root.addProperty("packageName", pkg);
        root.addProperty("active", processes != null && !processes.isEmpty());
        return root;
    }

    private static JsonObject foregroundStatePackage(PackageInfo packageInfo, String packageName, int userId,
                                                     List<ForegroundProcess> processes,
                                                     RunningProcessSnapshot snapshot) {
        JsonObject root = baseRecord("foregroundState", userId, packageName);
        int bestImportance = 1000;
        int bestProcessState = Integer.MAX_VALUE;
        int bestUid = -1;
        boolean running = processes != null && !processes.isEmpty();
        JsonArray processArray = new JsonArray();
        Set<String> sources = new LinkedHashSet<>();
        if (processes != null) {
            for (ForegroundProcess info : processes) {
                if (info == null) continue;
                sources.add(info.source);
                JsonObject item = new JsonObject();
                item.addProperty("pid", info.pid);
                item.addProperty("uid", info.uid);
                item.addProperty("userId", info.userId);
                item.addProperty("processName", safe(info.processName));
                item.addProperty("importance", info.importance);
                item.addProperty("importanceBucket", importanceBucket(info.importance));
                item.addProperty("foreground", isForegroundImportance(info.importance));
                item.addProperty("background", isBackgroundImportance(info.importance));
                item.addProperty("processState", info.processState);
                item.addProperty("importanceReasonCode", info.importanceReasonCode);
                item.addProperty("source", info.source);
                processArray.add(item);
                if (info.importance > 0 && info.importance < bestImportance) bestImportance = info.importance;
                if (info.processState >= 0 && info.processState < bestProcessState) bestProcessState = info.processState;
                if (bestUid < 0 && info.uid >= 0) bestUid = info.uid;
            }
        }
        if (!running) {
            bestImportance = 1000;
            bestProcessState = -1;
        } else if (bestProcessState == Integer.MAX_VALUE) {
            bestProcessState = -1;
        }
        boolean foreground = running && isForegroundImportance(bestImportance);
        boolean background = running && !foreground;
        int packageUid = -1;
        try {
            if (packageInfo != null && packageInfo.applicationInfo != null) packageUid = packageInfo.applicationInfo.uid;
        } catch (Throwable ignored) {}
        if (packageUid < 0) packageUid = bestUid;
        root.addProperty("packageUid", packageUid);
        root.addProperty("running", running);
        root.addProperty("foreground", foreground);
        root.addProperty("background", background);
        root.addProperty("importance", bestImportance);
        root.addProperty("importanceBucket", importanceBucket(bestImportance));
        root.addProperty("processState", bestProcessState);
        root.addProperty("stateSource", snapshot == null ? "unknown" : snapshot.source);
        root.addProperty("dumpsysFallbackUsed", snapshot != null && snapshot.dumpsysFallbackUsed);
        if (snapshot != null && !snapshot.note.isEmpty()) root.addProperty("stateNote", snapshot.note);
        JsonArray sourceArray = new JsonArray();
        for (String source : sources) sourceArray.add(source);
        root.add("sources", sourceArray);
        root.add("processes", processArray);
        setResult(root, ResultCode.OK, null);
        return root;
    }

    private static Map<String, List<ForegroundProcess>> indexForegroundProcessesForList(List<ForegroundProcess> running, int userId) {
        Map<String, List<ForegroundProcess>> out = new LinkedHashMap<>();
        if (running == null) return out;
        for (ForegroundProcess info : running) {
            if (info == null) continue;
            if (userId >= 0 && info.userId != userId) continue;
            String category = foregroundListCategory(info.importance);
            if (category.isEmpty()) continue;
            if (!isPrimaryProcessPackage(info)) continue;
            String packageName = safe(info.packageName);
            if (packageName.isEmpty()) continue;
            List<ForegroundProcess> bucket = out.get(packageName);
            if (bucket == null) {
                bucket = new ArrayList<>();
                out.put(packageName, bucket);
            }
            bucket.add(info);
        }
        return out;
    }

    private static boolean isPrimaryProcessPackage(ForegroundProcess info) {
        if (info == null) return false;
        String pkg = safe(info.packageName);
        String proc = safe(info.processName);
        if (pkg.isEmpty()) return false;
        if (proc.isEmpty()) return true;
        if (proc.equals(pkg) || proc.startsWith(pkg + ":")) return true;
        String fromProcess = packageFromProcessName(proc);
        return pkg.equals(fromProcess);
    }

    private static boolean isForegroundListPackage(PackageInfo packageInfo) {
        if (packageInfo == null || packageInfo.applicationInfo == null) return false;
        String pkg = safe(packageInfo.packageName);
        if (pkg.isEmpty() || "android".equals(pkg)) return false;
        int uid = packageInfo.applicationInfo.uid;
        // Drop core/shared system UIDs. User-visible system apps normally still have app UIDs >= 10000.
        return uid >= 10000;
    }

    private static JsonObject foregroundTopListItem(PackageManager pm, PackageManagerHidden pmHidden, int userId, TopApp top) {
        if (top == null || top.packageName.isEmpty()) return null;
        PackageInfo packageInfo = null;
        try { packageInfo = pmHidden.getPackageInfoAsUser(top.packageName, 0, userId); } catch (Throwable ignored) {}
        if (!isForegroundListPackage(packageInfo)) return null;
        JsonObject item = new JsonObject();
        item.addProperty("label", appLabelOrPackage(pm, packageInfo, top.packageName));
        item.addProperty("packageName", top.packageName);
        return item;
    }

    private static JsonObject foregroundListItem(PackageManager pm, PackageInfo packageInfo, String packageName,
                                                 int userId, List<ForegroundProcess> processes) {
        if (processes == null || processes.isEmpty()) return null;
        if (foregroundListBestCategory(processes).isEmpty()) return null;
        JsonObject item = new JsonObject();
        item.addProperty("label", appLabelOrPackage(pm, packageInfo, packageName));
        item.addProperty("packageName", packageName);
        return item;
    }

    private static String foregroundListBestCategory(List<ForegroundProcess> processes) {
        if (processes == null || processes.isEmpty()) return "";
        int bestImportance = 1000;
        for (ForegroundProcess info : processes) {
            if (info == null) continue;
            if (info.importance > 0 && info.importance < bestImportance) {
                bestImportance = info.importance;
            }
        }
        return foregroundListCategory(bestImportance);
    }

    private static String appLabelOrPackage(PackageManager pm, PackageInfo packageInfo, String packageName) {
        String label = "";
        try {
            if (packageInfo != null && packageInfo.applicationInfo != null) {
                label = safeLabel(pm, packageInfo.applicationInfo, packageName);
            }
        } catch (Throwable ignored) {}
        return label == null || label.isEmpty() ? safe(packageName) : label;
    }

    private static String foregroundListCategory(int importance) {
        if (importance <= 0) return "";
        if (importance <= 100) return "foreground";
        if (importance <= 125) return "foreground_service";
        if (importance <= 230) return "active";
        if (importance <= 350) return "background";
        if (importance < 1000) return "cached";
        return "";
    }

    private static void mergeProcesses(List<ForegroundProcess> out, List<ForegroundProcess> input) {
        if (out == null || input == null) return;
        Set<String> existing = new HashSet<>();
        for (ForegroundProcess p : out) existing.add(processKey(p));
        for (ForegroundProcess p : input) {
            String key = processKey(p);
            if (existing.add(key)) out.add(p);
        }
    }

    private static String processKey(ForegroundProcess p) {
        if (p == null) return "null";
        return p.packageName + "#" + p.processName + "#" + p.pid + "#" + p.uid;
    }

    private static final Pattern DUMPSYS_PROC_TOKEN = Pattern.compile("\\b([0-9]{2,7}):([A-Za-z0-9_.$:-]+)/(u\\d+a\\d+|u\\d+s\\d+|u\\d+i\\d+|u\\d+|system|root|[0-9]+)\\b");
    private static final Pattern TOP_USER_PACKAGE_ACTIVITY = Pattern.compile("\\bu(\\d+)\\s+([A-Za-z0-9_.]+)/(\\S+)");
    private static final Pattern TOP_PACKAGE_ACTIVITY = Pattern.compile("\\b([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/(\\S+)");

    private static List<ForegroundProcess> getDumpsysRunningProcesses(int userId) {
        List<ForegroundProcess> out = new ArrayList<>();
        String dump = runShellOutput("dumpsys activity processes") + "\n" + runShellOutput("dumpsys activity oom");
        if (dump == null || dump.isEmpty()) return out;
        BufferedReader reader = new BufferedReader(new java.io.StringReader(dump));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = DUMPSYS_PROC_TOKEN.matcher(line);
                while (matcher.find()) {
                    int pid = parseInt(matcher.group(1), -1);
                    String processName = matcher.group(2);
                    String pkg = packageFromProcessName(processName);
                    UidParts uidParts = decodeDumpsysUid(matcher.group(3));
                    int procUserId = uidParts.userId >= 0 ? uidParts.userId : 0;
                    if (userId >= 0 && procUserId != userId) continue;
                    int importance = inferImportanceFromDumpsysLine(line);
                    out.add(new ForegroundProcess(pkg, processName, pid, uidParts.uid, procUserId,
                            importance, -1, 0, "dumpsys_activity"));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static TopApp findTopApp(int userId) {
        TopApp top = findTopAppInDump(userId, "dumpsys activity activities", "dumpsys_activity");
        if (top != null) return top;
        top = findTopAppInDump(userId, "dumpsys window windows", "dumpsys_window");
        if (top != null) return top;
        top = findTopAppInDump(userId, "dumpsys activity top", "dumpsys_activity_top");
        return top;
    }

    private static TopApp findTopAppInDump(int userId, String command, String source) {
        String dump = runShellOutput(command);
        if (dump == null || dump.isEmpty()) return null;
        String[] lines = dump.split("\\r?\\n");
        String[] preferred = new String[]{"topresumedactivity", "mresumedactivity", "resumedactivity", "mcurrentfocus", "mfocusedapp"};
        for (String key : preferred) {
            for (String line : lines) {
                if (line == null) continue;
                String lower = line.toLowerCase(Locale.ROOT);
                if (!lower.contains(key)) continue;
                TopApp parsed = parseTopAppLine(line, userId, source);
                if (parsed != null) return parsed;
            }
        }
        for (String line : lines) {
            TopApp parsed = parseTopAppLine(line, userId, source);
            if (parsed != null) return parsed;
        }
        return null;
    }

    private static TopApp parseTopAppLine(String line, int userId, String source) {
        if (line == null) return null;
        Matcher userMatcher = TOP_USER_PACKAGE_ACTIVITY.matcher(line);
        while (userMatcher.find()) {
            int lineUser = parseInt(userMatcher.group(1), -1);
            if (userId >= 0 && lineUser != userId) continue;
            String pkg = userMatcher.group(2);
            String activity = normalizeActivityName(pkg, userMatcher.group(3));
            return new TopApp(pkg, activity, lineUser, source, line);
        }
        Matcher plainMatcher = TOP_PACKAGE_ACTIVITY.matcher(line);
        while (plainMatcher.find()) {
            String pkg = plainMatcher.group(1);
            if (pkg.startsWith("android.")) continue;
            String activity = normalizeActivityName(pkg, plainMatcher.group(2));
            return new TopApp(pkg, activity, userId, source, line);
        }
        return null;
    }

    private static String normalizeActivityName(String pkg, String rawActivity) {
        String value = rawActivity == null ? "" : rawActivity;
        int end = value.length();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '}' || c == ']') { end = i; break; }
        }
        value = value.substring(0, end);
        if (value.startsWith(".")) return pkg + value;
        return value;
    }

    private static String packageFromProcessName(String processName) {
        if (processName == null) return "";
        String value = processName.trim();
        int colon = value.indexOf(':');
        if (colon > 0) value = value.substring(0, colon);
        return value.matches("[A-Za-z0-9_.-]+") ? value : "";
    }

    private static final Pattern IMPORTANCE_WORD = Pattern.compile(
            "(?<![a-z0-9_.$:/-])(top-activity|mresumedactivity|top|fg-service|fgs|foreground service|visible|vis|perceptible|prcp|cached|cch|service|svc)(?![a-z0-9_.$:/-])");
    private static int inferImportanceFromDumpsysLine(String line) {
        String lower = line == null ? "" : line.toLowerCase(Locale.ROOT);
        Matcher words = IMPORTANCE_WORD.matcher(lower);
        int importance = 400;
        while (words.find()) {
            String word = words.group(1);
            int value;
            switch (word) {
                case "top": case "top-activity": case "mresumedactivity": value=100; break;
                case "fg-service": case "fgs": case "foreground service": value=125; break;
                case "vis": case "visible": value=200; break;
                case "prcp": case "perceptible": value=230; break;
                case "service": case "svc": value=300; break;
                default: value=400;
            }
            importance=Math.min(importance,value);
        }
        return importance;
    }

    private static String runShellOutput(String command) {
        try {
            BoundedShell.Result result = BoundedShell.run(command, 8000);
            return result.code == 0 ? result.output : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception e) { return ""; }
    }

    private static final class UidParts {
        final int uid;
        final int userId;
        UidParts(int uid, int userId) { this.uid = uid; this.userId = userId; }
    }

    private static UidParts decodeDumpsysUid(String raw) {
        if (raw == null) return new UidParts(-1, -1);
        String value = raw.trim();
        try {
            if (value.startsWith("u") && value.contains("a")) {
                int a = value.indexOf('a');
                int user = parseInt(value.substring(1, a), 0);
                int app = parseInt(value.substring(a + 1), -1);
                return new UidParts(app >= 0 ? user * 100000 + 10000 + app : -1, user);
            }
            if (value.startsWith("u") && value.contains("s")) {
                int s = value.indexOf('s');
                int user = parseInt(value.substring(1, s), 0);
                int sys = parseInt(value.substring(s + 1), -1);
                return new UidParts(sys >= 0 ? user * 100000 + sys : -1, user);
            }
            if (value.startsWith("u") && value.length() > 1) {
                int user = parseInt(value.substring(1).replaceAll("[^0-9].*", ""), 0);
                return new UidParts(-1, user);
            }
            if ("system".equals(value)) return new UidParts(1000, 0);
            if ("root".equals(value)) return new UidParts(0, 0);
            int uid = parseInt(value, -1);
            return new UidParts(uid, uid >= 100000 ? uid / 100000 : 0);
        } catch (Throwable ignored) {
            return new UidParts(-1, -1);
        }
    }

    private static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Throwable ignored) { return fallback; }
    }

    private static int getUserIdFromUid(int uid) {
        try { return UserHandleHidden.getUserId(uid); } catch (Throwable ignored) {}
        if (uid >= 100000) return uid / 100000;
        return 0;
    }

    private static boolean isForegroundImportance(int importance) {
        return importance > 0 && importance <= 200;
    }

    private static boolean isBackgroundImportance(int importance) {
        return importance > 200 && importance < 1000;
    }

    private static String importanceBucket(int importance) {
        if (importance <= 0) return "unknown";
        if (importance <= 100) return "foreground";
        if (importance <= 125) return "foreground_service";
        if (importance <= 200) return "visible";
        if (importance <= 230) return "perceptible";
        if (importance <= 350) return "background";
        if (importance < 1000) return "cached";
        return "not_running";
    }

    @SuppressLint("ServiceCast")
    private static EngineResponse processCanonicalBatch(String command, int userId, String body, boolean verifyOnly, String resultPrefix) {
        // The one-shot CLI historically passes its output format in extra.
        if ("ndjson".equals(resultPrefix) || "json".equals(resultPrefix)) resultPrefix = "";
        if (resultPrefix != null && !resultPrefix.isEmpty()) {
            File prefix = new File(resultPrefix);
            if (!prefix.isAbsolute() || prefix.getParentFile() == null || !prefix.getParentFile().isDirectory()) {
                return errorResponse(ResultCode.BAD_REQUEST, command, null, "invalid result prefix");
            }
            // Invalidate a previous completion marker before any Android mutation.
            try {
                java.nio.file.Files.deleteIfExists(new File(resultPrefix + ".summary").toPath());
            } catch (java.io.IOException e) {
                return errorResponse(ResultCode.INTERNAL_ERROR, command, null, "cannot invalidate result marker");
            }
        }
        final List<JsonObject> records;
        try {
            records = parseJsonRecords(body);
        } catch (IllegalArgumentException e) {
            return errorResponse(ResultCode.BAD_REQUEST, command, null, failureMessage(e));
        }
        if (records.isEmpty()) {
            return batchSummaryOnly(command, ResultCode.BAD_REQUEST, 0, 0, 0, 0,
                    "no canonical AppState records");
        }

        // Validate the complete batch before obtaining mutable services or touching any package.
        // A malformed/schema-incompatible record rejects the whole request with BAD_REQUEST.
        for (int i = 0; i < records.size(); i++) {
            JsonObject desired = records.get(i);
            String packageName = stringMember(desired, "packageName");
            try {
                validateCanonicalRecord(desired, packageName);
            } catch (IllegalArgumentException e) {
                return batchSummaryOnly(command, ResultCode.BAD_REQUEST, records.size(), 0, 0,
                        records.size(), "record=" + (i + 1) + " " + failureMessage(e));
            }
        }

        StringBuilder out = new StringBuilder();
        int ok = 0;
        int partial = 0;
        int vendorPartial = 0;
        int failed = 0;
        BatchResultFiles resultFiles = new BatchResultFiles(verifyOnly);
        ResultCode uniformFailure = null;
        boolean mixedFailures = false;
        try {
            RuntimeServices runtime = runtimeServices();
            PackageManager realPm = runtime.packageManager;
            PackageManagerHidden pmHidden = runtime.packageManagerHidden;
            AppOpsManagerHidden appOps = runtime.appOpsManager;
            UserHandle user = UserHandleHidden.of(userId);
            Set<String> idleWhitelist = verifyOnly ? getDeviceIdleWhitelist() : Collections.emptySet();
            GooglePackageSnapshot playStore = verifyOnly
                    ? googlePackageSnapshot(realPm, pmHidden, appOps, idleWhitelist, userId, "com.android.vending")
                    : null;
            GooglePackageSnapshot playServices = verifyOnly
                    ? googlePackageSnapshot(realPm, pmHidden, appOps, idleWhitelist, userId, "com.google.android.gms")
                    : null;

            for (JsonObject desired : records) {
                String packageName = stringMember(desired, "packageName");
                JsonObject result;
                try {
                    result = verifyOnly
                            ? verifyPackageState(realPm, pmHidden, appOps, user, userId, packageName,
                            desired, playStore, playServices, idleWhitelist)
                            : restorePackageState(realPm, pmHidden, appOps, user, userId, packageName, desired);
                } catch (PackageManager.NameNotFoundException e) {
                    result = packageErrorRecord(verifyOnly ? "verify" : "restore", userId, packageName,
                            ResultCode.PACKAGE_NOT_FOUND, failureMessage(e));
                } catch (IllegalArgumentException e) {
                    result = packageErrorRecord(verifyOnly ? "verify" : "restore", userId, packageName,
                            ResultCode.BAD_REQUEST, failureMessage(e));
                } catch (SecurityException e) {
                    result = packageErrorRecord(verifyOnly ? "verify" : "restore", userId, packageName,
                            ResultCode.PERMISSION_DENIED, failureMessage(e));
                } catch (Throwable e) {
                    result = packageErrorRecord(verifyOnly ? "verify" : "restore", userId, packageName,
                            ResultCode.INTERNAL_ERROR, failureMessage(e));
                }
                ResultCode code = resultCodeFromRecord(result);
                if (code == ResultCode.OK) {
                    ok++;
                } else if (code == ResultCode.PARTIAL || code == ResultCode.VERIFY_MISMATCH || code == ResultCode.VERIFY_VENDOR_CONSTRAINED) {
                    partial++;
                    if (code == ResultCode.VERIFY_VENDOR_CONSTRAINED) vendorPartial++;
                } else {
                    failed++;
                    if (uniformFailure == null) uniformFailure = code;
                    else if (uniformFailure != code) mixedFailures = true;
                }
                resultFiles.accept(result);
                out.append(GSON.toJson(result)).append('\n');
            }
        } catch (SecurityException e) {
            return errorResponse(ResultCode.PERMISSION_DENIED, command, null, failureMessage(e));
        } catch (Throwable e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, command, null, failureMessage(e));
        }

        ResultCode overall;
        if (failed == records.size() && partial == 0 && ok == 0
                && uniformFailure != null && !mixedFailures) {
            // Preserve a homogeneous terminal error in the daemon RESULT header and one-shot exit code.
            overall = uniformFailure;
        } else if (failed > 0) {
            overall = ResultCode.PARTIAL;
        } else if (partial > 0) {
            overall = verifyOnly
                    ? (vendorPartial == partial ? ResultCode.VERIFY_VENDOR_CONSTRAINED : ResultCode.VERIFY_MISMATCH)
                    : ResultCode.PARTIAL;
        } else {
            overall = ResultCode.OK;
        }
        try {
            resultFiles.publish(resultPrefix, overall.code);
        } catch (java.io.IOException e) {
            return errorResponse(ResultCode.INTERNAL_ERROR, command, null, "result files: " + failureMessage(e));
        }
        out.append(GSON.toJson(summaryRecord(command, overall, records.size(), ok, partial, failed, null))).append('\n');
        return new EngineResponse(overall, out.toString());
    }

    private static void validateCanonicalRecord(JsonObject record, String packageName) {
        if (record == null) throw new IllegalArgumentException("record is null");
        if (packageName == null || packageName.trim().isEmpty()) {
            throw new IllegalArgumentException("packageName is empty");
        }
        int schema = intMember(record, "schemaVersion", -1);
        if (schema != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported schemaVersion=" + schema);
        }
        if (!"snapshot".equals(stringMember(record, "recordType"))) {
            throw new IllegalArgumentException("recordType must be snapshot");
        }
        if (!record.has("permissions") || !record.get("permissions").isJsonArray()) {
            throw new IllegalArgumentException("permissions must be an array");
        }
        if (!record.has("specialAccess") || !record.get("specialAccess").isJsonObject()) {
            throw new IllegalArgumentException("specialAccess must be an object");
        }
        if (!record.has("otherAppOps") || !record.get("otherAppOps").isJsonArray()) {
            throw new IllegalArgumentException("otherAppOps must be an array");
        }
        if (!record.has("batterySettings") || !record.get("batterySettings").isJsonObject()) {
            throw new IllegalArgumentException("batterySettings must be an object");
        }
        validateScopedOpContract(record);
    }

    private static final class OperationReport {
        final JsonArray items = new JsonArray();
        final JsonArray errors = new JsonArray();
        ResultCode result = ResultCode.OK;

        void success(String category, String key, String message) {
            JsonObject item = operationItem(category, key, ResultCode.OK, message);
            items.add(item);
        }

        void skippedUnsupported(String category, String key) {
            JsonObject item = operationItem(category, key, ResultCode.OK, "skipped: not defined on destination");
            item.addProperty("action", "skipped_unsupported");
            items.add(item);
        }

        void vendorConstrainedSuccess(String category, String key, String message) {
            JsonObject item = operationItem(category, key, ResultCode.OK, message);
            item.addProperty("vendorConstrained", true);
            items.add(item);
        }

        void note(String category, String key, ResultCode code, String message) {
            JsonObject item = operationItem(category, key, code, message);
            items.add(item);
            if (code != ResultCode.OK) result = mergeResult(result, code);
        }

        void failure(String category, String key, Throwable throwable) {
            ResultCode code = classifyThrowable(throwable);
            JsonObject item = operationItem(category, key, code, failureMessage(throwable));
            items.add(item);
            errors.add(errorObject(category + (key == null || key.isEmpty() ? "" : "." + key),
                    code, failureMessage(throwable)));
            // Item-level SecurityException is expected on some Android 16 / vendor AppOps
            // and settings rows. Keep the per-item PERMISSION_DENIED detail, but do not
            // let a single denied item turn the whole package/daemon header into a
            // transport-like terminal failure. Callers must still receive the structured
            // body and continue to verify the rest of the restored state.
            ResultCode aggregate = (code == ResultCode.UNSUPPORTED || code == ResultCode.PERMISSION_DENIED)
                    ? ResultCode.PARTIAL : code;
            result = mergeResult(result, aggregate);
        }

        void mismatch(String category, String key, String message) {
            JsonObject item = operationItem(category, key, ResultCode.VERIFY_MISMATCH, message);
            items.add(item);
            result = mergeResult(result, ResultCode.VERIFY_MISMATCH);
        }
    }

    private static JsonObject operationItem(String category, String key, ResultCode code, String message) {
        JsonObject item = new JsonObject();
        item.addProperty("category", category == null ? "" : category);
        item.addProperty("key", key == null ? "" : key);
        setResult(item, code, message);
        return item;
    }

    private static JsonObject restorePackageState(PackageManager realPm, PackageManagerHidden pmHidden,
                                                  AppOpsManagerHidden appOps, UserHandle user, int userId,
                                                  String packageName, JsonObject desired) throws Exception {
        UID_SCOPE_CACHE.get().clear();
        PackageInfo packageInfo = pmHidden.getPackageInfoAsUser(packageName, snapshotPackageFlags(), userId);
        if (packageInfo == null || packageInfo.applicationInfo == null) {
            throw new PackageManager.NameNotFoundException(packageName);
        }
        int uid = packageInfo.applicationInfo.uid;
        OperationReport report = new OperationReport();
        JsonObject root = baseRecord("restore", userId, packageName);
        Set<Integer> expectedOps = collectExpectedOps(desired);

        AppOpsCompat.ResetResult reset = exclusiveAppUid(uid, packageName)
                ? AppOpsCompat.resetPackageModesSafe(appOps, userId, packageName)
                : AppOpsCompat.ResetResult.unsupported(null);
        if (reset.ok) {
            report.success("appOpsReset", packageName,
                    "package-scoped resetAllModes signature=" + reset.signature + " cached=" + reset.cached);
        } else {
            int resetCount = AppOpsCompat.resetKnownOpsToDefault(appOps, uid, packageName,
                    expectedOps, AppStateEngine::publicOpName);
            if (expectedOps.isEmpty() || resetCount == expectedOps.size()) {
                report.success("appOpsReset", packageName,
                        "package-scoped reset unavailable; package-only known-op fallback="
                                + resetCount + "/" + expectedOps.size());
            } else if (resetCount > 0) {
                report.note("appOpsReset", packageName, ResultCode.PARTIAL,
                        "package-only known-op fallback incomplete=" + resetCount
                                + "/" + expectedOps.size());
            } else {
                report.failure("appOpsReset", packageName,
                        new UnsupportedOperationException("package-scoped AppOps reset unavailable"));
            }
        }

        Set<String> requestedPermissions = new HashSet<>();
        if (packageInfo.requestedPermissions != null) {
            requestedPermissions.addAll(Arrays.asList(packageInfo.requestedPermissions));
        }
        int permissionMask = permissionFlagRestoreMask();
        JsonArray permissions = desired.getAsJsonArray("permissions");
        JsonArray deferredLocationAppOps = null;
        for (JsonElement element : permissions) {
            if (!element.isJsonObject()) continue;
            JsonObject permission = element.getAsJsonObject();
            String name = stringMember(permission, "name");
            if (name.isEmpty()) continue;
            boolean runtime = booleanMember(permission, "runtime", false);
            boolean development = booleanMember(permission, "development", false);
            int op = savedOp(permission, "appOp");
            boolean specialAccessOp = isSpecialAccessOp(op);
            int[] protection;
            try {
                protection = permissionProtection(realPm, name);
            } catch (PackageManager.NameNotFoundException absent) {
                report.skippedUnsupported("permission", name);
                continue;
            } catch (Exception failure) {
                report.failure("permission", name, failure);
                continue;
            }
            boolean changeableGrant = protection[0] == PermissionInfo.PROTECTION_DANGEROUS
                    || (protection[1] & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0;
            if (!requestedPermissions.contains(name)) {
                if (runtime || development) {
                    report.success("permission", name,
                            "skipped not requested by installed package; manifest drift after APK update");
                } else {
                    report.note("permission", name, ResultCode.UNSUPPORTED,
                            "permission not requested by installed package");
                }
                continue;
            }
            // Legacy app_details sometimes marked install-time or special-access permissions
            // (FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE, SYSTEM_ALERT_WINDOW,
            // PACKAGE_USAGE_STATS, DUMP, etc.) as runtime=true. Android correctly rejects
            // grant/revoke for those with "not a changeable permission type". The AppOp and
            // flags remain restorable; the permission grant itself is not a failure.
            if ((runtime || development) && changeableGrant && !specialAccessOp) {
                try {
                    boolean granted = booleanMember(permission, "granted", false);
                    int liveFlags = pmHidden.getPermissionFlags(name, packageName, user);
                    boolean liveGranted = permissionGrantedNow(pmHidden, packageName, name, userId);
                    if (liveGranted != granted && isPolicyFixedPermission(liveFlags)) {
                        report.note("permissionGrant", name, ResultCode.PARTIAL,
                                "platform-fixed grant retained; expected=" + granted + " actual=" + liveGranted + " liveFlags=" + liveFlags);
                    } else {
                        if (granted) pmHidden.grantRuntimePermission(packageName, name, user);
                        else pmHidden.revokeRuntimePermission(packageName, name, user);
                        boolean actual = permissionGrantedNow(pmHidden, packageName, name, userId);
                        if (actual != granted) report.note("permissionGrant", name, ResultCode.PARTIAL,
                                "grant readback mismatch; expected=" + granted + " actual=" + actual);
                        else report.success("permissionGrant", name, granted ? "granted; readback matched" : "revoked; readback matched");
                    }
                } catch (Throwable e) {
                    report.failure("permissionGrant", name, e);
                }
            } else if (runtime || development || specialAccessOp) {
                report.success("permissionGrant", name, "skipped non-changeable or special-access permission");
            }
            if (permission.has("flags") && !permission.get("flags").isJsonNull() && !specialAccessOp) {
                try {
                    int flags = intMember(permission, "flags", 0);
                    if (isNonRestorablePermissionFlags(name, flags & permissionMask)) {
                        report.success("permissionFlags", name,
                                "skipped non-restorable custom permission flags=" + flags
                                        + " mask=" + permissionMask);
                    } else {
                        PermissionCompat.updatePermissionFlags(pmHidden, packageName, name,
                                permissionMask, flags & permissionMask, userId, user);
                        report.success("permissionFlags", name, "flags=" + flags + " mask=" + permissionMask);
                    }
                } catch (Throwable e) {
                    if (isNonRestorablePermissionFlags(name, intMember(permission, "flags", 0) & permissionMask)
                            && (classifyThrowable(e) == ResultCode.PERMISSION_DENIED
                                || classifyThrowable(e) == ResultCode.BAD_REQUEST
                                || classifyThrowable(e) == ResultCode.UNSUPPORTED)) {
                        report.success("permissionFlags", name,
                                "skipped framework-rejected custom permission flags reason=" + failureMessage(e));
                    } else {
                        report.failure("permissionFlags", name, e);
                    }
                }
            }
            if (op != AppOpsManagerHidden.OP_NONE) {
                if (changeableGrant && runtime && !specialAccessOp) {
                    // Fine/coarse AppOps also depend on the background-location grant.
                    // Complete all grants/flags before setting and checking these modes.
                    if (isLocationPermission(name, op)) {
                        if (deferredLocationAppOps == null) deferredLocationAppOps = new JsonArray();
                        deferredLocationAppOps.add(permission);
                    } else {
                        restoreRuntimePermissionAppOp(appOps, uid, packageName, permission, op,
                                "permissionAppOp", name, report);
                    }
                } else {
                    // For legacy-migrated permission rows that are not emitted by the new
                    // snapshot schema, bridge their AppOp into the scoped writer so old
                    // backups still restore the meaningful state without creating verify noise.
                    restoreScopedAppOp(appOps, uid, packageName, permission, op, "appOpMode",
                            "permissionAppOp", name, false, report);
                }
            }
        }

        if (deferredLocationAppOps != null) {
            for (JsonElement element : deferredLocationAppOps) {
                JsonObject permission = element.getAsJsonObject();
                restoreRuntimePermissionAppOp(appOps, uid, packageName, permission,
                        savedOp(permission, "appOp"),
                        "permissionAppOp", stringMember(permission, "name"), report);
            }
        }

        JsonObject special = desired.getAsJsonObject("specialAccess");
        for (Map.Entry<String, JsonElement> entry : special.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject state = entry.getValue().getAsJsonObject();
            if (!booleanMember(state, "supported", true)
                    || !booleanMember(state, "requested", false)) continue;
            int op = savedOp(state, "op");
            if (op == AppOpsManagerHidden.OP_NONE) {
                report.note("specialAccess", entry.getKey(), ResultCode.UNSUPPORTED, "AppOp unavailable");
                continue;
            }
            restoreScopedAppOp(appOps, uid, packageName, state, op, "mode",
                    "specialAccess", entry.getKey(), false, report);
        }

        JsonArray otherOps = desired.getAsJsonArray("otherAppOps");
        for (JsonElement element : otherOps) {
            if (!element.isJsonObject()) continue;
            JsonObject state = element.getAsJsonObject();
            int op = savedOtherOp(state);
            if (op == AppOpsManagerHidden.OP_NONE) {
                String name = stringMember(state, "publicName");
                if (name.isEmpty()) name = stringMember(state, "appOpPublicName");
                if (isCanonicalMiuiOp(state, name)) {
                    report.skippedUnsupported("otherAppOp", name);
                    continue;
                }
                if (name.matches("android:[a-z][a-z0-9_]*")) {
                    // Distinguish a platform-rejected name from a resolver/transport failure.
                    try {
                        AppOpsManagerHidden.strOpToOp(name);
                    } catch (IllegalArgumentException absent) {
                        report.skippedUnsupported("otherAppOp", name);
                        continue;
                    } catch (Exception | LinkageError failure) {
                        report.failure("otherAppOp", name, failure);
                        continue;
                    }
                }
                report.note("otherAppOp", name, ResultCode.UNSUPPORTED,
                        "Saved AppOp could not be resolved on this device");
                continue;
            }
            String opName = publicOpName(op);
            if (isNonRestorableOtherAppOp(op, opName)) {
                report.success("otherAppOp", opName,
                        "skipped non-restorable unknown/private AppOp op=" + op);
                continue;
            }
            restoreScopedAppOp(appOps, uid, packageName, state, op, "mode",
                    "otherAppOp", opName, false, report);
        }

        JsonObject battery = desired.getAsJsonObject("batterySettings");
        restoreBatteryOp(appOps, uid, packageName, battery, "RUN_IN_BACKGROUND", report);
        restoreBatteryOp(appOps, uid, packageName, battery, "RUN_ANY_IN_BACKGROUND", report);
        if (battery.has("deviceidleWhitelist") && !battery.get("deviceidleWhitelist").isJsonNull()) {
            try {
                boolean enabled = battery.get("deviceidleWhitelist").getAsBoolean();
                setDeviceIdleWhitelist(packageName, enabled);
                report.success("battery", "deviceidleWhitelist", String.valueOf(enabled));
            } catch (Throwable e) {
                report.failure("battery", "deviceidleWhitelist", e);
            }
        }

        if (desired.has("ssaid") && !desired.get("ssaid").isJsonNull()) {
            String ssaid = stringMember(desired, "ssaid");
            if (!ssaid.isEmpty()) {
                try {
                    String normalized = SsaidUtil.normalizeSsaidForRestore(ssaid);
                    SsaidUtil.SsaidWriteResult result = SsaidUtil.writeSsaidValue(userId, packageName, normalized, pmHidden);
                    if (result.readbackMatched()) {
                        report.success("ssaid", packageName, "write/readback matched; " + result.compactDetails());
                    } else {
                        report.mismatch("ssaid", packageName, "write/readback mismatch; " + result.compactDetails());
                    }
                    JsonObject item = report.items.get(report.items.size() - 1).getAsJsonObject();
                    item.addProperty("action", !result.readbackMatched() ? "failed"
                            : result.changed ? "restored" : "same");
                    item.addProperty("expected", result.expected);
                    item.addProperty("actual", result.readBack);
                } catch (IllegalArgumentException e) {
                    report.note("ssaid", packageName, ResultCode.BAD_REQUEST,
                            "skip invalid SSAID; " + failureMessage(e) + " value=" + safe(ssaid));
                } catch (Throwable e) {
                    report.failure("ssaid", packageName, e);
                }
            }
        }

        root.add("items", report.items);
        if (report.errors.size() > 0) root.add("errors", report.errors);
        setResult(root, report.result, report.result == ResultCode.OK ? null : "one or more AppState items did not fully restore");
        return root;
    }

    private static void restoreBatteryOp(AppOpsManagerHidden appOps, int uid, String packageName,
                                         JsonObject battery, String key, OperationReport report) {
        JsonObject state = objectMember(battery, key);
        if (state == null || !booleanMember(state, "supported", true)) return;
        int op = savedOp(state, "op");
        if (op == AppOpsManagerHidden.OP_NONE) return;
        restoreScopedAppOp(appOps, uid, packageName, state, op, "mode", "battery", key, true, report);
    }

    private static boolean isVendorConstrainedImeCrossProfileAppOp(String packageName, String permissionName,
                                                                   int op, int expectedEffective,
                                                                   int actualEffective) {
        // Android 16/17 can derive INTERACT_ACROSS_PROFILES for the active/system IME
        // from profile and input-method policy. Field logs show both default->allowed
        // and allowed->default normalizations depending on framework build. This bit is
        // platform-policy owned, not a durable package AppState item.
        if (!"android.permission.INTERACT_ACROSS_PROFILES".equals(permissionName)) return false;
        if (op != 93) return false;
        if (packageName == null || !packageName.contains("inputmethod")) return false;
        boolean actualPolicyOwned = actualEffective == AppOpsManagerHidden.MODE_ALLOWED
                || actualEffective == AppOpsManagerHidden.MODE_DEFAULT;
        if (!actualPolicyOwned) return false;
        return expectedEffective == AppOpsManagerHidden.MODE_DEFAULT
                || expectedEffective == AppOpsManagerHidden.MODE_IGNORED
                || expectedEffective == AppOpsManagerHidden.MODE_ALLOWED;
    }

    private static boolean isAndroid17RuntimePermissionAppOpPackageFallback(String permissionName, int op,
                                                                            int expectedEffective,
                                                                            int actualEffective) {
        if (Build.VERSION.SDK_INT < 37) return false;
        if (actualEffective != AppOpsManagerHidden.MODE_IGNORED) return false;
        if (!(expectedEffective == AppOpsManagerHidden.MODE_ALLOWED
                || expectedEffective == AppOpsManagerHidden.MODE_FOREGROUND)) return false;
        return isAndroid17LocationPermissionAppOp(permissionName, op);
    }

    private static boolean isAndroid17LocationPermissionAppOp(String permissionName, int op) {
        if (Build.VERSION.SDK_INT < 37) return false;
        if (!("android.permission.ACCESS_FINE_LOCATION".equals(permissionName)
                || "android.permission.ACCESS_COARSE_LOCATION".equals(permissionName))) return false;
        return op == 0 || op == 1;
    }

    private static boolean isDefaultOrSystemDialerPackage(String packageName) {
        if (packageName == null) return false;
        return "com.google.android.dialer".equals(packageName)
                || "com.android.dialer".equals(packageName)
                || packageName.endsWith(".dialer")
                || packageName.contains(".dialer.");
    }

    private static boolean isLocationPermission(String name, int op) {
        return (op == 1 && "android.permission.ACCESS_FINE_LOCATION".equals(name))
                || (op == 0 && "android.permission.ACCESS_COARSE_LOCATION".equals(name));
    }

    private static int runtimePermissionExpectedMode(JsonObject state, int op) {
        int effective = intMember(state, "appOpMode", AppOpsManagerHidden.MODE_DEFAULT);
        Integer saved = nullableIntMember(state, "appOpRestoreMode");
        Integer stored = nullableIntMember(state, "appOpStoredMode");
        // Optional new snapshot field; old backups retain their existing interpretation.
        if ((op == 0 || op == 1) && booleanMember(state, "granted", false)
                && saved != null && saved.equals(stored) && allowedMode(saved)
                && effective == AppOpsManagerHidden.MODE_IGNORED
                && jsonBooleanIs(state.get("locationEnabled"), false)) return saved;
        return effective;
    }

    private static Boolean locationEnabledForUser(int userId) {
        try {
            Object service = HiddenApiServices.interfaceService("location", "android.location.ILocationManager$Stub");
            Object value = HiddenApiReflection.invokeFlexible(service, "isLocationEnabledForUser", userId);
            return value instanceof Boolean ? (Boolean) value : null;
        } catch (Throwable ignored) {
            return null; // Unavailable policy is not proof of a harmless mismatch.
        }
    }

    private static boolean restoredLocationIsGloballyDisabled(AppOpsManagerHidden appOps, int uid,
                                                               String packageName, JsonObject state,
                                                               int op, String key, int expected, int actual) {
        if (!isLocationPermission(key, op) || !booleanMember(state, "granted", false)
                || !allowedMode(expected) || actual != AppOpsManagerHidden.MODE_IGNORED) return false;
        Integer stored = AppOpModePolicy.storedMode(
                AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName),
                AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName),
                AppOpsCompat.tryGetDefaultMode(op));
        if (stored == null || stored != expected) return false;
        return AppOpModePolicy.locationDisabledMatches(expected, actual, stored,
                locationEnabledForUser(uid / 100000), true);
    }

    private static boolean scopedDefaultEquivalent(int op, int expected, int actual,
                                                    Integer expectedPackage, Integer actualPackage,
                                                    Integer expectedUid, Integer actualUid) {
        if (expected == actual || (expected != AppOpsManagerHidden.MODE_DEFAULT
                && actual != AppOpsManagerHidden.MODE_DEFAULT)) return false;
        return AppOpModePolicy.scopedDefaultMatches(expected, actual, expectedPackage, actualPackage,
                expectedUid, actualUid, AppOpsCompat.tryGetDefaultMode(op));
    }

    private static boolean reportRestoredLocationConstraint(AppOpsManagerHidden appOps, int uid,
                                                             String packageName, JsonObject state,
                                                             int op, String category, String key,
                                                             int expected, int actual,
                                                             OperationReport report) {
        if (!restoredLocationIsGloballyDisabled(appOps, uid, packageName, state, op, key,
                expected, actual)) return false;
        report.success(category, key, "op=" + op + " storedMode=" + expected
                + " effective=" + actual + " effectiveConstraint=location_disabled");
        return true;
    }

    private static void restoreRuntimePermissionAppOp(AppOpsManagerHidden appOps, int uid,
                                                      String packageName, JsonObject state, int op,
                                                      String category, String key,
                                                      OperationReport report) {
        try {
            int expectedEffective = runtimePermissionExpectedMode(state, op);
            if (exclusiveAppUid(uid, packageName)) {
                AppOpsCompat.setRuntimePermissionUidMode(appOps, op, uid, expectedEffective,
                        packageName, AppStateEngine::publicOpName);
            } else {
                AppOpsCompat.setPackageModeIfNeeded(appOps, op, uid, packageName, expectedEffective);
                report.note(category, key, ResultCode.PARTIAL, "shared UID: preserved other packages' UID mode");
            }
            int actualEffective = getEffectiveOpMode(appOps, op, uid, packageName);
            if (reportRestoredLocationConstraint(appOps, uid, packageName, state, op, category, key,
                    expectedEffective, actualEffective, report)) {
                return; // Waiting/re-writing cannot override a device-wide location switch.
            }
            if (!modeEquivalent(expectedEffective, actualEffective)) {
                actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
                // The saved mode may settle while the effective result remains ignored.
                if (reportRestoredLocationConstraint(appOps, uid, packageName, state, op, category, key,
                        expectedEffective, actualEffective, report)) return;
            }
            if ("android.permission.WRITE_EXTERNAL_STORAGE".equals(key) && op == 60
                    && expectedEffective == AppOpsManagerHidden.MODE_IGNORED
                    && actualEffective == AppOpsManagerHidden.MODE_ALLOWED
                    && exclusiveAppUid(uid, packageName)) {
                // A matching stored UID entry can coexist with an effective allow.
                AppOpsCompat.setUidMode(appOps, op, uid, expectedEffective, AppStateEngine::publicOpName);
                actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
            }
            if (modeEquivalent(expectedEffective, actualEffective)) {
                report.success(category, key, "op=" + op + " uidMode=" + expectedEffective
                        + " effective=" + actualEffective);
            } else if (isAndroid17RuntimePermissionAppOpPackageFallback(key, op, expectedEffective, actualEffective)) {
                AppOpsCompat.setPackageModeIfNeeded(appOps, op, uid, packageName, expectedEffective);
                int fallbackEffective = getEffectiveOpMode(appOps, op, uid, packageName);
                if (reportRestoredLocationConstraint(appOps, uid, packageName, state, op, category, key,
                        expectedEffective, fallbackEffective, report)) return;
                if (!modeEquivalent(expectedEffective, fallbackEffective)) {
                    fallbackEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
                    if (reportRestoredLocationConstraint(appOps, uid, packageName, state, op, category, key,
                            expectedEffective, fallbackEffective, report)) return;
                }
                if (modeEquivalent(expectedEffective, fallbackEffective)) {
                    report.success(category, key, "op=" + op
                            + " uidMode=" + expectedEffective
                            + " packageModeFallback=" + expectedEffective
                            + " initialEffective=" + actualEffective
                            + " effective=" + fallbackEffective
                            + " strategy=runtime_permission_uid_package_fallback"
                            + " android17=true");
                } else {
                    report.mismatch(category, key, "op=" + op
                            + " expectedEffective=" + expectedEffective
                            + " actualEffective=" + fallbackEffective
                            + " initialEffective=" + actualEffective
                            + " strategy=runtime_permission_uid_package_fallback"
                            + " android17=true");
                }
            } else if (isVendorConstrainedImeCrossProfileAppOp(packageName, key, op, expectedEffective, actualEffective)) {
                report.vendorConstrainedSuccess(category, key,
                        "op=" + op
                                + " expectedEffective=" + expectedEffective
                                + " actualEffective=" + actualEffective
                                + " strategy=runtime_permission_uid"
                                + " vendorConstrained=true reason=platform_owned_active_ime_profile_appop");
            } else {
                report.mismatch(category, key, "op=" + op
                        + " expectedEffective=" + expectedEffective
                        + " actualEffective=" + actualEffective
                        + " strategy=runtime_permission_uid");
            }
        } catch (Throwable e) {
            report.failure(category, key, e);
        }
    }

    private static boolean isLegacySpecialAccessPackageFallback(String category, String key,
                                                                  JsonObject state, int op) {
        if (!"specialAccess".equals(category)) return false;
        if (!(op == 43 && "GET_USAGE_STATS".equals(key))
                && !(op == 92 && "MANAGE_EXTERNAL_STORAGE".equals(key))) return false;
        return booleanMember(state, "requested", false)
                && booleanMember(state, "supported", true)
                && nullableIntMember(state, "uidMode") == null
                && nullableModeEquivalent(AppOpsManagerHidden.MODE_DEFAULT, nullableIntMember(state, "packageMode"))
                && intMember(state, "mode", AppOpsManagerHidden.MODE_DEFAULT) == AppOpsManagerHidden.MODE_ALLOWED;
    }

    private static boolean isPackageRestrictedSettingsDeny(JsonObject state, int op) {
        return "android:access_restricted_settings".equals(publicOpName(op))
                && "package".equals(stringMember(state, "scope"))
                && Integer.valueOf(AppOpsManagerHidden.MODE_ERRORED).equals(nullableIntMember(state, "mode"))
                && Integer.valueOf(AppOpsManagerHidden.MODE_ERRORED).equals(nullableIntMember(state, "packageMode"))
                && Integer.valueOf(AppOpsManagerHidden.MODE_DEFAULT).equals(nullableIntMember(state, "uidMode"));
    }

    private static void restoreScopedAppOp(AppOpsManagerHidden appOps, int uid, String packageName,
                                           JsonObject state, int op, String effectiveField,
                                           String category, String key, boolean mirrorUidWhenUnknown,
                                           OperationReport report) {
        try {
            Integer packageMode = nullableIntMember(state, "packageMode");
            Integer uidMode = nullableIntMember(state, "uidMode");
            int expectedEffective = intMember(state, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);

            // JSON null means that scope could not be observed, not MODE_DEFAULT. Do not erase an
            // unknown scope. Package mode is restored only when it carries an actual integer.
            if (packageMode != null) {
                AppOpsCompat.setPackageModeIfNeeded(appOps, op, uid, packageName, packageMode);
            }
            if (uidMode != null && exclusiveAppUid(uid, packageName)) {
                AppOpsCompat.setUidModeIfNeeded(appOps, op, uid, uidMode,
                        AppStateEngine::publicOpName);
            } else if (mirrorUidWhenUnknown && exclusiveAppUid(uid, packageName)) {
                // Android 16/vendor battery AppOps may be uid-authoritative even when getUidMode
                // is hidden. Mirror the desired effective mode, matching the proven legacy path.
                AppOpsCompat.setUidModeIfNeeded(appOps, op, uid, expectedEffective,
                        AppStateEngine::publicOpName);
            }

            Integer actualPackage = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName);
            Integer actualUid = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
            int actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
            // A source UID default (3) can become an explicit overriding row on a
            // destination whose framework default is allow (0). Let package deny win.
            if ("otherAppOp".equals(category) && isPackageRestrictedSettingsDeny(state, op)
                    && actualEffective == AppOpsManagerHidden.MODE_DEFAULT
                    && packageMode.equals(actualPackage) && uidMode.equals(actualUid)
                    && exclusiveAppUid(uid, packageName)
                    && Integer.valueOf(AppOpsManagerHidden.MODE_ALLOWED).equals(AppOpsCompat.tryGetDefaultMode(op))) {
                try {
                    AppOpsCompat.setUidMode(appOps, op, uid, AppOpsManagerHidden.MODE_ALLOWED, AppStateEngine::publicOpName);
                    actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
                    actualUid = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
                    actualPackage = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName);
                } finally {
                    if (actualEffective != expectedEffective || !packageMode.equals(actualPackage)
                            || !Integer.valueOf(AppOpsManagerHidden.MODE_ALLOWED).equals(actualUid)) {
                        AppOpsCompat.setUidMode(appOps, op, uid, uidMode, AppStateEngine::publicOpName);
                        actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
                        actualUid = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
                    }
                }
            }
            boolean packageFallback = false;
            if (isLegacySpecialAccessPackageFallback(category, key, state, op)
                    && !modeEquivalent(expectedEffective, actualEffective)) {
                // Preserve unknown UID state, especially shared UIDs. Only the
                // selected package receives the source's effective allow mode.
                AppOpsCompat.setPackageModeIfNeeded(appOps, op, uid, packageName, expectedEffective);
                actualPackage = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName);
                actualUid = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
                actualEffective = readEffectiveModeWithRetry(appOps, op, uid, packageName, expectedEffective);
                packageFallback = true;
            }
            boolean packageOk = packageMode == null || nullableModeEquivalent(packageMode, actualPackage);
            boolean uidOk = uidMode == null || nullableModeEquivalent(uidMode, actualUid);
            boolean explicitScopeOk = (packageMode != null || uidMode != null) && packageOk && uidOk;
            boolean effectiveModeMatched = modeEquivalent(expectedEffective, actualEffective);
            boolean defaultNormalized = scopedDefaultEquivalent(op, expectedEffective, actualEffective,
                    packageMode, actualPackage, uidMode, actualUid);
            boolean effectiveOk = effectiveModeMatched || defaultNormalized || (explicitScopeOk && isEffectiveModeAdvisory(op));
            boolean scopeDriftIgnored = !packageOk || !uidOk;
            boolean rawScopeOk = (packageOk && uidOk)
                    || (effectiveModeMatched && isRawScopeDriftAllowed(category, op))
                    || (packageFallback && effectiveModeMatched
                        && nullableModeEquivalent(expectedEffective, actualPackage) && uidOk);
            if (rawScopeOk && effectiveOk) {
                String suffix = isEffectiveModeAdvisory(op) && !effectiveModeMatched
                        ? " advisoryEffective=" + actualEffective
                        : " mode=" + actualEffective;
                String drift = scopeDriftIgnored
                        ? " scopeDriftIgnored=true expectedPackage=" + String.valueOf(packageMode)
                        + " actualPackage=" + String.valueOf(actualPackage)
                        + " expectedUid=" + String.valueOf(uidMode)
                        + " actualUid=" + String.valueOf(actualUid)
                        : "";
                report.success(category, key, "op=" + op + suffix
                        + " packageMode=" + String.valueOf(actualPackage)
                        + " uidMode=" + String.valueOf(actualUid)
                        + " packageFallback=" + packageFallback + drift
                        + (defaultNormalized ? " effectiveConstraint=matching_scopes_target_default" : ""));
            } else if ("permissionAppOp".equals(category)
                    && isVendorConstrainedImeCrossProfileAppOp(packageName, key, op, expectedEffective, actualEffective)
                    && packageOk && uidOk) {
                report.vendorConstrainedSuccess(category, key, "op=" + op
                        + " expectedEffective=" + expectedEffective + " actualEffective=" + actualEffective
                        + " expectedPackage=" + String.valueOf(packageMode) + " actualPackage=" + String.valueOf(actualPackage)
                        + " expectedUid=" + String.valueOf(uidMode) + " actualUid=" + String.valueOf(actualUid)
                        + " strategy=scoped_appop"
                        + " vendorConstrained=true reason=platform_owned_active_ime_profile_appop");
            } else {
                report.mismatch(category, key, "op=" + op
                        + " expectedEffective=" + expectedEffective + " actualEffective=" + actualEffective
                        + " expectedPackage=" + String.valueOf(packageMode) + " actualPackage=" + String.valueOf(actualPackage)
                        + " expectedUid=" + String.valueOf(uidMode) + " actualUid=" + String.valueOf(actualUid)
                        + " packageFallback=" + packageFallback);
            }
        } catch (Throwable e) {
            if ("permissionAppOp".equals(category)
                    && isNonRestorablePermissionAppOp(key, op)
                    && classifyThrowable(e) == ResultCode.BAD_REQUEST) {
                report.success(category, key,
                        "skipped non-restorable framework-private AppOp op=" + op
                                + " reason=" + failureMessage(e));
                return;
            }
            if ("otherAppOp".equals(category)
                    && isNonRestorableOtherAppOp(op, key)
                    && classifyThrowable(e) == ResultCode.BAD_REQUEST) {
                report.success(category, key,
                        "skipped framework-rejected unknown/private AppOp op=" + op
                                + " reason=" + failureMessage(e));
                return;
            }
            report.failure(category, key, e);
        }
    }

    private static boolean isEffectiveModeAdvisory(int op) {
        // OP_START_FOREGROUND / android:start_foreground. Package mode is restorable,
        // but effective mode may stay MODE_DEFAULT on Android 16 vendor builds.
        return op == 76;
    }

    private static boolean isRawScopeDriftAllowed(String category, int op) {
        // For informational otherAppOps, the user-visible behavior is the effective
        // mode. Some Android 15/16 vendor builds normalize package rows back to
        // MODE_DEFAULT (or delete them) while unsafeCheckOpNoThrow() still returns
        // the desired effective mode. Do not turn that into a restore failure.
        return "otherAppOp".equals(category) || isDerivedEffectiveOtherAppOp(op);
    }

    private static boolean isDerivedEffectiveOtherAppOp(int op) {
        // Some location-related otherAppOps are derived/ephemeral on Android 15/16
        // vendor ROMs.  After restore, unsafeCheckOpNoThrow() can report the desired
        // effective mode while getOpsForPackage() omits the explicit package row.
        // Treat a missing row as semantically acceptable for these derived ops, just
        // as restorePackageState already tolerates package/uid raw-scope drift when
        // the effective behavior was restored.
        // OP_GPS / android:gps
        // OP_WIFI_SCAN / android:wifi_scan
        // OP_MONITOR_LOCATION / android:monitor_location
        // OP_MONITOR_HIGH_POWER_LOCATION / android:monitor_location_high_power
        return op == 2 || op == 10 || op == 41 || op == 42;
    }

    private static int readEffectiveModeWithRetry(AppOpsManagerHidden appOps, int op, int uid,
                                                   String packageName, int expected) {
        int actual = getEffectiveOpMode(appOps, op, uid, packageName);
        for (int attempt = 0; attempt < 3 && !modeEquivalent(expected, actual); attempt++) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            actual = getEffectiveOpMode(appOps, op, uid, packageName);
        }
        return actual;
    }

    private static JsonObject verifyPackageState(PackageManager realPm, PackageManagerHidden pmHidden,
                                                 AppOpsManagerHidden appOps, UserHandle user, int userId,
                                                 String packageName, JsonObject desired,
                                                 GooglePackageSnapshot playStore,
                                                 GooglePackageSnapshot playServices, Set<String> idleWhitelist) throws Exception {
        PackageInfo packageInfo = pmHidden.getPackageInfoAsUser(packageName, snapshotPackageFlags(), userId);
        JsonObject current = snapshotPackage(realPm, pmHidden, appOps, idleWhitelist, user, userId,
                packageName, playStore, playServices);
        JsonObject root = baseRecord("verify", userId, packageName);
        JsonArray mismatches = new JsonArray();
        JsonArray effectiveConstraints = new JsonArray();

        compareInstallState(desired, current, mismatches);
        JsonArray unsupported = new JsonArray();
        comparePermissionState(desired, current, mismatches, effectiveConstraints, unsupported, realPm);
        compareSpecialAccessState(desired, current, mismatches, effectiveConstraints);
        compareOtherAppOpsState(desired, current, mismatches, effectiveConstraints, unsupported, appOps, packageInfo.applicationInfo.uid, packageName);
        if (unsupported.size() > 0) root.add("skippedUnsupported", unsupported);
        compareBatteryState(desired, current, mismatches, effectiveConstraints);
        compareSsaidState(desired, current, mismatches);
        if (desired.has("ssaid") && !desired.get("ssaid").isJsonNull()) {
            JsonObject ssaidResult = new JsonObject();
            ssaidResult.add("expected", desired.get("ssaid"));
            ssaidResult.add("actual", current.get("ssaid"));
            boolean matched = true;
            for (JsonElement e : mismatches) {
                if ("ssaid".equals(stringMember(e.getAsJsonObject(), "path"))) matched = false;
            }
            ssaidResult.addProperty("status", matched ? "ok" : "failed");
            root.add("ssaidVerification", ssaidResult);
        }

        root.addProperty("uid", packageInfo.applicationInfo.uid);
        root.add("mismatches", mismatches);
        if (effectiveConstraints.size() > 0) root.add("effectiveConstraints", effectiveConstraints);
        JsonObject currentResult = objectMember(current, "result");
        if (currentResult != null) root.add("currentSnapshotResult", currentResult.deepCopy());
        ResultCode currentCode = resultCodeFromRecord(current);
        ResultCode code;
        String message = null;
        if (mismatches.size() > 0) {
            boolean vendorOnly = allVendorConstrainedMismatches(packageName, mismatches);
            if (vendorOnly) {
                code = ResultCode.VERIFY_VENDOR_CONSTRAINED;
                message = mismatches.size() + " vendor constrained AppState mismatch(es)";
                root.addProperty("vendorConstrained", true);
                root.addProperty("vendorConstraintCount", mismatches.size());
                root.add("vendorConstraintPaths", vendorConstraintPaths(mismatches));
            } else {
                code = ResultCode.VERIFY_MISMATCH;
                message = mismatches.size() + " AppState mismatch(es)";
            }
        } else if (currentCode != ResultCode.OK) {
            code = ResultCode.PARTIAL;
            message = "current snapshot was partial";
        } else {
            code = ResultCode.OK;
        }
        setResult(root, code, message);
        return root;
    }

    private static boolean allVendorConstrainedMismatches(String packageName, JsonArray mismatches) {
        if (mismatches == null || mismatches.size() == 0) return false;
        for (JsonElement element : mismatches) {
            if (element == null || !element.isJsonObject()) return false;
            if (!isVendorConstrainedMismatch(packageName, element.getAsJsonObject())) return false;
        }
        return true;
    }

    private static JsonArray vendorConstraintPaths(JsonArray mismatches) {
        JsonArray out = new JsonArray();
        if (mismatches == null) return out;
        Set<String> seen = new HashSet<>();
        for (JsonElement element : mismatches) {
            if (element == null || !element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject();
            String path = stringMember(item, "path");
            if (path.isEmpty() || seen.contains(path)) continue;
            seen.add(path);
            out.add(path);
        }
        return out;
    }

    private static boolean isVendorConstrainedMismatch(String packageName, JsonObject mismatch) {
        if (mismatch == null) return false;
        String path = stringMember(mismatch, "path");
        String message = stringMember(mismatch, "message");
        if (path.startsWith("permissions.") && path.endsWith(".granted")
                && "value mismatch".equals(message)
                && booleanMember(mismatch, "platformFixed", false)
                && isPolicyFixedPermission(intMember(mismatch, "currentPermissionFlags", 0))) return true;
        JsonElement expected = mismatch.has("expected") ? mismatch.get("expected") : null;
        JsonElement actual = mismatch.has("actual") ? mismatch.get("actual") : null;
        if ("otherAppOps.119.mode".equals(path)
                && jsonModeIs(expected, 0) && jsonModeIs(actual, 3)
                && "effective mode mismatch".equals(message)) return true;
        if ("otherAppOps.119".equals(path)
                && jsonIsNull(actual) && jsonObjectOpIs(expected, 119)
                && jsonObjectStringIs(expected, "publicName", "android:access_restricted_settings")
                && "missing AppOp record".equals(message)) return true;
        if ("otherAppOps.87".equals(path)
                && jsonIsNull(actual) && jsonObjectOpIs(expected, 87)
                && jsonObjectStringIs(expected, "publicName", "android:legacy_storage")
                && "missing AppOp record".equals(message)) return true;
        if (isDefaultOrSystemDialerPackage(packageName)) {
            if ("permissions.android.permission.WRITE_SECURE_SETTINGS.granted".equals(path)
                    && jsonBooleanIs(expected, false) && jsonBooleanIs(actual, true)
                    && "value mismatch".equals(message)) return true;
            if ("permissions.android.permission.INTERACT_ACROSS_USERS.granted".equals(path)
                    && jsonBooleanIs(expected, false) && jsonBooleanIs(actual, true)
                    && "value mismatch".equals(message)) return true;
        }
        if ("batterySettings.RUN_IN_BACKGROUND.mode".equals(path)
                && jsonModeIs(expected, 0) && jsonModeIs(actual, 3)
                && "effective mode mismatch".equals(message)) return true;
        if ("permissions.android.permission.GET_ACCOUNTS".equals(path)
                && jsonIsNull(actual) && jsonObjectStringIs(expected, "name", "android.permission.GET_ACCOUNTS")
                && "missing permission record".equals(message)) return true;
        if ("otherAppOps.36.mode".equals(path)
                && jsonModeIs(expected, 1) && jsonModeIs(actual, 4)
                && "effective mode mismatch".equals(message)) return true;
        // Android 16 may derive INTERACT_ACROSS_PROFILES AppOp for the active/system IME.
        // This is platform policy owned by profile/input-method services, not a durable
        // package AppState bit that root restore can force across users/ROMs.
        if ("permissions.android.permission.INTERACT_ACROSS_PROFILES.appOp.appOpMode".equals(path)
                && packageName != null && packageName.contains("inputmethod")
                && "effective mode mismatch".equals(message)) {
            if ((jsonModeIs(expected, 3) && jsonModeIs(actual, 0))
                    || (jsonModeIs(expected, 0) && jsonModeIs(actual, 3))) return true;
        }
        // Location mode differences alone do not establish a platform restriction.
        if (isAndroid17PlatformPermissionPolicyMismatch(packageName, path, expected, actual, message)) return true;
        return false;
    }

    private static boolean isAndroid17PlatformPermissionPolicyMismatch(String packageName, String path,
                                                                       JsonElement expected, JsonElement actual,
                                                                       String message) {
        if (Build.VERSION.SDK_INT < 37) return false;
        if (!"value mismatch".equals(message)) return false;
        if (!jsonBooleanIs(expected, false) || !jsonBooleanIs(actual, true)) return false;
        if (packageName == null) return false;
        if ("com.google.android.verifier".equals(packageName)) {
            return "permissions.android.permission.INTERACT_ACROSS_USERS.granted".equals(path);
        }
        if ("com.google.android.as.oss".equals(packageName)
                || "com.google.android.as".equals(packageName)
                || packageName.startsWith("com.google.android.as.")) {
            return "permissions.android.permission.WRITE_SECURE_SETTINGS.granted".equals(path)
                    || "permissions.android.permission.MANAGE_VIRTUAL_MACHINE.granted".equals(path);
        }
        return false;
    }

    private static boolean jsonModeIs(JsonElement element, int value) {
        if (element == null || element.isJsonNull()) return false;
        try {
            if (element.isJsonPrimitive()) return String.valueOf(value).equals(element.getAsString());
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean jsonIsNull(JsonElement element) {
        return element == null || element.isJsonNull();
    }

    private static boolean jsonBooleanIs(JsonElement element, boolean value) {
        if (element == null || element.isJsonNull()) return false;
        try {
            if (element.isJsonPrimitive()) return element.getAsBoolean() == value;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean jsonObjectOpIs(JsonElement element, int op) {
        if (element == null || !element.isJsonObject()) return false;
        return intMember(element.getAsJsonObject(), "op", -1) == op;
    }

    private static boolean jsonObjectStringIs(JsonElement element, String key, String value) {
        if (element == null || !element.isJsonObject()) return false;
        return value.equals(stringMember(element.getAsJsonObject(), key));
    }

    private static void compareInstallState(JsonObject desired, JsonObject current, JsonArray mismatches) {
        JsonObject expected = objectMember(desired, "installDiagnostics");
        JsonObject actual = objectMember(current, "installDiagnostics");
        if (expected == null || actual == null) return;
        compareScalar(mismatches, "installDiagnostics.versionCode", expected, actual, "versionCode", false);
        compareScalar(mismatches, "installDiagnostics.signingSha256", expected, actual, "signingSha256", false);
        compareScalar(mismatches, "installDiagnostics.splitCount", expected, actual, "splitCount", false);
    }

    private static void comparePermissionState(JsonObject desired, JsonObject current, JsonArray mismatches, JsonArray notes, JsonArray unsupported, PackageManager pm) {
        Map<String, JsonObject> expected = indexArrayByString(desired.getAsJsonArray("permissions"), "name");
        Map<String, JsonObject> actual = indexArrayByString(current.getAsJsonArray("permissions"), "name");
        int mask = permissionFlagRestoreMask();
        for (Map.Entry<String, JsonObject> entry : expected.entrySet()) {
            String name = entry.getKey();
            JsonObject e = entry.getValue();
            int op = savedOp(e, "appOp");
            boolean runtime = booleanMember(e, "runtime", false);
            boolean development = booleanMember(e, "development", false);
            boolean legacySpecialOrNonSnapshot = isSpecialAccessOp(op)
                    || isNonRestorablePermissionAppOp(name, op)
                    || (runtime && !isSnapshotPermissionName(name));
            JsonObject a = actual.get(name);
            if (a == null) {
                try {
                    pm.getPermissionInfo(name, 0);
                } catch (PackageManager.NameNotFoundException absent) {
                    unsupported.add(name);
                    continue;
                } catch (RuntimeException failure) {
                    addMismatch(mismatches, "permissions." + name, e, null, "target permission lookup failed");
                    continue;
                }
                if (legacySpecialOrNonSnapshot) {
                    // Old app_details can carry special-access/install-time permissions in
                    // the permissions array. New schema intentionally emits those through
                    // specialAccess/other AppOps or omits non-restorable grant rows.
                    continue;
                }
                if (runtime || development) {
                    // If a newer installed APK no longer requests a runtime/development
                    // permission that existed in the backup, Android cannot restore it.
                    // The restore path already records this as UNSUPPORTED; verify should
                    // not convert package manifest drift into an AppState mismatch.
                    continue;
                }
                addMismatch(mismatches, "permissions." + name, e, null, "missing permission record");
                continue;
            }
            if (!legacySpecialOrNonSnapshot) {
                int grantMismatchStart = mismatches.size();
                compareScalar(mismatches, "permissions." + name + ".granted", e, a, "granted", false);
                // Only evidence from the fresh target snapshot may classify a
                // mismatch as policy constrained. Never trust backup flags.
                if (mismatches.size() > grantMismatchStart && !a.has("flagsError")
                        && isPolicyFixedPermission(intMember(a, "flags", 0))) {
                    JsonObject mismatch = mismatches.get(grantMismatchStart).getAsJsonObject();
                    mismatch.addProperty("platformFixed", true);
                    mismatch.addProperty("currentPermissionFlags", intMember(a, "flags", 0));
                }
                if (e.has("flags")) {
                    int ef = intMember(e, "flags", 0) & mask;
                    int af = intMember(a, "flags", 0) & mask;
                    if (ef != af) addMismatch(mismatches, "permissions." + name + ".flags", ef, af, "restorable flag mask mismatch");
                }
            }
            if (op != AppOpsManagerHidden.OP_NONE
                    && !isSpecialAccessOp(op)
                    && !isNonRestorablePermissionAppOp(name, op)) {
                if (runtime && !legacySpecialOrNonSnapshot) {
                    int expectedMode = runtimePermissionExpectedMode(e, op);
                    int actualMode = intMember(a, "appOpMode", AppOpsManagerHidden.MODE_DEFAULT);
                    String path = "permissions." + name + ".appOp.appOpMode";
                    Boolean enabled = a.has("locationEnabled") && !a.get("locationEnabled").isJsonNull()
                            ? a.get("locationEnabled").getAsBoolean() : null;
                    if (isLocationPermission(name, op) && AppOpModePolicy.locationDisabledMatches(
                            expectedMode, actualMode, nullableIntMember(a, "appOpStoredMode"),
                            enabled, booleanMember(a, "granted", false))) {
                        addEffectiveConstraint(notes, path, expectedMode, actualMode, "location_disabled");
                    } else if (isLocationPermission(name, op) && Boolean.FALSE.equals(enabled)
                            && booleanMember(a, "granted", false) && expectedMode == actualMode
                            && actualMode == AppOpsManagerHidden.MODE_IGNORED
                            && nullableIntMember(a, "appOpStoredMode") != null
                            && nullableIntMember(a, "appOpStoredMode") != expectedMode) {
                        addMismatch(mismatches, "permissions." + name + ".appOpStoredMode", expectedMode,
                                nullableIntMember(a, "appOpStoredMode"), "stored mode differs under location restriction");
                    } else if (!modeEquivalent(expectedMode, actualMode)) {
                        addMismatch(mismatches, path, expectedMode, actualMode, "effective mode mismatch");
                    }
                } else {
                    compareOpState(mismatches, "permissions." + name + ".appOp", e, a, "appOpMode", notes);
                }
            }
        }
    }

    private static void compareSpecialAccessState(JsonObject desired, JsonObject current, JsonArray mismatches, JsonArray notes) {
        JsonObject expected = desired.getAsJsonObject("specialAccess");
        JsonObject actual = current.getAsJsonObject("specialAccess");
        for (Map.Entry<String, JsonElement> entry : expected.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject e = entry.getValue().getAsJsonObject();
            if (!booleanMember(e, "supported", true)
                    || !booleanMember(e, "requested", false)) continue;
            JsonObject a = objectMember(actual, entry.getKey());
            if (a == null) {
                addMismatch(mismatches, "specialAccess." + entry.getKey(), e, null, "missing special access record");
                continue;
            }
            if (isLegacySpecialAccessPackageFallback("specialAccess", entry.getKey(), e,
                    savedOp(e, "op"))
                    && nullableModeEquivalent(AppOpsManagerHidden.MODE_ALLOWED, nullableIntMember(a, "packageMode"))
                    && intMember(a, "mode", AppOpsManagerHidden.MODE_DEFAULT) == AppOpsManagerHidden.MODE_ALLOWED) {
                // A package-only migration is intentional; source UID was unknown.
                continue;
            }
            compareOpState(mismatches, "specialAccess." + entry.getKey(), e, a, "mode", notes);
        }
    }

    private static void compareOtherAppOpsState(JsonObject desired, JsonObject current, JsonArray mismatches, JsonArray notes, JsonArray unsupported,
                                                AppOpsManagerHidden appOps, int uid, String packageName) {
        Map<Integer, JsonObject> expected = indexArrayByInt(desired.getAsJsonArray("otherAppOps"), "op");
        Map<Integer, JsonObject> actual = indexArrayByInt(current.getAsJsonArray("otherAppOps"), "op");
        for (Map.Entry<Integer, JsonObject> entry : expected.entrySet()) {
            JsonObject e = entry.getValue();
            String savedName = stringMember(e, "publicName");
            if (savedName.isEmpty()) savedName = stringMember(e, "appOpPublicName");
            if (savedName.startsWith("MIUI:")) {
                if (!isCanonicalMiuiOp(e, savedName)) {
                    addMismatch(mismatches, "otherAppOps." + entry.getKey(), e, null, "invalid vendor AppOp identity");
                    continue;
                }
                if (savedOtherOp(e) == AppOpsManagerHidden.OP_NONE) {
                    unsupported.add(savedName);
                    continue;
                }
            }
            int targetOp = entry.getKey();
            if (savedName.matches("android:[a-z][a-z0-9_]*")) {
                targetOp = savedOtherOp(e);
                if (targetOp == AppOpsManagerHidden.OP_NONE) {
                    try {
                        targetOp = AppOpsManagerHidden.strOpToOp(savedName);
                    } catch (IllegalArgumentException absent) {
                        unsupported.add(savedName);
                        continue;
                    } catch (Exception | LinkageError failure) {
                        addMismatch(mismatches, "otherAppOps." + entry.getKey(), e, null, "target AppOp lookup failed");
                        continue;
                    }
                }
            }
            if (isNonRestorableOtherAppOp(targetOp, publicOpName(targetOp))) continue;
            JsonObject a = actual.get(targetOp);
            if (savedName.startsWith("MIUI:")) {
                int op = entry.getKey();
                Integer pkgMode = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName);
                Integer uidMode = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
                String path = "otherAppOps." + op;
                if (nullableIntMember(e, "packageMode") != null && !nullableIntMember(e, "packageMode").equals(pkgMode))
                    addMismatch(mismatches, path + ".packageMode", e.get("packageMode"), pkgMode, "package mode mismatch");
                if (nullableIntMember(e, "uidMode") != null && !nullableIntMember(e, "uidMode").equals(uidMode))
                    addMismatch(mismatches, path + ".uidMode", e.get("uidMode"), uidMode, "uid mode mismatch");
                int effective = appOps.unsafeCheckOpRawNoThrow(op, uid, packageName);
                if (effective != intMember(e, "mode", AppOpsManagerHidden.MODE_DEFAULT))
                    addMismatch(mismatches, path + ".mode", e.get("mode"), effective, "effective mode mismatch");
                continue;
            }
            if (a == null) {
                // getOpsForPackage() only returns AppOps that have an explicit non-default
                // package record on many Android builds.  If the canonical backup expected
                // a pure default state (packageMode/default, uidMode/null or default,
                // effective mode/default), the missing row is semantically identical to
                // MODE_DEFAULT and must not fail verify.  This hit op=119
                // android:access_restricted_settings after restore: setting it to default
                // removed the row, which is the correct platform representation.
                if (isDefaultAppOpRecord(e, "mode")) continue;
                if (isDerivedEffectiveOtherAppOp(targetOp)) continue;
                addMismatch(mismatches, "otherAppOps." + entry.getKey(), e, null, "missing AppOp record");
                continue;
            }
            compareOpState(mismatches, "otherAppOps." + entry.getKey(), e, a, "mode", notes);
        }
    }

    private static void compareBatteryState(JsonObject desired, JsonObject current, JsonArray mismatches, JsonArray notes) {
        JsonObject expected = desired.getAsJsonObject("batterySettings");
        JsonObject actual = current.getAsJsonObject("batterySettings");
        for (String key : Arrays.asList("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND")) {
            JsonObject e = objectMember(expected, key);
            if (e == null || !booleanMember(e, "supported", true)) continue;
            JsonObject a = objectMember(actual, key);
            if (a == null) {
                addMismatch(mismatches, "batterySettings." + key, e, null, "missing battery AppOp record");
                continue;
            }
            compareOpState(mismatches, "batterySettings." + key, e, a, "mode", notes);
        }
        // An unreadable whitelist is unknown, not false. Snapshot PARTIAL below
        // still prevents verification from claiming success for unavailable data.
        if (actual != null && actual.has("deviceidleWhitelist")
                && !actual.get("deviceidleWhitelist").isJsonNull()) {
            compareScalar(mismatches, "batterySettings.deviceidleWhitelist", expected, actual,
                    "deviceidleWhitelist", false);
        }
    }

    private static void compareSsaidState(JsonObject desired, JsonObject current, JsonArray mismatches) {
        if (!desired.has("ssaid") || desired.get("ssaid").isJsonNull()) return;
        JsonElement expected = desired.get("ssaid");
        JsonElement actual = current.has("ssaid") ? current.get("ssaid") : null;
        String expectedNorm = null;
        String actualNorm = null;
        try {
            if (expected != null && !expected.isJsonNull()) {
                expectedNorm = SsaidUtil.normalizeSsaidOrNull(expected.getAsString());
            }
            if (actual != null && !actual.isJsonNull()) {
                actualNorm = SsaidUtil.normalizeSsaidOrNull(actual.getAsString());
            }
        } catch (Throwable ignored) {
            expectedNorm = null;
            actualNorm = null;
        }
        if (expectedNorm != null && actualNorm != null) {
            if (!expectedNorm.equals(actualNorm)) {
                addMismatch(mismatches, "ssaid", expectedNorm, actualNorm, "SSAID mismatch");
            }
            return;
        }
        if (!jsonElementEquals(expected, actual)) {
            addMismatch(mismatches, "ssaid", expected, actual, "SSAID mismatch");
        }
    }

    private static void compareEffectiveOpState(JsonArray mismatches, String path,
                                                JsonObject expected, JsonObject actual,
                                                String effectiveField) {
        int expectedMode = intMember(expected, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);
        int actualMode = intMember(actual, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);
        if (!modeEquivalent(expectedMode, actualMode)) {
            addMismatch(mismatches, path + "." + effectiveField, expectedMode, actualMode,
                    "effective mode mismatch");
        }
    }

    private static void compareOpState(JsonArray mismatches, String path, JsonObject expected,
                                       JsonObject actual, String effectiveField, JsonArray notes) {
        int op = savedOp(expected, expected.has("appOp") ? "appOp" : "op");
        boolean packageCompared = false;
        boolean packageOk = true;
        boolean uidCompared = false;
        boolean uidOk = true;
        if (expected.has("packageMode") && !expected.get("packageMode").isJsonNull()) {
            packageCompared = true;
            Integer e = nullableIntMember(expected, "packageMode");
            Integer a = nullableIntMember(actual, "packageMode");
            packageOk = nullableModeEquivalent(e, a);
            if (!packageOk) {
                addMismatch(mismatches, path + ".packageMode", e, a, "package mode mismatch");
            }
        }
        if (expected.has("uidMode") && !expected.get("uidMode").isJsonNull()) {
            uidCompared = true;
            Integer e = nullableIntMember(expected, "uidMode");
            Integer a = nullableIntMember(actual, "uidMode");
            uidOk = nullableModeEquivalent(e, a);
            if (!uidOk && path.startsWith("otherAppOps.") && isPackageRestrictedSettingsDeny(expected, op)
                    && packageOk && Integer.valueOf(AppOpsManagerHidden.MODE_ALLOWED).equals(a)
                    && a.equals(AppOpsCompat.tryGetDefaultMode(op))
                    && intMember(actual, effectiveField, -1) == AppOpsManagerHidden.MODE_ERRORED) {
                uidOk = true;
                addEffectiveConstraint(notes, path + ".uidMode", e, a, "package_deny_target_uid_default");
            }
            if (!uidOk) {
                addMismatch(mismatches, path + ".uidMode", e, a, "uid mode mismatch");
            }
        }
        // Some Android 15/16 vendor builds report OP_START_FOREGROUND's effective
        // unsafeCheckOpNoThrow() result as MODE_DEFAULT even after the package-scoped
        // override was correctly written and can be read back from getOpsForPackage().
        // For such ops, the restorable state is the explicit package/uid scope; the
        // effective value is diagnostic only and must not fail restore/verify.
        if (isEffectiveModeAdvisory(op) && (packageCompared || uidCompared) && packageOk && uidOk) {
            return;
        }
        int expectedMode = intMember(expected, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);
        int actualMode = intMember(actual, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);
        if (scopedDefaultEquivalent(op, expectedMode, actualMode,
                nullableIntMember(expected, "packageMode"), nullableIntMember(actual, "packageMode"),
                nullableIntMember(expected, "uidMode"), nullableIntMember(actual, "uidMode"))) {
            addEffectiveConstraint(notes, path + "." + effectiveField, expectedMode, actualMode,
                    "matching_scopes_target_default");
            return;
        }
        compareEffectiveOpState(mismatches, path, expected, actual, effectiveField);
    }

    private static void addEffectiveConstraint(JsonArray notes, String path, int expected,
                                               int actual, String reason) {
        JsonObject note = new JsonObject();
        note.addProperty("path", path);
        note.addProperty("expected", expected);
        note.addProperty("actual", actual);
        note.addProperty("reason", reason);
        note.addProperty("storedStateMatched", true);
        notes.add(note);
    }

    private static void compareScalar(JsonArray mismatches, String path, JsonObject expected,
                                      JsonObject actual, String key, boolean mode) {
        if (expected == null || !expected.has(key)) return;
        JsonElement e = expected.get(key);
        JsonElement a = actual != null && actual.has(key) ? actual.get(key) : null;
        boolean equal;
        if (mode && e != null && !e.isJsonNull() && a != null && !a.isJsonNull()) {
            equal = modeEquivalent(e.getAsInt(), a.getAsInt());
        } else {
            equal = jsonElementEquals(e, a);
        }
        if (!equal) addMismatch(mismatches, path, e, a, "value mismatch");
    }

    private static void addMismatch(JsonArray mismatches, String path, Object expected,
                                    Object actual, String message) {
        JsonObject item = new JsonObject();
        item.addProperty("path", path);
        addJsonValue(item, "expected", expected);
        addJsonValue(item, "actual", actual);
        item.addProperty("message", message);
        setResult(item, ResultCode.VERIFY_MISMATCH, message);
        mismatches.add(item);
    }

    private static void addJsonValue(JsonObject object, String key, Object value) {
        if (value == null) {
            addJsonNull(object, key);
        } else if (value instanceof JsonElement) {
            object.add(key, ((JsonElement) value).deepCopy());
        } else if (value instanceof Number) {
            object.addProperty(key, (Number) value);
        } else if (value instanceof Boolean) {
            object.addProperty(key, (Boolean) value);
        } else {
            object.addProperty(key, String.valueOf(value));
        }
    }

    private static boolean jsonElementEquals(JsonElement first, JsonElement second) {
        if (first == null || first.isJsonNull()) return second == null || second.isJsonNull();
        if (second == null || second.isJsonNull()) return false;
        if (first.equals(second) || first.toString().equals(second.toString())) return true;
        if (first.isJsonPrimitive() && second.isJsonPrimitive()) {
            try {
                java.math.BigDecimal a = first.getAsBigDecimal();
                java.math.BigDecimal b = second.getAsBigDecimal();
                return a.compareTo(b) == 0;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static Map<String, JsonObject> indexArrayByString(JsonArray array, String key) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        if (array == null) return out;
        for (JsonElement element : array) {
            if (!element.isJsonObject()) continue;
            JsonObject object = element.getAsJsonObject();
            String value = stringMember(object, key);
            if (!value.isEmpty()) out.put(value, object);
        }
        return out;
    }

    private static Map<Integer, JsonObject> indexArrayByInt(JsonArray array, String key) {
        Map<Integer, JsonObject> out = new LinkedHashMap<>();
        if (array == null) return out;
        for (JsonElement element : array) {
            if (!element.isJsonObject()) continue;
            JsonObject object = element.getAsJsonObject();
            int value = intMember(object, key, AppOpsManagerHidden.OP_NONE);
            if (value != AppOpsManagerHidden.OP_NONE) out.put(value, object);
        }
        return out;
    }

    private static Set<Integer> collectExpectedOps(JsonObject desired) {
        Set<Integer> out = new LinkedHashSet<>();
        JsonArray permissions = desired.getAsJsonArray("permissions");
        if (permissions != null) {
            for (JsonElement element : permissions) {
                if (!element.isJsonObject()) continue;
                addExpectedOp(out, savedOp(element.getAsJsonObject(), "appOp"));
            }
        }
        JsonObject special = desired.getAsJsonObject("specialAccess");
        if (special != null) {
            for (Map.Entry<String, JsonElement> entry : special.entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    JsonObject state = entry.getValue().getAsJsonObject();
                    if (booleanMember(state, "supported", true)
                            && booleanMember(state, "requested", false)) {
                        addExpectedOp(out, savedOp(state, "op"));
                    }
                }
            }
        }
        JsonArray other = desired.getAsJsonArray("otherAppOps");
        if (other != null) {
            for (JsonElement element : other) {
                if (!element.isJsonObject()) continue;
                int op = savedOtherOp(element.getAsJsonObject());
                if (!isNonRestorableOtherAppOp(op, publicOpName(op))) addExpectedOp(out, op);
            }
        }
        JsonObject battery = desired.getAsJsonObject("batterySettings");
        if (battery != null) {
            for (String key : Arrays.asList("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND")) {
                JsonObject state = objectMember(battery, key);
                if (state != null) addExpectedOp(out, savedOp(state, "op"));
            }
        }
        return out;
    }

    private static void addExpectedOp(Set<Integer> out, int op) {
        if (op != AppOpsManagerHidden.OP_NONE && op >= 0) out.add(op);
    }

    private static boolean modeEquivalent(int expected, int actual) {
        return expected == actual || equivalentAllowedMode(actual, expected);
    }

    private static boolean nullableModeEquivalent(Integer expected, Integer actual) {
        if (expected == null || expected == AppOpsManagerHidden.MODE_DEFAULT) {
            return actual == null || actual == AppOpsManagerHidden.MODE_DEFAULT;
        }
        if (actual == null) return false;
        return modeEquivalent(expected, actual);
    }

    private static boolean isDefaultAppOpRecord(JsonObject object, String effectiveField) {
        if (object == null) return true;
        Integer packageMode = nullableIntMember(object, "packageMode");
        Integer uidMode = nullableIntMember(object, "uidMode");
        int effective = intMember(object, effectiveField, AppOpsManagerHidden.MODE_DEFAULT);
        return nullableModeEquivalent(AppOpsManagerHidden.MODE_DEFAULT, packageMode)
                && nullableModeEquivalent(AppOpsManagerHidden.MODE_DEFAULT, uidMode)
                && modeEquivalent(AppOpsManagerHidden.MODE_DEFAULT, effective);
    }

    private static Integer nullableIntMember(JsonObject object, String name) {
        try {
            if (object == null || !object.has(name) || object.get(name).isJsonNull()) return null;
            return object.get(name).getAsInt();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean booleanMember(JsonObject object, String name, boolean fallback) {
        try {
            if (object == null || !object.has(name) || object.get(name).isJsonNull()) return fallback;
            return object.get(name).getAsBoolean();
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean permissionGrantedNow(PackageManagerHidden pm, String pkg, String permission, int userId) {
        PackageInfo fresh = pm.getPackageInfoAsUser(pkg, PackageManager.GET_PERMISSIONS, userId);
        if (fresh != null && fresh.requestedPermissions != null && fresh.requestedPermissionsFlags != null) {
            for (int i = 0; i < fresh.requestedPermissions.length; i++) {
                if (permission.equals(fresh.requestedPermissions[i]) && i < fresh.requestedPermissionsFlags.length)
                    return (fresh.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
            }
        }
        throw new IllegalStateException("permission grant readback unavailable");
    }

    private static boolean isPolicyFixedPermission(int flags) {
        int fixed = PermissionCompat.packageManagerFlag("FLAG_PERMISSION_SYSTEM_FIXED", 1 << 4)
                | PermissionCompat.packageManagerFlag("FLAG_PERMISSION_POLICY_FIXED", 1 << 2);
        return (flags & fixed) != 0;
    }

    private static int permissionFlagRestoreMask() {
        int mask = 0;
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_USER_SET", 1 << 0);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_USER_FIXED", 1 << 1);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_REVIEW_REQUIRED", 1 << 6);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_REVOKE_WHEN_REQUESTED", 1 << 14);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_AUTO_REVOKED", 1 << 15);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_ONE_TIME", 1 << 16);
        mask |= PermissionCompat.packageManagerFlag("FLAG_PERMISSION_SELECTED_LOCATION_ACCURACY", 1 << 19);
        return mask;
    }

    private static void setDeviceIdleWhitelist(String packageName, boolean enabled) throws Exception {
        Set<String> current = getDeviceIdleWhitelist();
        if (current == null) throw new UnsupportedOperationException("deviceidle whitelist unavailable");
        if (current.contains(packageName) == enabled) return;
        Throwable serviceFailure = null;
        try {
            Object service = HiddenApiServices.deviceIdle();
            if (enabled) {
                HiddenApiReflection.callRequired(service,
                        new HiddenApiReflection.Call("addPowerSaveWhitelistApp", packageName));
            } else {
                HiddenApiReflection.callRequired(service,
                        new HiddenApiReflection.Call("removePowerSaveWhitelistApp", packageName));
            }
            return;
        } catch (Throwable e) {
            serviceFailure = e;
        }
        String safePackage = packageName == null ? "" : packageName.replaceAll("[^A-Za-z0-9._-]", "");
        if (safePackage.isEmpty()) throw new IllegalArgumentException("invalid package for deviceidle whitelist");
        String prefix = enabled ? "+" : "-";
        int rc = runShellCommand("cmd deviceidle whitelist " + prefix + safePackage);
        if (rc != 0) {
            int fallbackRc = runShellCommand("dumpsys deviceidle whitelist " + prefix + safePackage);
            if (fallbackRc != 0) {
                if (serviceFailure instanceof Exception) throw (Exception) serviceFailure;
                throw new IllegalStateException("deviceidle whitelist update failed rc=" + rc + "/" + fallbackRc,
                        serviceFailure);
            }
        }
    }

    private static int runShellCommand(String command) throws Exception {
        return BoundedShell.run(command, 8000).code;
    }

    static List<String> parsePackageLines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("\\r?\\n")) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) continue;
            for (String token : value.split("\\s+")) {
                if (!token.isEmpty()) out.add(token);
            }
        }
        return dedupePackages(out);
    }

    private static JsonObject snapshotPackage(PackageManager realPm, PackageManagerHidden pmHidden,
                                              AppOpsManagerHidden appOps, Set<String> idleWhitelist,
                                              UserHandle user, int userId, String packageName,
                                              GooglePackageSnapshot playStore,
                                              GooglePackageSnapshot playServices) throws Exception {
        PackageInfo packageInfo = pmHidden.getPackageInfoAsUser(
                packageName, snapshotPackageFlags(), userId);
        JsonObject root = baseRecord("snapshot", userId, packageName);
        JsonArray errors = new JsonArray();
        ResultCode code = ResultCode.OK;

        JsonObject packageObject = new JsonObject();
        packageObject.addProperty("uid", packageInfo.applicationInfo.uid);
        packageObject.addProperty("label", safeLabel(realPm, packageInfo.applicationInfo, packageName));
        packageObject.addProperty("versionCode", longVersionCode(packageInfo));
        packageObject.addProperty("versionName", packageInfo.versionName == null ? "" : packageInfo.versionName);
        packageObject.addProperty("systemApp", (packageInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
        String installer = null;
        try {
            installer = realPm.getInstallerPackageName(packageName);
        } catch (Throwable e) {
            errors.add(errorObject("installer", ResultCode.PARTIAL, failureMessage(e)));
            code = ResultCode.PARTIAL;
        }
        if (installer == null) addJsonNull(packageObject, "installer");
        else packageObject.addProperty("installer", installer);
        root.add("package", packageObject);
        try {
            root.add("installDiagnostics", collectInstallDiagnostics(
                    realPm, packageInfo, installer, playStore, playServices));
        } catch (Throwable e) {
            root.add("installDiagnostics", new JsonObject());
            errors.add(errorObject("installDiagnostics", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }

        Map<Integer, Integer> rawOps;
        try {
            rawOps = readPackageOps(appOps, packageInfo.applicationInfo.uid, packageName);
        } catch (Throwable e) {
            rawOps = new LinkedHashMap<>();
            errors.add(errorObject("otherAppOps", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }
        Set<Integer> handledOps = new HashSet<>();
        Set<Integer> specialManagedOps = collectRequestedSpecialAccessOps(packageInfo);
        handledOps.addAll(specialManagedOps);
        try {
            root.add("permissions", collectPermissions(realPm, pmHidden, appOps, user, packageInfo,
                    rawOps, handledOps, specialManagedOps));
        } catch (Throwable e) {
            root.add("permissions", new JsonArray());
            errors.add(errorObject("permissions", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }

        JsonObject specialAccess;
        try {
            specialAccess = collectSpecialAccess(appOps, packageInfo);
            root.add("specialAccess", specialAccess);
            for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) {
                int op = resolveOp(descriptor.publicName);
                if (op != AppOpsManagerHidden.OP_NONE) handledOps.add(op);
            }
        } catch (Throwable e) {
            root.add("specialAccess", new JsonObject());
            errors.add(errorObject("specialAccess", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }

        try {
            root.add("batterySettings", collectBatterySettings(appOps, packageInfo, idleWhitelist));
            if (idleWhitelist == null) {
                errors.add(errorObject("batterySettings.deviceidleWhitelist", ResultCode.UNSUPPORTED,
                        "deviceidle whitelist unavailable; battery AppOps retained"));
                code = ResultCode.PARTIAL;
            }
            int runInBackground = resolveOp("android:run_in_background");
            int runAnyInBackground = resolveOp("android:run_any_in_background");
            if (runInBackground != AppOpsManagerHidden.OP_NONE) {
                handledOps.add(runInBackground);
                rawOps.remove(runInBackground);
            }
            if (runAnyInBackground != AppOpsManagerHidden.OP_NONE) {
                handledOps.add(runAnyInBackground);
                rawOps.remove(runAnyInBackground);
            }
        } catch (Throwable e) {
            root.add("batterySettings", new JsonObject());
            errors.add(errorObject("batterySettings", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }

        root.add("otherAppOps", collectOtherAppOps(appOps, packageInfo, rawOps, handledOps));

        try {
            String ssaid = SsaidUtil.readSsaidValue(userId, packageName, pmHidden);
            if (ssaid == null) addJsonNull(root, "ssaid");
            else root.addProperty("ssaid", ssaid);
        } catch (Throwable e) {
            addJsonNull(root, "ssaid");
            errors.add(errorObject("ssaid", classifyThrowable(e), failureMessage(e)));
            code = ResultCode.PARTIAL;
        }

        // Canonical schema v2 contract: every AppOp-bearing record always exposes both
        // packageMode and uidMode, even when one scope is unavailable (explicit JSON null).
        enforceScopedOpContract(root);
        // Drop non-restorable display/debug fields before persistence.
        compactSnapshotRecord(root);

        // Fail the package snapshot before serialization if the declared scoped-AppOps
        // contract is incomplete. This prevents capability/output drift in release builds.
        validateScopedOpContract(root);
        if (errors.size() > 0) root.add("errors", errors);
        setResult(root, code, code == ResultCode.PARTIAL ? "one or more optional fields failed" : null);
        return root;
    }

    private static JsonArray collectPermissions(PackageManager realPm, PackageManagerHidden pmHidden,
                                                AppOpsManagerHidden appOps, UserHandle user,
                                                PackageInfo packageInfo, Map<Integer, Integer> rawOps,
                                                Set<Integer> handledOps, Set<Integer> specialManagedOps) {
        JsonArray out = new JsonArray();
        String[] requested = packageInfo.requestedPermissions;
        int[] requestedFlags = packageInfo.requestedPermissionsFlags;
        if (requested == null) return out;
        for (int i = 0; i < requested.length; i++) {
            String permissionName = requested[i];
            JsonObject item = new JsonObject();
            item.addProperty("name", permissionName);
            item.addProperty("nameCn", AppStateLocalization.permissionCn(permissionName));
            boolean granted = requestedFlags != null && i < requestedFlags.length
                    && (requestedFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
            item.addProperty("granted", granted);
            try {
                item.addProperty("flags", pmHidden.getPermissionFlags(permissionName, packageInfo.packageName, user));
            } catch (Throwable e) {
                item.addProperty("flags", 0);
                item.addProperty("flagsError", failureMessage(e));
            }
            int protection = -1;
            int protectionFlags = 0;
            try {
                int[] info = permissionProtection(realPm, permissionName);
                protection = info[0];
                protectionFlags = info[1];
            } catch (Throwable ignored) {
            }
            item.addProperty("protection", protection);
            item.addProperty("protectionFlags", protectionFlags);
            item.addProperty("runtime", protection == PermissionInfo.PROTECTION_DANGEROUS);
            item.addProperty("development", (protectionFlags & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0);
            int op = AppOpsManagerHidden.OP_NONE;
            try {
                op = AppOpsManagerHidden.permissionToOpCode(permissionName);
            } catch (Throwable ignored) {
            }
            boolean managedBySpecialAccess = op != AppOpsManagerHidden.OP_NONE
                    && specialManagedOps.contains(op);
            item.addProperty("appOp", managedBySpecialAccess ? AppOpsManagerHidden.OP_NONE : op);
            if (!managedBySpecialAccess && op != AppOpsManagerHidden.OP_NONE) {
                String appOpPublicName = publicOpName(op);
                item.addProperty("appOpName", appOpPublicName);
                item.addProperty("appOpNameCn", AppStateLocalization.permissionCn(appOpPublicName));
            }
            if (managedBySpecialAccess) {
                item.addProperty("appOpManagedBy", "specialAccess");
            } else if (op != AppOpsManagerHidden.OP_NONE) {
                addScopedOpState(item, appOps, op, packageInfo.applicationInfo.uid,
                        packageInfo.packageName, "appOpMode");
                handledOps.add(op);
                rawOps.remove(op);
            }
            if ((!managedBySpecialAccess && op != AppOpsManagerHidden.OP_NONE)
                    || protection == PermissionInfo.PROTECTION_DANGEROUS
                    || (!managedBySpecialAccess
                    && (protectionFlags & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0)) {
                out.add(item);
            }
        }
        return out;
    }

    private static Set<Integer> collectRequestedSpecialAccessOps(PackageInfo packageInfo) {
        Set<Integer> out = new HashSet<>();
        for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) {
            if (!isSpecialAccessRequested(descriptor, packageInfo)) continue;
            int op = resolveOp(descriptor.publicName);
            if (op != AppOpsManagerHidden.OP_NONE) out.add(op);
        }
        return out;
    }

    private static boolean isSpecialAccessOp(int op) {
        if (op == AppOpsManagerHidden.OP_NONE) return false;
        for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) {
            if (resolveOp(descriptor.publicName) == op) return true;
        }
        return false;
    }

    private static boolean isNonRestorableOtherAppOp(int op, String publicName) {
        // Android 16 / vendor frameworks can leak private or table-incompatible AppOps
        // through getOpsForPackage() in old backups.  AppOpsService.verifyIncomingOp()
        // rejects direct setMode() for these values (observed: op154/op155 with
        // android:unknown(154/155)), so they are not safe user-facing state to restore.
        if (op == 154 || op == 155) return true;
        return publicName != null && publicName.startsWith("android:unknown(");
    }

    private static boolean isNonRestorablePermissionAppOp(String permissionName, int op) {
        // Android 15/16 vendor frameworks can expose android.permission.SYSTEM_APPLICATION_OVERLAY
        // in legacy permission rows with AppOp android:system_application_overlay / op=164,
        // but AppOpsService.verifyIncomingOp() rejects direct setMode() for that private op.
        // It is not one of the user-facing special-access knobs SpeedBackup can safely restore.
        return op == 164
                && "android.permission.SYSTEM_APPLICATION_OVERLAY".equals(permissionName);
    }

    private static boolean isNonRestorablePermissionFlags(String permissionName, int restorableFlags) {
        // Shizuku's API permission is an app-defined runtime permission. Some Android 16/vendor
        // builds reject updatePermissionFlags() for it even when the canonical backup only asks
        // for restorableFlags=0. Grant/revoke is still handled separately; the flags write is noise.
        return restorableFlags == 0
                && permissionName != null
                && permissionName.startsWith("moe.shizuku.manager.permission.");
    }

    private static boolean isSnapshotPermissionName(String permissionName) {
        if (permissionName == null) return false;
        try {
            int[] protection = permissionProtection(runtimeServices().packageManager, permissionName);
            int base = protection[0];
            int flags = protection[1];
            return base == PermissionInfo.PROTECTION_DANGEROUS
                    || (flags & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static JsonObject collectSpecialAccess(AppOpsManagerHidden appOps, PackageInfo packageInfo) {
        JsonObject out = new JsonObject();
        for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) {
            JsonObject item = new JsonObject();
            int op = resolveOp(descriptor.publicName);
            boolean supported = op != AppOpsManagerHidden.OP_NONE;
            boolean requested = isSpecialAccessRequested(descriptor, packageInfo);
            item.addProperty("keyCn", AppStateLocalization.specialCn(descriptor.key));
            item.addProperty("publicName", descriptor.publicName);
            item.addProperty("publicNameCn", AppStateLocalization.permissionCn(descriptor.publicName));
            if (descriptor.manifestPermission == null) addJsonNull(item, "manifestPermission");
            else {
                item.addProperty("manifestPermission", descriptor.manifestPermission);
                item.addProperty("manifestPermissionCn", AppStateLocalization.permissionCn(descriptor.manifestPermission));
            }
            item.addProperty("requested", requested);
            item.addProperty("supported", supported);
            item.addProperty("op", op);
            item.addProperty("source", "appop");
            if (supported) {
                int uid = packageInfo.applicationInfo.uid;
                Integer packageMode = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageInfo.packageName);
                Integer uidMode = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
                int mode = getEffectiveOpMode(appOps, op, uid, packageInfo.packageName);
                if (packageMode == null) addJsonNull(item, "packageMode");
                else item.addProperty("packageMode", packageMode);
                if (uidMode == null) addJsonNull(item, "uidMode");
                else item.addProperty("uidMode", uidMode);
                String scope = packageMode == null || uidMode == null ? "unknown" : "default";
                if (packageMode != null && packageMode != AppOpsManagerHidden.MODE_DEFAULT) scope = "package";
                else if (uidMode != null && uidMode != AppOpsManagerHidden.MODE_DEFAULT) scope = "uid";
                item.addProperty("scope", scope);
                item.addProperty("mode", mode);
                item.addProperty("modeName", modeName(mode));
                item.addProperty("modeCn", AppStateLocalization.modeCn(mode));
                item.addProperty("allowed", allowedMode(mode));
            } else {
                addJsonNull(item, "packageMode");
                addJsonNull(item, "uidMode");
                item.addProperty("scope", "unsupported");
                item.addProperty("mode", AppOpsManagerHidden.MODE_DEFAULT);
                item.addProperty("modeName", "unsupported");
                item.addProperty("modeCn", "不支援");
                item.addProperty("allowed", false);
            }
            out.add(descriptor.key, item);
        }
        return out;
    }

    private static JsonArray collectOtherAppOps(AppOpsManagerHidden appOps, PackageInfo packageInfo,
                                                Map<Integer, Integer> rawOps, Set<Integer> handledOps) {
        JsonArray out = new JsonArray();
        List<Map.Entry<Integer, Integer>> entries = new ArrayList<>(rawOps.entrySet());
        entries.sort(Comparator.comparingInt(e -> e.getKey()));
        for (Map.Entry<Integer, Integer> entry : entries) {
            if (handledOps.contains(entry.getKey())) continue;
            JsonObject item = new JsonObject();
            item.addProperty("op", entry.getKey());
            String opPublicName = publicOpName(entry.getKey());
            item.addProperty("publicName", opPublicName);
            item.addProperty("publicNameCn", AppStateLocalization.permissionCn(opPublicName));
            addScopedOpState(item, appOps, entry.getKey(), packageInfo.applicationInfo.uid,
                    packageInfo.packageName, "mode");
            out.add(item);
        }
        return out;
    }


    private static void compactSnapshotRecord(JsonObject root) {
        if (root == null) return;

        JsonObject install = objectMember(root, "installDiagnostics");
        if (install != null) {
            JsonObject compact = new JsonObject();
            copyJsonMember(install, compact, "installer");
            copyJsonMember(install, compact, "installing");
            copyJsonMember(install, compact, "initiating");
            copyJsonMember(install, compact, "packageSourceName");
            copyJsonMember(install, compact, "versionCode");
            copyJsonMember(install, compact, "versionName");
            copyJsonMember(install, compact, "signingSha256");
            copyJsonMember(install, compact, "splitCount");
            root.add("installDiagnostics", compact);
        }

        JsonArray permissions = root.getAsJsonArray("permissions");
        if (permissions != null) {
            for (JsonElement element : permissions) {
                if (!element.isJsonObject()) continue;
                pruneJsonObject(element.getAsJsonObject(),
                        "name", "nameCn", "granted", "flags", "flagsError",
                        "runtime", "development", "appOp", "appOpName", "appOpNameCn", "appOpManagedBy",
                        "packageMode", "uidMode", "scope", "appOpMode", "appOpModeName", "appOpModeCn",
                        "appOpStoredMode", "appOpRestoreMode", "locationEnabled");
            }
        }

        JsonObject specialAccess = objectMember(root, "specialAccess");
        if (specialAccess != null) {
            for (Map.Entry<String, JsonElement> entry : specialAccess.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                pruneJsonObject(entry.getValue().getAsJsonObject(),
                        "keyCn", "requested", "supported", "op", "publicName", "publicNameCn", "manifestPermission", "manifestPermissionCn",
                        "packageMode", "uidMode", "scope", "mode", "modeName", "modeCn");
            }
        }

        JsonArray otherAppOps = root.getAsJsonArray("otherAppOps");
        if (otherAppOps != null) {
            for (JsonElement element : otherAppOps) {
                if (!element.isJsonObject()) continue;
                pruneJsonObject(element.getAsJsonObject(),
                        "op", "publicName", "publicNameCn", "packageMode", "uidMode", "scope", "mode", "modeName", "modeCn");
            }
        }

        JsonObject battery = objectMember(root, "batterySettings");
        if (battery != null) {
            for (String key : Arrays.asList("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND")) {
                JsonObject item = objectMember(battery, key);
                if (item != null) {
                    pruneJsonObject(item,
                            "op", "publicName", "publicNameCn", "supported", "packageMode", "uidMode", "scope", "mode", "modeName", "modeCn");
                }
            }
        }
    }

    private static void copyJsonMember(JsonObject from, JsonObject to, String name) {
        if (from == null || to == null || !from.has(name)) return;
        JsonElement value = from.get(name);
        to.add(name, value == null ? JsonNull.INSTANCE : value.deepCopy());
    }

    private static void pruneJsonObject(JsonObject object, String... keepNames) {
        if (object == null) return;
        Set<String> keep = new HashSet<>(Arrays.asList(keepNames));
        List<String> remove = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            if (!keep.contains(entry.getKey())) remove.add(entry.getKey());
        }
        for (String key : remove) object.remove(key);
    }

    private static JsonObject collectBatterySettings(AppOpsManagerHidden appOps, PackageInfo packageInfo,
                                                     Set<String> idleWhitelist) {
        JsonObject out = new JsonObject();
        out.add("RUN_IN_BACKGROUND", appOpState(appOps, packageInfo, resolveOp("android:run_in_background")));
        out.add("RUN_ANY_IN_BACKGROUND", appOpState(appOps, packageInfo, resolveOp("android:run_any_in_background")));
        if (idleWhitelist == null) addJsonNull(out, "deviceidleWhitelist");
        else out.addProperty("deviceidleWhitelist", idleWhitelist.contains(packageInfo.packageName));
        return out;
    }

    private static JsonObject appOpState(AppOpsManagerHidden appOps, PackageInfo packageInfo, int op) {
        JsonObject item = new JsonObject();
        item.addProperty("op", op);
        if (op != AppOpsManagerHidden.OP_NONE) {
            String opPublicName = publicOpName(op);
            item.addProperty("publicName", opPublicName);
            item.addProperty("publicNameCn", AppStateLocalization.permissionCn(opPublicName));
        }
        item.addProperty("supported", op != AppOpsManagerHidden.OP_NONE);
        if (op == AppOpsManagerHidden.OP_NONE) {
            addJsonNull(item, "packageMode");
            addJsonNull(item, "uidMode");
            item.addProperty("scope", "unsupported");
            item.addProperty("mode", AppOpsManagerHidden.MODE_DEFAULT);
            item.addProperty("modeName", "unsupported");
            item.addProperty("modeCn", "不支援");
            item.addProperty("allowed", false);
        } else {
            addScopedOpState(item, appOps, op, packageInfo.applicationInfo.uid,
                    packageInfo.packageName, "mode");
        }
        return item;
    }

    private static void addScopedOpState(JsonObject item, AppOpsManagerHidden appOps, int op,
                                         int uid, String packageName, String modeField) {
        Integer packageMode = AppOpsCompat.tryGetPackageModeRaw(appOps, op, uid, packageName);
        Integer uidMode = AppOpsCompat.tryGetUidModeRaw(appOps, op, uid, AppStateEngine::publicOpName);
        int mode = getEffectiveOpMode(appOps, op, uid, packageName);
        if (packageMode == null) addJsonNull(item, "packageMode");
        else item.addProperty("packageMode", packageMode);
        if (uidMode == null) addJsonNull(item, "uidMode");
        else item.addProperty("uidMode", uidMode);
        String scope = packageMode == null || uidMode == null ? "unknown" : "default";
        if (packageMode != null && packageMode != AppOpsManagerHidden.MODE_DEFAULT) scope = "package";
        else if (uidMode != null && uidMode != AppOpsManagerHidden.MODE_DEFAULT) scope = "uid";
        item.addProperty("scope", scope);
        item.addProperty(modeField, mode);
        item.addProperty(modeField + "Name", modeName(mode));
        item.addProperty(modeField + "Cn", AppStateLocalization.modeCn(mode));
        item.addProperty("allowed", allowedMode(mode));
        if (isLocationPermission(stringMember(item, "name"), op)) {
            Integer stored = AppOpModePolicy.storedMode(packageMode, uidMode, AppOpsCompat.tryGetDefaultMode(op));
            if (stored != null) item.addProperty("appOpStoredMode", stored);
            if (mode == AppOpsManagerHidden.MODE_IGNORED && stored != null && allowedMode(stored)
                    && booleanMember(item, "granted", false)) {
                Boolean enabled = locationEnabledForUser(uid / 100000);
                if (enabled != null) item.addProperty("locationEnabled", enabled);
                if (AppOpModePolicy.locationDisabledMatches(stored, mode, stored, enabled, true)) {
                    item.addProperty("appOpRestoreMode", stored);
                }
            }
        }
    }

    private static void addJsonNull(JsonObject object, String name) {
        object.add(name, JsonNull.INSTANCE);
    }

    private static void ensureNullableMember(JsonObject object, String name) {
        if (object != null && !object.has(name)) addJsonNull(object, name);
    }

    private static void ensureScopedOpFields(JsonObject object) {
        if (object == null) return;
        ensureNullableMember(object, "packageMode");
        ensureNullableMember(object, "uidMode");
    }

    private static void enforceScopedOpContract(JsonObject root) {
        JsonArray permissions = root.getAsJsonArray("permissions");
        if (permissions != null) {
            for (JsonElement element : permissions) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                if (intMember(item, "appOp", AppOpsManagerHidden.OP_NONE) != AppOpsManagerHidden.OP_NONE) {
                    ensureScopedOpFields(item);
                }
            }
        }
        JsonObject specialAccess = objectMember(root, "specialAccess");
        if (specialAccess != null) {
            for (Map.Entry<String, JsonElement> entry : specialAccess.entrySet()) {
                if (entry.getValue().isJsonObject()) ensureScopedOpFields(entry.getValue().getAsJsonObject());
            }
        }
        JsonArray otherAppOps = root.getAsJsonArray("otherAppOps");
        if (otherAppOps != null) {
            for (JsonElement element : otherAppOps) {
                if (element.isJsonObject()) ensureScopedOpFields(element.getAsJsonObject());
            }
        }
        JsonObject battery = objectMember(root, "batterySettings");
        if (battery != null) {
            for (String key : Arrays.asList("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND")) {
                JsonObject item = objectMember(battery, key);
                if (item != null) ensureScopedOpFields(item);
            }
        }
    }

    private static void validateScopedOpObject(JsonObject object, String path) {
        if (object == null) throw new IllegalArgumentException(path + " must be an object");
        if (!object.has("packageMode")) throw new IllegalArgumentException(path + ".packageMode is missing");
        if (!object.has("uidMode")) throw new IllegalArgumentException(path + ".uidMode is missing");
        if (!object.has("scope")) throw new IllegalArgumentException(path + ".scope is missing");
        if (!object.has("mode") && !object.has("appOpMode")) {
            throw new IllegalArgumentException(path + ".effective mode is missing");
        }
    }

    private static void validateScopedOpContract(JsonObject root) {
        JsonArray permissions = optionalArrayMember(root, "permissions", "permissions");
        if (permissions != null) {
            int permissionIndex = 0;
            for (JsonElement element : permissions) {
                if (!element.isJsonObject()) {
                    throw new IllegalArgumentException("permissions[" + permissionIndex + "] must be an object");
                }
                JsonObject item = element.getAsJsonObject();
                if (intMember(item, "appOp", AppOpsManagerHidden.OP_NONE) != AppOpsManagerHidden.OP_NONE) {
                    validateScopedOpObject(item, "permissions[" + permissionIndex + "]");
                }
                permissionIndex++;
            }
        }
        JsonObject specialAccess = optionalObjectMember(root, "specialAccess", "specialAccess");
        if (specialAccess != null) {
            for (Map.Entry<String, JsonElement> entry : specialAccess.entrySet()) {
                if (!entry.getValue().isJsonObject()) {
                    throw new IllegalArgumentException("specialAccess." + entry.getKey() + " must be an object");
                }
                validateScopedOpObject(entry.getValue().getAsJsonObject(), "specialAccess." + entry.getKey());
            }
        }
        JsonArray otherAppOps = optionalArrayMember(root, "otherAppOps", "otherAppOps");
        if (otherAppOps != null) {
            int appOpIndex = 0;
            for (JsonElement element : otherAppOps) {
                if (!element.isJsonObject()) {
                    throw new IllegalArgumentException("otherAppOps[" + appOpIndex + "] must be an object");
                }
                validateScopedOpObject(element.getAsJsonObject(), "otherAppOps[" + appOpIndex + "]");
                appOpIndex++;
            }
        }
        JsonObject battery = optionalObjectMember(root, "batterySettings", "batterySettings");
        if (battery != null) {
            for (String key : Arrays.asList("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND")) {
                if (battery.has(key)) validateScopedOpObject(objectMember(battery, key), "batterySettings." + key);
            }
        }
    }

    private static Map<Integer, Integer> readPackageOps(AppOpsManagerHidden appOps, int uid, String packageName) {
        Map<Integer, Integer> out = new LinkedHashMap<>();
        List<AppOpsManagerHidden.PackageOps> list = appOps.getOpsForPackage(uid, packageName, null);
        if (list != null && !list.isEmpty() && list.get(0).getOps() != null) {
            for (AppOpsManagerHidden.OpEntry entry : list.get(0).getOps()) out.put(entry.getOp(), entry.getMode());
        }
        return out;
    }

    private static int getOpMode(AppOpsManagerHidden appOps, int op, int uid, String packageName) {
        if (op == AppOpsManagerHidden.OP_NONE) return AppOpsManagerHidden.MODE_DEFAULT;
        try {
            return appOps.unsafeCheckOpRawNoThrow(op, uid, packageName);
        } catch (Throwable ignored) {
        }
        try {
            return appOps.checkOpNoThrow(op, uid, packageName);
        } catch (Throwable ignored) {
        }
        return AppOpsManagerHidden.MODE_DEFAULT;
    }

    private static int getEffectiveOpMode(AppOpsManagerHidden appOps, int op, int uid, String packageName) {
        // unsafeCheckOpRawNoThrow/checkOpNoThrow are suitable for the effective result only.
        // Stored package and uid scopes are captured separately by AppOpsCompat.
        return getOpMode(appOps, op, uid, packageName);
    }

    private static boolean isCanonicalMiuiOp(JsonObject state, String name) {
        Integer op = nullableIntMember(state, "op");
        return op != null && op >= 0 && ("MIUI:" + op).equals(name);
    }

    private static int savedOtherOp(JsonObject state) {
        String name = stringMember(state, "publicName");
        if (name.isEmpty()) name = stringMember(state, "appOpPublicName");
        if (!name.startsWith("MIUI:")) return savedOp(state, "op");
        if (!isCanonicalMiuiOp(state, name)) return AppOpsManagerHidden.OP_NONE;
        int op = state.get("op").getAsInt();
        try {
            return name.equals(AppOpsManagerHidden.opToPublicName(op)) ? op : AppOpsManagerHidden.OP_NONE;
        } catch (IllegalArgumentException | IndexOutOfBoundsException absent) {
            return AppOpsManagerHidden.OP_NONE;
        }
    }

    private static int savedOp(JsonObject state, String numericKey) {
        String name = stringMember(state, "publicName");
        if (name.isEmpty()) name = stringMember(state, "appOpPublicName");
        if (name.isEmpty() && "appOp".equals(numericKey)) {
            try { name = android.app.AppOpsManager.permissionToOp(stringMember(state, "name")); }
            catch (Throwable ignored) {}
        }
        if (name == null || !name.startsWith("android:")) return AppOpsManagerHidden.OP_NONE;
        int resolved = resolveOp(name);
        if (resolved != AppOpsManagerHidden.OP_NONE) return resolved;
        // A vendor code is usable only when this ROM exposes the same saved name.
        try {
            int numeric = state.get(numericKey).getAsInt();
            if (numeric >= 0 && name.equals(publicOpName(numeric))) return numeric;
        } catch (Throwable ignored) { }
        return AppOpsManagerHidden.OP_NONE;
    }

    private static final ThreadLocal<Map<Integer,Boolean>> UID_SCOPE_CACHE = ThreadLocal.withInitial(HashMap::new);
    private static boolean exclusiveAppUid(int uid, String packageName) {
        Boolean cached=UID_SCOPE_CACHE.get().get(uid); if(cached!=null)return cached;
        try {
            String[] packages = runtimeServices().packageManager.getPackagesForUid(uid);
            boolean exclusive=packages != null && packages.length == 1 && packageName.equals(packages[0]);
            UID_SCOPE_CACHE.get().put(uid,exclusive); return exclusive;
        } catch (Throwable ignored) { return false; }
    }

    private static int resolveOp(String publicName) {
        Integer cached = OP_CACHE.get(publicName);
        if (cached != null) return cached;
        int op = AppOpsManagerHidden.OP_NONE;
        try {
            op = AppOpsManagerHidden.strOpToOp(publicName);
        } catch (Throwable ignored) {
        }
        if (op == AppOpsManagerHidden.OP_NONE) {
            try {
                String fieldName = "OP_" + publicName.substring(publicName.indexOf(':') + 1)
                        .toUpperCase(Locale.ROOT);
                Class<?> clazz = HiddenApiReflection.classForNameCached("android.app.AppOpsManager");
                java.lang.reflect.Field field = clazz.getDeclaredField(fieldName);
                field.setAccessible(true);
                op = field.getInt(null);
            } catch (Throwable ignored) {
            }
        }
        OP_CACHE.put(publicName, op);
        return op;
    }

    private static String publicOpName(int op) {
        try {
            String name = AppOpsManagerHidden.opToPublicName(op);
            if (name != null && !name.isEmpty()) return name;
        } catch (Throwable ignored) {
        }
        try {
            String name = AppOpsManagerHidden.opToName(op);
            if (name != null && !name.isEmpty()) return "android:" + name.toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
        }
        return "android:op_" + op;
    }

    private static String modeName(int mode) {
        switch (mode) {
            case AppOpsManagerHidden.MODE_ALLOWED: return "allow";
            case AppOpsManagerHidden.MODE_IGNORED: return "ignore";
            case AppOpsManagerHidden.MODE_ERRORED: return "deny";
            case AppOpsManagerHidden.MODE_DEFAULT: return "default";
            case AppOpsManagerHidden.MODE_FOREGROUND: return "foreground";
            default: return String.valueOf(mode);
        }
    }

    private static boolean allowedMode(int mode) {
        return mode == AppOpsManagerHidden.MODE_ALLOWED || mode == AppOpsManagerHidden.MODE_FOREGROUND;
    }

    private static boolean equivalentAllowedMode(int actual, int expected) {
        return allowedMode(actual) && allowedMode(expected);
    }

    private static boolean isSpecialAccessRequested(SpecialAccessDescriptor descriptor, PackageInfo packageInfo) {
        if (descriptor.requirePictureInPictureActivity) {
            if (packageInfo.activities == null) return false;
            for (ActivityInfo activityInfo : packageInfo.activities) {
                if (activityInfo != null
                        && (activityInfo.flags & ActivityInfoHidden.FLAG_SUPPORTS_PICTURE_IN_PICTURE) != 0) {
                    return true;
                }
            }
            return false;
        }
        if (descriptor.manifestPermission == null) return true;
        if (packageInfo.requestedPermissions == null) return false;
        for (String permission : packageInfo.requestedPermissions) {
            if (descriptor.manifestPermission.equals(permission)) return true;
        }
        return false;
    }

    private static int[] permissionProtection(PackageManager pm, String permissionName)
            throws PackageManager.NameNotFoundException {
        int[] cached = PERMISSION_PROTECTION_CACHE.get(permissionName);
        if (cached != null) return cached;
        PermissionInfo info = pm.getPermissionInfo(permissionName, 0);
        int[] value = new int[] {
                info.protectionLevel & 0x0000000f,
                info.protectionLevel & 0xfffffff0
        };
        PERMISSION_PROTECTION_CACHE.put(permissionName, value);
        return value;
    }

    private static Set<String> getDeviceIdleWhitelist() {
        Set<String> result = new HashSet<>();
        try {
            Object service = HiddenApiServices.deviceIdle();
            Object names = HiddenApiReflection.callFirst(service,
                    new HiddenApiReflection.Call("getFullPowerWhitelist"),
                    new HiddenApiReflection.Call("getFullPowerWhitelistExceptIdle"));
            if (names instanceof String[]) {
                result.addAll(Arrays.asList((String[]) names));
                result.remove(null);
                result.remove("");
                return result;
            }
        } catch (Throwable ignored) {
        }
        try {
            BoundedShell.Result shell = BoundedShell.run("dumpsys deviceidle whitelist", 5000);
            if (shell.code != 0) return null;
            for (String token : shell.output.split("[,\\s]+")) {
                if (token.contains(".") && token.matches("[A-Za-z0-9._-]+")) result.add(token);
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {}
        return null;
    }

    private static int snapshotPackageFlags() {
        int flags = PackageManager.GET_PERMISSIONS | PackageManager.GET_ACTIVITIES;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        } else {
            //noinspection deprecation
            flags |= PackageManager.GET_SIGNATURES;
        }
        return flags;
    }

    private static JsonObject collectInstallDiagnostics(PackageManager pm, PackageInfo packageInfo,
                                                        String installerFallback,
                                                        GooglePackageSnapshot playStore,
                                                        GooglePackageSnapshot playServices) {
        JsonObject out = new JsonObject();
        String installing = installerFallback;
        String initiating = null;
        String originating = null;
        String updateOwner = null;
        String packageSource = "null";
        String packageSourceName = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? "UNKNOWN" : "UNAVAILABLE_API_LT_30";
        String updateOwnerApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? "api34_plus" : "unsupported_pre34";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Object info = HiddenApiReflection.invokeFlexible(pm, "getInstallSourceInfo", packageInfo.packageName);
                installing = firstNonEmpty(safeString(invokeNoArg(info, "getInstallingPackageName")), installerFallback);
                initiating = safeString(invokeNoArg(info, "getInitiatingPackageName"));
                originating = safeString(invokeNoArg(info, "getOriginatingPackageName"));
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    updateOwner = safeString(invokeNoArg(info, "getUpdateOwnerPackageName"));
                }
                Object source = invokeNoArg(info, "getPackageSource");
                if (source instanceof Number) {
                    int value = ((Number) source).intValue();
                    packageSource = String.valueOf(value);
                    packageSourceName = packageSourceToName(value);
                }
            } catch (Throwable ignored) {
            }
        }
        addNullable(out, "installer", installerFallback);
        addNullable(out, "installing", installing);
        addNullable(out, "initiating", initiating);
        addNullable(out, "originating", originating);
        addNullable(out, "updateOwner", updateOwner);
        out.addProperty("updateOwnerApi", updateOwnerApi);
        out.addProperty("packageSource", packageSource);
        out.addProperty("packageSourceName", packageSourceName);
        long versionCode = longVersionCode(packageInfo);
        String signingSha256 = signingSha256(packageInfo);
        int splitCount = packageInfo.splitNames == null ? 0 : packageInfo.splitNames.length;
        out.addProperty("versionCode", versionCode);
        out.addProperty("versionName", packageInfo.versionName == null ? "" : packageInfo.versionName);
        out.addProperty("signingSha256", signingSha256);
        out.addProperty("splitCount", splitCount);
        addNullable(out, "sourceDir", packageInfo.applicationInfo == null ? null : packageInfo.applicationInfo.sourceDir);
        addGooglePackageDiagnostics(out, "playStore", playStore);
        addGooglePackageDiagnostics(out, "playServices", playServices);
        addPlayRestoreRisks(out, installerFallback, updateOwner, versionCode, signingSha256, splitCount,
                playStore == null ? "missing" : playStore.state,
                playServices == null ? "missing" : playServices.state);
        return out;
    }

    private static GooglePackageSnapshot googlePackageSnapshot(
            PackageManager realPm, PackageManagerHidden pmHidden, AppOpsManagerHidden appOps,
            Set<String> idleWhitelist, int userId, String packageName) {
        return GooglePackageSnapshot.collect(realPm, pmHidden, appOps, idleWhitelist, userId, packageName);
    }

    private static void addGooglePackageDiagnostics(JsonObject out, String prefix,
                                                    GooglePackageSnapshot snapshot) {
        GooglePackageSnapshot value = snapshot == null ? new GooglePackageSnapshot() : snapshot;
        out.addProperty(prefix, value.state);
        out.addProperty(prefix + "EnabledState", value.enabledState);
        out.addProperty(prefix + "Uid", value.uid);
        out.addProperty(prefix + "VersionCode", value.versionCode);
        out.addProperty(prefix + "RunInBackgroundMode", value.runInBackgroundMode);
        out.addProperty(prefix + "RunAnyInBackgroundMode", value.runAnyInBackgroundMode);
        out.addProperty(prefix + "DeviceIdleWhitelist", value.deviceIdleWhitelist);
    }

    private static void addPlayRestoreRisks(JsonObject out, String installer, String updateOwner,
                                            long versionCode, String signingSha256, int splitCount,
                                            String playStoreState, String playServicesState) {
        if (installer == null || installer.isEmpty()) {
            out.addProperty("risk_INSTALLER_NULL", "SET_INSTALLER_IF_PLAY_APP");
        } else if (!"com.android.vending".equals(installer)) {
            out.addProperty("risk_INSTALLER_NOT_PLAY", "SET_INSTALLER_COM_ANDROID_VENDING_IF_NEEDED");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && "com.android.vending".equals(updateOwner)) {
            out.addProperty("risk_UPDATE_OWNER_PLAY_API34_PLUS",
                    "USE_PLAY_UPDATE_OR_REINSTALL_WITH_CORRECT_SESSION");
        }
        if (versionCode <= 0) out.addProperty("risk_VERSION_UNKNOWN", "REINSTALL_CORRECT_APK");
        if (signingSha256 == null || signingSha256.isEmpty() || "null".equals(signingSha256)) {
            out.addProperty("risk_SIGNATURE_UNREADABLE", "REINSTALL_CORRECT_SIGNED_APK");
        }
        if (splitCount > 0) out.addProperty("risk_HAS_SPLITS", "BACKUP_AND_RESTORE_ALL_SPLIT_APKS");
        if (!"installed_enabled".equals(playStoreState)) {
            out.addProperty("risk_PLAY_STORE_NOT_READY", "ENABLE_OR_RESTORE_COM_ANDROID_VENDING");
        }
        if (!"installed_enabled".equals(playServicesState)) {
            out.addProperty("risk_PLAY_SERVICES_NOT_READY", "ENABLE_OR_RESTORE_COM_GOOGLE_ANDROID_GMS");
        }
    }

    private static Object invokeNoArg(Object target, String methodName) {
        if (target == null) return null;
        try {
            return HiddenApiReflection.invokeFlexible(target, methodName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String firstNonEmpty(String first, String second) {
        return first != null && !first.isEmpty() ? first : second;
    }

    private static void addNullable(JsonObject object, String key, String value) {
        if (value == null || value.isEmpty()) addJsonNull(object, key);
        else object.addProperty(key, value);
    }

    private static volatile Map<Integer, String> PACKAGE_SOURCE_NAMES;

    private static String packageSourceToName(int source) {
        Map<Integer, String> map = PACKAGE_SOURCE_NAMES;
        if (map == null) {
            map = new HashMap<>();
            try {
                Class<?> clazz = HiddenApiReflection.classForNameCached("android.content.pm.PackageInstaller");
                for (java.lang.reflect.Field field : clazz.getFields()) {
                    if (field.getName().startsWith("PACKAGE_SOURCE_") && field.getType() == int.class) {
                        map.put(field.getInt(null), field.getName());
                    }
                }
            } catch (Throwable ignored) {
            }
            PACKAGE_SOURCE_NAMES = map;
        }
        String name = map.get(source);
        return name == null ? "UNKNOWN_" + source : name;
    }

    private static String signingSha256(PackageInfo packageInfo) {
        try {
            android.content.pm.Signature[] signatures = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && packageInfo.signingInfo != null) {
                signatures = packageInfo.signingInfo.hasMultipleSigners()
                        ? packageInfo.signingInfo.getApkContentsSigners()
                        : packageInfo.signingInfo.getSigningCertificateHistory();
            }
            //noinspection deprecation
            if ((signatures == null || signatures.length == 0) && packageInfo.signatures != null) {
                //noinspection deprecation
                signatures = packageInfo.signatures;
            }
            if (signatures == null || signatures.length == 0) return "null";
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            List<String> hashes = new ArrayList<>();
            for (android.content.pm.Signature signature : signatures) {
                if (signature != null) hashes.add(bytesToHex(digest.digest(signature.toByteArray())));
            }
            return hashes.isEmpty() ? "null" : String.join(",", hashes);
        } catch (Throwable ignored) {
            return "null";
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = hex[value >>> 4];
            out[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(out);
    }

    private static long longVersionCode(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return info.getLongVersionCode();
        //noinspection deprecation
        return info.versionCode;
    }

    private static String safeLabel(PackageManager pm, ApplicationInfo info, String fallbackPackage) {
        try {
            CharSequence value = info.loadLabel(pm);
            return safePathLabel(value == null ? "" : value.toString(), fallbackPackage);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safePathLabel(String raw, String fallback) {
        String value = raw == null ? "" : raw.replaceAll("\\s+", "").replace('/', '_').replace('\\', '_').replace("..", "__");
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            value = fallback == null ? "" : fallback.replaceAll("[^A-Za-z0-9._-]", "_").replace("..", "__");
        }
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) value = "app";
        return value;
    }

    private static Map<String, SpecialAccessDescriptor> buildSpecialAccessMap() {
        Map<String, SpecialAccessDescriptor> out = new LinkedHashMap<>();
        for (SpecialAccessDescriptor descriptor : SPECIAL_ACCESS) out.put(descriptor.key, descriptor);
        return Collections.unmodifiableMap(out);
    }

    private static void addCapability(JsonArray array, String name, boolean enabled, boolean critical, String protocol) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("enabled", enabled);
        item.addProperty("critical", critical);
        item.addProperty("protocol", protocol);
        array.add(item);
    }

    private static JsonObject baseRecord(String recordType, int userId, String packageName) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("recordType", recordType);
        root.addProperty("userId", userId);
        root.addProperty("packageName", packageName == null ? "" : packageName);
        return root;
    }

    private static JsonObject packageErrorRecord(String recordType, int userId, String packageName,
                                                 ResultCode code, String message) {
        JsonObject root = baseRecord(recordType, userId, packageName);
        setResult(root, code, message);
        return root;
    }

    private static JsonObject summaryRecord(String command, ResultCode code, int total, int ok,
                                            int partial, int failed, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("recordType", "summary");
        root.addProperty("command", command);
        root.addProperty("total", total);
        root.addProperty("ok", ok);
        root.addProperty("partial", partial);
        root.addProperty("failed", failed);
        setResult(root, code, message);
        return root;
    }

    private static void setResult(JsonObject root, ResultCode code, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("code", code.code);
        result.addProperty("name", code.name());
        result.addProperty("retryable", code.retryable);
        if (message == null || message.isEmpty()) addJsonNull(result, "message");
        else result.addProperty("message", message);
        root.add("result", result);
    }

    private static JsonObject errorObject(String field, ResultCode code, String message) {
        JsonObject item = new JsonObject();
        item.addProperty("field", field);
        item.addProperty("code", code.code);
        item.addProperty("name", code.name());
        item.addProperty("message", message);
        return item;
    }

    /** Structured daemon framing/protocol error; package-private for AppStateUtil. */
    static EngineResponse protocolError(ResultCode code, String message) {
        ResultCode safeCode = code == null ? ResultCode.INTERNAL_ERROR : code;
        return errorResponse(safeCode, "daemon", null, safe(message));
    }

    private static EngineResponse errorResponse(ResultCode code, String command, String packageName, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("recordType", "error");
        root.addProperty("command", command == null ? "" : command);
        if (packageName == null) addJsonNull(root, "packageName");
        else root.addProperty("packageName", packageName);
        setResult(root, code, message);
        return new EngineResponse(code, GSON.toJson(root) + "\n");
    }

    private static EngineResponse batchSummaryOnly(String command, ResultCode code, int total, int ok,
                                                   int partial, int failed, String message) {
        return new EngineResponse(code,
                GSON.toJson(summaryRecord(command, code, total, ok, partial, failed, message)) + "\n");
    }

    private static ResultCode resultCodeFromRecord(JsonObject record) {
        try {
            String name = record.getAsJsonObject("result").get("name").getAsString();
            return ResultCode.valueOf(name);
        } catch (Throwable ignored) {
            return ResultCode.INTERNAL_ERROR;
        }
    }

    private static ResultCode mergeResult(ResultCode current, ResultCode next) {
        if (current == ResultCode.INTERNAL_ERROR || current == ResultCode.PERMISSION_DENIED
                || current == ResultCode.BAD_REQUEST || current == ResultCode.PACKAGE_NOT_FOUND) return current;
        if (next == ResultCode.INTERNAL_ERROR || next == ResultCode.PERMISSION_DENIED
                || next == ResultCode.BAD_REQUEST || next == ResultCode.PACKAGE_NOT_FOUND) return next;
        if (current == ResultCode.VERIFY_MISMATCH || next == ResultCode.VERIFY_MISMATCH) return ResultCode.VERIFY_MISMATCH;
        if (current == ResultCode.PARTIAL || next == ResultCode.PARTIAL || next == ResultCode.UNSUPPORTED) return ResultCode.PARTIAL;
        return ResultCode.OK;
    }

    private static ResultCode classifyThrowable(Throwable e) {
        for (int depth = 0; depth < 16 && e.getCause() != null && e.getCause() != e; depth++) {
            if (!(e instanceof java.lang.reflect.InvocationTargetException)
                    && !(e instanceof java.lang.reflect.UndeclaredThrowableException)) break;
            e = e.getCause();
        }
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof PackageManager.NameNotFoundException) return ResultCode.PACKAGE_NOT_FOUND;
            cur = cur.getCause();
        }
        if (e instanceof SecurityException) return ResultCode.PERMISSION_DENIED;
        if (e instanceof UnsupportedOperationException) return ResultCode.UNSUPPORTED;
        if (e instanceof IllegalArgumentException) return ResultCode.BAD_REQUEST;
        return ResultCode.INTERNAL_ERROR;
    }

    private static List<String> dedupePackages(List<String> packageNames) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (packageNames != null) {
            for (String packageName : packageNames) {
                if (packageName == null) continue;
                String value = packageName.trim();
                if (value.isEmpty() || value.startsWith("#")) continue;
                out.add(value);
            }
        }
        return new ArrayList<>(out);
    }

    private static List<JsonObject> parseJsonRecords(String ndjson) {
        List<JsonObject> out = new ArrayList<>();
        if (ndjson == null) return out;
        int lineNo = 0;
        for (String line : ndjson.split("\\r?\\n")) {
            lineNo++;
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) continue;
            try {
                JsonElement element = JsonParser.parseString(value);
                if (!element.isJsonObject()) throw new IllegalArgumentException("line " + lineNo + " is not a JSON object");
                JsonObject object = element.getAsJsonObject();
                if ("summary".equals(stringMember(object, "recordType"))) continue;
                out.add(object);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("invalid NDJSON at line " + lineNo + ": " + failureMessage(e), e);
            }
        }
        return out;
    }

    private static JsonObject objectMember(JsonObject object, String name) {
        if (object == null || !object.has(name) || !object.get(name).isJsonObject()) return null;
        return object.getAsJsonObject(name);
    }

    private static JsonObject optionalObjectMember(JsonObject object, String name, String path) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) return null;
        if (!object.get(name).isJsonObject()) throw new IllegalArgumentException(path + " must be an object");
        return object.getAsJsonObject(name);
    }

    private static JsonArray optionalArrayMember(JsonObject object, String name, String path) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) return null;
        if (!object.get(name).isJsonArray()) throw new IllegalArgumentException(path + " must be an array");
        return object.getAsJsonArray(name);
    }

    private static String stringMember(JsonObject object, String name) {
        try {
            if (object == null || !object.has(name) || object.get(name).isJsonNull()) return "";
            return object.get(name).getAsString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int intMember(JsonObject object, String name, int fallback) {
        try {
            if (object == null || !object.has(name) || object.get(name).isJsonNull()) return fallback;
            return object.get(name).getAsInt();
        } catch (Throwable ignored) {
            return fallback;
        }
    }


    private static String normalizeCommand(String command) {
        if (command == null) return "";
        String value = command.trim().toLowerCase(Locale.ROOT);
        switch (value) {
            case "snapshotappstatebatch": return "snapshot";
            case "snapshotappstatebatchfiles": return "snapshotfiles";
            case "snapshotappstatebatchpublish": return "snapshotpublish";
            case "foreground":
            case "foregroundstate":
            case "foregroundstatebatch":
            case "processstatebatch": return "foregroundstate";
            case "foregroundrunning":
            case "foregroundrunningbatch":
            case "foregroundstaterunning":
            case "foregroundstaterunningbatch": return "foregroundrunning";
            case "foregroundlist":
            case "foregroundlistjson":
            case "foregroundstatelist":
            case "foregroundstatejson":
            case "foregroundjson": return "foregroundlist";
            case "foregroundtop":
            case "foregroundtopapp": return "foregroundtop";
            case "defaulthome":
            case "defaultlauncher":
            case "homeactivity":
            case "launcherhome": return "defaulthome";
            case "appstaterunresults": return "runresults";
            case "restoreappstatebatch": return "restore";
            case "verifyappstatebatch": return "verify";
            default: return value;
        }
    }

    private static String failureMessage(Throwable e) {
        if (e == null) return "unknown";
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        String message = cause.getMessage();
        if (message == null || message.trim().isEmpty()) message = cause.getClass().getSimpleName();
        return safe(message);
    }

    private static String safe(String value) {
        if (value == null) return "";
        return value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
    }
}
