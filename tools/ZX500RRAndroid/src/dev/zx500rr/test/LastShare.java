package dev.zx500rr.test;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.format.DateUtils;

/** Only a finished screen-sharing attempt replaces the previous one. */
final class LastShare {
    private static final String FILE = "last_share";
    private static final String TRIAL = "trial";
    private static final String TILE = "tile";
    private static final String MANUAL = "manual";

    private final String mode;
    private final long started = System.currentTimeMillis();
    private final long elapsedStart = SystemClock.elapsedRealtime();

    LastShare(boolean trial, boolean tile) {
        mode = trial ? TRIAL : tile ? TILE : MANUAL;
    }

    void finish(Context context, int frames, int darkFrames, String message) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString("mode", mode)
                .putLong("started", started)
                .putLong("seconds", (SystemClock.elapsedRealtime() - elapsedStart) / 1000)
                .putInt("frames", frames)
                .putInt("darkFrames", darkFrames)
                .putString("reason", shortReason(message))
                .apply();
    }

    static String summary(Context context) {
        SharedPreferences saved = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        String mode = saved.getString("mode", null);
        if (mode == null) return null;
        String title;
        switch (mode) {
            case TRIAL: title = "无车试关"; break;
            case TILE: title = "快捷开关投屏"; break;
            case MANUAL: title = "应用内投屏"; break;
            default: return null;
        }
        int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR | DateUtils.FORMAT_SHOW_TIME;
        String startedAt = DateUtils.formatDateTime(context, saved.getLong("started", 0), flags);
        String elapsed = DateUtils.formatElapsedTime(saved.getLong("seconds", 0));
        String verb = TRIAL.equals(mode) ? "已编码" : "已发送";
        return title + " · " + startedAt + " · 用时 " + elapsed + "\n"
                + verb + " " + saved.getInt("frames", 0) + " 帧，其中关面板后 "
                + saved.getInt("darkFrames", 0) + " 帧\n" + saved.getString("reason", "会话已结束");
    }

    // Socket and platform exception messages can include network addresses. Store only fixed labels.
    static String shortReason(String raw) {
        String message = ConnectionRecord.withoutChannelPrefix(raw);
        switch (message) {
            case "无车试关已结束，已请求恢复面板": return "15 秒试关已完成，已请求恢复面板";
            case "已停止":
            case "已停止投屏": return "投屏已停止";
            case "已从快捷开关停止投屏": return "从快捷开关停止";
            case "已通过悬浮按钮停止共享": return "从悬浮按钮停止";
            case "仪表要求结束投屏": return "仪表请求结束投屏";
            case "仪表会话已结束":
            case "无车屏幕共享已结束":
            case "已关闭应用，整屏共享已停止":
            case "已切换系统用户，整屏共享已停止":
            case "投屏服务已结束": return message;
            case "请先在「500RR 路书」选择并连接自己的仪表一次": return "尚未配对仪表，请在车旁选择自己的 500RR";
            case "手机未能切换到横屏，未关闭面板":
            case "未保持横屏，已取消关面板":
            case "横屏锁定已失效，已结束投屏并请求恢复面板":
                return "手机未能保持横屏。请先将高德转到横屏，再启动投屏";
            case "仪表连接已结束，已取消关面板":
            case "仪表已关闭连接":
            case "仪表版本心跳中断":
                return "仪表连接已中断。请重新打开仪表投屏模式，在路书确认连接后再试";
        }
        if (message.startsWith("系统录屏 30 秒内未送出完整首帧") || message.equals("系统录屏没有输出完整图像"))
            return "系统录屏未送出完整画面。请检查路书的 Root 授权，在高德前台重试";
        if (message.startsWith("Root 共享视频转码超时")) return "视频转码超时。请结束其他录屏，再从高德重新投屏";
        if (message.startsWith("TCP 11113 连接失败")) return "仪表控制端口（TCP 11113）未连通。请检查仪表投屏模式和所选网络";
        if (message.startsWith("TCP 11111 连接失败")) return "仪表视频端口（TCP 11111）未连通。请重新进入仪表投屏模式";
        if (message.startsWith("仪表未返回 OK")) return "仪表已连接，尚未确认投屏。请重新进入仪表投屏模式再试";
        if (message.contains("之前确认的连接已失效")) return "仪表网络已变化。请在「仪表连接」重新选择当前网络";
        if (message.contains("悬浮窗")) return "固定横屏缺少悬浮窗权限。请关闭应用内固定横屏，或授权后再试";
        if (message.contains("通知")) return "运行通知未开启，可在「出发检查」中设置通知";
        if (message.contains("附近") || message.contains("定位权限")) return "缺少查找仪表的权限，可在「出发检查」中授权";
        if (message.contains("锁屏") || message.contains("解锁") || message.contains("手机已锁定") || message.contains("息屏"))
            return "手机解锁或亮屏状态已改变。请解锁手机，再确认共享";
        if (message.contains("授权") || message.contains("root 管理器")) return "未取得本次共享授权，请在 Root 管理器中允许路书后重试";
        if (message.contains("面板")) return "面板控制已中断";
        if (message.contains("录屏") || message.contains("编码")) return "录屏或编码已中断";
        if (message.contains("仪表") || message.contains("Wi-Fi") || message.startsWith("TCP "))
            return "仪表连接或协商未完成，或连接已中断";
        return "投屏未正常完成";
    }
}
