package dev.zx500rr.test;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** An on-demand check of local settings. Discovery starts only when the rider chooses it. */
final class DepartureCheck {
    static String summary(Context context) {
        String pair;
        if (JoinedWifi.selected(context)) {
            pair = JoinedWifi.available(context) ? "已选仪表 Wi-Fi，投屏时核验仪表" : "请重新确认已连的仪表 Wi-Fi";
        } else {
            pair = RememberedPeer.hasSelection(context) ? "已选择仪表" : "首次使用需在车旁选择仪表";
        }
        return RideService.shareNoticeVisible(context) ? pair : pair + " · 运行通知待开启";
    }

    static void show(MainActivity activity, Runnable scan, Runnable chooseWifi, Runnable setupOverlay,
                     Runnable openNotifications, Runnable setupRoot, Runnable addTile) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(activity.dp(8), 0, activity.dp(8), 0);
        scroll.addView(rows);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("出发检查")
                .setView(scroll).setPositiveButton("完成", null).create();
        boolean idle = !RideService.active;
        boolean direct = activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
                && activity.getSystemService(Context.WIFI_P2P_SERVICE) != null;
        WifiManager wifi = activity.getApplicationContext().getSystemService(WifiManager.class);
        boolean wifiOn = wifi != null && wifi.isWifiEnabled();
        String wifiStatus = !wifiOn ? "Wi-Fi 已关闭" : JoinedWifi.selected(activity)
                ? (JoinedWifi.available(activity) ? "当前 Wi-Fi 已确认，开始投屏时核验仪表" : "请重新确认当前仪表 Wi-Fi")
                : "已在系统 Wi-Fi 设置连上仪表时，直接使用当前网络";
        row(rows, dialog, "仪表 Wi-Fi", wifiStatus, !idle ? null : wifiOn ? "使用已连的仪表 Wi-Fi" : "打开 Wi-Fi 设置",
                wifiOn ? chooseWifi : () -> settings(activity, Settings.ACTION_WIFI_SETTINGS));
        row(rows, dialog, "手机上网", internetStatus(activity), "打开网络设置",
                () -> settings(activity, Settings.ACTION_WIRELESS_SETTINGS));

        boolean modern = Build.VERSION.SDK_INT >= 33;
        String permission = modern ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        boolean allowed = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        boolean locationOff = !modern && !locationOn(activity);
        String access = modern ? "附近设备权限" : "定位权限";
        InstrumentPeer selected = InstrumentPeer.saved(activity);
        String picked = selected.canReconnect() ? "已记住自己的仪表" : selected.available() ? "已选择本次连接的仪表" : "尚未选择仪表";
        String action = null;
        Runnable pairAction = scan;
        if (direct && wifiOn && idle) {
            if (!allowed) action = "授权并查找";
            else if (locationOff) {
                action = "打开定位设置";
                pairAction = () -> settings(activity, Settings.ACTION_LOCATION_SOURCE_SETTINGS);
            } else action = selected.available() ? "重新选择" : "查找仪表";
        }
        String directStatus = !direct ? "手机未提供 Wi-Fi Direct" : picked + " · " + access
                + (allowed ? "已允许" : "待允许") + (locationOff ? " · 系统定位已关闭" : "");
        row(rows, dialog, "Wi-Fi Direct 配对", directStatus, action, pairAction);

        boolean notices = RideService.shareNoticeVisible(activity);
        row(rows, dialog, "运行通知", notices ? "已允许，可从通知停止投屏" : "当前无法显示投屏通知",
                !notices && idle ? "设置通知" : null, openNotifications);
        boolean root = MainActivity.directShareEnabled(activity);
        row(rows, dialog, "快捷整屏共享", root ? "root 模式已开启，授权在实际共享时验证" : "root 模式已关闭",
                !root && idle ? "设置共享模式" : null, setupRoot);

        boolean wantsOverlay = activity.getPreferences(Context.MODE_PRIVATE).getBoolean(ShareStopControl.PREFERENCE, false);
        boolean overlayReady = wantsOverlay && Settings.canDrawOverlays(activity);
        String overlay = overlayReady ? "已开启，可点悬浮按钮停止投屏" : "可选 · 悬浮停止按钮未开启";
        if (root && !overlayReady && "PGEM10".equalsIgnoreCase(Build.MODEL))
            overlay += "。本机实测开启后可在高德前台持续编码";
        row(rows, dialog, "悬浮停止按钮", overlay, root && !overlayReady && idle ? "设置悬浮按钮" : null, setupOverlay);
        row(rows, dialog, "下拉快捷开关", "高德开始导航后，下拉点「500RR 投屏」",
                root && idle ? (Build.VERSION.SDK_INT >= 33 ? "添加开关" : "查看添加方法") : null, addTile);
        dialog.show();
    }

    static String internetStatus(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return "系统未提供网络状态";
        Network active = manager.getActiveNetwork();
        NetworkCapabilities current = active == null ? null : manager.getNetworkCapabilities(active);
        String status = "路书当前没有可用的默认网络";
        if (current != null) {
            String transport;
            if (current.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport = "VPN";
            else if (current.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transport = "Wi-Fi";
            else if (current.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transport = "移动数据";
            else transport = "其他网络";
            status = "路书当前默认使用" + transport;
            if (current.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return status + "，系统已验证可上网";
            status += "，系统尚未验证可上网";
        }
        for (Network network : manager.getAllNetworks()) {
            if (network.equals(active)) continue;
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                return status + "。另有一条已验证的移动数据连接";
            }
        }
        return status + "。请检查移动数据及高德的联网权限";
    }

    private static boolean locationOn(Context context) {
        if (Build.VERSION.SDK_INT >= 28) {
            LocationManager locations = context.getSystemService(LocationManager.class);
            return locations != null && locations.isLocationEnabled();
        }
        return Settings.Secure.getInt(context.getContentResolver(), Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF;
    }

    private static void settings(Context context, String action) {
        try {
            context.startActivity(new Intent(action));
        } catch (ActivityNotFoundException | SecurityException ignored) {
            Toast.makeText(context, "请在系统设置中开启此项", Toast.LENGTH_SHORT).show();
        }
    }

    private static void row(LinearLayout rows, AlertDialog dialog, String title, String value,
                            String action, Runnable open) {
        MainActivity activity = (MainActivity) rows.getContext();
        LinearLayout item = new LinearLayout(activity);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setPadding(activity.dp(12), activity.dp(9), activity.dp(12), activity.dp(9));
        rows.addView(item);
        TextView heading = new TextView(activity);
        heading.setText(title);
        heading.setTextColor(0xff122a26);
        heading.setTextSize(16);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        item.addView(heading);
        TextView detail = new TextView(activity);
        detail.setText(value);
        detail.setTextColor(0xff445e57);
        detail.setTextSize(14);
        item.addView(detail);
        if (action == null) return;
        TextView link = new TextView(activity);
        link.setText(action);
        link.setTextSize(14);
        link.setTextColor(0xff006b59);
        item.addView(link);
        TypedValue background = new TypedValue();
        if (activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true))
            item.setBackgroundResource(background.resourceId);
        item.setFocusable(true);
        item.setContentDescription(title + "，" + value + "，" + action);
        heading.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        detail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        link.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        item.setOnClickListener(v -> { dialog.dismiss(); open.run(); });
    }
}
