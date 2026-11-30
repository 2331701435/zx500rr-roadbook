package dev.zx500rr.test;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Network;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Objects;

/** Device selection belongs to the visible activity. The ride service owns the sockets. */
final class PeerPicker {
    interface Listener { void status(String text); }
    static final class RouteInfo {
        final InetAddress host, local;
        final Network network;
        RouteInfo(InetAddress host, InetAddress local, Network network) {
            this.host=host; this.local=local; this.network=network;
        }
    }
    interface Ready { void run(RouteInfo info); }
    private interface GroupFound {
        void accept(String owner, String name, RouteInfo route);
    }
    private static final int SCAN_MS=15000, PAIR_MS=30000, RECHECK_MS=3000, POLL_MS=450;
    private final Activity activity;
    private final Listener listener;
    private final WifiP2pManager manager;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Handler eventHandler=new Handler(Looper.getMainLooper());
    private WifiP2pManager.Channel channel;
    private int generation, channelGeneration;
    private boolean paused;
    private boolean awaitingConnectReply;
    private long pairUntil;
    private WifiP2pDevice chosen;
    private AlertDialog dialog;
    private Runnable timeout;
    private String timeoutMessage;
    private int eventGeneration;
    private Runnable unregisterEvents;
    private String pausedPairEvent;

    PeerPicker(Activity activity, Listener listener) {
        this.activity=activity;
        this.listener=listener;
        manager=(WifiP2pManager)activity.getSystemService(Activity.WIFI_P2P_SERVICE);
    }

    private boolean init() {
        if (manager==null) { fail("这台手机未提供 Wi-Fi Direct"); return false; }
        if (channel!=null) return true;
        int id=++channelGeneration;
        try {
            channel=manager.initialize(activity.getApplicationContext(),activity.getMainLooper(),()->{
                if (id!=channelGeneration) return;
                channel=null;
                if (!paused) fail("Wi-Fi Direct 已断开，请重新查找仪表");
            });
        } catch (SecurityException e) { fail("系统未允许 Wi-Fi Direct，请检查附近设备或定位权限"); return false; }
        catch (RuntimeException e) { fail("无法初始化 Wi-Fi Direct"); return false; }
        if (channel==null) { fail("无法初始化 Wi-Fi Direct"); return false; }
        return true;
    }
    private void clearCallbacks() {
        generation++;
        handler.removeCallbacksAndMessages(null);
        timeout=null;
        awaitingConnectReply=false;
        if (dialog!=null) { dialog.dismiss(); dialog=null; }
    }
    void invalidate() {
        clearCallbacks();
        stopPairEvents();
        pausedPairEvent=null;
        chosen=null;
        pairUntil=0;
    }
    void pause() {
        paused=true;
        // Only an explicit selection may survive the system pairing activity. Discard all callbacks
        // including a pending media-start callback, and re-read system group state on return.
        clearCallbacks();
    }
    void resume() {
        if (!paused) return;
        paused=false;
        if (chosen==null || !init()) return;
        long remaining=Math.max(RECHECK_MS,pairUntil-SystemClock.elapsedRealtime());
        listener.status("已返回路书，正在核对仪表配对结果");
        if (pausedPairEvent!=null) {
            listener.status(pausedPairEvent);
            pausedPairEvent=null;
        }
        arm(generation,remaining,"配对后仍未取得仪表直连信息，请检查仪表的配对提示");
        awaitGroup(generation);
    }
    void dispose() {
        paused=true;
        invalidate();
        channelGeneration++;
        if (channel!=null && Build.VERSION.SDK_INT>=27) {
            try {channel.close();} catch (RuntimeException ignored) { }
        }
        channel=null;
    }
    private boolean live(int gen) {
        return gen==generation && !paused && !activity.isFinishing() && !activity.isDestroyed();
    }
    private void run(int gen, Runnable action) {
        if (!live(gen)) return;
        try { action.run(); }
        catch (SecurityException e) { fail("系统未允许访问 Wi-Fi Direct，请检查附近设备或定位权限"); }
        catch (RuntimeException e) { fail("读取仪表无线连接失败 · "+e.getClass().getSimpleName()); }
    }
    private void disarm() {
        if (timeout!=null) handler.removeCallbacks(timeout);
        timeout=null;
    }
    private void arm(int gen,long ms,String message) {
        disarm();
        timeoutMessage=message;
        timeout=()->{ if (live(gen)) fail(timeoutMessage); };
        handler.postDelayed(timeout,ms);
    }
    private void fail(String message) {
        invalidate();
        listener.status(message);
    }
    private void soon(int gen,Runnable action) {
        handler.postDelayed(()->run(gen,action),POLL_MS);
    }
    private static String error(int code) {
        switch(code) {
            case WifiP2pManager.BUSY: return "系统正忙";
            case WifiP2pManager.P2P_UNSUPPORTED: return "系统不支持 Wi-Fi Direct";
            case WifiP2pManager.ERROR: return "系统未完成请求";
            default: return "系统错误 "+code;
        }
    }

