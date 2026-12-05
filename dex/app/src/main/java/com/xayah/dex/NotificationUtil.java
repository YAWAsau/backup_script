package com.xayah.dex;

import android.annotation.SuppressLint;
import android.app.INotificationManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.ParceledListSlice;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.RemoteException;
import android.os.UserHandleHidden;
import android.net.LocalSocket;
import android.net.Credentials;

import com.xayah.dex.compat.HiddenApiServices;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

public class NotificationUtil extends BaseUtil {
    public static final String VERSION = DexBuildInfo.VERSION;
    public static final int SHELL_UID = 2000;
    public static final String SHELL_PACKAGE = "com.android.shell";
    public static final int NOTIFICATION_ID = 2020;


    private static final String CHANNEL_COMPLETION_ID = "speedbackup_completion";
    public static final String CHANNEL_PROGRESS_ID = "speedbackup_progress";
    public static final String CHANNEL_RESULT_ID = "speedbackup_result";
    public static final String CHANNEL_ERROR_ID = "speedbackup_error";
    public static final String CHANNEL_DEBUG_ID = "speedbackup_debug";

    private static final int DEFAULT_RESULT_ID = 2020;
    private static final int MAX_INBOX_LINES = 6;
    private static final int SPEEDBACKUP_NOTIFICATION_COLOR = 0xFF2F6FED;

    private static INotificationManager sService;
    private static volatile Icon sSpeedBackupSmallIcon;

    private static void human(String msg) {
        if ("1".equals(System.getenv("DEX_HUMAN_LOG"))) {
            System.err.println("HUMAN " + msg);
        }
    }

    private static void onHelp() {
        DaemonOutput.current().println("NotificationUtil commands:");
        DaemonOutput.current().println("  help");
        DaemonOutput.current().println();
        DaemonOutput.current().println("  daemonunix SOCKET [idleSec] [ownerPid]");
        DaemonOutput.current().println();
        DaemonOutput.current().println("daemon-only command: notifyBatch");
        DaemonOutput.current().println("notifyBatch stdin sections:");
        DaemonOutput.current().println("  EVENT|BACKUP_PROGRESS|RESTORE_PROGRESS|BACKUP_DONE|RESTORE_DONE|ERROR|WARN|DEBUG");
        DaemonOutput.current().println("  TAG|speedbackup");
        DaemonOutput.current().println("  ID|1001");
        DaemonOutput.current().println("  CHANNEL|progress|result|error|debug");
        DaemonOutput.current().println("  TITLE|SpeedBackup");
        DaemonOutput.current().println("  TEXT|current task");
        DaemonOutput.current().println("  BIGTEXT|expanded text");
        DaemonOutput.current().println("  SUBTEXT|small status line");
        DaemonOutput.current().println("  PACKAGE|jp.naver.line.android        # app label / large icon");
        DaemonOutput.current().println("  PROGRESS|100|50|0                    # max|progress|indeterminate(0/1)");
        DaemonOutput.current().println("  ITEMS|50|100                         # done|total, for speed/ETA");
        DaemonOutput.current().println("  BYTES|1048576|10485760               # done|total, for speed/ETA");
        DaemonOutput.current().println("  THROTTLE_MS|500                      # skip non-urgent repeat updates inside window");
        DaemonOutput.current().println("  INBOX|1                              # recent event list");
        DaemonOutput.current().println("  ERROR_AGGREGATE|1                    # aggregate ERROR/WARN notifications");
        DaemonOutput.current().println("  LOG_PATH|/data/user/0/io.github.yawasau.speedbackup.webview/files/.speedbackup/debug/run_x/main.log     # metadata only, no notification action");
        DaemonOutput.current().println("  DIR_PATH|/data/user/0/io.github.yawasau.speedbackup.webview/files/.speedbackup/debug/run_x              # metadata only, no notification action");
        DaemonOutput.current().println("  ONGOING|1");
        DaemonOutput.current().println("  AUTO_CANCEL|0");
        DaemonOutput.current().println("  ONLY_ALERT_ONCE|1");
        DaemonOutput.current().println("  END");
        DaemonOutput.current().println();
        DaemonOutput.current().println("notes:");
        DaemonOutput.current().println("  no notification buttons/actions are created; this build is pure classes.dex notifyBatch without companion APK dependency.");
        DaemonOutput.current().println("  TAG/ID are normalized: main= speedbackup_main/2020, error= speedbackup_error/2021, debug= speedbackup_debug/2023.");
        DaemonOutput.current().println("  notifyBatch is daemon-only; single app_process notifyBatch CLI fallback is intentionally removed.");
    }

    private static boolean isSupportedCommand(String cmd) {
        return "help".equals(cmd) || "daemonunix".equals(cmd) || "version".equals(cmd) || "--version".equals(cmd) || "-v".equals(cmd);
    }

    private static void rejectUnknownCommand(String cmd) {
        DaemonOutput.current().println("UNKNOWN_COMMAND " + cmd);
        System.exit(1);
    }

    private static void onCommand() {
        switch (mCmd) {
            case "help":
                onHelp();
                break;
            case "daemonunix":
                cmdDaemonUnix();
                break;
            case "version":
            case "--version":
            case "-v":
                DaemonOutput.current().println(DexBuildInfo.VERSION_DISPLAY);
                break;
            default:
                rejectUnknownCommand(mCmd);
                break;
        }
    }

    public static void main(String[] args) {
        mArgs = args;
        if (args == null || args.length <= 0) {
            onHelp();
            System.exit(0);
        }

        mCmd = args[0];

        // Legacy single-notify entry is intentionally removed.  Reject unknown
        // commands before touching notification service so dex_check can verify
        // the public API surface without depending on framework service state.
        if (!isSupportedCommand(mCmd)) {
            rejectUnknownCommand(mCmd);
        }

        if ("help".equals(mCmd)) {
            onHelp();
            System.exit(0);
        }
        if ("version".equals(mCmd) || "--version".equals(mCmd) || "-v".equals(mCmd)) {
            DaemonOutput.current().println(DexBuildInfo.VERSION_DISPLAY);
            System.exit(0);
        }

        HiddenApiBypassBridge.installExemptionsOnce();

        if ("daemonunix".equals(mCmd)) {
            cmdDaemonUnix();
            System.exit(0);
        }

        getService();
        if (sService == null) {
            DaemonOutput.current().println("NOTIFICATION_NOTIFY_FAILED reason=no_notification_service");
            human("通知發送失敗: 無法取得 notification service");
            System.exit(1);
        }

        onCommand();
        System.exit(0);
    }

    private static final int DAEMON_PROTOCOL_VERSION = 1;

