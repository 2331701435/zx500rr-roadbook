package dev.zx500rr.test;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.SocketException;

/** One main-thread lookup for an explicit tile tap. It never removes a Wi-Fi Direct group. */
final class RememberedPeer implements AutoCloseable {
    private final Context context;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final WifiP2pManager manager;
    private final InstrumentPeer peer;
    private WifiP2pManager.Channel channel;
    private PeerPicker.Ready success;
    private PeerPicker.Listener failure;
    private String actionFailure;
    private boolean closed, discovery, connectIssued, connectAccepted, groupSeen;

    RememberedPeer(Context context) {
        this.context=context.getApplicationContext();
        manager=(WifiP2pManager)context.getSystemService(Context.WIFI_P2P_SERVICE);
        peer=InstrumentPeer.saved(context);
    }
    static boolean hasSelection(Context context) {
        return JoinedWifi.selected(context) ? JoinedWifi.available(context) : InstrumentPeer.saved(context).available();
    }

    void start(PeerPicker.Ready success, PeerPicker.Listener failure) {
        if (this.success!=null || closed) throw new IllegalStateException("此仪表连接请求已经结束或开始");
        this.success=success;
        this.failure=failure;
        if (JoinedWifi.selected(context)) {
            try {
                PeerPicker.RouteInfo route=JoinedWifi.resolve(context);
                close();
                success.run(route);
            } catch (IOException e) { fail(e.getMessage()); }
            return;
        }
        if (!peer.available()) { fail("请先在「500RR 路书」选择并连接自己的仪表一次"); return; }
        if (manager==null) { fail("这台手机未提供 Wi-Fi Direct"); return; }
        String permission=Build.VERSION.SDK_INT>=33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        if (context.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED) {
            fail("请先打开「500RR 路书」，允许查找附近的仪表"); return;
        }
        run(()->{
            channel=manager.initialize(context,main.getLooper(),()->{
                channel=null;
                fail("Wi-Fi Direct 已断开，请在仪表开启投屏后重试");
            });
            if (channel==null) { fail("无法初始化 Wi-Fi Direct"); return; }
            // Also covers devices that never answer one of the asynchronous Wi-Fi callbacks.
            main.postDelayed(()->{
                if (actionFailure!=null) fail(actionFailure);
                else if (connectIssued) fail("连接已选仪表超时，请检查仪表的投屏或配对提示");
                else fail("未连接到已选仪表，请确认仪表已开启投屏");
            },35000);
            readGroup();
        });
    }

    private void run(Runnable operation) {
        if (closed) return;
        try { operation.run(); }
        catch (SecurityException e) { fail("系统未允许访问 Wi-Fi Direct，请检查附近设备或定位权限"); }
        catch (RuntimeException e) { fail("读取仪表连接失败 · "+e.getClass().getSimpleName()); }
    }
    private void retry() { main.postDelayed(()->run(this::readGroup),650); }
    private void actionFailed(int code,String reason) {
        // BUSY can mean Android is still negotiating the group. Keep checking it until the session timeout.
        actionFailure=reason;
        if (code!=WifiP2pManager.BUSY) main.postDelayed(()->{
            if (reason.equals(actionFailure)) fail(reason);
        },3000);
    }
    private void readGroup() {
        manager.requestConnectionInfo(channel,info->run(()->manager.requestGroupInfo(channel,
                group->run(()->inspect(info,group)))));
    }
    private void inspect(WifiP2pInfo info,WifiP2pGroup group) {
        if (!peer.stillSelected(context)) { fail("已选仪表发生变化，请重新点磁贴"); return; }
        if ((info==null || !info.groupFormed) && group==null) {
            if (connectIssued) { retry(); return; }
            if (!peer.canReconnect()) { fail("无法自动重连此仪表，请在「500RR 路书」重新确认"); return; }
            manager.requestPeers(channel,devices->run(()->findTarget(devices)));
            return;
        }
        groupSeen=true;
        if ((info!=null && info.isGroupOwner) || (group!=null && group.isGroupOwner())) {
            fail("当前手机是 Wi-Fi Direct 组主，请连接由 500RR 开启的投屏网络"); return;
        }
        if (info==null || !info.groupFormed || group==null || group.getOwner()==null ||
                group.getNetworkName()==null || !(info.groupOwnerAddress instanceof Inet4Address)) {
            retry(); return;
        }
        String owner=group.getOwner().deviceAddress;
        String name=group.getNetworkName();
        boolean negotiated=connectAccepted && peer.sameOwner(owner,name);
        if (!negotiated && InstrumentPeer.realAddress(owner) && peer.canReconnect() && !peer.matches(owner,name,null)) {
            // A new SSID for the same owner needs acceptance of our explicit connect request.
            if (connectIssued && actionFailure==null && peer.sameOwner(owner,name)) { retry(); return; }
            fail("当前组主或网络名与已选仪表不同，请在「500RR 路书」重新确认"); return;
        }
        try {
            PeerPicker.RouteInfo route=InstrumentPeer.endpoint(context,info,group);
            if (route==null) { retry(); return; }
            if (!peer.matches(owner,name,route.network)) {
                if (!negotiated) { fail("无法核实当前仪表，请在「500RR 路书」重新选择"); return; }
                // P2P negotiation with the explicitly requested owner can allocate a new SSID.
                InstrumentPeer.remember(context,owner,name,route.network);
            }
            close();
            success.run(route);
        } catch (SocketException e) { fail("无法读取仪表网络接口"); }
    }

