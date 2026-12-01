package dev.zx500rr.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.widget.TextView;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowNetwork;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35, shadows=JoinedWifiTest.Networks.class)
public class JoinedWifiTest {
    private static Network network;
    private static LinkProperties link;
    private static NetworkCapabilities caps;
    private static boolean online;
    private Activity activity;
    private final List<String> status = new ArrayList<>();

    @Implements(ConnectivityManager.class)
    public static class Networks {
        @Implementation protected Network[] getAllNetworks() { return online ? new Network[]{network} : new Network[0]; }
        @Implementation protected LinkProperties getLinkProperties(Network n) { return link; }
        @Implementation protected NetworkCapabilities getNetworkCapabilities(Network n) { return caps; }
    }
    private static LinkProperties properties(String iface, String address) {
        LinkProperties properties = new LinkProperties();
        properties.setInterfaceName(iface);
        if (address != null) properties.addLinkAddress(new LinkAddress(address));
        return properties;
    }
    private static RouteInfo route(String destination, String gateway) throws Exception {
        return new RouteInfo(new IpPrefix(destination), gateway == null ? null : InetAddress.getByName(gateway), link.getInterfaceName());
    }
    @Before public void setup() {
        network = ShadowNetwork.newInstance(201);
        link = properties("wlan0", "192.168.13.21/24");
        caps = new NetworkCapabilities().addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        online = true;
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        JoinedWifi.clear(activity);
    }
    private AlertDialog open() {
        JoinedWifi.choose(activity, status::add, () -> {});
        return ShadowAlertDialog.getLatestAlertDialog();
    }
    private void confirm(AlertDialog dialog) {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
    }
    private void confirm() { confirm(open()); }
    private String message(AlertDialog dialog) {
        return ((TextView)dialog.findViewById(android.R.id.message)).getText().toString();
    }

