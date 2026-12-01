package dev.zx500rr.test;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNetwork;
import static android.net.NetworkCapabilities.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE, shadows=DepartureNetTest.Networks.class)
public class DepartureNetTest {
    private static Network active;
    private static final Map<Network, NetworkCapabilities> visible = new LinkedHashMap<>();

    @Implements(ConnectivityManager.class)
    public static class Networks {
        @Implementation protected Network getActiveNetwork() { return active; }
        @Implementation protected Network[] getAllNetworks() { return visible.keySet().toArray(new Network[0]); }
        @Implementation protected NetworkCapabilities getNetworkCapabilities(Network network) { return visible.get(network); }
    }

    @Before public void reset() {
        active = null;
        visible.clear();
    }

    private Network add(int id, boolean validated, int... transports) {
        Network network = ShadowNetwork.newInstance(id);
        NetworkCapabilities caps = new NetworkCapabilities();
        for (int transport : transports) caps.addTransportType(transport);
        if (validated) caps.addCapability(NET_CAPABILITY_VALIDATED);
        visible.put(network, caps);
        return network;
    }

    private String status() {
        return DepartureCheck.internetStatus(RuntimeEnvironment.getApplication());
    }

    @Test public void noDefault() {
        assertTrue(status().contains("没有可用的默认网络"));
    }

    @Test public void preferredMobile() {
        active = add(101, true, TRANSPORT_CELLULAR);
        assertEquals("路书当前默认使用移动数据，系统已验证可上网", status());
    }

    @Test public void localWifiWithValidatedMobile() {
        active = add(102, false, TRANSPORT_WIFI);
        add(103, true, TRANSPORT_CELLULAR);
        assertTrue(status().contains("Wi-Fi，系统尚未验证可上网。另有一条已验证的移动数据连接"));
    }

    @Test public void wifiOnly() {
        active = add(101, false, TRANSPORT_WIFI);
        assertTrue(status().contains("请检查移动数据"));
        assertFalse(status().contains("另有"));
    }

    @Test public void vpnIsTheDefault() {
        active = add(101, true, TRANSPORT_VPN, TRANSPORT_CELLULAR);
        assertTrue(status().contains("默认使用VPN"));
    }

    @Test public void vpnDoesNotImplySeparateMobileInternet() {
        active = add(101, false, TRANSPORT_WIFI);
        add(102, true, TRANSPORT_VPN, TRANSPORT_CELLULAR);
        assertFalse(status().contains("另有"));
    }
}
