package dev.zx500rr.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.provider.Settings;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** The instrument can also be joined from Android's ordinary Wi-Fi settings. */
final class JoinedWifi {
    private static final String PREFS = "joined_instrument_wifi";
    private static final String MODE = "selected";
    private static final String RESELECT = "请在路书重新确认当前的仪表 Wi-Fi，之前确认的连接已失效";
    static final String NO_LINK = "未见已连接的 Wi-Fi 或活动的 P2P 接口";
    static final String NO_IPV4 = "无线接口尚未取得 IPv4 地址";
    static final String NO_ROUTE = "无线接口已有 IPv4，未找到可用的仪表路由";
    enum Profile {
        ZX2025(13, "2025 款原车抓包中的仪表地址 "),
        ZX2026(21, "2026 款实验仪表地址 ");

        final InetAddress expectedHost;
        final String fallbackLabel;
        Profile(int subnet, String fallbackLabel) {
            this.fallbackLabel = fallbackLabel;
            try { expectedHost = InetAddress.getByAddress(new byte[]{(byte)192, (byte)168, (byte)subnet, 1}); }
            catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
        }
    }
    private static volatile Candidate session;

    static final class Candidate {
        final Profile profile;
        final PeerPicker.RouteInfo endpoint;
        final String iface, ssid;
        final boolean captured;
        final int index;

        Candidate(Profile profile, PeerPicker.RouteInfo endpoint, String iface, String ssid, boolean captured, int index) {
            this.profile = profile;
            this.endpoint = endpoint;
            this.iface = iface;
            this.ssid = ssid;
            this.captured = captured;
            this.index = index;
        }

        boolean same(Candidate other) {
            return other != null && profile == other.profile && index == other.index && captured == other.captured
                    && Objects.equals(endpoint.network, other.endpoint.network)
                    && endpoint.host.equals(other.endpoint.host) && endpoint.local.equals(other.endpoint.local)
                    && iface.equals(other.iface) && Objects.equals(ssid, other.ssid);
        }

        String description() {
            String name = ssid != null ? ssid : p2pName(iface) ? "Wi-Fi Direct 接口" : "系统未提供 Wi-Fi 名称";
            return name + "\n" + iface + " · 本机 " + endpoint.local.getHostAddress()
                    + "\n" + (captured ? profile.fallbackLabel : "系统报告的 Wi-Fi 网关 ") + endpoint.host.getHostAddress();
        }
    }

    static final class Links {
        final Profile profile;
        Links() { this(Profile.ZX2025); }
        Links(Profile profile) { this.profile = profile; }
        final ArrayList<Candidate> candidates = new ArrayList<>();
        final HashSet<String> managed = new HashSet<>();
        boolean wireless, ipv4;

        String missing() { return !wireless ? NO_LINK : ipv4 ? NO_ROUTE : NO_IPV4; }

