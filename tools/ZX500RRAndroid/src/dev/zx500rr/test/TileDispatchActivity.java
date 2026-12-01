package dev.zx500rr.test;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.PowerManager;
import android.widget.Toast;

/** A separate transparent task lets the shade collapse and returns straight to the previous app. */
public final class TileDispatchActivity extends Activity {
    private boolean handled;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) handled = state.getBoolean("handled");
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("handled", handled);
    }

    private boolean unlocked() {
        return !getSystemService(KeyguardManager.class).isKeyguardLocked()
                && getSystemService(PowerManager.class).isInteractive();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        if (handled) {
            if (!isFinishing()) finish();
            return;
        }
        handled = true;
        String action = getIntent().getAction();
        Intent command = new Intent(this, RideService.class).setAction(action);
        try {
            if (RideService.TILE_STOP.equals(action)) {
                if (RideService.tileSession) startService(command);
            } else if (RideService.TILE_START.equals(action) && !RideService.active && !RideService.tileSession) {
                if (!unlocked()) {
                    Toast.makeText(this, "请先解锁手机，再点 500RR 投屏", Toast.LENGTH_SHORT).show();
                } else if (!RememberedPeer.hasSelection(this)) {
                    Toast.makeText(this, "请先在出发检查中选择仪表", Toast.LENGTH_LONG).show();
                    startActivity(new Intent(this, MainActivity.class)
                            .setAction("android.service.quicksettings.action.QS_TILE_PREFERENCES")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                } else {
                    startForegroundService(command);
                }
            }
        } catch (RuntimeException failure) {
            Toast.makeText(this, "快捷投屏启动失败 · " + failure.getMessage(), Toast.LENGTH_LONG).show();
        }
        finishAndRemoveTask();
    }
}
