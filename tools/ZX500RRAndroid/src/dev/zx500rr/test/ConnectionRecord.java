package dev.zx500rr.test;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.format.DateUtils;
import java.lang.ref.WeakReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local progress from the last user-initiated choice. Never stores raw Wi-Fi/status strings. */
final class ConnectionRecord {
    static final String WIFI = "已连接的仪表 Wi-Fi", P2P = "Wi-Fi Direct 配对";
    static final String CHOOSE_WIFI = "等待确认当前 Wi-Fi", NO_WIFI = "当前 Wi-Fi 没有可用的局域网网关";
    static final String CANCELLED = "已取消选择", PERMISSION = "查找仪表所需权限未允许";
    private static final String FILE = "last_connection";
    private static final String WIRE_FILE = "last_instrument_handshake";
    private static final Pattern CODE = Pattern.compile("系统错误 (-?[0-9]{1,4})(?![0-9.])");
    private static final Pattern CONNECT = Pattern.compile("连接 (?:[0-9]{1,3}\\.){3}[0-9]{1,3} · TCP (11113|11111)");
    private static final String[] WIRE_STEPS = {"开始仪表会话", "连接控制端口 TCP 11113", "连接视频端口 TCP 11111",
            "双 TCP 通道已连接，等待仪表 OK", "已收到符合 500RR 参数的仪表 OK", "首帧已发送"};
    private static long start = -1;
    private static WeakReference<Context> selectionOwner = new WeakReference<>(null);
    private static long wireStart = -1;
    private static int wireStep;
    private static boolean wifi;
    private static String last = "";

    static synchronized void begin(Context context, String path) {
        if (!P2P.equals(path) && !WIFI.equals(path)) return;
        start = SystemClock.elapsedRealtime();
        selectionOwner = new WeakReference<>(context);
        wifi = WIFI.equals(path);
        last = "";
        String initial = wifi ? "读取当前 Wi-Fi 和本地网关" : "开始查找直连仪表";
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear()
                .putString("path", path).putLong("time", System.currentTimeMillis())
                .putString("steps", "+0 秒  " + initial).commit();
    }

    static void note(Context context, String phase) {
        noteStatus(context, phase);
    }

    private static final String[][] WAITING = {
            {CHOOSE_WIFI, CHOOSE_WIFI},
            {"正在核对已有", "检查已有直连组"},
            {"正在查找", "开始发现附近仪表"},
            {"已发现", "已列出附近设备，等待选择"},
            {"正在核对 ", "已选择设备，检查系统配对状态"},
            {"已请求连接 ", "已向系统提交配对请求"},
            {"系统显示仪表已连接", "系统报告设备已连接，等待读取地址"},
            {"系统已发出配对邀请", "系统已发出邀请，等待仪表确认"},
            {"系统已受理配对", "系统已受理配对，等待成组及地址"},
            {"已返回路书", "从系统配对界面返回，重新读取直连组"},
            {"系统返回“", "配对请求收到系统反馈，复查直连组"}
    };
    private static final String[][] WIFI_FINISHED = {
            {NO_WIFI, NO_WIFI}, {JoinedWifi.NO_LINK, JoinedWifi.NO_LINK},
            {JoinedWifi.NO_IPV4, JoinedWifi.NO_IPV4}, {JoinedWifi.NO_ROUTE, JoinedWifi.NO_ROUTE},
            {"已选当前 Wi-Fi", "已确认仪表 Wi-Fi 网关，投屏握手待验证"},
            {"已选抓包地址", "已确认抓包中的仪表地址，投屏握手待验证"},
            {"请在路书重新确认", "确认期间连接已变化，需重新选择"}
    };
    private static final String[][] FINISHED = {
            {CANCELLED, CANCELLED}, {PERMISSION, PERMISSION},
            {"已连接仪表 Wi-Fi Direct", "已确认直连组主和本机 IPv4，投屏握手待验证"},
            {"等待配对 30 秒", "配对等待 30 秒，仍未取得仪表地址"},
            {"配对后仍未取得", "返回后等待超时，未取得仪表直连信息"},
            {"查找仪表超时", "发现超时，未取得直连信息"},
            {"查找仪表失败", "设备发现失败"},
            {"仪表配对请求失败", "配对请求失败，复查后未取得仪表地址"},
            {"仪表直连已成组", "直连组已建立，获取本机 IPv4 超时"},
            {"系统报告已有 Wi-Fi Direct 组", "已成组，获取组主地址或接口超时"},
            {"当前直连组主与所选", "直连组主与所选仪表不同"},
            {"手机是 Wi-Fi Direct 组主", "手机成为组主，等待仪表作为组主"},
            {"确认期间", "确认期间连接已变化，需重新选择"},
            {"系统未允许", PERMISSION}, {"请在系统设置允许所需权限", PERMISSION},
            {"系统未提供可用于配对", "系统未提供可用于配对的设备地址"},
            {"这台手机未提供 Wi-Fi Direct", "手机未提供 Wi-Fi Direct"},
            {"Wi-Fi Direct 已断开", "Wi-Fi Direct 已断开"},
            {"无法初始化 Wi-Fi Direct", "Wi-Fi Direct 初始化失败"},
            {"读取仪表无线连接失败", "读取本机无线连接失败"},
            {"无法读取仪表直连", "读取本机无线连接失败"},
            {"尚无可用的仪表直连", "未取得可用的仪表直连"}
    };

