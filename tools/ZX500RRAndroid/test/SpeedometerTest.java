package dev.zx500rr.test;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.location.Location;
import android.location.LocationManager;
import java.util.concurrent.TimeUnit;

/** Run main from an instrumented Android app with the production class and system fonts. */
public final class SpeedometerTest {
    private long now = TimeUnit.SECONDS.toNanos(60);
    private final Speedometer meter = new Speedometer(() -> now);

    private Location fix(Float speed, Float accuracy) {
        Location point = new Location(LocationManager.GPS_PROVIDER);
        point.setElapsedRealtimeNanos(++now);
        if (speed != null) point.setSpeed(speed);
        if (accuracy != null) point.setSpeedAccuracyMetersPerSecond(accuracy);
        return point;
    }

    private void expect(String value, String state) {
        String expected = value + " km/h · " + state;
        if (!expected.equals(meter.readableStatus()))
            throw new AssertionError("expected " + expected + ", got " + meter.readableStatus());
    }

    private void readings() {
        expect("--", "等待 GPS 定位");
        meter.update(fix(12.5f, .3f));
        expect("45", "GPS 已定位");
        meter.update(fix(0f, .1f));
        expect("0", "GPS 已定位");
        meter.update(fix(null, .1f));
        expect("--", "GPS 暂无速度读数");
        meter.update(fix(12f, 2.1f));
        expect("--", "GPS 速度精度不足");
        meter.update(fix(.02f, 1.1f));
        expect("--", "GPS 速度精度不足");
        meter.update(fix(12f, null));
        expect("43", "GPS 速度精度未知");
        meter.update(fix(0f, null));
        expect("--", "GPS 速度精度未知");
        meter.update(fix(Float.NaN, .1f));
        expect("--", "GPS 暂无速度读数");
        meter.update(fix(9f, Float.NaN));
        expect("--", "GPS 速度精度不足");
    }

    private void timing() {
        Location old = fix(0f, .2f);
        Location current = fix(20f, .2f);
        meter.update(current);
        meter.update(old);
        current.setSpeed(99);
        Location other = fix(65f, .2f);
        other.setProvider(LocationManager.NETWORK_PROVIDER);
        meter.update(other);
        expect("72", "GPS 已定位");
        Location future = fix(30f, .2f);
        future.setElapsedRealtimeNanos(now + TimeUnit.MINUTES.toNanos(1));
        meter.update(future);
        expect("72", "GPS 已定位");
        now = current.getElapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(5) - 1;
        expect("72", "GPS 已定位");
        now++;
        expect("--", "GPS 读数已过期");
        meter.update(fix(1f, .1f));
        expect("4", "GPS 已定位");
        meter.unavailable();
        meter.update(current);
        now += TimeUnit.MINUTES.toNanos(1);
        expect("--", "GPS 不可用");
        meter.update(fix(0f, .2f));
        expect("0", "GPS 已定位");
    }

    private void drawing() {
        Bitmap bitmap = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        int saves = canvas.getSaveCount();
        meter.update(fix(30f, .2f));
        meter.draw(canvas, bitmap.getWidth(), bitmap.getHeight());
        int drawn = countLightDigits(bitmap);
        if (drawn < 4000 || canvas.getSaveCount() != saves)
            throw new AssertionError("Missing large speed digits or unbalanced Canvas");
        now += TimeUnit.SECONDS.toNanos(5);
        meter.draw(canvas, bitmap.getWidth(), bitmap.getHeight());
        if (countLightDigits(bitmap) != 0)
            throw new AssertionError("Old numeric pixels remain after expiry");
        bitmap.recycle();
    }

    private int countLightDigits(Bitmap image) {
        int count = 0;
        for (int y = 100; y < 300; y += 2) {
            for (int x = 16; x < image.getWidth() - 16; x += 2) {
                if (image.getPixel(x, y) == 0xfff4faf9) count++;
            }
        }
        return count;
    }

    public static void main(String[] args) {
        SpeedometerTest test = new SpeedometerTest();
        test.readings();
        test.timing();
        test.drawing();
        System.out.println("SpeedometerTest passed: measurements, GPS state, freshness, recovery and pixels.");
    }
}
