package dev.zx500rr.test;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.net.Network;
import android.net.wifi.p2p.*;
import android.os.Looper;
import java.net.*;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.*;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowLooper;
import static org.junit.Assert.*;

/** Android 15 Robolectric. The fake radio never initiates a real P2P operation. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE,sdk=35,shadows={RememberedPeerTest.Radio.class})
public final class RememberedPeerTest {
    static final String OWNER="da:33:00:43:aa:7b", OTHER="56:23:98:76:aa:fe", SSID="DIRECT-go-ZXJC-TEST";
    static WifiP2pInfo info;
    static WifiP2pGroup group;
    static WifiP2pDeviceList peers;
    static String requested;
    static int discover, connect, cancel;
    static boolean silent, holdConnect, holdDiscover;
    static WifiP2pManager.ActionListener connectReply, discoverReply;
    Application app;
    RememberedPeer resolver;
    String failure;
    PeerPicker.RouteInfo result;

    @Implements(WifiP2pManager.class)
    public static final class Radio {
        @Implementation protected WifiP2pManager.Channel initialize(Context c,Looper l,WifiP2pManager.ChannelListener listener) {
            return Shadow.newInstanceOf(WifiP2pManager.Channel.class);
        }
        @Implementation protected void requestConnectionInfo(WifiP2pManager.Channel c,WifiP2pManager.ConnectionInfoListener cb) {
            if (!silent) cb.onConnectionInfoAvailable(info);
        }
        @Implementation protected void requestGroupInfo(WifiP2pManager.Channel c,WifiP2pManager.GroupInfoListener cb) {cb.onGroupInfoAvailable(group);}
        @Implementation protected void requestPeers(WifiP2pManager.Channel c,WifiP2pManager.PeerListListener cb) {cb.onPeersAvailable(peers);}
        @Implementation protected void discoverPeers(WifiP2pManager.Channel c,WifiP2pManager.ActionListener cb) {
            discover++;
            discoverReply=cb;
            if (!holdDiscover) cb.onSuccess();
        }
        @Implementation protected void stopPeerDiscovery(WifiP2pManager.Channel c,WifiP2pManager.ActionListener cb) {}
        @Implementation protected void connect(WifiP2pManager.Channel c,WifiP2pConfig config,WifiP2pManager.ActionListener cb) {
            connect++;
            connectReply=cb;
            requested=config.deviceAddress;
            peers.get(requested).status=WifiP2pDevice.INVITED;
            if (!holdConnect) cb.onSuccess();
        }
        @Implementation protected void cancelConnect(WifiP2pManager.Channel c,WifiP2pManager.ActionListener cb) {cancel++;}
        @Implementation protected void removeGroup(WifiP2pManager.Channel c,WifiP2pManager.ActionListener cb) {throw new AssertionError("removed group");}
    }
    @Before public void prepare() {
        app=RuntimeEnvironment.getApplication();
        Shadow.<ShadowApplication>extract(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES);
        info=new WifiP2pInfo(); group=null; peers=new WifiP2pDeviceList();
        requested=null; discover=0; connect=0; cancel=0; silent=false;
        holdConnect=false; holdDiscover=false; connectReply=null; discoverReply=null;
        InstrumentPeer.clearConnection();
        // Key names as written by the released 0.4.0 APK.
        app.getSharedPreferences("chosen_instrument",0).edit().putString("owner",OWNER).putString("group",SSID).commit();
    }
    private void start() {
        resolver=new RememberedPeer(app);
        resolver.start(route->result=route,reason->failure=reason);
    }
    private WifiP2pDevice device(String addr,int status) {
        WifiP2pDevice d=new WifiP2pDevice(); d.deviceAddress=addr; d.status=status; return d;
    }
    private void setGroup(String addr,String name) throws Exception {
        group=new WifiP2pGroup();
        group.setOwner(device(addr,WifiP2pDevice.CONNECTED));
        // Robolectric 4.14.1's setNetworkName shadow writes the interface field.
        org.robolectric.util.ReflectionHelpers.setField(group,"mNetworkName",name);
        info.groupFormed=true; info.groupOwnerAddress=InetAddress.getByName("192.168.49.1");
        for (NetworkInterface net:Collections.list(NetworkInterface.getNetworkInterfaces()))
            for (InetAddress ip:Collections.list(net.getInetAddresses()))
                if(ip instanceof Inet4Address && !ip.isLoopbackAddress()) {group.setInterface(net.getName());return;}
        throw new AssumptionViolatedException("no non-loopback IPv4 interface");
    }
    private void advance(long ms) {Shadow.<ShadowLooper>extract(Looper.getMainLooper()).idleFor(ms,TimeUnit.MILLISECONDS);}
    @Test public void connected04PeerNeedsNoDiscovery() throws Exception {
        setGroup(OWNER,SSID); start();
        assertNotNull(result); assertEquals(info.groupOwnerAddress,result.host);
        assertNull(failure); assertNull(requested); assertEquals(0,discover); assertEquals(0,cancel);
    }
    @Test public void rejectsOtherOwnerEvenWithMatchingSsid() throws Exception {
        setGroup(OTHER,SSID); start();
        assertNotNull(failure); assertNull(result); assertNull(requested); assertEquals(0,cancel);
    }
    @Test public void changedGroupNeedsUserConfirmation() throws Exception {
        setGroup(OWNER,SSID+"-changed"); start();
        assertNotNull(failure); assertNull(result); assertNull(requested);
    }
    @Test public void reconnectsOnlyDiscoveredMatchingPeerThenRechecksGroup() throws Exception {
        peers.update(device(OTHER,WifiP2pDevice.AVAILABLE)); start();
        assertEquals(1,discover); assertNull(requested);
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        advance(700);
        assertEquals(OWNER,requested); assertNull(result);
        setGroup(OWNER,SSID);
        advance(700);
        assertNotNull(result); assertNull(failure); assertEquals(0,cancel);
    }
    @Test public void cancelPendingInvitationNeverReturnsRoute() throws Exception {
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE)); start();
        assertEquals(OWNER,requested); resolver.close(); assertEquals(1,cancel);
        setGroup(OWNER,SSID); advance(36000);
        assertNull(result); assertNull(failure);
    }
    @Test public void freshNegotiationMayRenameSameVerifiedOwner() throws Exception {
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE)); start();
        assertEquals(OWNER,requested); setGroup(OWNER,SSID+"-new");
        advance(700);
        assertNotNull(result); assertNull(failure);
        assertEquals(SSID+"-new",app.getSharedPreferences("chosen_instrument",0).getString("group",""));
    }
    @Test public void freshNegotiationRejectsUnexpectedOwner() throws Exception {
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE)); start();
        assertEquals(OWNER,requested); setGroup(OTHER,SSID+"-new");
        advance(700);
        assertNull(result); assertNotNull(failure);
        assertEquals(SSID,app.getSharedPreferences("chosen_instrument",0).getString("group",""));
    }
    @Test public void callbackTimeoutIsBounded() {
        silent=true; start(); advance(36000);
        assertNotNull(failure); assertNull(result); assertNull(requested);
    }
    @Test public void lostConnectCallbackStillRecognizesRememberedGroup() throws Exception {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start(); advance(1500);
        setGroup(OWNER,SSID); advance(700);
        assertNotNull(result);
        connectReply.onFailure(WifiP2pManager.BUSY);
        advance(36000);
        assertNull(failure); assertEquals(1,connect); assertEquals(0,cancel);
    }
    @Test public void connectBusyWhileRememberedGroupIsForming() throws Exception {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start();
        connectReply.onFailure(WifiP2pManager.BUSY);
        advance(4500);
        assertNull(failure);
        setGroup(OWNER,SSID); advance(700);
        assertNotNull(result); assertNull(failure); assertEquals(1,connect); assertEquals(0,cancel);
    }
    @Test public void rejectedNegotiationCannotAuthorizeRenamedGroup() throws Exception {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start();
        connectReply.onFailure(WifiP2pManager.BUSY);
        setGroup(OWNER,SSID+"-unconfirmed"); advance(700);
        assertNotNull(failure); assertNull(result); assertEquals(0,cancel);
        assertEquals(SSID,app.getSharedPreferences("chosen_instrument",0).getString("group",""));
    }
    @Test public void reorderedAcceptanceCanAuthorizeRenamedGroup() throws Exception {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start();
        setGroup(OWNER,SSID+"-new"); advance(700);
        assertNull(failure); assertNull(result);
        assertEquals(SSID,app.getSharedPreferences("chosen_instrument",0).getString("group",""));
        connectReply.onSuccess(); advance(700);
        assertNull(failure); assertNotNull(result);
        assertEquals(SSID+"-new",app.getSharedPreferences("chosen_instrument",0).getString("group",""));
    }
    @Test public void lostDiscoveryCallbackStillRecognizesRememberedGroup() throws Exception {
        holdDiscover=true;
        start();
        setGroup(OWNER,SSID); advance(700);
        assertNotNull(result);
        discoverReply.onFailure(WifiP2pManager.BUSY); advance(36000);
        assertNull(failure); assertEquals(1,discover); assertEquals(0,connect);
    }
    @Test public void discoveryBusyWhileRememberedGroupIsForming() throws Exception {
        holdDiscover=true;
        start(); discoverReply.onFailure(WifiP2pManager.BUSY);
        advance(4500);
        setGroup(OWNER,SSID); advance(700);
        assertNull(failure); assertNotNull(result); assertEquals(1,discover); assertEquals(0,connect);
    }
    @Test public void busyDiscoveryCanStillFindAndConnectSavedPeer() throws Exception {
        holdDiscover=true;
        start(); discoverReply.onFailure(WifiP2pManager.BUSY);
        advance(1400);
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE)); advance(700);
        assertEquals(OWNER,requested);
        setGroup(OWNER,SSID); advance(700);
        assertNotNull(result); assertNull(failure); assertEquals(1,discover); assertEquals(1,connect);
    }
    @Test public void refusedConnectReportsErrorWithoutCancellingAnotherInvitation() {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start(); connectReply.onFailure(WifiP2pManager.ERROR);
        advance(4000);
        assertNotNull(failure); assertNull(result); assertEquals(1,connect); assertEquals(0,cancel);
    }
    @Test public void busyWithoutGroupEventuallyReportsReason() {
        holdConnect=true;
        peers.update(device(OWNER,WifiP2pDevice.AVAILABLE));
        start(); connectReply.onFailure(WifiP2pManager.BUSY);
        advance(4500);
        assertNull(failure);
        advance(35000);
        assertNotNull(failure); assertTrue(failure.contains(Integer.toString(WifiP2pManager.BUSY)));
        assertNull(result); assertEquals(1,connect); assertEquals(0,cancel);
    }
    @Test public void noConnectionInfoAndNoGroupStartsSearch() {
        info=null;
        start();
        assertEquals(1,discover); assertNull(requested); assertNull(failure); resolver.close();
    }
    @Test public void redactedAddressCannotReconnectOrTrustAnotherNetwork() {
        Network active=new Network(114),other=new Network(116);
        InstrumentPeer.remember(app,"02:00:00:00:00:00",SSID,active);
        InstrumentPeer selected=InstrumentPeer.saved(app);
        assertFalse(selected.canReconnect()); assertTrue(selected.matches(null,SSID,active));
        assertFalse(selected.matches(null,SSID,other));
        InstrumentPeer.clearConnection(); assertFalse(RememberedPeer.hasSelection(app));
    }
}
