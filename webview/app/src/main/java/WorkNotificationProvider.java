package io.github.yawasau.speedbackup.webview;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.util.ArrayList;

/** Constructs notifications with the registered host identity on ROMs that require it. */
public final class WorkNotificationProvider extends ContentProvider {
    private Icon smallIcon;
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle data) {
        if (Binder.getCallingUid() != 0) throw new SecurityException("root worker required");
        if (!"post".equals(method) || data == null) throw new IllegalArgumentException("invalid request");
        long token = Binder.clearCallingIdentity();
        try {
            Context ctx = getContext();
            NotificationManager manager = ctx.getSystemService(NotificationManager.class);
            NotificationChannel channel = data.getParcelable("channel");
            Bundle result = new Bundle();
            if (channel == null || !manager.areNotificationsEnabled()) return result;
            manager.createNotificationChannel(channel);
            if (manager.getNotificationChannel(channel.getId()).getImportance() == NotificationManager.IMPORTANCE_NONE)
                return result;
            if (smallIcon == null) smallIcon = Icon.createWithBitmap(com.xayah.dex.SpeedBackupIcons.notificationBitmap(96));
            Notification.Builder b = new Notification.Builder(ctx, channel.getId())
                    .setSmallIcon(smallIcon).setColor(0xff2f6fed)
                    .setContentTitle(data.getString("title")).setContentText(data.getString("text"))
                    .setOngoing(data.getBoolean("ongoing")).setAutoCancel(data.getBoolean("autoCancel"))
                    .setOnlyAlertOnce(data.getBoolean("once")).setShowWhen(data.getBoolean("showWhen"))
                    .setWhen(data.getLong("when")).setSubText(data.getString("sub"))
                    .setGroup(data.getString("group")).setGroupSummary(data.getBoolean("summary"));
            Bitmap icon = data.getParcelable("icon");
            if (icon != null) b.setLargeIcon(icon);
            if (data.getBoolean("hasProgress")) {
                int max = Math.max(0, data.getInt("max"));
                int progress = Math.max(0, data.getInt("progress"));
                b.setProgress(max, max > 0 ? Math.min(max, progress) : progress, data.getBoolean("indeterminate"));
            }
            ArrayList<String> lines = data.getStringArrayList("lines");
            String big = data.getString("big");
            if (lines != null && !lines.isEmpty()) {
                Notification.InboxStyle style = new Notification.InboxStyle();
                if (big != null && !big.isEmpty()) style.setBigContentTitle(data.getString("title"));
                for (String line : lines) style.addLine(line);
                if (data.getString("metric") != null) style.setSummaryText(data.getString("metric"));
                b.setStyle(style);
            } else if (big != null && !big.isEmpty()) b.setStyle(new Notification.BigTextStyle().bigText(big));
            manager.notify(data.getString("tag"), data.getInt("id"), b.build());
            result.putBoolean("posted", true);
            return result;
        } finally { Binder.restoreCallingIdentity(token); }
    }
    @Override public Cursor query(Uri u, String[] columns, String where, String[] args, String order) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String where, String[] args) { throw new UnsupportedOperationException(); }
}
