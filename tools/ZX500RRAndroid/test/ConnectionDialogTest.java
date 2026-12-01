package dev.zx500rr.test;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.widget.TextView;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35)
public class ConnectionDialogTest {
    @Test public void failedTileNotificationOpensItsShareWithoutPreviousHandshake() {
        ServiceController<RideService> service = Robolectric.buildService(RideService.class).create();
        try {
            RideService ride = service.get();
            ConnectionRecord.wireStart(ride);
            ConnectionRecord.wireStatus(ride, "首帧已发送");
            ConnectionRecord.wireFailure(ride, "仪表会话已结束");
            RideService.tileSession = true;
            ReflectionHelpers.setField(ride, "shareToSave", new LastShare(false,true));
            ReflectionHelpers.callInstanceMethod(ride, "finishRide",
                    ReflectionHelpers.ClassParameter.from(String.class,"TCP 11113 连接失败 · 192.168.13.1"));
            NotificationManager manager = ride.getSystemService(NotificationManager.class);
            Notification result = Shadows.shadowOf(manager).getNotification(501);
            assertNotNull(result);
            assertFalse(result.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("192.168"));
            Intent open = Shadows.shadowOf(result.contentIntent).getSavedIntent();
            try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class,open).setup()) {
                AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                TextView body = dialog.findViewById(android.R.id.message);
                assertTrue(body.getText().toString().contains("11113"));
                assertFalse(body.getText().toString().contains("首帧已发送"));
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
                ShadowLooper.shadowMainLooper().idle();
                AlertDialog check = ShadowAlertDialog.getLatestAlertDialog();
                assertTrue(check.isShowing());
                assertEquals("出发检查",Shadows.shadowOf(check).getTitle());
                assertFalse(RideService.active);
            }
        } finally { service.destroy(); }
    }

    @Test public void repeatedTilePreferencesOpensOneCheckAndRestoresOnlyWhileVisible() {
        Intent press = new Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES");
        try (ActivityController<MainActivity> page = Robolectric.buildActivity(MainActivity.class,press).setup()) {
            AlertDialog first = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("出发检查",Shadows.shadowOf(first).getTitle());
            page.newIntent(new Intent(press));
            ShadowLooper.shadowMainLooper().idle();
            assertSame(first,ShadowAlertDialog.getLatestAlertDialog());
            page.recreate();
            AlertDialog restored = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(restored.isShowing());
            assertNotSame(first,restored);
            assertEquals("出发检查",Shadows.shadowOf(restored).getTitle());
            restored.dismiss();
            ShadowLooper.shadowMainLooper().idle();
            page.recreate();
            assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
        }
    }

    @Test public void openRecordRefreshesAndCopyReadsLatestEventImmediately() {
        try (ActivityController<MainActivity> page = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = page.get();
            ConnectionRecord.begin(activity, ConnectionRecord.P2P);
            ConnectionRecord.noteStatus(activity, "系统报告配对事件：直连组已移除");
            ReflectionHelpers.callInstanceMethod(activity, "showConnectionRecord");
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            TextView message = dialog.findViewById(android.R.id.message);
            assertTrue(message.getText().toString().contains("直连组已移除"));

            ConnectionRecord.noteStatus(activity, "系统已受理配对，正在等待仪表确认并分配地址");
            ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
            assertTrue(message.getText().toString().contains("等待成组及地址"));

            ConnectionRecord.noteStatus(activity, "已连接仪表 Wi-Fi Direct");
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick();
            ShadowLooper.shadowMainLooper().idle();
            String copied = activity.getSystemService(ClipboardManager.class).getPrimaryClip()
                    .getItemAt(0).getText().toString();
            assertTrue(copied.contains("已确认直连组主和本机 IPv4"));
            assertFalse(copied.contains("尚未记录完成结果"));
        }
    }
}