    private void findTarget(WifiP2pDeviceList list) {
        WifiP2pDevice target=null;
        for (WifiP2pDevice device:list.getDeviceList()) {
            if (peer.address.equalsIgnoreCase(device.deviceAddress)) target=device;
            else if (device.status==WifiP2pDevice.INVITED || device.status==WifiP2pDevice.CONNECTED) {
                fail("当前有其他 Wi-Fi Direct 连接，请先确认连接的是 500RR"); return;
            }
        }
        if (target!=null && (target.status==WifiP2pDevice.INVITED || target.status==WifiP2pDevice.CONNECTED)) {
            retry(); return;
        }
        if (target!=null && target.status==WifiP2pDevice.AVAILABLE) {
            // A group may have formed during discovery; recheck before initiating negotiation.
            manager.requestGroupInfo(channel,group->run(()->{
                if (group!=null) { retry(); return; }
                groupSeen=false;
                connectIssued=true;
                actionFailure=null;
                manager.connect(channel,InstrumentPeer.config(peer.address),new WifiP2pManager.ActionListener() {
                    public void onSuccess() { if (!closed) connectAccepted=true; }
                    public void onFailure(int code) {
                        if (closed) return;
                        actionFailed(code,"连接已选仪表失败（"+code+"），请检查仪表的投屏模式");
                    }
                });
                retry();
            }));
            return;
        }
        if (discovery || actionFailure!=null) { retry(); return; }
        discovery=true;
        manager.discoverPeers(channel,new WifiP2pManager.ActionListener() {
            public void onSuccess() {}
            public void onFailure(int code) {
                if (closed || connectIssued || actionFailure!=null) return;
                discovery=false;
                actionFailed(code,"搜索已选仪表失败（"+code+"），请检查手机 Wi-Fi 和系统定位");
            }
        });
        retry();
    }

    private void fail(String reason) {
        if (closed) return;
        close();
        failure.status(reason);
    }
    @Override public void close() {
        if (closed) return;
        closed=true;
        main.removeCallbacksAndMessages(null);
        if (channel==null) return;
        WifiP2pManager.Channel owned=channel;
        channel=null;
        if (discovery && (!connectIssued || actionFailure!=null)) {
            try { manager.stopPeerDiscovery(owned,null); } catch (RuntimeException ignored) { }
        }
        if (!connectIssued || actionFailure!=null || groupSeen) { release(owned); return; }
        // A tile turned off mid-negotiation. Cancel only if our peer still has the pending invitation.
        Handler cleanup=new Handler(main.getLooper());
        boolean[] done={false};
        Runnable finish=()->{
            if (!done[0]) { done[0]=true; cleanup.removeCallbacksAndMessages(null); release(owned); }
        };
        cleanup.postDelayed(finish,1500);
        try {
            manager.requestGroupInfo(owned,group->{
                if (done[0]) return;
                if (group!=null) { finish.run(); return; }
                try {
                    manager.requestPeers(owned,devices->{
                        if (done[0]) return;
                        try {
                            WifiP2pDevice target=devices.get(peer.address);
                            if (target!=null && target.status==WifiP2pDevice.INVITED)
                                manager.cancelConnect(owned,null);
                        } catch (RuntimeException ignored) {
                            // The Wi-Fi service or the session's nearby-device grant may already be gone.
                        } finally { finish.run(); }
                    });
                } catch (RuntimeException ignored) { finish.run(); }
            });
        } catch (RuntimeException ignored) { finish.run(); }
    }
    private static void release(WifiP2pManager.Channel owned) {
        if (Build.VERSION.SDK_INT>=27) {
            try { owned.close(); } catch (RuntimeException ignored) { }
        }
    }
}
