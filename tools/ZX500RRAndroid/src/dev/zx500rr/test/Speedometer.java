package dev.zx500rr.test;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationManager;
import android.os.SystemClock;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** The GPS speed shown on the cluster. No coordinates or fix history are retained. */
final class Speedometer {
    private static final long FRESH_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final float MAX_SPEED_ERROR_MPS = 2f;
    private static final float MAX_STATIONARY_ERROR_MPS = 1f;
    private static final int BACKGROUND = 0xff0b151a;
    private static final int WHITE = 0xfff4faf9;
    private static final int SECONDARY = 0xffbecdd0;
    private static final int GREEN = 0xff65e5bc;
    private static final int AMBER = 0xffffcf77;
    private static final String EMPTY = "--";

    private enum Signal {
        WAITING("等待 GPS 定位", SECONDARY),
        READY("GPS 已定位", GREEN),
        NO_ACCURACY("GPS 速度精度未知", AMBER),
        NO_SPEED("GPS 暂无速度读数", AMBER),
        WEAK("GPS 速度精度不足", AMBER),
        STALE("GPS 读数已过期", AMBER),
        UNAVAILABLE("GPS 不可用", AMBER);

        final String label;
        final int color;

        Signal(String label, int color) {
            this.label = label;
            this.color = color;
        }
    }

    private final LongSupplier clock;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private long latestNanos;
    private Signal signal = Signal.WAITING;
    private String value = EMPTY;

    Speedometer() { this(SystemClock::elapsedRealtimeNanos); }

    Speedometer(LongSupplier clock) { this.clock = clock; }

    synchronized void update(Location fix) {
        if (fix == null || !LocationManager.GPS_PROVIDER.equals(fix.getProvider())) return;
        long time = fix.getElapsedRealtimeNanos();
        if (time <= latestNanos || time > clock.getAsLong()) return;
        latestNanos = time;
        value = EMPTY;
        float mps = fix.getSpeed();
        if (!fix.hasSpeed() || !Float.isFinite(mps) || mps < 0) {
            signal = Signal.NO_SPEED;
            return;
        }
        long kmh = Math.round(mps * 3.6d);
        if (fix.hasSpeedAccuracy()) {
            float error = fix.getSpeedAccuracyMetersPerSecond();
            float limit = kmh == 0 ? MAX_STATIONARY_ERROR_MPS : MAX_SPEED_ERROR_MPS;
            if (!Float.isFinite(error) || error < 0 || error > limit) {
                signal = Signal.WEAK;
                return;
            }
            signal = Signal.READY;
        } else {
            signal = Signal.NO_ACCURACY;
            if (kmh == 0) return;
        }
        value = Long.toString(kmh);
    }

    synchronized void unavailable() {
        // Reject a callback already in flight when the GPS provider was disabled.
        latestNanos = clock.getAsLong();
        signal = Signal.UNAVAILABLE;
        value = EMPTY;
    }

    private Signal currentSignal() {
        if (signal != Signal.WAITING && signal != Signal.UNAVAILABLE
                && clock.getAsLong() - latestNanos >= FRESH_NANOS) return Signal.STALE;
        return signal;
    }

    synchronized String readableStatus() {
        Signal current = currentSignal();
        return (current == Signal.STALE ? EMPTY : value) + " km/h · " + current.label;
    }

    synchronized void draw(Canvas canvas, int width, int height) {
        canvas.drawColor(BACKGROUND);
        if (width <= 0 || height <= 0) return;
        int saved = canvas.save();
        float scale = Math.min(width / 800f, height / 400f);
        canvas.translate((width - 800 * scale) / 2, (height - 400 * scale) / 2);
        canvas.scale(scale, scale);
        Signal current = currentSignal();
        String digits = current == Signal.STALE ? EMPTY : value;

        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(29);
        paint.setTextAlign(Paint.Align.LEFT);
        float left = (800 - paint.measureText(current.label) - 26) / 2;
        paint.setColor(current.color);
        canvas.drawCircle(left + 7, 52, 7, paint);
        canvas.drawText(current.label, left + 26, 62, paint);

        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setColor(EMPTY.equals(digits) ? SECONDARY : WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(238);
        float numberWidth = paint.measureText(digits);
        if (numberWidth > 720) paint.setTextSize(238 * 720 / numberWidth);
        canvas.drawText(digits, 400, 279, paint);

        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(41);
        paint.setColor(SECONDARY);
        canvas.drawText("km/h", 400, 354, paint);
        canvas.restoreToCount(saved);
    }
}