    private static void cmdDaemonUnix() {
        if (mArgs == null || mArgs.length < 2) {
            System.err.println("NOTIFICATION_DAEMON_BAD_ARGS daemonunix <socketPath> [idleTimeoutSec] [ownerPid]");
            System.exit(2);
        }
        String socketPath = mArgs[1];
        long idleTimeoutMs = 1800_000L;
        if (mArgs.length >= 3) {
            try { idleTimeoutMs = Math.max(1L, Long.parseLong(mArgs[2])) * 1000L; } catch (Throwable ignored) {}
        }
        final int ownerPid = mArgs.length >= 4 ? parsePositiveInt(mArgs[3], -1) : -1;
        getService();
        if (sService == null) {
            System.err.println("NOTIFICATION_DAEMON_FAILED reason=no_notification_service");
            System.exit(1);
        }
        DaemonBootstrap.runUnixDaemon(
                "NOTIFICATION",
                socketPath,
                idleTimeoutMs,
                ownerPid,
                "NOTIFY_DAEMON_READY_UNIX " + socketPath,
                false,
                NotificationUtil::handleDaemonClient);
    }

    private static void handleDaemonClient(LocalSocket client) {
        try (LocalSocket c = client) {
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            DaemonBootstrap.RequestHeader header=DaemonBootstrap.readRequestHeader(in);
            String command=header.command;
            int rc;
            String name;
            String body;
            if (!header.valid(DAEMON_PROTOCOL_VERSION)) {
                rc = 2;
                name = "BAD_REQUEST";
                body = "NOTIFICATION_DAEMON_BAD_REQUEST\n";
            } else {
                byte[] request = header.readBody(in);
                int callingUid = peerUid(c);
                if (callingUid < 0) {
                    rc = 2;
                    name = "BAD_PEER_UID";
                    body = "NOTIFICATION_DAEMON_BAD_PEER_UID\n";
                } else {
                    DaemonRunResult result = runDaemonCommand(command, request, callingUid);
                    rc = result.rc;
                    name = rc == 0 ? "OK" : "FAIL";
                    body = result.stdout;
                }
            }
            DaemonBootstrap.writeResult(out,rc,name,body);
        } catch (Throwable t) {
            System.err.println("[notify-daemon] " + t.getClass().getName() + ": " + t.getMessage());
        }
    }

    static synchronized DaemonRunResult runDaemonCommand(String command, byte[] request) {
        // Single notifyBatch CLI entry is removed; keep this overload only for in-process tests.
        // Never derive AF_UNIX daemon identity from Binder in app_process raw-socket context.
        return runDaemonCommand(command, request, SHELL_UID);
    }

    static synchronized DaemonRunResult runDaemonCommand(String command, byte[] request, int callingUid) {
        if (command == null) command = "";
        command = command.trim();
        if ("ping".equals(command)) {
            return new DaemonRunResult(0, "PONG\n");
        }
        PrintStream oldOut = null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int rc;
        try {
            oldOut = DaemonOutput.begin(baos);
            if ("notifyBatch".equals(command)) {
                rc = notifyBatchCommand(new ByteArrayInputStream(request == null ? new byte[0] : request), callingUid);
            } else {
                DaemonOutput.current().println("UNKNOWN_COMMAND " + command);
                rc = 2;
            }
        } catch (Throwable t) {
            DaemonOutput.current().println("NOTIFICATION_DAEMON_COMMAND_FAILED command=" + command + " exception=" + t.getClass().getName());
            t.printStackTrace(System.err);
            rc = 1;
        } finally {
            try { DaemonOutput.current().flush(); } catch (Throwable ignored) {}
            DaemonOutput.end(oldOut);
        }
        return new DaemonRunResult(rc, baos.toString());
    }

    static final class DaemonRunResult {
        final int rc;
        final String stdout;
        DaemonRunResult(int rc, String stdout) { this.rc = rc; this.stdout = stdout == null ? "" : stdout; }
    }

