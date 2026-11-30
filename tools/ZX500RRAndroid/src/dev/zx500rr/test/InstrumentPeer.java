package dev.zx500rr.test;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

/** Identity confirmed by the user. Ephemeral Android Network handles are never saved to disk. */
final class InstrumentPeer {
    private static String currentGroup;
    private static Network currentNetwork;
    final String address;
    private final String group, sessionGroup;
    private final Network sessionNetwork;

    private InstrumentPeer(SharedPreferences prefs) {
        address=prefs.getString("owner","");
        group=prefs.getString("group","");
        sessionGroup=currentGroup;
        sessionNetwork=currentNetwork;
    }

    static InstrumentPeer saved(Context context) {
        return new InstrumentPeer(context.getSharedPreferences("chosen_instrument",Context.MODE_PRIVATE));
    }
    static void clearConnection() { currentGroup=null; currentNetwork=null; }

    static boolean realAddress(String value) {
        return value!=null && value.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}") &&
                !"02:00:00:00:00:00".equals(value) && !"00:00:00:00:00:00".equals(value) &&
                (Character.digit(value.charAt(1),16) & 1)==0;
    }
    private static boolean knownGroup(String value) {
        return value!=null && !value.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(value);
    }
    boolean canReconnect() { return realAddress(address) && knownGroup(group); }
    boolean sameOwner(String owner,String negotiatedGroup) {
        return canReconnect() && address.equalsIgnoreCase(owner) && knownGroup(negotiatedGroup);
    }
    boolean stillSelected(Context context) {
        InstrumentPeer now=saved(context);
        if (canReconnect()) return now.canReconnect() && address.equalsIgnoreCase(now.address) && group.equals(now.group);
        return sessionNetwork!=null && sessionNetwork.equals(now.sessionNetwork) &&
                sessionGroup!=null && sessionGroup.equals(now.sessionGroup);
    }
    boolean available() { return canReconnect() || (sessionNetwork!=null && knownGroup(sessionGroup)); }
    boolean matches(String actualOwner,String actualGroup,Network network) {
        if (!knownGroup(actualGroup)) return false;
        if (realAddress(actualOwner) && canReconnect())
            return address.equalsIgnoreCase(actualOwner) && group.equals(actualGroup);
        return network!=null && network.equals(sessionNetwork) && actualGroup.equals(sessionGroup);
    }
    static void remember(Context context,String owner,String group,Network network) {
        currentNetwork=network; currentGroup=group;
        SharedPreferences.Editor editor=context.getSharedPreferences("chosen_instrument",Context.MODE_PRIVATE).edit();
        if (realAddress(owner) && knownGroup(group)) editor.putString("owner",owner).putString("group",group);
        else editor.clear();
        editor.apply();
    }

    static WifiP2pConfig config(String address) {
        WifiP2pConfig config=new WifiP2pConfig();
        config.deviceAddress=address;
        // ZXMOTO 1.4.5 P2PService.connectP2P uses PBC and an owner intent of 2.
        config.groupOwnerIntent=2;
        config.wps.setup=WpsInfo.PBC;
        return config;
    }

    static PeerPicker.RouteInfo endpoint(Context context,WifiP2pInfo info,WifiP2pGroup group) throws SocketException {
        String name=group.getInterface();
        if(name==null || name.isEmpty() || !(info.groupOwnerAddress instanceof Inet4Address)) return null;
        NetworkInterface face=NetworkInterface.getByName(name);
        if(face==null) return null;
        InetAddress local=null;
        for(InetAddress ip:Collections.list(face.getInetAddresses()))
            if(ip instanceof Inet4Address && !ip.isLoopbackAddress()) {local=ip;break;}
        if(local==null) return null;
        ConnectivityManager manager=context.getSystemService(ConnectivityManager.class);
        Network network=null;
        for(Network candidate:manager.getAllNetworks()) {
            LinkProperties properties=manager.getLinkProperties(candidate);
            if(properties!=null && name.equals(properties.getInterfaceName())) {network=candidate;break;}
        }
        return new PeerPicker.RouteInfo(info.groupOwnerAddress,local,network);
    }
}
