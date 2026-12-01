package dev.zx500rr.test;

import android.Manifest;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Looper;
import android.os.PowerManager;
import android.view.View;
import android.widget.Button;
import java.time.Duration;
import java.util.ArrayList;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35, shadows={RootProjectionTest.WaitingRadio.class,
        RootProjectionTest.RadioChannel.class})
public class RootProjectionTest {
    // Hold group resolution so the real foreground service can be cancelled before any TCP or su call.
    @Implements(WifiP2pManager.class)
    public static class WaitingRadio {
        @Implementation protected WifiP2pManager.Channel initialize(Context context, Looper looper,
                WifiP2pManager.ChannelListener listener) {
            return Shadow.newInstanceOf(WifiP2pManager.Channel.class);
        }
        @Implementation protected void requestConnectionInfo(WifiP2pManager.Channel channel,
                WifiP2pManager.ConnectionInfoListener listener) {}
    }

    @Implements(WifiP2pManager.Channel.class)
    public static class RadioChannel {
        @Implementation protected void close() { }
    }
    private Application app;

    @Before public void freshPhone() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.POST_NOTIFICATIONS);
        RideService.active = false;
        RideService.tileSession = false;
        InstrumentPeer.clearConnection();
    }

    private void remember() {
        InstrumentPeer.remember(app, "0a:12:34:56:78:9a", "DIRECT-test", null);
    }

    private ActivityController<TileDispatchActivity> tap(String action) {
        return Robolectric.buildActivity(TileDispatchActivity.class,
                new Intent(app, TileDispatchActivity.class).setAction(action)).setup();
    }

    private void checkConnectionAndCancel() {
        remember();
        try (ActivityController<TileDispatchActivity> page = tap(RideService.TILE_START)) {
            assertNull(shadowOf(page.get()).getNextStartedActivityForResult());
            Intent start = shadowOf(app).getNextStartedService();
            assertNotNull(start);
            assertEquals(RideService.TILE_START, start.getAction());
            assertFalse(start.hasExtra("projectionGrant"));
            ServiceController<RideService> service = Robolectric.buildService(RideService.class).create();
            try {
                RideService ride = service.get();
                ride.onStartCommand(start, 0, 1);
                assertTrue(RideService.status, RideService.active && RideService.tileSession);
                assertNotNull(RideService.mirror);
                Object current = ReflectionHelpers.getField(RideService.mirror, "current");
                assertTrue(ReflectionHelpers.getField(current, "recorder") instanceof RootScreenSource);
                assertEquals(0, ride.getForegroundServiceType() & ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                assertFalse(RideService.mirror.mayToggle());
                try (ActivityController<TileDispatchActivity> ignored = tap(RideService.TILE_START)) {
                    assertNull(shadowOf(app).getNextStartedService());
                }
                try (ActivityController<TileDispatchActivity> stopped = tap(RideService.TILE_STOP)) {
                    ride.onStartCommand(shadowOf(app).getNextStartedService(), 0, 2);
                }
                assertFalse(RideService.active);
                assertFalse(RideService.tileSession);
                assertNull(RideService.mirror);
            } finally {
                service.destroy();
            }
        }
    }

    @Test public void freshInstallStartsRootCaptureWithoutSystemPicker() {
        checkConnectionAndCancel();
    }

    @Test public void upgradeFromSystemSharingStartsRootCaptureWithoutPicker() {
        app.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit()
                .putBoolean("directScreen", false).commit();
        checkConnectionAndCancel();
    }

    @Test public void unpairedTapOpensSetupWithoutSharing() {
        try (ActivityController<TileDispatchActivity> page = tap(RideService.TILE_START)) {
            Intent opened = shadowOf(page.get()).getNextStartedActivity();
            assertNotNull(opened);
            assertEquals(MainActivity.class.getName(), opened.getComponent().getClassName());
            assertEquals("android.service.quicksettings.action.QS_TILE_PREFERENCES", opened.getAction());
            assertNull(shadowOf(app).getNextStartedService());
        }
    }

    @Test public void lockedOrNoninteractiveStartNeverRunsSharing() {
        remember();
        KeyguardManager keyguard = app.getSystemService(KeyguardManager.class);
        shadowOf(keyguard).setKeyguardLocked(true);
        try (ActivityController<TileDispatchActivity> ignored = tap(RideService.TILE_START)) {
            assertNull(shadowOf(app).getNextStartedService());
        }
        shadowOf(keyguard).setKeyguardLocked(false);
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        try (ActivityController<TileDispatchActivity> ignored = tap(RideService.TILE_START)) {
            assertNull(shadowOf(app).getNextStartedService());
        }
    }

    @Test public void stopDoesNotRequireUnlockOrStartAnIdleSession() {
        shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        try (ActivityController<TileDispatchActivity> ignored = tap(RideService.TILE_STOP)) {
            assertNull(shadowOf(app).getNextStartedService());
        }
        RideService.tileSession = true;
        try (ActivityController<TileDispatchActivity> ignored = tap(RideService.TILE_STOP)) {
            assertEquals(RideService.TILE_STOP, shadowOf(app).getNextStartedService().getAction());
        }
    }

    @Test public void lostInstrumentAfterFirstPictureCannotDarkenPanel() throws Exception {
        ArrayList<String> ended = new ArrayList<>();
        MirrorRide.Listener listener = new MirrorRide.Listener() {
            public void panelChanged() {}
            public void ended(String message) { ended.add(message); }
            public boolean canDarken() { return false; }
        };
        try (MirrorRide mirror = new MirrorRide(app, false, true, listener)) {
            mirror.firstPicture(true);
            assertFalse(mirror.mayToggle());
            assertTrue(ended.isEmpty());
            Object current = ReflectionHelpers.getField(mirror, "current");
            ReflectionHelpers.setField(current, "pictureSent", true);
            mirror.firstPicture(true);
            ShadowLooper.shadowMainLooper().idle();
            assertEquals(1, ended.size());
            assertTrue(ended.get(0).contains("仪表连接已结束"));
            assertEquals(MirrorRide.Panel.LIT, mirror.phase());
        }
    }

    @Test public void keyguardPausesUntilAnExplicitUnlockedResume() throws Exception {
        MirrorRide.Listener listener = new MirrorRide.Listener() {
            public void panelChanged() {}
            public void ended(String message) { fail(message); }
        };
        try (MirrorRide mirror = new MirrorRide(app, false, true, listener)) {
            KeyguardManager keyguard = app.getSystemService(KeyguardManager.class);
            shadowOf(keyguard).setKeyguardLocked(true);
            mirror.screenOff();
            assertTrue(mirror.pausedForLock());
            assertEquals(MirrorRide.Panel.LIT, mirror.phase());
            assertThrows(java.io.IOException.class, mirror::resumeAfterUnlock);
            shadowOf(keyguard).setKeyguardLocked(false);
            ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
            assertTrue(mirror.pausedForLock());
            assertTrue(mirror.resumeAfterUnlock());
            assertFalse(mirror.pausedForLock());
            assertFalse(mirror.resumeAfterUnlock());
            assertFalse(mirror.mayToggle());
        }
    }

    @Test public void homepageExposesRootPanelToolsWithoutStartingCapture() {
        app.getSharedPreferences("MainActivity", Context.MODE_PRIVATE).edit()
                .putBoolean("directScreen", false).commit();
        try (ActivityController<MainActivity> page = Robolectric.buildActivity(MainActivity.class).setup()) {
            Button tile = ReflectionHelpers.getField(page.get(), "addTile");
            Button panel = ReflectionHelpers.getField(page.get(), "mirrorPanel");
            assertTrue(tile.isEnabled());
            assertEquals(View.VISIBLE, panel.getVisibility());
            assertFalse(panel.isEnabled());
            assertNull(shadowOf(app).getNextStartedService());
            assertNull(shadowOf(page.get()).getNextStartedActivityForResult());
        }
    }
}