    private static int peerUid(LocalSocket socket) {
        try {
            Credentials credentials = socket == null ? null : socket.getPeerCredentials();
            if (credentials != null && credentials.getUid() >= 0) return credentials.getUid();
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try { int v = Integer.parseInt(raw == null ? "" : raw.trim()); return v > 0 ? v : fallback; } catch (Throwable ignored) { return fallback; }
    }

    private static int notifyBatchCommand(InputStream requestInput, int callingUid) {
        int events = 0;
        int sent = 0;
        int skipped = 0;
        int failed = 0;
        try {
            final Context ctx = HiddenApiHelper.getContext();
            final List<NotifyEvent> parsed = parseNotifyBatch(requestInput);
            for (NotifyEvent ev : parsed) {
                events++;
                try {
                    prepareEvent(ctx, ev);
                    if (shouldThrottle(ev)) {
                        skipped++;
                        DaemonOutput.current().println("NOTIFICATION_EVENT_SKIPPED reason=throttle event=" + safeLog(ev.event)
                                + " tag=" + safeLog(ev.tag) + " id=" + ev.id);
                        continue;
                    }
                    sendNotifyEvent(ctx, callingUid, ev);
                    saveEventState(ev);
                    sent++;
                    DaemonOutput.current().println("NOTIFICATION_EVENT_OK event=" + safeLog(ev.event)
                            + " tag=" + safeLog(ev.tag) + " id=" + ev.id
                            + " channel=" + safeLog(ev.channelAlias)
                            + " actions=0");
                } catch (Throwable t) {
                    failed++;
                    DaemonOutput.current().println("NOTIFICATION_EVENT_FAILED event=" + safeLog(ev.event)
                            + " reason=" + t.getClass().getSimpleName());
                    t.printStackTrace(System.err);
                }
            }
            DaemonOutput.current().println("NOTIFICATION_BATCH_OK events=" + events + " sent=" + sent + " skipped=" + skipped + " failed=" + failed);
            return failed == 0 ? 0 : 1;
        } catch (Exception e) {
            human("批量通知工具失敗: " + e.getMessage());
            DaemonOutput.current().println("NOTIFICATION_BATCH_FAILED reason=" + e.getClass().getSimpleName());
            e.printStackTrace(System.err);
            return 1;
        }
    }

    private static List<NotifyEvent> parseNotifyBatch(InputStream input) throws Exception {
        final ArrayList<NotifyEvent> out = new ArrayList<>();
        final BufferedReader br = new BufferedReader(new InputStreamReader(input));
        NotifyEvent current = new NotifyEvent();
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.length() == 0 || line.startsWith("#")) {
                continue;
            }
            final String[] parts = line.split("\\|", 4);
            final String key = parts[0].trim().toUpperCase(Locale.ROOT);
            if ("END".equals(key)) {
                current.normalize();
                out.add(current);
                current = new NotifyEvent();
                continue;
            }
            final int delimiter = line.indexOf('|');
            final String value = delimiter >= 0 ? line.substring(delimiter + 1) : "";
            current.touched = true;
            if ("EVENT".equals(key)) current.event = value;
            else if ("LANGUAGE".equals(key)) current.language = value;
            else if ("OPERATION_ID".equals(key)) current.operationId = value;
            else if ("TAG".equals(key)) current.tag = value;
            else if ("ID".equals(key)) current.id = parseInt(value, current.id);
            else if ("CHANNEL".equals(key)) current.channelAlias = value;
            else if ("TITLE".equals(key)) current.title = value;
            else if ("TEXT".equals(key)) current.text = value;
            else if ("BIGTEXT".equals(key)) current.bigText = value;
            else if ("SUBTEXT".equals(key)) current.subText = value;
            else if ("PACKAGE".equals(key) || "PKG".equals(key)) current.packageName = value;
            else if ("LOG_PATH".equals(key) || "DIR_PATH".equals(key) || "FOLDER_PATH".equals(key)
                    || "PAUSE_FILE".equals(key) || "STOP_FILE".equals(key) || "DEFAULT_ACTIONS".equals(key)
                    || "COMPANION_APK".equals(key) || "NO_ACTIONS".equals(key) || "SINGLE_MAIN".equals(key)) {
                /* no-actions build: metadata/action keys are intentionally ignored */
            }
            else if ("INBOX".equals(key)) current.inbox = parseBool(value, current.inbox);
            else if ("ERROR_AGGREGATE".equals(key)) current.errorAggregate = parseBool(value, current.errorAggregate);
            else if ("THROTTLE_MS".equals(key)) current.throttleMs = parseLong(value, current.throttleMs);
            else if ("GROUP".equals(key)) current.group = value;
            else if ("GROUP_SUMMARY".equals(key)) current.groupSummary = parseBool(value, current.groupSummary);
            else if ("ACTION".equals(key)) {
                /* no-actions build: ignore ACTION lines so no buttons are displayed */
            } else if ("PROGRESS".equals(key)) {
                current.hasProgress = true;
                current.progressMax = parts.length >= 2 ? parseInt(parts[1], current.progressMax) : current.progressMax;
                current.progress = parts.length >= 3 ? parseInt(parts[2], current.progress) : current.progress;
                current.indeterminate = parts.length >= 4 && parseBool(parts[3], current.indeterminate);
            } else if ("ITEMS".equals(key)) {
                current.metricDone = parts.length >= 2 ? parseLong(parts[1], current.metricDone) : current.metricDone;
                current.metricTotal = parts.length >= 3 ? parseLong(parts[2], current.metricTotal) : current.metricTotal;
                current.metricKind = "items";
            } else if ("BYTES".equals(key)) {
                current.metricDone = parts.length >= 2 ? parseLong(parts[1], current.metricDone) : current.metricDone;
                current.metricTotal = parts.length >= 3 ? parseLong(parts[2], current.metricTotal) : current.metricTotal;
                current.metricKind = "bytes";
            } else if ("PROGRESS_MAX".equals(key)) current.progressMax = parseInt(value, current.progressMax);
            else if ("PROGRESS_CURRENT".equals(key) || "PROGRESS_VALUE".equals(key)) current.progress = parseInt(value, current.progress);
            else if ("INDETERMINATE".equals(key)) current.indeterminate = parseBool(value, current.indeterminate);
            else if ("ONGOING".equals(key)) current.ongoing = parseBool(value, current.ongoing);
            else if ("AUTO_CANCEL".equals(key)) current.autoCancel = parseBool(value, current.autoCancel);
            else if ("ONLY_ALERT_ONCE".equals(key)) current.onlyAlertOnce = parseBool(value, current.onlyAlertOnce);
            else if ("SHOW_WHEN".equals(key)) current.showWhen = parseBool(value, current.showWhen);
            else if ("WHEN".equals(key)) current.when = parseLong(value, current.when);
            else if ("IMPORTANCE".equals(key)) current.importanceAlias = value;
        }
        if (current.hasContent()) {
            current.normalize();
            out.add(current);
        }
        return out;
    }

    private static void prepareEvent(Context ctx, NotifyEvent ev) {
        if (ev.isOperationFinish()) return; // Keep the final message free of per-app metrics/history.
        enrichPackage(ctx, ev);
        applyMetrics(ev);
        updateRecentAndErrors(ev);
    }

    private static void enrichPackage(Context ctx, NotifyEvent ev) {
        if (ev.packageName == null || ev.packageName.length() == 0) return;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(ev.packageName, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) {
                ev.appLabel = label.toString();
                if (ev.subText == null || ev.subText.length() == 0) ev.subText = ev.appLabel;
            }
            Drawable icon = pm.getApplicationIcon(ai);
            ev.largeIcon = drawableToBitmap(icon);
        } catch (Throwable ignored) {
        }
    }

    private static void applyMetrics(NotifyEvent ev) {
        if (ev.metricTotal <= 0 && ev.hasProgress && ev.progressMax > 0) {
            ev.metricDone = ev.progress;
            ev.metricTotal = ev.progressMax;
            ev.metricKind = "items";
        }
        if (ev.metricTotal <= 0 || ev.metricDone < 0) return;
        Properties p = loadState(ev.stateFile());
        long now = System.currentTimeMillis();
        long startMs = parseLong(p.getProperty("start.ms"), 0L);
        long startValue = parseLong(p.getProperty("start.value"), ev.metricDone);
        if (startMs <= 0 || ev.metricDone <= 0 || ev.metricDone < startValue || ev.metricDone >= ev.metricTotal) {
            startMs = now;
            startValue = Math.max(0, ev.metricDone);
        }
        long elapsed = Math.max(1L, now - startMs);
        long delta = Math.max(0L, ev.metricDone - startValue);
        String line = "";
        if (delta > 0 && ev.metricDone < ev.metricTotal) {
            double perSec = delta * 1000.0d / elapsed;
            long remain = Math.max(0L, ev.metricTotal - ev.metricDone);
            long etaSec = perSec > 0 ? Math.round(remain / perSec) : -1L;
            if ("bytes".equals(ev.metricKind)) {
                line = percent(ev.metricDone, ev.metricTotal) + " · " + formatBytesPerSec(perSec) + " · 剩餘 " + formatDuration(etaSec);
            } else {
                line = percent(ev.metricDone, ev.metricTotal) + " · " + String.format(Locale.ROOT, "%.1f項/s", perSec) + " · 剩餘 " + formatDuration(etaSec);
            }
        } else if (ev.metricTotal > 0) {
            line = percent(ev.metricDone, ev.metricTotal);
        }
        if (line.length() > 0) {
            ev.metricLine = line;
            if (ev.subText == null || ev.subText.length() == 0) ev.subText = line;
            if (ev.bigText == null || ev.bigText.length() == 0 || ev.bigText.equals(ev.text)) {
                ev.bigText = ev.text + "\n" + line;
            } else if (!ev.bigText.contains(line)) {
                ev.bigText = ev.bigText + "\n" + line;
            }
        }
        p.setProperty("start.ms", String.valueOf(startMs));
        p.setProperty("start.value", String.valueOf(startValue));
        saveState(ev.stateFile(), p);
    }

    private static void updateRecentAndErrors(NotifyEvent ev) {
        if (ev.isRootStartEvent()) {
            recentFile().delete();
            errorFile().delete();
            errorPropsFile().delete();
        }
        String line = timestamp() + " " + shortEvent(ev.event) + " " + firstNonEmpty(ev.appLabel, ev.text);
        appendBoundedLines(recentFile(), line, 16);
        ev.inboxLines.clear();
        if (ev.inbox) {
            ev.inboxLines.addAll(tailLines(recentFile(), MAX_INBOX_LINES));
        }
        if (ev.errorAggregate && ev.isErrorLike()) {
            appendBoundedLines(errorFile(), line, 20);
            int count = incrementErrorCount();
            ev.title = "SpeedBackup 錯誤/警告 (" + count + ")";
            ev.inboxLines.clear();
            ev.inboxLines.addAll(tailLines(errorFile(), MAX_INBOX_LINES));
            if (ev.bigText == null || ev.bigText.length() == 0) ev.bigText = ev.text;
        }
    }

    private static boolean shouldThrottle(NotifyEvent ev) {
        if (ev.isOperationFinish() && !ev.operationId.isEmpty()
                && ev.operationId.equals(loadState(ev.stateFile()).getProperty("completion.id"))) return true;
        if (ev.throttleMs <= 0 || ev.isUrgent()) return false;
        Properties p = loadState(ev.stateFile());
        long now = System.currentTimeMillis();
        long last = parseLong(p.getProperty("last.ms"), 0L);
        if (last > 0 && now - last < ev.throttleMs) {
            return true;
        }
        return false;
    }

    private static void saveEventState(NotifyEvent ev) {
        Properties p = loadState(ev.stateFile());
        if (ev.isOperationFinish()) p.setProperty("completion.id", ev.operationId);
        p.setProperty("last.ms", String.valueOf(System.currentTimeMillis()));
        p.setProperty("last.text", ev.text == null ? "" : ev.text);
        p.setProperty("last.progress", String.valueOf(ev.progress));
        saveState(ev.stateFile(), p);
    }

    private static Context hostResolverContext;

    private static void sendNotifyEvent(Context ctx, int callingUid, NotifyEvent ev) throws Exception {
        if (callingUid == 0 && Build.VERSION.SDK_INT >= 35) {
            sendHostNotification(ctx, ev);
            return;
        }
        sendDaemonNotification(ctx, callingUid, ev);
    }

    private static void sendHostNotification(Context ctx, NotifyEvent ev) {
        if (hostResolverContext == null) hostResolverContext = new FakeContext(ctx, true);
        android.os.Bundle data = new android.os.Bundle();
        data.putParcelable("channel", makeChannel(resolveChannelId(ev), ev.importance()));
        data.putString("title", ev.display(ev.title));
        data.putString("text", ev.display(ev.text));
        data.putString("big", ev.display(ev.bigText));
        data.putString("sub", ev.display(ev.subText));
        data.putString("metric", ev.display(ev.metricLine));
        ArrayList<String> lines = new ArrayList<>();
        for (String line : ev.inboxLines) lines.add(ev.display(line));
        data.putStringArrayList("lines", lines);
        data.putParcelable("icon", ev.largeIcon);
        data.putString("group", ev.group);
        data.putBoolean("summary", ev.groupSummary);
        data.putBoolean("ongoing", ev.ongoing);
        data.putBoolean("autoCancel", ev.autoCancel);
        data.putBoolean("once", ev.onlyAlertOnce);
        data.putBoolean("showWhen", ev.showWhen);
        data.putLong("when", ev.when);
        data.putBoolean("hasProgress", ev.hasProgress);
        data.putInt("max", ev.progressMax);
        data.putInt("progress", ev.progress);
        data.putBoolean("indeterminate", ev.indeterminate);
        data.putString("tag", ev.tag);
        data.putInt("id", ev.id);
        android.os.Bundle reply = hostResolverContext.getContentResolver().call(
                android.net.Uri.parse("content://io.github.yawasau.speedbackup.webview.notifications"),
                "post", null, data);
        if (reply == null || !reply.getBoolean("posted"))
            throw new IllegalStateException("SpeedBackup notifications unavailable or disabled");
    }

    private static void sendDaemonNotification(Context ctx, int callingUid, NotifyEvent ev) throws Exception {
        final boolean shellCaller = callingUid == SHELL_UID;
        final String channelId = resolveChannelId(ev);
        Notification.Builder builder;
        if (shellCaller) {
            ensureSpeedBackupChannels(SHELL_PACKAGE);
            builder = new Notification.Builder(ctx, channelId);
        } else {
            final NotificationManager notificationManager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && notificationManager != null) {
                // Root's Binder UID is 0, but notifications from this context belong
                // to android/1000. Ordinary creation silently registers android/0.
                ArrayList<NotificationChannel> channels = new ArrayList<>();
                channels.add(makeChannel(channelId, ev.importance()));
                getService().createNotificationChannelsForPackage(ctx.getPackageName(),
                        ctx.getPackageManager().getPackageUid(ctx.getPackageName(), 0), new ParceledListSlice<>(channels));
            }
            builder = new Notification.Builder(ctx, channelId);
        }
        builder.setContentTitle(ev.display(ev.title))
                .setContentText(ev.display(ev.text))
                .setOngoing(ev.ongoing)
                .setAutoCancel(ev.autoCancel)
                .setOnlyAlertOnce(ev.onlyAlertOnce)
                .setShowWhen(ev.showWhen)
                .setWhen(ev.when);
        applySpeedBackupNotificationIcon(builder);
        if (ev.subText != null && ev.subText.length() > 0) {
            builder.setSubText(ev.display(ev.subText));
        }
        if (ev.largeIcon != null) {
            builder.setLargeIcon(ev.largeIcon);
        }
        if (ev.group != null && ev.group.length() > 0) {
            builder.setGroup(ev.group);
            builder.setGroupSummary(ev.groupSummary);
        }
        if (ev.hasProgress) {
            int max = Math.max(0, ev.progressMax);
            int progress = Math.max(0, ev.progress);
            if (max > 0 && progress > max) progress = max;
            builder.setProgress(max, progress, ev.indeterminate);
        }
        if (ev.inboxLines.size() > 0) {
            Notification.InboxStyle style = new Notification.InboxStyle();
            if (ev.bigText != null && ev.bigText.length() > 0) style.setBigContentTitle(ev.display(ev.title));
            for (String line : ev.inboxLines) style.addLine(ev.display(line));
            if (ev.metricLine != null && ev.metricLine.length() > 0) style.setSummaryText(ev.display(ev.metricLine));
            builder.setStyle(style);
        } else if (ev.bigText != null && ev.bigText.length() > 0) {
            builder.setStyle(new Notification.BigTextStyle().bigText(ev.display(ev.bigText)));
        }
        setCompatPriority(builder, ev.importance());
        final Notification n = builder.build();
        if (shellCaller) {
            sService.enqueueNotificationWithTag(SHELL_PACKAGE, SHELL_PACKAGE, ev.tag,
                    ev.id, n, UserHandleHidden.getUserId(callingUid));
        } else {
            final NotificationManager notificationManager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            notificationManager.notify(ev.tag, ev.id, n);
        }
    }

    private static Context notificationUser(Context ctx,int user) throws Exception {
        android.os.UserHandle handle = (android.os.UserHandle) android.os.UserHandle.class
                .getMethod("of", int.class).invoke(null, user);
        return (Context) Context.class.getMethod("createContextAsUser",
                android.os.UserHandle.class, int.class).invoke(ctx, handle, 0);
    }

    static android.app.PendingIntent workResumeTap(Context ctx,int user) throws Exception {
        return workResumeTap(notificationUser(ctx,user));
    }

    private static android.app.PendingIntent workResumeTap(Context userContext) {
        android.content.Intent intent = new android.content.Intent().setComponent(new android.content.ComponentName(
                "io.github.yawasau.speedbackup.webview", "io.github.yawasau.speedbackup.webview.MainActivity"))
                .setAction("io.github.yawasau.speedbackup.RESUME").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return android.app.PendingIntent.getActivity(userContext, 2024, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
    }

    // Root-owned fallback, independent of the host APK and its foreground service.
    static void hostFallback(Context ctx, String tag, int user, boolean show) throws Exception {
        Context userContext = notificationUser(ctx,user);
        NotificationManager manager = (NotificationManager) userContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (!show) { manager.cancel(tag, 2024); return; }
        // A new ID avoids inheriting the old channel's persisted audible default.
        // Refreshes and reposts after timeout must remain silent, not merely
        // rely on onlyAlertOnce while a previous notification still exists.
        String channel = "speedbackup_host_fallback_silent";
        ArrayList<NotificationChannel> channels = new ArrayList<>();
        NotificationChannel fallbackChannel = new NotificationChannel(channel,
                notificationText("SpeedBackup 工作接回"), NotificationManager.IMPORTANCE_LOW);
        fallbackChannel.setSound(null, null);
        fallbackChannel.enableVibration(false);
        channels.add(fallbackChannel);
        getService().createNotificationChannelsForPackage(userContext.getPackageName(),
                userContext.getPackageManager().getPackageUid(userContext.getPackageName(), 0), new ParceledListSlice<>(channels));
        android.app.PendingIntent click = workResumeTap(userContext);
        String liveLanguage=hostNotificationLanguage();
        Notification.Builder builder = new Notification.Builder(userContext, channel)
                .setContentTitle(notificationText("SpeedBackup 工作仍在進行",liveLanguage))
                .setContentText(notificationText("我的進程鼠掉了，點此接回目前工作",liveLanguage))
                .setContentIntent(click).setTimeoutAfter(30000).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false);
        applySpeedBackupNotificationIcon(builder);
        manager.notify(tag, 2024, builder.build());
    }

    private static void applySpeedBackupNotificationIcon(Notification.Builder builder) {
        try {
            builder.setSmallIcon(getSpeedBackupSmallIcon());
        } catch (Throwable t) {
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done);
        }
        try {
            builder.setColor(SPEEDBACKUP_NOTIFICATION_COLOR);
        } catch (Throwable ignored) {
        }
    }

    private static Icon getSpeedBackupSmallIcon() {
        Icon cached = sSpeedBackupSmallIcon;
        if (cached != null) return cached;
        synchronized (NotificationUtil.class) {
            cached = sSpeedBackupSmallIcon;
            if (cached != null) return cached;
            cached = Icon.createWithBitmap(drawSpeedBackupSmallIconBitmap());
            sSpeedBackupSmallIcon = cached;
            return cached;
        }
    }

    private static Bitmap drawSpeedBackupSmallIconBitmap() {
        return com.xayah.dex.SpeedBackupIcons.notificationBitmap(96);
    }

    private static void setCompatPriority(Notification.Builder builder, int importance) {
        try {
            if (importance >= NotificationManager.IMPORTANCE_HIGH) {
                builder.setPriority(Notification.PRIORITY_HIGH);
            } else if (importance <= NotificationManager.IMPORTANCE_LOW) {
                builder.setPriority(Notification.PRIORITY_LOW);
            } else {
                builder.setPriority(Notification.PRIORITY_DEFAULT);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String resolveChannelId(NotifyEvent ev) {
        String alias = ev.channelAlias == null ? "" : ev.channelAlias.trim().toLowerCase(Locale.ROOT);
        if ("completion".equals(alias)) return CHANNEL_COMPLETION_ID;
        if ("progress".equals(alias) || CHANNEL_PROGRESS_ID.equals(alias)) return CHANNEL_PROGRESS_ID;
        if ("result".equals(alias) || CHANNEL_RESULT_ID.equals(alias)) return CHANNEL_RESULT_ID;
        if ("error".equals(alias) || CHANNEL_ERROR_ID.equals(alias)) return CHANNEL_ERROR_ID;
        if ("debug".equals(alias) || CHANNEL_DEBUG_ID.equals(alias)) return CHANNEL_DEBUG_ID;
        String event = ev.event == null ? "" : ev.event.toUpperCase(Locale.ROOT);
        if (event.contains("ERROR") || event.contains("FAIL") || event.contains("WARN")) return CHANNEL_ERROR_ID;
        if (event.contains("DONE") || event.contains("RESULT") || event.contains("FINISH")) return CHANNEL_RESULT_ID;
        if (event.contains("DEBUG") || event.contains("SELFTEST")) return CHANNEL_DEBUG_ID;
        return CHANNEL_PROGRESS_ID;
    }

    // Only the rare host-death fallback fetches live preferences. Normal progress
    // notifications retain their event language and never pay for an HTTP request.
    private static String hostNotificationLanguage() {
        java.net.HttpURLConnection connection=null;
        try {
            String source=System.getenv("SPEEDBACKUP_CONSOLE_URL");
            if(source==null)return System.getenv("SPEEDBACKUP_UI_LANGUAGE");
            android.net.Uri uri=android.net.Uri.parse(source);
            if(!"unix".equals(uri.getScheme())||uri.getHost()==null||!uri.getHost().matches("sb-ui-[0-9a-f]{64}")||uri.getPort()!=-1||uri.getUserInfo()!=null||!"/".equals(uri.getPath())||uri.getQuery()!=null||uri.getFragment()==null||!uri.getFragment().matches("[0-9a-f]{64}"))return System.getenv("SPEEDBACKUP_UI_LANGUAGE");
            connection=new UnixHttpConnection("unix://"+uri.getHost()+"/api/language");
            connection.setConnectTimeout(1000);connection.setReadTimeout(1000);connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("X-SpeedBackup-Token",uri.getFragment());
            if(connection.getResponseCode()==200)try(java.io.InputStream in=connection.getInputStream()){
                byte[] bytes=new byte[17];int count=0,n;
                while(count<bytes.length&&(n=in.read(bytes,count,bytes.length-count))!=-1)count+=n;
                String language=new String(bytes,0,count,java.nio.charset.StandardCharsets.US_ASCII).trim();
                if("zh-Hans".equals(language)||"zh-Hant".equals(language))return language;
            }
        }catch(Exception ignored){}finally{if(connection!=null)connection.disconnect();}
        return System.getenv("SPEEDBACKUP_UI_LANGUAGE");
    }

    static String notificationText(String value) {
        return notificationText(value,System.getenv("SPEEDBACKUP_UI_LANGUAGE"));
    }
    private static String notificationText(String value,String language) {
        if(value==null)return null;
        boolean simplified=language!=null ? ("zh-Hans".equals(language) || "CN".equalsIgnoreCase(language)) : "CN".equalsIgnoreCase(System.getenv("SCRIPT_LANG"));
        if(!simplified)return value;
        return value
                .replace("SpeedBackup 工作仍在進行", "SpeedBackup 工作仍在进行")
                .replace("我的進程鼠掉了，點此接回目前工作", "我的进程鼠掉了，点此接回当前工作")
                .replace("SpeedBackup 結束提示", "SpeedBackup 结束提示")
                .replace("SpeedBackup 執行中", "SpeedBackup 执行中");
    }

    private static NotificationChannel makeChannel(String id, int importance) {
        String name;
        if (CHANNEL_COMPLETION_ID.equals(id)) name = "SpeedBackup 結束提示";
        else if (CHANNEL_PROGRESS_ID.equals(id)) name = "SpeedBackup 進度";
        else if (CHANNEL_RESULT_ID.equals(id)) name = "SpeedBackup 結果";
        else if (CHANNEL_ERROR_ID.equals(id)) name = "SpeedBackup 錯誤";
        else if (CHANNEL_DEBUG_ID.equals(id)) name = "SpeedBackup Debug";
        else name = "SpeedBackup";
        NotificationChannel channel = new NotificationChannel(id, notificationText(name), importance);
        if (CHANNEL_COMPLETION_ID.equals(id)) {
            channel.setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                    new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        }
        return channel;
    }

    static void ensureSpeedBackupChannels(String callingPackage) throws RemoteException {
        final ArrayList<NotificationChannel> channels = new ArrayList<>();
        channels.add(makeChannel(CHANNEL_COMPLETION_ID, NotificationManager.IMPORTANCE_DEFAULT));
        channels.add(makeChannel(CHANNEL_PROGRESS_ID, NotificationManager.IMPORTANCE_LOW));
        channels.add(makeChannel(CHANNEL_RESULT_ID, NotificationManager.IMPORTANCE_DEFAULT));
        channels.add(makeChannel(CHANNEL_ERROR_ID, NotificationManager.IMPORTANCE_HIGH));
        channels.add(makeChannel(CHANNEL_DEBUG_ID, NotificationManager.IMPORTANCE_LOW));
        sService.createNotificationChannels(callingPackage, new ParceledListSlice<>(channels));
    }

    private static final Object STATE_LOCK = new Object();
    private static File fallbackStateDir;
    private static long fallbackStateDev, fallbackStateIno;
    private static boolean fallbackStateClosing, fallbackStateCleaned;

    // Only this process's unscoped notification scratch is disposable. Run-owned
    // notification/guard state remains under the existing shell cleanup contract.
    private static void cleanupFallbackState() {
        synchronized (STATE_LOCK) {
        fallbackStateClosing = true;
        if (fallbackStateCleaned) return;
        File dir = fallbackStateDir;
        if (dir == null) return;
        try {
            checkedStateDir(dir);
            android.system.StructStat st = android.system.Os.lstat(dir.getPath());
            if (st.st_dev != fallbackStateDev || st.st_ino != fallbackStateIno
                    || !new File("/data/local/tmp").equals(dir.getParentFile())
                    || !dir.getName().startsWith(".speedbackup_notify_"))
                throw new IOException("fallback notification state identity changed");
            // Unlink entries only: never follow symlinks or recursively erase
            // unexpected directories. Work is O(files) once at process exit.
            try (java.nio.file.DirectoryStream<java.nio.file.Path> entries =
                         java.nio.file.Files.newDirectoryStream(dir.toPath())) {
                for (java.nio.file.Path entry : entries) {
                    android.system.StructStat item = android.system.Os.lstat(entry.toString());
                    if (android.system.OsConstants.S_ISDIR(item.st_mode))
                        throw new IOException("unexpected notification state directory");
                    java.nio.file.Files.deleteIfExists(entry);
                }
            }
            java.nio.file.Files.deleteIfExists(dir.toPath());
            fallbackStateCleaned = true;
        } catch (Exception e) {
            System.err.println("NOTIFICATION_FALLBACK_CLEANUP_FAILED " + e.getClass().getSimpleName());
        }
            }
    }

    private static File stateDir() {
        synchronized (STATE_LOCK) {
        try {
        String env = System.getenv("SPEEDBACKUP_NOTIFY_STATE_DIR");
        String base = env;
        if (base == null || base.length() == 0) {
            String run = System.getenv("SPEEDBACKUP_RUN_TMPDIR");
            if (run == null || run.length() == 0) {
                String tmp = System.getenv("TMPDIR");
                if (tmp != null && tmp.contains(".run_")) run = tmp;
            }
            if (run == null || run.length() == 0) {
                if (fallbackStateClosing) throw new IOException("notification state closing");
                if (fallbackStateDir == null) {
                    File created = java.nio.file.Files.createTempDirectory(
                            new File("/data/local/tmp").toPath(), ".speedbackup_notify_",
                            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))).toFile();
                    try {
                        android.system.StructStat owned = android.system.Os.lstat(created.getPath());
                        Runtime.getRuntime().addShutdownHook(new Thread(
                                NotificationUtil::cleanupFallbackState, "notification-fallback-cleanup"));
                        // Publish only after identity and hook registration succeed.
                        // STATE_LOCK prevents the hook from running before this.
                        fallbackStateDev = owned.st_dev; fallbackStateIno = owned.st_ino;
                        fallbackStateDir = created;
                    } catch (Exception | Error e) {
                        // No state files are exposed yet: remove only this empty
                        // newly created directory, never recurse on failed setup.
                        try { java.nio.file.Files.deleteIfExists(created.toPath()); }
                        catch (Exception cleanup) {
                            e.addSuppressed(cleanup);
                            System.err.println("NOTIFICATION_FALLBACK_INIT_CLEANUP_FAILED " + cleanup.getClass().getSimpleName());
                        }
                        throw e;
                    }
                }
                return checkedStateDir(fallbackStateDir);
            }
            base = new File(run, ".speedbackup_notify_state").getAbsolutePath();
        }
        File dir = new File(base).getAbsoluteFile();
        GuardLifecycle.runDirectory(dir.getParentFile());
        try {
            java.nio.file.Files.createDirectory(dir.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        } catch (java.nio.file.FileAlreadyExistsException existing) { /* Validate below. */ }
        return checkedStateDir(dir);
        } catch (Exception e) {
            throw new IllegalStateException("unsafe notification state directory", e);
        }
            }
    }

    private static File checkedStateDir(File dir) throws Exception {
        android.system.StructStat st = android.system.Os.lstat(dir.getPath());
        if (!dir.getCanonicalFile().equals(dir.getAbsoluteFile())
                || !android.system.OsConstants.S_ISDIR(st.st_mode)
                || st.st_uid != android.os.Process.myUid() || (st.st_mode & 0077) != 0)
            throw new IOException("notification state directory");
        return dir;
    }

    private static java.io.FileDescriptor stateDescriptor(File file, boolean write) throws Exception {
        synchronized (STATE_LOCK) {
        // Serialize path opening with the exit hook. Open descriptors may finish
        // after unlink, but no new file can appear after cleanup starts.
        if (fallbackStateClosing && file.getParentFile().equals(fallbackStateDir))
            throw new IOException("notification state closing");
        checkedStateDir(file.getParentFile());
        int flags = android.system.OsConstants.O_NOFOLLOW | android.system.OsConstants.O_CLOEXEC
                | android.system.OsConstants.O_NONBLOCK;
        flags |= write ? android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_CREAT
                : android.system.OsConstants.O_RDONLY;
        java.io.FileDescriptor fd = android.system.Os.open(file.getPath(), flags, 0600);
        try {
            android.system.StructStat st = android.system.Os.fstat(fd);
            if (!android.system.OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1
                    || st.st_uid != android.os.Process.myUid() || (!write && st.st_size > 1024 * 1024))
                throw new IOException("notification state file");
            if (write) {
                android.system.Os.fchmod(fd, 0600);
                android.system.Os.ftruncate(fd, 0);
            }
            return fd;
        } catch (Exception e) {
            android.system.Os.close(fd);
            throw e;
        }
            }
    }

    private static File recentFile() { return new File(stateDir(), "recent.log"); }
    private static File errorFile() { return new File(stateDir(), "errors.log"); }
    private static File errorPropsFile() { return new File(stateDir(), "errors.properties"); }

    private static Properties loadState(File file) {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(stateDescriptor(file, false))) { p.load(in); } catch (Throwable ignored) {}
        return p;
    }

    private static void saveState(File file, Properties p) {
        try {
            try (FileOutputStream out = new FileOutputStream(stateDescriptor(file, true))) { p.store(out, "SpeedBackup notification state"); }
        } catch (Throwable ignored) {}
    }

    private static int incrementErrorCount() {
        File f = errorPropsFile();
        Properties p = loadState(f);
        int n = parseInt(p.getProperty("count"), 0) + 1;
        p.setProperty("count", String.valueOf(n));
        saveState(f, p);
        return n;
    }

    private static void appendBoundedLines(File file, String line, int max) {
        try {
            List<String> lines = tailLines(file, Math.max(0, max - 1));
            lines.add(line);
            try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(stateDescriptor(file, true)), StandardCharsets.UTF_8)) {
                for (String s : lines) {
                    w.write(s);
                    w.write('\n');
                }
            }
        } catch (Throwable ignored) {}
    }

    private static List<String> tailLines(File file, int max) {
        ArrayList<String> out = new ArrayList<>();
        if (max <= 0 || file == null || !file.exists()) return out;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(stateDescriptor(file, false)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.length() == 0) continue;
                out.add(line);
                while (out.size() > max) out.remove(0);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static Bitmap drawableToBitmap(Drawable drawable) {
        if (drawable == null) return null;
        try {
            if (drawable instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) drawable).getBitmap();
                if (b != null) return b;
            }
            int w = Math.max(1, drawable.getIntrinsicWidth());
            int h = Math.max(1, drawable.getIntrinsicHeight());
            if (w <= 1) w = 96;
            if (h <= 1) h = 96;
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            drawable.draw(canvas);
            return bitmap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable ignored) { return def; }
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Throwable ignored) { return def; }
    }

    private static boolean parseBool(String s, boolean def) {
        if (s == null) return def;
        s = s.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(s) || "true".equals(s) || "yes".equals(s) || "y".equals(s) || "on".equals(s)) return true;
        if ("0".equals(s) || "false".equals(s) || "no".equals(s) || "n".equals(s) || "off".equals(s)) return false;
        return def;
    }

    private static String safeLog(String s) {
        if (s == null) return "";
        return s.replace(' ', '_').replace('\t', '_').replace('\n', '_');
    }

    private static String safeFileName(String s) {
        if (s == null || s.length() == 0) return "default";
        return s.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static String timestamp() {
        try { return new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()); } catch (Throwable ignored) { return "--:--:--"; }
    }

    private static String shortEvent(String event) {
        if (event == null) return "INFO";
        String e = event.toUpperCase(Locale.ROOT);
        if (e.contains("ERROR") || e.contains("FAIL")) return "❌";
        if (e.contains("WARN")) return "⚠️";
        if (e.contains("DONE") || e.contains("FINISH")) return "✅";
        return "•";
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && a.length() > 0) return a;
        return b == null ? "" : b;
    }

    private static String percent(long done, long total) {
        if (total <= 0) return "0%";
        long pct = Math.max(0, Math.min(100, Math.round(done * 100.0d / total)));
        return pct + "%";
    }

    private static String formatDuration(long sec) {
        if (sec < 0) return "--:--";
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    private static String formatBytesPerSec(double bytesPerSec) {
        if (bytesPerSec >= 1024d * 1024d * 1024d) return String.format(Locale.ROOT, "%.1f GB/s", bytesPerSec / 1024d / 1024d / 1024d);
        if (bytesPerSec >= 1024d * 1024d) return String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / 1024d / 1024d);
        if (bytesPerSec >= 1024d) return String.format(Locale.ROOT, "%.1f KB/s", bytesPerSec / 1024d);
        return String.format(Locale.ROOT, "%.0f B/s", bytesPerSec);
    }

    private static class NotifyEvent {
        String language = "";
        String operationId = "";
        String event = "INFO";
        String tag = "speedbackup";
        int id = DEFAULT_RESULT_ID;
        String channelAlias = "result";
        String importanceAlias = "";
        String title = "SpeedBackup";
        String text = "";
        String bigText = "";
        String subText = "";
        String packageName = "";
        String appLabel = "";
        String metricKind = "";
        String metricLine = "";
        String group = "speedbackup";
        boolean groupSummary = false;
        boolean touched = false;
        boolean hasProgress = false;
        int progressMax = 0;
        int progress = 0;
        long metricDone = -1L;
        long metricTotal = -1L;
        long throttleMs = 0L;
        boolean indeterminate = false;
        boolean ongoing = false;
        boolean autoCancel = true;
        boolean onlyAlertOnce = true;
        boolean showWhen = true;
        boolean inbox = false;
        boolean errorAggregate = true;
        long when = System.currentTimeMillis();
        Bitmap largeIcon = null;
        final ArrayList<String> inboxLines = new ArrayList<>();

        String display(String value) {
            if (value == null) return null;
            return notificationText(value, language != null && !language.isEmpty() ? language : System.getenv("SPEEDBACKUP_UI_LANGUAGE"));
        }

        boolean hasContent() {
            return touched;
        }

        void normalize() {
            if (event == null || event.length() == 0) event = "INFO";
            if (title == null || title.length() == 0) title = "SpeedBackup";
            if (text == null || text.isEmpty() || text.contains("service_notification_apply_auto_template_title") || text.contains("service_notification_apply_auto_template_message")) { text = "SpeedBackup 執行中"; bigText = text; }
            if (hasProgress && !indeterminate && "PROGRESS".equals(event)) {
                if (progressMax <= 0) progressMax = 100;
                progress = Math.max(0, Math.min(progress, progressMax));
                if ("items".equals(metricKind)) { metricDone=progress; metricTotal=progressMax; }
            }
            if (bigText == null || bigText.length() == 0) bigText = text;
            if (isOperationFinish()) {
                tag = "speedbackup_main";
                id = 2020;
                channelAlias = "completion";
                importanceAlias = "DEFAULT";
                text = "OPERATION_BACKUP_FINISH".equals(event) ? "備份結束" : "恢復結束";
                bigText = text;
                title = "SpeedBackup";
                subText = null;
                ongoing = false;
                autoCancel = true;
                onlyAlertOnce = false;
                hasProgress = false;
                inbox = false;
                errorAggregate = false;
                throttleMs = 0;
                return;
            }
            final String up = event.toUpperCase(Locale.ROOT);
            if (channelAlias == null || channelAlias.length() == 0) {
                if (up.contains("ERROR") || up.contains("WARN") || up.contains("FAIL")) channelAlias = "error";
                else if (up.contains("DEBUG") || up.contains("SELFTEST")) channelAlias = "debug";
                else channelAlias = "progress";
            }
            final String ch = channelAlias.toLowerCase(Locale.ROOT);
            if ("error".equals(ch) || up.contains("ERROR") || up.contains("WARN") || up.contains("FAIL")) {
                tag = "speedbackup_error";
                id = 2021;
                channelAlias = "error";
                ongoing = false;
                autoCancel = true;
                onlyAlertOnce = false;
                inbox = true;
            } else if ("debug".equals(ch)) {
                tag = "speedbackup_debug";
                id = 2023;
                onlyAlertOnce = true;
            } else {
                tag = "speedbackup_main";
                id = 2020;
                channelAlias = "progress";
                onlyAlertOnce = true;
                if (throttleMs <= 0) throttleMs = 500L;
                inbox = true;
                if (hasProgress || "progress".equals(channelAlias)) {
                    ongoing = true;
                    autoCancel = false;
                }
                if (up.contains("DONE") || up.contains("RESULT") || up.contains("FINISH")) {
                    ongoing = false;
                    autoCancel = true;
                }
            }
        }

        boolean isOperationFinish() {
            return "OPERATION_BACKUP_FINISH".equals(event) || "OPERATION_RESTORE_FINISH".equals(event);
        }

        boolean isRootStartEvent() {
            String t = text == null ? "" : text.trim();
            String up = event == null ? "" : event.toUpperCase(Locale.ROOT);
            return up.contains("BACKUP_START") || up.contains("RESTORE_START") || "開始備份".equals(t) || t.startsWith("開始恢復");
        }

        boolean isUrgent() {
            String up = event == null ? "" : event.toUpperCase(Locale.ROOT);
            return up.contains("ERROR") || up.contains("WARN") || up.contains("FAIL") || up.contains("DONE") || up.contains("FINISH") || up.contains("RESULT");
        }

        boolean isErrorLike() {
            String up = event == null ? "" : event.toUpperCase(Locale.ROOT);
            String ch = channelAlias == null ? "" : channelAlias.toLowerCase(Locale.ROOT);
            return "error".equals(ch) || up.contains("ERROR") || up.contains("WARN") || up.contains("FAIL");
        }

        File stateFile() {
            return new File(stateDir(), safeFileName(tag + "_" + id) + ".properties");
        }

        int importance() {
            String imp = importanceAlias == null ? "" : importanceAlias.trim().toUpperCase(Locale.ROOT);
            if ("HIGH".equals(imp) || "MAX".equals(imp)) return NotificationManager.IMPORTANCE_HIGH;
            if ("LOW".equals(imp)) return NotificationManager.IMPORTANCE_LOW;
            if ("MIN".equals(imp)) return NotificationManager.IMPORTANCE_MIN;
            if ("NONE".equals(imp)) return NotificationManager.IMPORTANCE_NONE;
            final String ch = channelAlias == null ? "" : channelAlias.toLowerCase(Locale.ROOT);
            if ("error".equals(ch)) return NotificationManager.IMPORTANCE_HIGH;
            if ("progress".equals(ch) || "debug".equals(ch)) return NotificationManager.IMPORTANCE_LOW;
            return NotificationManager.IMPORTANCE_DEFAULT;
        }
    }

    private static INotificationManager getService() {
        if (sService != null) {
            return sService;
        }
        try {
            sService = (INotificationManager) HiddenApiServices.notification();
        } catch (Throwable ignored) {
            sService = null;
        }
        return sService;
    }
}
