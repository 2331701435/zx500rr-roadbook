package dev.zx500rr.test;

import android.content.Context;
import android.content.SharedPreferences;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class LastShareTest {
    @Test public void reportRetainsActionableReasonWithoutNetworkAddresses() {
        Context context = RuntimeEnvironment.getApplication();
        new LastShare(false, true).finish(context, 0, 0, "TCP 11113 连接失败：/192.168.13.1:11113");
        String report = LastShare.summary(context);
        assertTrue(report.contains("控制端口"));
        assertTrue(report.contains("检查仪表投屏模式"));
        assertFalse(report.contains("192.168."));
    }

    @Test public void attributesFailuresToTheRightStage() {
        assertTrue(LastShare.shortReason("EY：仪表要求结束投屏").contains("仪表请求结束"));
        assertTrue(LastShare.shortReason("横屏锁定已失效，已结束投屏并请求恢复面板").contains("保持横屏"));
        assertTrue(LastShare.shortReason("仪表连接已结束，已取消关面板").contains("仪表连接已中断"));
        String timeout = LastShare.shortReason("系统录屏 30 秒内未送出完整首帧。请检查路书的 Root 授权，在高德前台重试");
        assertTrue(timeout.contains("Root 授权"));
        assertFalse(timeout.contains("系统共享"));
        assertTrue(LastShare.shortReason("H264：unknown 192.168.13.1").equals("投屏未正常完成"));
    }

    @Test public void oldSavedReportsStillOpenAfterUpgrade() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences saved = context.getSharedPreferences("last_share", Context.MODE_PRIVATE);
        saved.edit().putString("mode", "tile").putInt("frames", 29)
                .putString("reason", "从快捷开关停止").commit();
        String report = LastShare.summary(context);
        assertTrue(report.contains("29 帧"));
        assertTrue(report.contains("从快捷开关停止"));
    }
}