    @Test public void ordinaryWifiWithoutDefaultUsesCaptureAfterConfirmation() throws Exception {
        link.addRoute(route("192.168.13.0/24", null));
        AlertDialog dialog = open();
        assertTrue(message(dialog), message(dialog).contains("原车抓包中的仪表地址 192.168.13.1"));
        assertFalse(JoinedWifi.selected(activity));
        confirm(dialog);
        assertTrue(status.toString(), status.get(status.size()-1).startsWith("已选抓包地址"));
        PeerPicker.RouteInfo endpoint = JoinedWifi.resolve(activity);
        assertEquals(network, endpoint.network);
        assertEquals("192.168.13.1", endpoint.host.getHostAddress());
        assertEquals("192.168.13.21", endpoint.local.getHostAddress());
    }
    @Test public void managedP2pBindsAndroidNetworkEvenWhenNoDefaultExists() throws Exception {
        link.setInterfaceName("p2p0");
        caps.addCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P);
        confirm();
        assertEquals(network, JoinedWifi.resolve(activity).network);
        JoinedWifi.Links links = new JoinedWifi.Links();
        links.network(network, caps, link);
        links.p2p("p2p0", 7, InetAddress.getByName("192.168.13.21"), 24);
        assertEquals(1, links.candidates.size());
        assertEquals(network, links.candidates.get(0).endpoint.network);
    }
    @Test public void realDefaultGatewayStaysSelectableAlongsideCaptureOnRawP2p() throws Exception {
        link = properties("wlan0", "10.30.40.5/24");
        link.addRoute(route("0.0.0.0/0", "10.30.40.1"));
        JoinedWifi.Links links = new JoinedWifi.Links();
        links.network(network, caps, link);
        links.p2p("p2p0", 7, InetAddress.getByName("192.168.13.21"), 24);
        assertEquals(2, links.candidates.size());
        JoinedWifi.Candidate first = links.candidates.get(0), second = links.candidates.get(1);
        assertTrue(first.description().contains("系统报告的 Wi-Fi 网关 10.30.40.1"));
        assertTrue(second.description().contains("原车抓包中的仪表地址 192.168.13.1"));
        assertNull(second.endpoint.network);
        assertEquals("192.168.13.21", second.endpoint.local.getHostAddress());
        assertFalse(first.same(second));
    }
    @Test public void unrelatedSubnetNoV4AndNoWirelessHaveDifferentResults() {
        link = properties("wlan0", "192.168.23.21/24");
        open();
        assertEquals(JoinedWifi.NO_ROUTE, status.get(status.size()-1));
        link = properties("wlan0", "fe80::21/64");
        open();
        assertEquals(JoinedWifi.NO_IPV4, status.get(status.size()-1));
        online = false;
        open();
        assertEquals(JoinedWifi.NO_LINK, status.get(status.size()-1));
    }
    @Test public void networkLossAndReplacementRequireNewConfirmation() throws Exception {
        confirm();
        assertTrue(JoinedWifi.available(activity));
        online = false;
        assertFalse(JoinedWifi.available(activity));
        online = true;
        assertFalse(JoinedWifi.available(activity));
        confirm();
        network = ShadowNetwork.newInstance(202);
        try { JoinedWifi.resolve(activity); fail("replacement network must be confirmed"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("重新确认")); }
    }
    @Test public void captureCandidatesWorkOnlyForMatchingP2pClientAndInterfaceInstance() throws Exception {
        JoinedWifi.Links links = new JoinedWifi.Links();
        InetAddress local = InetAddress.getByName("192.168.13.21");
        for (String name : new String[]{"wlan0","tun0","rmnet0","ap0","p2p-eth0-1"}) links.p2p(name, 7, local, 24);
        links.p2p("p2p0", 7, InetAddress.getByName("192.168.13.1"), 24);
        links.p2p("p2p0", 7, InetAddress.getByName("192.168.22.21"), 24);
        assertTrue(links.candidates.isEmpty());
        links.p2p("p2p-wlan0-0", 7, local, 24);
        links.p2p("p2p-wlan0-0", 8, local, 24);
        assertEquals(2, links.candidates.size());
        assertFalse(links.candidates.get(0).same(links.candidates.get(1)));
    }
    @Test public void vpnAndCellularNeverProvideARawOrManagedCandidate() throws Exception {
        for (int transport : new int[]{NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR}) {
            link.setInterfaceName("p2p0");
            JoinedWifi.Links links = new JoinedWifi.Links();
            caps.addTransportType(transport);
            links.network(network, caps, link);
            links.p2p("p2p0", 7, InetAddress.getByName("192.168.13.21"), 24);
            assertTrue(links.candidates.isEmpty());
            caps.removeTransportType(transport);
        }
    }
    @Test public void explicitHostRouteViaAnotherGatewayBlocksCapturedFallback() throws Exception {
        link.addRoute(route("192.168.13.0/24", null));
        link.addRoute(route("192.168.13.1/32", "192.168.13.2"));
        open();
        assertEquals(JoinedWifi.NO_ROUTE, status.get(status.size()-1));
    }

    @Test public void explicitlySelected2026CanUseItsOwnNoGatewayRoute() throws Exception {
        link = properties("wlan0", "192.168.21.55/24");
        JoinedWifi.Links normal = new JoinedWifi.Links();
        normal.network(network, caps, link);
        assertTrue(normal.candidates.isEmpty());
        JoinedWifi.choose(activity, JoinedWifi.Profile.ZX2026, status::add, () -> {});
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(message(dialog).contains("2026 款实验仪表地址 192.168.21.1"));
        assertFalse(JoinedWifi.selected(activity));
        confirm(dialog);
        assertEquals("192.168.21.1", JoinedWifi.resolve(activity).host.getHostAddress());
        link = properties("wlan0", "192.168.13.21/24");
        assertFalse(JoinedWifi.available(activity));
    }

    @Test public void experimentalProfileDoesNotUseAnUnrelatedGateway() throws Exception {
        link = properties("wlan0", "10.23.45.17/24");
        link.addRoute(route("0.0.0.0/0", "10.23.45.1"));
        JoinedWifi.Links normal = new JoinedWifi.Links();
        normal.network(network, caps, link);
        assertEquals(1, normal.candidates.size());
        JoinedWifi.Links experimental = new JoinedWifi.Links(JoinedWifi.Profile.ZX2026);
        experimental.network(network, caps, link);
        assertTrue(experimental.candidates.isEmpty());
        experimental.p2p("p2p0", 7, InetAddress.getByName("192.168.21.70"), 24);
        assertEquals(1, experimental.candidates.size());
        assertEquals("192.168.21.1", experimental.candidates.get(0).endpoint.host.getHostAddress());
    }
}
