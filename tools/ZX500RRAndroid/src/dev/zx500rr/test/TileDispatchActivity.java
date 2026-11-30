package dev.zx500rr.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

/** A separate transparent task lets the shade collapse and returns straight to the previous app. */
public final class TileDispatchActivity extends Activity {
    private static final int OVERLAY_SETTINGS = 1;
    private boolean waitingForPermission;
    private AlertDialog dialog;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        waitingForPermission = state != null && state.getBoolean("waitingForPermission");
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        if (isFinishing() || waitingForPermission || (dialog != null && dialog.isShowing())) return;
        String action = getIntent().getAction();
        if (RideService.TILE_STOP.equals(action)) {
            try {
                if (RideService.tileSession)
                    startService(new Intent(this, RideService.class).setAction(action));
            } catch (RuntimeException failure) {
                toast("未能停止快捷投屏 · " + failure.getMessage());
            }
            finishAndRemoveTask();
        } else if (RideService.TILE_START.equals(action)) {
            chooseOrStart();
        } else {
            finishAndRemoveTask();
        }
    }

    private boolean canStart() {
        if (RideService.active || RideService.tileSession || isFinishing()) {
            finishAndRemoveTask();
            return false;
        }
        if (getSystemService(KeyguardManager.class).isKeyguardLocked()
                || !getSystemService(PowerManager.class).isInteractive()) {
            toast("请先解锁手机，再点 500RR 投屏");
            finishAndRemoveTask();
            return false;
        }
        return true;
    }

    private void chooseOrStart() {
        if (!canStart()) return;
        SharedPreferences preferences = ShareStopControl.settings(this);
        String key = ShareStopControl.LANDSCAPE_PREFERENCE;
        if (!preferences.contains(key)) {
            dialog = new AlertDialog.Builder(this).setTitle("投屏时的屏幕方向")
                    .setMessage("固定横屏让手机竖放时也保持横向画面，需要悬浮窗权限。选好后，下次点磁贴直接投屏。")
                    .setPositiveButton("固定横屏", (d, w) -> select(true))
                    .setNegativeButton("跟随手机", (d, w) -> select(false))
                    .setOnCancelListener(d -> finishAndRemoveTask()).show();
            return;
        }
        if (preferences.getBoolean(key, false) && !Settings.canDrawOverlays(this)) {
            dialog = new AlertDialog.Builder(this).setTitle("固定横屏需要悬浮窗权限")
                    .setMessage("在系统设置中允许「500RR 路书」显示在其他应用上层，返回后开始投屏。")
                    .setPositiveButton("去授权", (d, w) -> openPermission())
                    .setNegativeButton("改为跟随手机", (d, w) -> select(false))
                    .setNeutralButton("取消", (d, w) -> finishAndRemoveTask())
                    .setOnCancelListener(d -> finishAndRemoveTask()).show();
            return;
        }
        try {
            startForegroundService(new Intent(this, RideService.class).setAction(RideService.TILE_START));
        } catch (RuntimeException failure) {
            toast("快捷投屏启动失败 · " + failure.getMessage());
        } finally {
            finishAndRemoveTask();
        }
    }

    private void select(boolean fixed) {
        ShareStopControl.settings(this).edit()
                .putBoolean(ShareStopControl.LANDSCAPE_PREFERENCE, fixed).apply();
        InstrumentTileService.refresh(this);
        if (fixed && !Settings.canDrawOverlays(this)) openPermission();
        else chooseOrStart();
    }

    private void openPermission() {
        if (!canStart()) return;
        waitingForPermission = true;
        try {
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())), OVERLAY_SETTINGS);
        } catch (RuntimeException failure) {
            waitingForPermission = false;
            toast("请在系统悬浮窗设置中允许「500RR 路书」，再点 500RR 投屏");
            finishAndRemoveTask();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == OVERLAY_SETTINGS) waitingForPermission = false;
        // onPostResume rechecks permission, the keyguard and any session started while away.
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("waitingForPermission", waitingForPermission);
    }

    @Override protected void onDestroy() {
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
