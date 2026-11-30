package dev.zx500rr.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.*;
import android.os.Looper;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.*;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

/** Exercises the in-app picker with independently controllable discovery, negotiation and group callbacks. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35, shadows=PeerPickerTest.Radio.class)
public class PeerPickerTest {
    private static final String OWNER="da:33:00:43:aa:7b", OTHER="56:23:98:76:aa:fe";
    private static final String SSID="DIRECT-go-ZXJC-TEST";
    private static WifiP2pInfo info;
    private static WifiP2pGroup group;
    private static WifiP2pDeviceList devices;
    private static int discoveries, negotiations;
    private static boolean busy, withholdInfo;
    private static WifiP2pManager.ConnectionInfoListener withheld;
    private static WifiP2pManager.ActionListener attempted;
    private static WifiP2pManager.WifiP2pListener pairEvents;
    private static Executor pairExecutor;
    private static int unregistered;
    private final List<String> status = new ArrayList<>();
    private Activity activity;
    private PeerPicker picker;

    @Implements(WifiP2pManager.class)
    public static class Radio {
        @Implementation protected WifiP2pManager.Channel initialize(Context context, Looper looper,
                WifiP2pManager.ChannelListener listener) {
            return Shadow.newInstanceOf(WifiP2pManager.Channel.class);
        }
        @Implementation protected void requestConnectionInfo(WifiP2pManager.Channel c,
                WifiP2pManager.ConnectionInfoListener callback) {
            if (withholdInfo) withheld=callback;
            else callback.onConnectionInfoAvailable(info);
        }
        @Implementation protected void requestGroupInfo(WifiP2pManager.Channel c,
                WifiP2pManager.GroupInfoListener callback) { callback.onGroupInfoAvailable(group); }
        @Implementation protected void discoverPeers(WifiP2pManager.Channel c, WifiP2pManager.ActionListener callback) {
            discoveries++;
            callback.onSuccess();
        }
        @Implementation protected void requestPeers(WifiP2pManager.Channel c, WifiP2pManager.PeerListListener callback) {
            callback.onPeersAvailable(devices);
        }
        @Implementation protected void connect(WifiP2pManager.Channel c, WifiP2pConfig config,
                WifiP2pManager.ActionListener callback) {
            negotiations++;
            assertEquals(OWNER,config.deviceAddress);
            assertEquals(2,config.groupOwnerIntent);
            assertEquals(WpsInfo.PBC,config.wps.setup);
            attempted=callback;
            if (!busy) callback.onSuccess();
        }
        @Implementation protected void removeGroup(WifiP2pManager.Channel c, WifiP2pManager.ActionListener callback) {
            fail("The picker must not disconnect an existing group");
        }
        @Implementation protected void registerWifiP2pListener(Executor executor,WifiP2pManager.WifiP2pListener listener) {
            assertNull("Previous observer still active",pairEvents);
            pairExecutor=executor;
            pairEvents=listener;
        }
        @Implementation protected void unregisterWifiP2pListener(WifiP2pManager.WifiP2pListener listener) {
            assertSame(pairEvents,listener);
            pairEvents=null;
            pairExecutor=null;
            unregistered++;
        }
    }

    @Before public void prepare() {
        activity=Robolectric.buildActivity(Activity.class).setup().get();
        activity.getSharedPreferences("chosen_instrument",0).edit().clear().commit();
        InstrumentPeer.clearConnection();
        info=new WifiP2pInfo();
        group=null;
        devices=new WifiP2pDeviceList();
        discoveries=negotiations=0;
        busy=withholdInfo=false;
        withheld=null;
        attempted=null;
        pairEvents=null; pairExecutor=null; unregistered=0;
        picker=new PeerPicker(activity,text->{
            status.add(text);
            ConnectionRecord.noteStatus(activity,text);
        });
    }

    private void advance(long millis) {
        Shadow.<ShadowLooper>extract(Looper.getMainLooper()).idleFor(millis,TimeUnit.MILLISECONDS);
    }
    private static WifiP2pDevice device(String address,int state) {
        WifiP2pDevice peer=new WifiP2pDevice();
        peer.deviceName="ZXJC-test"; peer.deviceAddress=address; peer.status=state;
        return peer;
    }
    private static void formGroup(String owner) throws Exception {
        group=new WifiP2pGroup();
        group.setOwner(device(owner,WifiP2pDevice.CONNECTED));
        ReflectionHelpers.setField(group,"mNetworkName",SSID);
        info.groupFormed=true;
        info.groupOwnerAddress=InetAddress.getByName("192.168.13.1");
        for (NetworkInterface iface:Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (InetAddress addr:Collections.list(iface.getInetAddresses())) {
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    group.setInterface(iface.getName());
                    return;
                }
            }
        }
        throw new AssumptionViolatedException("No non-loopback IPv4 interface");
    }
    private void chooseListed(int state) {
        devices.update(device(OWNER,state));
        picker.scan();
        advance(1000);
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("Expected the manual peer chooser",dialog);
        assertEquals(1,dialog.getListView().getCount());
        dialog.getListView().performItemClick(null,0,0);
        advance(150);
    }
    private void acceptGroupIfPrompted() {
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        if (dialog!=null && dialog.isShowing() && dialog.getListView()==null) {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            advance(50);
        }
    }
    private String owner() { return InstrumentPeer.saved(activity).address; }

    @Test public void formedUnselectedGroupIsConfirmedWithoutAnotherDiscoveryOrConnect() throws Exception {
        formGroup(OWNER);
        picker.scan();
        advance(2000);
        assertEquals(0,discoveries);
        assertEquals(0,negotiations);
        assertFalse("Unconfirmed peer must not be remembered",InstrumentPeer.saved(activity).available());
        acceptGroupIfPrompted();
        assertEquals(OWNER,owner());
    }

    @Test public void connectedListEntryWaitsForItsGroupWithoutRenegotiating() throws Exception {
        chooseListed(WifiP2pDevice.CONNECTED);
        assertEquals(0,negotiations);
        formGroup(OWNER);
        advance(3000);
        acceptGroupIfPrompted();
        assertEquals(OWNER,owner());
    }

    @Test public void busyCallbackAfterRequestedGroupFormsStillCompletes() throws Exception {
        busy=true;
        chooseListed(WifiP2pDevice.AVAILABLE);
        assertEquals(1,negotiations);
        formGroup(OWNER);
        attempted.onFailure(WifiP2pManager.BUSY);
        advance(4000);
        acceptGroupIfPrompted();
        assertEquals(OWNER,owner());
        assertEquals(1,negotiations);
    }

    @Test public void groupFormsWithoutConnectCallbackAndLateRefusalDoesNotUndoSuccess() throws Exception {
        busy=true;
        chooseListed(WifiP2pDevice.AVAILABLE);
        formGroup(OWNER);
        advance(3500);
        assertEquals(OWNER,owner());
        int messagesAtSuccess=status.size();
        attempted.onFailure(WifiP2pManager.BUSY);
        advance(35000);
        assertEquals(messagesAtSuccess,status.size());
        assertEquals(1,negotiations);
    }

    @Test public void provisionDiscoveryFailureIsRecordedAndDoesNotEndPairingOrLeakIntoNextAttempt() throws Exception {
        ConnectionRecord.begin(activity,ConnectionRecord.P2P);
        chooseListed(WifiP2pDevice.AVAILABLE);
        assertNotNull(pairEvents);
        WifiP2pManager.WifiP2pListener first=pairEvents;
        Executor firstExecutor=pairExecutor;
        Runnable provisionFailed=()->first.onGroupCreationFailed(
                WifiP2pManager.GROUP_CREATION_FAILURE_REASON_PROVISION_DISCOVERY_FAILED);
        firstExecutor.execute(provisionFailed);
        advance(100);
        String event="系统报告配对事件：配对准备失败";
        assertTrue(status.contains(event));
        assertTrue(ConnectionRecord.summary(activity).contains(event));
        assertFalse(InstrumentPeer.saved(activity).available());
        assertEquals(0,unregistered);

        formGroup(OWNER); advance(1000);
        assertEquals(OWNER,owner());
        assertTrue(ConnectionRecord.summary(activity).contains(event));
        assertTrue(ConnectionRecord.summary(activity).contains("已确认直连组主和本机 IPv4"));
        assertEquals(1,unregistered); assertNull(pairEvents);

        info=new WifiP2pInfo(); group=null;
        ConnectionRecord.begin(activity,ConnectionRecord.P2P);
        chooseListed(WifiP2pDevice.AVAILABLE);
        assertNotNull(pairEvents); assertNotSame(first,pairEvents);
        String before=ConnectionRecord.summary(activity);
        assertFalse(before.contains(event));
        int messages=status.size();
        firstExecutor.execute(provisionFailed); advance(100);
        assertEquals(messages,status.size());
        assertEquals(before,ConnectionRecord.summary(activity));
        advance(31000);
        assertEquals(2,unregistered); assertNull(pairEvents);
    }

    @Test public void replacedGroupWhileFirstConfirmationIsOpenIsNotAccepted() throws Exception {
        formGroup(OWNER);
        picker.scan();
        advance(800);
        AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(confirm);
        assertTrue(confirm.isShowing());
        formGroup(OTHER);
        confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        advance(3500);
        assertFalse(InstrumentPeer.saved(activity).available());
        assertEquals(0,negotiations);
    }

    private void groupRemovedDuringPairing() {
        ConnectionRecord.begin(activity,ConnectionRecord.P2P);
        chooseListed(WifiP2pDevice.AVAILABLE);
        advance(10000);
        WifiP2pManager.WifiP2pListener observer=pairEvents;
        pairExecutor.execute(()->observer.onGroupCreationFailed(
                WifiP2pManager.GROUP_CREATION_FAILURE_REASON_GROUP_REMOVED));
        advance(100);
        assertTrue(ConnectionRecord.summary(activity).contains("系统报告配对事件：直连组已移除"));
    }

    @Test public void groupRemovedDuringPairingCanBeFollowedByAConfirmedGroup() throws Exception {
        groupRemovedDuringPairing();
        formGroup(OWNER);
        advance(800);
        String record=ConnectionRecord.summary(activity);
        assertTrue(record.contains("直连组已移除"));
        assertTrue(record.contains("已确认直连组主和本机 IPv4"));
        assertEquals(OWNER,owner());
    }

    @Test public void groupRemovedWithoutAGroupEventuallyRecordsAddressTimeout() {
        groupRemovedDuringPairing();
        advance(21000);
        String record=ConnectionRecord.summary(activity);
        assertTrue(record.contains("直连组已移除"));
        assertTrue(record.contains("配对等待 30 秒，仍未取得仪表地址"));
        assertFalse(record.contains("尚未记录完成结果"));
    }

    @Test public void pendingGroupRemovalFromPreviousProcessIsIdentifiedAsInterrupted() {
        groupRemovedDuringPairing();
        assertFalse(ConnectionRecord.summary(activity).contains("上次运行"));
        // The new process reads the same preferences with fresh static fields.
        ReflectionHelpers.setStaticField(ConnectionRecord.class,"start",-1L);
        String record=ConnectionRecord.summary(activity);
        assertTrue(record.contains("直连组已移除"));
        assertTrue(record.contains("上次运行未记录最终结果"));
        assertFalse(record.contains("等待 30 秒"));
    }

    @Test public void closingTheOwningPageEndsItsRecordButLeavesAnotherPagesSelectionAlone() {
        groupRemovedDuringPairing();
        Activity other=Robolectric.buildActivity(Activity.class).setup().get();
        ConnectionRecord.closeSelection(other);
        assertTrue(ConnectionRecord.summary(activity).contains("等待后续步骤"));
        ConnectionRecord.closeSelection(activity);
        String ended=ConnectionRecord.summary(other);
        assertTrue(ended.contains("直连组已移除"));
        assertTrue(ended.contains("连接页面已关闭，最终连接结果未知"));
        assertFalse(ended.contains("等待后续步骤"));
        ConnectionRecord.begin(other,ConnectionRecord.P2P);
        ConnectionRecord.noteStatus(activity,"已取消选择");
        ConnectionRecord.closeSelection(activity);
        assertTrue(ConnectionRecord.summary(other).contains("等待后续步骤"));
    }

    @Test public void joinedWifiOutcomesRemainSeparateFromPairingAndStoreNoAddresses() {
        for (String status:new String[]{JoinedWifi.NO_LINK,JoinedWifi.NO_IPV4,JoinedWifi.NO_ROUTE}) {
            ConnectionRecord.begin(activity,ConnectionRecord.WIFI);
            ConnectionRecord.noteStatus(activity,status);
            String record=ConnectionRecord.summary(activity);
            assertTrue(record.contains(status));
            assertFalse(record.contains("等待后续步骤"));
        }
        ConnectionRecord.begin(activity,ConnectionRecord.WIFI);
        ConnectionRecord.noteStatus(activity,"已选抓包地址 · 192.168.13.1");
        String record=ConnectionRecord.summary(activity);
        assertTrue(record.contains("已确认抓包中的仪表地址，投屏握手待验证"));
        assertFalse(record.contains("192.168.13.1"));
        ConnectionRecord.begin(activity,ConnectionRecord.P2P);
        ConnectionRecord.noteStatus(activity,JoinedWifi.NO_ROUTE);
        assertFalse(ConnectionRecord.summary(activity).contains(JoinedWifi.NO_ROUTE));
    }

    @Test public void anotherOwnerDuringNegotiationIsNeverSaved() throws Exception {
        chooseListed(WifiP2pDevice.AVAILABLE);
        formGroup(OTHER);
        advance(4000);
        assertFalse(InstrumentPeer.saved(activity).available());
        assertEquals(1,negotiations);
    }

    @Test public void delayedCallbackAfterDeadlineCannotStartTheRequestedShare() throws Exception {
        withholdInfo=true;
        int[] delivered={0};
        picker.current(route->delivered[0]++);
        assertNotNull(withheld);
        int before=status.size();
        advance(60000);
        assertTrue("Missing connection-info callback must have a terminal status",status.size()>before);
        int after=status.size();
        formGroup(OWNER);
        InstrumentPeer.remember(activity,OWNER,SSID,null);
        withholdInfo=false;
        withheld.onConnectionInfoAvailable(info);
        advance(1000);
        assertEquals(0,delivered[0]);
        assertEquals("Late callback should not replace terminal status",after,status.size());
    }

    @Test public void pauseForSystemPairingThenResumeConfirmsOriginalTarget() throws Exception {
        chooseListed(WifiP2pDevice.AVAILABLE);
        picker.pause();
        formGroup(OWNER);
        advance(1200);
        picker.resume();
        advance(3000);
        acceptGroupIfPrompted();
        assertEquals(OWNER,owner());
        assertEquals(1,negotiations);
    }

    @Test public void resumeNeverStartsShareRequestedBeforePause() throws Exception {
        withholdInfo=true;
        int[] delivered={0};
        picker.current(route->delivered[0]++);
        assertNotNull(withheld);
        picker.pause();
        formGroup(OWNER);
        InstrumentPeer.remember(activity,OWNER,SSID,null);
        withholdInfo=false;
        picker.resume();
        withheld.onConnectionInfoAvailable(info);
        advance(4000);
        assertEquals(0,delivered[0]);
    }
}
