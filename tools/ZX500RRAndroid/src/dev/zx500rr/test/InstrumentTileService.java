package dev.zx500rr.test;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** SystemUI binds this component only while the Quick Settings tile needs attention. */
public final class InstrumentTileService extends TileService {
    private static volatile InstrumentTileService listening;
    private static long lastTap;

    static void refresh(Context context) {
        InstrumentTileService service = listening;
        if (service != null) new Handler(context.getMainLooper()).post(() -> {
            if (listening == service) service.render();
        });
    }

    @Override public void onStartListening() {
        super.onStartListening();
        listening = this;
        render();
    }

    @Override public void onStopListening() {
        if (listening == this) listening = null;
        super.onStopListening();
    }

    @Override public void onDestroy() {
        if (listening == this) listening = null;
        super.onDestroy();
    }

    private void render() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean ours = RideService.tileSession;
        boolean other = !ours && RideService.active;
        String hint = ours ? (RideService.frames > 0 ? "投屏中 · 点按停止" : "连接中 · 点按取消")
                : other ? "其他仪表会话运行中" : idleHint();
        String label = getString(R.string.instrument_tile_label);
        tile.setLabel(label);
        tile.setContentDescription(label + "，" + hint);
        if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(hint);
        tile.setState(ours ? Tile.STATE_ACTIVE : other ? Tile.STATE_UNAVAILABLE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    private String idleHint() {
        SharedPreferences preferences = ShareStopControl.settings(this);
        String key = ShareStopControl.LANDSCAPE_PREFERENCE;
        if (!preferences.contains(key)) return "点按选择投屏方向";
        boolean fixed = preferences.getBoolean(key, false);
        if (fixed && !Settings.canDrawOverlays(this)) return "固定横屏需悬浮窗权限";
        return (fixed ? "固定横屏" : "跟随手机") + " · " + MirrorRide.AutoPanel.selected(this).label;
    }

    @Override public void onClick() {
        super.onClick();
        long now = SystemClock.elapsedRealtime();
        if (lastTap != 0 && now - lastTap < 600) return;
        lastTap = now;
        boolean stop = RideService.tileSession;
        try {
            if (isLocked()) {
                if (stop) startService(new Intent(this, RideService.class).setAction(RideService.TILE_STOP));
                else Toast.makeText(this, "请先解锁手机，再点 500RR 投屏", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!stop && RideService.active) { render(); return; }
            Intent action = new Intent(this, TileDispatchActivity.class)
                    .setAction(stop ? RideService.TILE_STOP : RideService.TILE_START)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent open = PendingIntent.getActivity(this, 0, action, PendingIntent.FLAG_IMMUTABLE);
                startActivityAndCollapse(open);
            } else {
                startActivityAndCollapse(action);
            }
        } catch (RuntimeException failure) {
            Toast.makeText(this, "系统未能执行这次快捷投屏操作，请重试", Toast.LENGTH_LONG).show();
        }
    }
}
