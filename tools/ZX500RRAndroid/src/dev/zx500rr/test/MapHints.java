package dev.zx500rr.test;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.HashMap;
import java.util.Map;
import dev.zx500rr.test.MapHintText.Candidate;

/** Volatile, opt-in turn text feed; no notification body is logged or written to storage. */
public final class MapHints extends NotificationListenerService {
    private static MapHints listener;
    private static boolean guiding;
    private static final Map<String, Candidate> active = new HashMap<>();
    private static MapHintText lastVisible;
    static volatile int changes, darkChanges;

    static boolean enabled(Context context) {
        ComponentName target = new ComponentName(context, MapHints.class);
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                NotificationManager manager = context.getSystemService(NotificationManager.class);
                return manager != null && manager.isNotificationListenerAccessGranted(target);
            }
            String granted = Settings.Secure.getString(context.getContentResolver(),
                    "enabled_notification_listeners");
            if (granted != null) {
                for (String item : granted.split(":")) {
                    if (target.equals(ComponentName.unflattenFromString(item))) return true;
                }
            }
        } catch (SecurityException ignored) { }
        return false;
    }

    static synchronized void startGuidance() {
        guiding = true;
        changes = 0;
        darkChanges = 0;
        lastVisible = null;
        active.clear();
        refreshSession();
    }

    static synchronized void stopGuidance() {
        if (guiding && GuideFrame.current().textOnly) GuideFrame.publish(GuideFrame.TEST);
        guiding = false;
        active.clear();
        lastVisible = null;
    }

    /** Explicit UI action; obtains a live snapshot without starting or changing a ride. */
    static synchronized GuideFrame preview(Context context) {
        if (!enabled(context)) return needsPermission();
        if (listener == null) return disconnected();
        Map<String, Candidate> snapshot = new HashMap<>();
        if (!listener.load(snapshot)) return disconnected();
        return frame(MapHintText.latest(snapshot));
    }

    private static GuideFrame needsPermission() {
        return GuideFrame.hint("地图提示", "需要通知使用权", "在系统设置中允许读取导航通知");
    }

    private static GuideFrame disconnected() {
        return GuideFrame.hint("地图提示", "等待系统连接", "检查通知使用权后稍候再试");
    }

    private static GuideFrame frame(Candidate item) {
        if (item == null) return GuideFrame.hint("地图提示", "等待导航文字", "请在地图 App 开始导航");
        return GuideFrame.hint(item.text.source, item.text.title, item.text.detail);
    }

    private static Candidate extract(StatusBarNotification sbn) {
        if (sbn == null) return null;
        String source = MapHintText.source(sbn.getPackageName());
        if (source == null || !Process.myUserHandle().equals(sbn.getUser())) return null;
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0 ||
                !MapHintText.mayRead(n.category, sbn.isOngoing())) return null;
        try {
            Bundle extras = n.extras;
            if (extras == null) return null;
            MapHintText text = MapHintText.select(source, n.category, sbn.isOngoing(),
                    extras.getCharSequence(Notification.EXTRA_TITLE), extras.getCharSequence(Notification.EXTRA_TEXT),
                    extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            return text == null ? null : new Candidate(sbn.getKey(), sbn.getPostTime(), text);
        } catch (RuntimeException malformedExtras) {
            // A third-party notification may have malformed/deprecated extras. Discard its previous text.
            return null;
        }
    }

    private boolean load(Map<String, Candidate> result) {
        try {
            StatusBarNotification[] entries = getActiveNotifications();
            if (entries == null) return false;
            for (StatusBarNotification sbn : entries) {
                Candidate item = extract(sbn);
                if (item != null) result.put(item.key, item);
            }
            return true;
        } catch (SecurityException | IllegalStateException unavailable) {
            result.clear();
            return false;
        }
    }

    private static void refreshSession() {
        if (!guiding) return;
        active.clear();
        if (listener == null) GuideFrame.publish(disconnected());
        else if (!enabled(listener)) GuideFrame.publish(needsPermission());
        else if (!listener.load(active)) GuideFrame.publish(disconnected());
        else publish(null);
    }

    private static void publish(Candidate newlyPosted) {
        Candidate newest = MapHintText.latest(active);
        if (newest != null) {
            if (newest == newlyPosted && !newest.text.sameText(lastVisible)) {
                changes++;
                PowerManager screen = listener.getSystemService(PowerManager.class);
                if (screen != null && !screen.isInteractive()) darkChanges++;
            }
            lastVisible = newest.text;
        }
        GuideFrame.publish(frame(newest));
    }

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        synchronized (MapHints.class) {
            listener = this;
            refreshSession();
        }
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        synchronized (MapHints.class) {
            if (!guiding || listener != this || sbn == null || MapHintText.source(sbn.getPackageName()) == null) return;
            if (!enabled(this)) {
                active.clear();
                lastVisible = null;
                GuideFrame.publish(needsPermission());
                return;
            }
            Candidate item = extract(sbn);
            if (item != null) active.put(item.key, item);
            else if (active.remove(sbn.getKey()) == null) return;
            publish(item);
        }
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        synchronized (MapHints.class) {
            if (!guiding || listener != this || sbn == null ||
                    MapHintText.source(sbn.getPackageName()) == null) return;
            if (active.remove(sbn.getKey()) != null) publish(null);
        }
    }

    private void disconnectedInstance() {
        synchronized (MapHints.class) {
            if (listener != this) return;
            listener = null;
            active.clear();
            lastVisible = null;
            if (guiding) GuideFrame.publish(disconnected());
        }
    }

    @Override public void onListenerDisconnected() {
        disconnectedInstance();
        super.onListenerDisconnected();
    }

    @Override public void onDestroy() {
        disconnectedInstance();
        super.onDestroy();
    }
}
