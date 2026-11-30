package dev.zx500rr.test;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.PowerManager;
import android.widget.Toast;

/** A separate transparent task lets the shade collapse and returns straight to the previous app. */
public final class TileDispatchActivity extends Activity {
    private boolean handled;

    @Override protected void onPostResume() {
        super.onPostResume();
        if (handled) return;
        handled = true;
        String action = getIntent().getAction();
        Intent command = new Intent(this, RideService.class).setAction(action);
        try {
            if (RideService.TILE_STOP.equals(action)) {
                if (RideService.tileSession) startService(command);
            } else if (RideService.TILE_START.equals(action) && !RideService.active && !RideService.tileSession) {
                if (getSystemService(KeyguardManager.class).isKeyguardLocked()
                        || !getSystemService(PowerManager.class).isInteractive()) {
                    Toast.makeText(this, "请先解锁手机，再点 500RR 投屏", Toast.LENGTH_SHORT).show();
                } else startForegroundService(command);
            }
        } catch (RuntimeException failure) {
            Toast.makeText(this, "快捷投屏启动失败 · " + failure.getMessage(), Toast.LENGTH_LONG).show();
        } finally {
            finishAndRemoveTask();
        }
    }
}
