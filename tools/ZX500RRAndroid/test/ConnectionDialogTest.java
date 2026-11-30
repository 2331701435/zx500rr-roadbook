package dev.zx500rr.test;

import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.widget.TextView;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35)
public class ConnectionDialogTest {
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