    private static String label(String[][] rules, String status) {
        for (String[] rule : rules) if (status.startsWith(rule[0])) return rule[1];
        return null;
    }

    private static String pairingEvent(String status) {
        switch (status) {
            case "系统报告配对事件：配对准备失败":
            case "系统报告配对事件：已超时":
            case "系统报告配对事件：用户已拒绝":
            case "系统报告配对事件：配对已取消":
            case "系统报告配对事件：直连组已移除":
            case "系统报告配对事件：邀请失败":
            case "系统报告配对事件：原因未知": return status;
            default: return null;
        }
    }

    static synchronized void noteStatus(Context context, String status) {
        if (start < 0 || selectionOwner.get() != context || status == null) return;
        String wifiResult = label(WIFI_FINISHED, status);
        boolean wifiStatus = status.equals(CHOOSE_WIFI) || wifiResult != null;
        if (!CANCELLED.equals(status) && wifi != wifiStatus) return;
        String label = label(WAITING, status);
        if (label == null) label = pairingEvent(status);
        boolean done = label == null;
        if (done) label = wifiResult != null ? wifiResult : label(FINISHED, status);
        if (label == null) return;
        if (status.startsWith("系统返回“") || status.startsWith("仪表配对请求失败") || status.startsWith("查找仪表失败"))
            label += errorCode(status);
        if (!done && label.equals(last)) return;
        last = label;
        SharedPreferences prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        prefs.edit().putString("steps", appendStep(prefs, start, label)).putBoolean("done", done).commit();
        if (done) {
            start = -1;
            selectionOwner.clear();
        }
    }

    static synchronized void closeSelection(Context context) {
        if (start < 0 || selectionOwner.get() != context) return;
        SharedPreferences prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        prefs.edit().putString("steps", appendStep(prefs, start, "连接页面已关闭，最终连接结果未知"))
                .putBoolean("done", true).commit();
        start = -1;
        selectionOwner.clear();
    }

    private static String appendStep(SharedPreferences prefs, long since, String label) {
        String[] entries = prefs.getString("steps", "").split("\n");
        StringBuilder steps = new StringBuilder();
        for (int i = Math.max(0, entries.length - 9); i < entries.length; i++) {
            if (!entries[i].isEmpty()) steps.append(entries[i]).append('\n');
        }
        return steps.append('+').append((SystemClock.elapsedRealtime() - since) / 1000)
                .append(" 秒  ").append(label).toString();
    }

    private static String errorCode(String status) {
        if (status.contains("系统正忙")) return "（系统忙，2）";
        if (status.contains("系统不支持 Wi-Fi Direct")) return "（系统不支持，1）";
        if (status.contains("系统未完成请求")) return "（系统错误，0）";
        Matcher m = CODE.matcher(status);
        return m.find() ? "（系统代码 " + m.group(1) + "）" : "";
    }

