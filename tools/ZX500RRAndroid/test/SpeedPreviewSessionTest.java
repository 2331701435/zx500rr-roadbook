package dev.zx500rr.test;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import android.location.LocationManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowLocationManager;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class SpeedPreviewSessionTest {
    private ServiceController<RideService> controller;
    private int startId;

    @Before public void setUp() {
        Application app = RuntimeEnvironment.getApplication();
        Shadow.<ShadowApplication>extract(app).grantPermissions(
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION);
        ShadowLocationManager gps = Shadow.extract(app.getSystemService(LocationManager.class));
        gps.setLocationEnabled(true);
        gps.setProviderEnabled(LocationManager.GPS_PROVIDER, true);
        controller = Robolectric.buildService(RideService.class).create();
    }

    @After public void tearDown() {
        controller.destroy();
    }

    private void send(Intent intent) {
        controller.get().onStartCommand(intent, 0, ++startId);
    }

    private long startPreview() {
        send(new Intent().putExtra("speedometer", true).putExtra("nav", true).putExtra("phone", true));
        assertTrue(RideService.phoneSpeedPreview);
        assertNotEquals(0L, RideService.previewId);
        return RideService.previewId;
    }

    private Intent attachSpeed() {
        return new Intent().setAction(RideService.ATTACH).putExtra("speedometer", true);
    }

    @Test public void delayedAttachAfterStopKeepsServiceStopped() {
        long stoppedPreview = startPreview();
        send(new Intent().setAction(RideService.STOP));

        send(attachSpeed().putExtra("previewId", stoppedPreview));

        assertFalse(RideService.active);
        assertFalse(RideService.phoneSpeedPreview);
        assertNull(RideService.speedometer);
        assertEquals(0L, RideService.previewId);
    }

    @Test public void replacementPreviewIgnoresMissingAndSupersededIds() {
        long stoppedPreview = startPreview();
        send(new Intent().setAction(RideService.STOP));
        long replacementId = startPreview();
        Speedometer replacement = RideService.speedometer;
        assertNotEquals(stoppedPreview, replacementId);

        send(attachSpeed());
        send(attachSpeed().putExtra("previewId", stoppedPreview));

        assertTrue(RideService.active);
        assertTrue(RideService.phoneSpeedPreview);
        assertSame(replacement, RideService.speedometer);
        assertEquals(replacementId, RideService.previewId);
    }
}