        void network(Network network, NetworkCapabilities caps, LinkProperties link) {
            if (link != null && link.getInterfaceName() != null) managed.add(link.getInterfaceName());
            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P))) return;
            wireless = true;
            if (network == null || link == null || link.getInterfaceName() == null) return;
            for (LinkAddress addr : link.getLinkAddresses()) {
                if (addr.getAddress() instanceof Inet4Address) ipv4 = true;
            }
            PeerPicker.RouteInfo route = gateway(network, link);
            // Experimental 2026 is explicit. Do not send to an unrelated Wi-Fi gateway.
            if (profile == Profile.ZX2026 && route != null && !profile.expectedHost.equals(route.host)) route = null;
            boolean captured = route == null;
            if (captured) {
                LinkAddress local = bestLocal(link.getLinkAddresses(), profile.expectedHost);
                if (local == null || !directRoute(link, local, profile.expectedHost)) return;
                route = new PeerPicker.RouteInfo(profile.expectedHost, local.getAddress(), network);
            }
            String ssid = null;
            if (Build.VERSION.SDK_INT >= 29 && caps.getTransportInfo() instanceof WifiInfo) {
                String raw = ((WifiInfo)caps.getTransportInfo()).getSSID();
                if (raw != null && !"<unknown ssid>".equalsIgnoreCase(raw) && !raw.isEmpty()) ssid = raw;
            }
            candidates.add(new Candidate(profile, route, link.getInterfaceName(), ssid, captured, 0));
        }

        void p2p(String name, int index, InetAddress local, int prefix) {
            if (managed.contains(name) || !p2pName(name) || index <= 0) return;
            wireless = true;
            if (local instanceof Inet4Address) ipv4 = true;
            if (sameLan(local, prefix, profile.expectedHost)) candidates.add(new Candidate(profile,
                    new PeerPicker.RouteInfo(profile.expectedHost, local, null), name, null, true, index));
        }
    }

    private static boolean p2pName(String name) {
        return name != null && name.matches("p2p(?:[0-9]+|-(?:wlan|p2p)[0-9]+-[0-9]+)");
    }

    static boolean selected(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(MODE, false);
    }

    static void clear(Context context) {
        if (!selected(context)) return;
        session = null;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(MODE).apply();
    }

    static boolean available(Context context) {
        return selected(context) && confirmed(context) != null;
    }

    static PeerPicker.RouteInfo resolve(Context context) throws IOException {
        Candidate confirmed = selected(context) ? confirmed(context) : null;
        if (confirmed == null) throw new IOException(RESELECT);
        return confirmed.endpoint;
    }

    static void choose(Activity activity, PeerPicker.Listener status, Runnable selected) {
        choose(activity, Profile.ZX2025, status, selected);
    }

    static void choose(Activity activity, Profile profile, PeerPicker.Listener status, Runnable selected) {
        Links links = inspect(activity, profile);
        ArrayList<Candidate> networks = links.candidates;
        if (networks.isEmpty()) {
            status.status(links.missing());
            new AlertDialog.Builder(activity).setTitle("暂未找到可用的仪表连接")
                    .setMessage(links.missing() + "。请确认仪表已开启投屏、手机已连上仪表网络，再回到路书重试。")
                    .setPositiveButton("打开 Wi-Fi 设置", (dialog, which) -> {
                        try { activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
                        catch (ActivityNotFoundException | SecurityException error) { status.status("请在系统设置中连接仪表 Wi-Fi"); }
                    }).setNegativeButton("取消", null).show();
            return;
        }
        status.status(ConnectionRecord.CHOOSE_WIFI);
        if (networks.size() == 1) {
            confirm(activity, networks.get(0), status, selected);
        } else {
            String[] options = new String[networks.size()];
            for (int i = 0; i < options.length; i++) options[i] = networks.get(i).description();
            new AlertDialog.Builder(activity).setTitle("选择仪表所在的 Wi-Fi").setItems(options,
                    (dialog, which) -> confirm(activity, networks.get(which), status, selected))
                    .setNegativeButton("取消", (dialog, which) -> status.status(ConnectionRecord.CANCELLED))
                    .setOnCancelListener(dialog -> status.status(ConnectionRecord.CANCELLED)).show();
        }
    }

    private static void confirm(Activity activity, Candidate candidate, PeerPicker.Listener status, Runnable selected) {
        new AlertDialog.Builder(activity).setTitle(candidate.profile == Profile.ZX2026
                ? "将此 Wi-Fi 用于 2026 款 500RR 投屏（实验）？" : "将此 Wi-Fi 用于 500RR 投屏？")
                .setMessage(candidate.description() + "\n\n请核对这是自己的仪表网络。开始投屏时，路书会在此连接上核验仪表。")
                .setPositiveButton("使用此 Wi-Fi", (dialog, which) -> {
                    Candidate fresh = current(activity, candidate);
                    if (fresh == null) { status.status(RESELECT); return; }
                    session = fresh;
                    activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(MODE, true).apply();
                    status.status((fresh.profile == Profile.ZX2026 ? "已选当前 Wi-Fi · 2026 款（实验） · "
                            : fresh.captured ? "已选抓包地址 · " : "已选当前 Wi-Fi · ") + fresh.endpoint.host.getHostAddress() + "，开始投屏时核验仪表");
                    selected.run();
                }).setNegativeButton("取消", (dialog, which) -> status.status(ConnectionRecord.CANCELLED))
                .setOnCancelListener(dialog -> status.status(ConnectionRecord.CANCELLED)).show();
    }

    private static synchronized Candidate confirmed(Context context) {
        session = current(context, session);
        return session;
    }

    private static Candidate current(Context context, Candidate previous) {
        if (previous == null) return null;
        for (Candidate now : inspect(context, previous.profile).candidates) if (previous.same(now)) return now;
        return null;
    }

    private static Links inspect(Context context, Profile profile) {
        Links links = new Links(profile);
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager != null) {
            for (Network network : manager.getAllNetworks()) {
                links.network(network, manager.getNetworkCapabilities(network), manager.getLinkProperties(network));
            }
        }
        // The original sender used p2p0 with no Android Network handle. Use only an UP P2P
        // interface with its own on-link IPv4 prefix. Never probe possible peer addresses.
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (links.managed.contains(iface.getName()) || !p2pName(iface.getName())) continue;
                try {
                    if (!iface.isUp() || iface.isLoopback() || iface.isPointToPoint()) continue;
                    links.wireless = true;
                    for (InterfaceAddress addr : iface.getInterfaceAddresses())
                        links.p2p(iface.getName(), iface.getIndex(), addr.getAddress(), addr.getNetworkPrefixLength());
                } catch (SocketException | SecurityException ignored) { /* Interface removed or hidden. */ }
            }
        } catch (SocketException | SecurityException ignored) { /* Network API candidates still apply. */ }
        return links;
    }

    private static PeerPicker.RouteInfo gateway(Network network, LinkProperties link) {
        PeerPicker.RouteInfo result = null;
        for (RouteInfo r : link.getRoutes()) {
            InetAddress gateway = r.getGateway();
            if (!(gateway instanceof Inet4Address) || !gateway.isSiteLocalAddress() || !r.isDefaultRoute()
                    || !(r.getDestination().getAddress() instanceof Inet4Address)
                    || !link.getInterfaceName().equals(r.getInterface()) || !unicast(r)) continue;
            LinkAddress best = bestLocal(link.getLinkAddresses(), gateway);
            if (best != null) {
                if (result != null && !result.host.equals(gateway)) return null;
                result = new PeerPicker.RouteInfo(gateway, best.getAddress(), network);
            }
        }
        return result;
    }

    private static LinkAddress bestLocal(List<LinkAddress> addresses, InetAddress target) {
        LinkAddress best = null;
        for (LinkAddress local : addresses) {
            if (sameLan(local.getAddress(), local.getPrefixLength(), target)
                    && (best == null || local.getPrefixLength() > best.getPrefixLength())) best = local;
        }
        return best;
    }

    private static boolean unicast(RouteInfo route) {
        return Build.VERSION.SDK_INT < 33 || route.getType() == RouteInfo.RTN_UNICAST;
    }

    private static boolean directRoute(LinkProperties link, LinkAddress local, InetAddress host) {
        // Android may publish the assigned on-link prefix without duplicating it in getRoutes().
        // An explicit equal or more specific route wins over that prefix.
        int best = local.getPrefixLength();
        boolean direct = true;
        for (RouteInfo r : link.getRoutes()) {
            int prefix = r.getDestination().getPrefixLength();
            if (!link.getInterfaceName().equals(r.getInterface()) || !r.matches(host) || prefix < best) continue;
            boolean onLink = unicast(r) && (r.getGateway() == null || r.getGateway().isAnyLocalAddress());
            direct = prefix == best ? direct && onLink : onLink;
            best = prefix;
        }
        return direct;
    }

    private static boolean sameLan(InetAddress local, int prefix, InetAddress gateway) {
        if (!(local instanceof Inet4Address) || !local.isSiteLocalAddress() || local.equals(gateway)
                || prefix <= 0 || prefix > 31) return false;
        int mask = -1 << (32 - prefix);
        int localIp = ipv4(local), gatewayIp = ipv4(gateway);
        if ((localIp & mask) != (gatewayIp & mask)) return false;
        int host = gatewayIp & ~mask;
        return prefix == 31 || (host != 0 && host != ~mask);
    }

    private static int ipv4(InetAddress address) {
        int value = 0;
        for (byte part : address.getAddress()) value = (value << 8) | (part & 255);
        return value;
    }
}