    static synchronized void wireStart(Context context) {
        wireStart = SystemClock.elapsedRealtime();
        wireStep = 0;
        context.getSharedPreferences(WIRE_FILE, Context.MODE_PRIVATE).edit().clear()
                .putLong("time", System.currentTimeMillis()).putString("steps", "+0 秒  " + WIRE_STEPS[0]).commit();
    }

    static synchronized void wireStatus(Context context, String status) {
        if (wireStart < 0 || status == null) return;
        int step;
        if (status.equals("首帧已发送")) step = 5;
        else if (status.startsWith("仪表 OK · ")) step = 4;
        else if (status.equals("已连接双 TCP 通道，等待仪表 OK")) step = 3;
        else {
            Matcher port = CONNECT.matcher(status);
            if (!port.matches()) return;
            step = "11113".equals(port.group(1)) ? 1 : 2;
        }
        if (step <= wireStep) return;
        wireStep = step;
        SharedPreferences prefs = context.getSharedPreferences(WIRE_FILE, Context.MODE_PRIVATE);
        prefs.edit().putString("steps", appendStep(prefs, wireStart, WIRE_STEPS[step])).commit();
    }

    private static final String[][] WIRE_END = {
            {"TCP 11113 连接失败", "控制端口 TCP 11113 连接失败"},
            {"TCP 11111 连接失败", "视频端口 TCP 11111 连接失败"},
            {"仪表未返回 OK", "等待仪表 OK 超时"},
            {"仪表 OK 参数不适用", "仪表 OK 参数与 500RR 不匹配"},
            {"仪表协商参数改变", "仪表协商参数发生变化"},
            {"仪表已关闭连接", "仪表关闭了连接"}, {"EOFException", "仪表响应尚未读完，连接已关闭"},
            {"无法识别仪表视频响应", "视频通道响应无法识别"},
            {"仪表反馈长度异常", "视频通道反馈长度异常"},
            {"EY 帧头异常", "控制通道响应无法识别"}, {"EY 长度异常", "控制通道响应长度异常"},
            {"写入仪表超时", "写入仪表超时"}, {"仪表版本心跳中断", "仪表版本心跳中断"},
            {"仪表要求结束投屏", "仪表要求结束投屏"}, {"仪表会话已结束", "仪表会话正常结束"},
            {"已停止", "投屏已停止"}, {"已从快捷开关停止", "投屏已停止"}, {"已通过悬浮按钮停止", "投屏已停止"},
            {"已关闭应用", "投屏已停止"}, {"已切换系统用户", "系统用户已切换"}, {"系统已息屏", "系统已息屏"}
    };

    static synchronized void wireFailure(Context context, String reason) {
        if (wireStart < 0) return;
        String message = reason == null ? "" : reason;
        // Readers prefix failures with their channel name.
        for (String prefix : new String[] {"H264：", "EY：", "watchdog：", "窗口上报："}) {
            if (message.startsWith(prefix)) { message = message.substring(prefix.length()); break; }
        }
        String label = label(WIRE_END, message);
        if (label == null) label = "会话已结束，原因未分类";
        SharedPreferences prefs = context.getSharedPreferences(WIRE_FILE, Context.MODE_PRIVATE);
        prefs.edit().putString("steps", appendStep(prefs, wireStart, label)).putBoolean("done", true).commit();
        wireStart = -1;
    }

    private static String section(Context context, SharedPreferences prefs, String title, boolean inProgress) {
        int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME;
        String time = DateUtils.formatDateTime(context, prefs.getLong("time", 0), flags);
        String state = "";
        if (!prefs.getBoolean("done", false)) {
            state = inProgress ? "\n尚未记录完成结果，等待后续步骤" : "\n上次运行未记录最终结果";
        }
        return title + " · " + time + "\n" + prefs.getString("steps", "") + state;
    }

    static synchronized String summary(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        String path = prefs.getString("path", null);
        String pairing = path == null ? null : section(context, prefs, "最近一次连接选择 · " + path, start >= 0);
        SharedPreferences wire = context.getSharedPreferences(WIRE_FILE, Context.MODE_PRIVATE);
        if (!wire.contains("time")) return pairing;
        String handshake = section(context, wire, "最近一次仪表握手", wireStart >= 0);
        return pairing == null ? handshake : pairing + "\n\n" + handshake;
    }
}