    void scan() {
        invalidate();
        if (paused || !init()) return;
        int gen=generation;
        listener.status("正在核对已有仪表连接…");
        arm(gen,SCAN_MS,"查找仪表超时，系统尚未返回可用的直连信息");
        readGroup(gen,this::useForPairing,()->discover(gen));
    }
    private void discover(int gen) {
        listener.status("正在查找，请让仪表进入投屏或导航互联模式");
        manager.discoverPeers(channel,new WifiP2pManager.ActionListener(){
            public void onSuccess() { run(gen,()->listPeers(gen)); }
            public void onFailure(int code) { run(gen,()->recheckFailure(gen,"查找仪表失败，"+error(code),RECHECK_MS)); }
        });
    }
    private void listPeers(int gen) {
        manager.requestPeers(channel,list->run(gen,()->{
            ArrayList<WifiP2pDevice> devices=new ArrayList<>(list.getDeviceList());
            if (devices.isEmpty()) {
                soon(gen,()->readGroup(gen,PeerPicker.this::useForPairing,()->listPeers(gen)));
                return;
            }
            disarm(); // Allow the rider to read the list before choosing.
            devices.sort(Comparator.comparing(d->String.valueOf(d.deviceName)));
            String[] names=new String[devices.size()];
            for(int i=0;i<names.length;i++) {
                WifiP2pDevice device=devices.get(i);
                names[i]=device.deviceName+"\n"+device.deviceAddress;
            }
            dialog=new AlertDialog.Builder(activity).setTitle("选择你的 500RR 仪表")
                    .setItems(names,(d,index)->{if (live(gen)) select(devices.get(index));})
                    .setNegativeButton("取消",(d,w)->{if (live(gen)) fail("已取消选择");})
                    .setOnCancelListener(d->{if (live(gen)) fail("已取消选择");}).show();
            listener.status("已发现设备，等待选择仪表");
        }));
    }
    private void select(WifiP2pDevice device) {
        invalidate();
        chosen=device;
        pairUntil=SystemClock.elapsedRealtime()+PAIR_MS;
        int gen=generation;
        listener.status("正在核对 "+device.deviceName+" 的配对状态…");
        watchPairEvents();
        arm(gen,PAIR_MS,"等待配对 30 秒仍未取得仪表地址，请确认仪表上的配对提示后重新查找");
        readGroup(gen,this::useForPairing,()->{
            if (pairingOrConnected(device)) { watchReportedPair(gen,device); return; }
            // The discovery dialog can be left open while Android starts pairing on its own.
            manager.requestPeers(channel,list->run(gen,()->{
                WifiP2pDevice current=list.get(device.deviceAddress);
                if (current!=null && pairingOrConnected(current)) { watchReportedPair(gen,current); return; }
                if (!InstrumentPeer.realAddress(device.deviceAddress)) {
                    fail("系统未提供可用于配对的仪表地址，请先在手机设置中连接仪表"); return;
                }
                connect(gen,device);
            }));
        });
    }
    private static boolean pairingOrConnected(WifiP2pDevice device) {
        return device.status==WifiP2pDevice.CONNECTED || device.status==WifiP2pDevice.INVITED;
    }
    private void watchPairEvents() {
        if (Build.VERSION.SDK_INT<35) return;
        int id=++eventGeneration;
        try {
            unregisterEvents=Api35.observe(manager,eventHandler,text->{
                if (id!=eventGeneration || chosen==null || activity.isFinishing() || activity.isDestroyed()) return;
                // Group creation events carry no peer address. Only report them as diagnostics.
                if (paused) pausedPairEvent=text;
                else listener.status(text);
            });
            eventHandler.postDelayed(this::stopPairEvents,PAIR_MS);
        } catch (RuntimeException | LinkageError ignored) { stopPairEvents(); }
    }
    private void stopPairEvents() {
        eventGeneration++;
        eventHandler.removeCallbacksAndMessages(null);
        if (unregisterEvents==null) return;
        try { unregisterEvents.run(); } catch (RuntimeException | LinkageError ignored) { }
        unregisterEvents=null;
    }
    private static final class Api35 {
        static Runnable observe(WifiP2pManager manager,Handler main,Listener event) {
            WifiP2pManager.WifiP2pListener observer=new WifiP2pManager.WifiP2pListener() {
                @Override public void onGroupCreationFailed(int reason) {
                    String label;
                    switch (reason) {
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_PROVISION_DISCOVERY_FAILED: label="配对准备失败"; break;
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_TIMED_OUT: label="已超时"; break;
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_USER_REJECTED: label="用户已拒绝"; break;
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_CONNECTION_CANCELLED: label="配对已取消"; break;
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_GROUP_REMOVED: label="直连组已移除"; break;
                        case WifiP2pManager.GROUP_CREATION_FAILURE_REASON_INVITATION_FAILED: label="邀请失败"; break;
                        default: label="原因未知"; break;
                    }
                    event.status("系统报告配对事件："+label);
                }
            };
            manager.registerWifiP2pListener(main::post,observer);
            return ()->manager.unregisterWifiP2pListener(observer);
        }
    }
    private void watchReportedPair(int gen,WifiP2pDevice device) {
        listener.status(device.status==WifiP2pDevice.CONNECTED ? "系统显示仪表已连接，正在读取仪表地址" :
                "系统已发出配对邀请，正在等待仪表确认");
        awaitGroupLater(gen);
    }
    private void connect(int gen,WifiP2pDevice device) {
        listener.status("已请求连接 "+device.deviceName+"，正在核对系统配对状态");
        awaitingConnectReply=true;
        manager.connect(channel,InstrumentPeer.config(device.deviceAddress),new WifiP2pManager.ActionListener(){
            public void onSuccess() { run(gen,()->{
                if (!awaitingConnectReply) return;
                awaitingConnectReply=false;
                listener.status("系统已受理配对，正在等待仪表确认并分配地址");
            }); }
            public void onFailure(int code) { run(gen,()->{
                if (!awaitingConnectReply) return;
                awaitingConnectReply=false;
                String reason=error(code);
                listener.status("系统返回“"+reason+"”，正在核对已有连接");
                long waitMs=code==WifiP2pManager.BUSY ? Math.max(RECHECK_MS,pairUntil-SystemClock.elapsedRealtime()) : RECHECK_MS;
                arm(gen,waitMs,"仪表配对请求失败（"+reason+"），未取得仪表地址。请确认仪表上的配对提示后重新查找");
            }); }
        });
        // A vendor may form the group without delivering the connect callback.
        // Poll exactly once per interval, independent of that optional acknowledgement.
        awaitGroup(gen);
    }
    private void recheckFailure(int gen,String failure,long waitMs) {
        arm(gen,waitMs,failure+"。未取得已连接仪表的直连信息");
        awaitGroup(gen);
    }
    private void awaitGroupLater(int gen) { soon(gen,()->awaitGroup(gen)); }
    private void awaitGroup(int gen) {
        readGroup(gen,this::useForPairing,()->awaitGroupLater(gen));
    }
    private void useForPairing(String owner,String name,RouteInfo route) {
        verify(owner,name,route,endpoint->{
            JoinedWifi.clear(activity);
            listener.status("已连接仪表 Wi-Fi Direct · "+endpoint.host.getHostAddress());
        });
    }
    void current(Ready ready) {
        invalidate();
        if (paused || !init()) return;
        int gen=generation;
        arm(gen,RECHECK_MS,"尚无可用的仪表直连，请查找仪表或连接仪表 Wi-Fi");
        pollCurrent(gen,ready);
    }
    private void pollCurrent(int gen,Ready ready) {
        readGroup(gen,(owner,name,route)->verify(owner,name,route,ready),()->soon(gen,()->pollCurrent(gen,ready)));
    }
    private void readGroup(int gen,GroupFound found,Runnable missing) {
        run(gen,()->manager.requestConnectionInfo(channel,info->run(gen,()->
                manager.requestGroupInfo(channel,group->run(gen,()->inspect(gen,info,group,found,missing))))));
    }
    private void inspect(int gen,WifiP2pInfo info,WifiP2pGroup group,GroupFound found,Runnable missing) {
        if ((info==null || !info.groupFormed) && group==null) { missing.run(); return; }
        if ((info!=null && info.isGroupOwner) || (group!=null && group.isGroupOwner())) {
            fail("手机是 Wi-Fi Direct 组主，请连接由仪表开启的投屏网络"); return;
        }
        String name=group==null ? null : group.getNetworkName();
        if (info!=null && info.groupFormed && info.groupOwnerAddress instanceof Inet4Address &&
                group!=null && group.getOwner()!=null && group.getInterface()!=null &&
                name!=null && !name.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(name)) {
            String owner=group.getOwner().deviceAddress;
            if (chosen!=null && InstrumentPeer.realAddress(chosen.deviceAddress) &&
                    InstrumentPeer.realAddress(owner) && !chosen.deviceAddress.equalsIgnoreCase(owner)) {
                fail("当前直连组主与所选仪表不同，请在系统 Wi-Fi 中核对连接"); return;
            }
            try {
                RouteInfo route=InstrumentPeer.endpoint(activity,info,group);
                if (route!=null) { found.accept(owner,name,route); return; }
                timeoutMessage="仪表直连已成组，本机尚未取得该接口的 IPv4 地址";
            } catch (SocketException e) { fail("无法读取仪表直连的本机网络接口"); return; }
        } else {
            timeoutMessage="系统报告已有 Wi-Fi Direct 组，组主 IPv4 地址或接口信息仍不完整";
        }
        // Framework callbacks and IPv4 assignment can complete at different times.
        soon(gen,()->readGroup(gen,found,missing));
    }
    private void verify(String owner,String name,RouteInfo route,Ready ready) {
        // Once the group is usable, a delayed action callback must not disturb its confirmation dialog.
        awaitingConnectReply=false;
        stopPairEvents();
        boolean selected=chosen!=null && InstrumentPeer.realAddress(owner) && owner.equalsIgnoreCase(chosen.deviceAddress);
        boolean saved=InstrumentPeer.saved(activity).matches(owner,name,route.network);
        if (selected || (chosen==null && saved)) {
            if (!saved) InstrumentPeer.remember(activity,owner,name,route.network);
            complete(ready,route);
            return;
        }
        disarm();
        int gen=generation;
        dialog=new AlertDialog.Builder(activity).setTitle("使用已经连接的直连仪表？")
                .setMessage((name==null?"Wi-Fi Direct":name)+"\n"+route.host.getHostAddress())
                .setPositiveButton("使用此仪表",(d,w)->{
                    if (!live(gen)) return;
                    arm(gen,RECHECK_MS,"确认期间连接发生变化，请重新选择仪表");
                    readGroup(gen,(nowOwner,nowName,nowRoute)->{
                        if (!Objects.equals(owner,nowOwner) || !Objects.equals(name,nowName) ||
                                !route.host.equals(nowRoute.host) || !Objects.equals(route.network,nowRoute.network)) {
                            fail("确认期间仪表网络发生变化，请重新选择"); return;
                        }
                        if (!InstrumentPeer.saved(activity).matches(nowOwner,nowName,nowRoute.network))
                            InstrumentPeer.remember(activity,nowOwner,nowName,nowRoute.network);
                        complete(ready,nowRoute);
                    },()->fail("确认期间仪表连接已断开，请重新选择"));
                }).setNegativeButton("取消",(d,w)->{if (live(gen)) fail("已取消选择");})
                .setOnCancelListener(d->{if (live(gen)) fail("已取消选择");}).show();
    }
    private void complete(Ready ready,RouteInfo route) {
        invalidate();
        ready.run(route);
    }
}
