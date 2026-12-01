package dev.zx500rr.test;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the current capture or lock-screen placeholder for one instrument connection. */
final class MirrorRide implements InstrumentSession.VideoSource, AutoCloseable {
    interface Listener {
        void panelChanged();
        void ended(String reason);
        default boolean canDarken() { return true; }
        default void panelFailed(String reason) {}
    }

    enum Panel { LIT, AUTHORIZING, COUNTDOWN, SWITCHING, DARK }
    enum AutoPanel {
        AFTER_8(8, "8 秒后关面板"), AFTER_15(15, "15 秒后关面板"), MANUAL(0, "手动关面板");
        final int seconds;
        final String label;
        AutoPanel(int seconds, String label) { this.seconds = seconds; this.label = label; }
        static AutoPanel selected(Context context) {
            int seconds = context.getSharedPreferences("panel", Context.MODE_PRIVATE).getInt("tileDelaySeconds", 8);
            for (AutoPanel choice : values()) if (choice.seconds == seconds) return choice;
            return AFTER_8;
        }
        void save(Context context) {
            context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putInt("tileDelaySeconds", seconds).apply();
        }
    }
    private static final long TILE_DELAY_MS = 5000, ROTATION_SETTLE_MS = 5000;
    static final long COUNTDOWN_MS = 8000, TRIAL_MS = 15000;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService panelWorker = Executors.newSingleThreadExecutor();
    private final Listener listener;
    private final boolean rootCapture;
    private volatile Segment current;
    private long nextPauseId;
    private final boolean trial;
    private final int landscapeRotation;
    private final PowerManager power;
    private final KeyguardManager keyguard;
    private final Runnable dim = this::darken;
    private final Runnable trialEnd = () -> end("无车试关已结束，已请求恢复面板");
    private volatile boolean closed;
    private volatile Panel panel = Panel.LIT;
    private PanelController controller;
    private PowerManager.WakeLock interactive;
    private long deadline;
    private String detail = "等待第一帧";
    private boolean hasPicture;
    private long waitForLandscapeUntil;
    private boolean landscapeConfirmed;

    MirrorRide(Context context, Intent grant, boolean rootCapture, boolean trial, boolean fromTile, Listener listener) throws IOException {
        this.context = context;
        this.trial = trial;
        this.rootCapture = rootCapture;
        this.listener = listener;
        landscapeRotation = fromTile ? chooseLandscapeRotation() : -1;
        power = context.getSystemService(PowerManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        if (!unlocked()) throw new IOException("请先解锁手机，再开始共享高德");
        current = new Segment(grant);
        if (rootCapture) detail = "等待系统录屏首帧；首次使用请允许 root";
        main.post(checkSharing);
    }

    private final class Segment {
        final long pauseId;
        final RootScreenSource recorder;
        final MediaProjection projection;
        final MediaProjection.Callback callback;
        volatile boolean lockObserved;
        volatile boolean pictureSent;

        Segment(long pauseId) {
            this.pauseId = pauseId;
            recorder = null;
            projection = null;
            callback = null;
        }
        Segment(Intent grant) throws IOException {
            pauseId = 0;
            recorder = rootCapture ? new RootScreenSource(context, () -> observedLock(this), landscapeRotation) : null;
            if (rootCapture) {
                projection = null;
                callback = null;
                return;
            }
            if (grant == null) throw new IOException("请重新选择要共享的画面");
            MediaProjectionManager manager = context.getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(Activity.RESULT_OK, grant);
            if (projection == null) throw new IOException("系统未允许屏幕共享");
            callback = new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (closed || current != Segment.this) return;
                    if (lockObserved || !unlocked()) screenOff();
                    else end("系统已结束屏幕共享");
                }
            };
            try { projection.registerCallback(callback, main); }
            catch (RuntimeException e) { projection.stop(); throw e; }
        }
        void close() {
            if (recorder != null) recorder.close();
            if (projection != null) {
                try { projection.unregisterCallback(callback); }
                finally { projection.stop(); }
            }
        }
    }

    private boolean unlocked() { return power.isInteractive() && !keyguard.isKeyguardLocked(); }
    private final Runnable checkSharing = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (rootCapture && !RideService.shareNoticeVisible(context)) { end("运行通知已关闭，整屏共享已停止"); return; }
            if (!unlocked()) screenOff();
            else if (landscapeConfirmed && !isLockedLandscape()) {
                end("横屏锁定已失效，已结束投屏并请求恢复面板"); return;
            }
            if (!closed) main.postDelayed(this, 1500);
        }
    };
    boolean panelDark() { return panel == Panel.DARK; }
    Panel phase() { return panel; }
    boolean mayToggle() { return hasPicture && !closed && !pausedForLock() && (landscapeRotation < 0 || landscapeConfirmed); }
    boolean usesRootCapture() { return rootCapture; }
    boolean pausedForLock() { return pauseId() != 0; }
    long pauseId() { Segment source = current; return source == null ? 0 : source.pauseId; }

    // A worker can see the lock before the main thread receives ACTION_SCREEN_OFF.
    // Permanently fence this capture even if the phone is unlocked again before the callback.
    private synchronized void observedLock(Segment source) {
        if (closed || current != source || source.lockObserved) return;
        source.lockObserved = true;
        main.post(() -> { if (!closed && current == source) screenOff(); });
    }

    private synchronized void setSegment(Segment next) {
        current = next;
        notifyAll();
    }

    void screenOff() {
        if (closed || pausedForLock()) return;
        if (trial) { end("系统已锁屏，已结束无车验证并请求恢复面板"); return; }
        Segment old = current;
        old.lockObserved = true;
        setSegment(new Segment(++nextPauseId));
        hasPicture = false;
        landscapeConfirmed = false;
        try { old.close(); }
        finally { restore("手机已锁屏，地图已暂停。解锁后可继续共享"); }
    }

    boolean resumeAfterUnlock(Intent freshGrant) throws IOException {
        if (closed || !pausedForLock()) return false;
        if (!unlocked()) throw new IOException("请先解锁手机，再继续共享");
        Segment next = new Segment(freshGrant);
        if (!unlocked()) {
            next.close();
            throw new IOException("手机已再次锁定，请解锁后重试");
        }
        hasPicture = false;
        detail = "正在恢复地图共享，等待首帧";
        setSegment(next);
        listener.panelChanged();
        return true;
    }
    String panelStatus() {
        if (panel == Panel.COUNTDOWN) {
            long seconds = Math.max(0, deadline - SystemClock.elapsedRealtime() + 999) / 1000;
            return seconds + " 秒后关面板 · 现在可返回高德";
        }
        return detail;
    }
    private Display phoneDisplay() {
        return context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    }
    private int chooseLandscapeRotation() throws IOException {
        Display display = phoneDisplay();
        if (display == null) throw new IOException("未找到手机屏幕");
        Point size = new Point();
        display.getRealSize(size);
        int current = display.getRotation();
        if (size.x > size.y) return current;
        return current == Surface.ROTATION_90 || current == Surface.ROTATION_270
                ? Surface.ROTATION_0 : Surface.ROTATION_90;
    }
    private boolean isLockedLandscape() {
        Display display = phoneDisplay();
        if (display == null || display.getRotation() != landscapeRotation) return false;
        Point size = new Point();
        display.getRealSize(size);
        return size.x > size.y;
    }
    private final Runnable awaitLandscape = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (!unlocked()) { screenOff(); return; }
            if (!listener.canDarken()) { end("仪表连接已结束，已取消关面板"); return; }
            if (isLockedLandscape()) {
                landscapeConfirmed = true;
                beginCountdown(TILE_DELAY_MS, true);
            } else if (SystemClock.elapsedRealtime() < waitForLandscapeUntil) {
                main.postDelayed(this, 100);
            } else end("手机未能切换到横屏，未关闭面板");
        }
    };
    void firstPicture(boolean automaticPanel) {
        Segment source = current;
        if (hasPicture || closed || source == null || source.pauseId != 0 || !source.pictureSent) return;
        hasPicture = true;
        if (landscapeRotation >= 0) {
            waitForLandscapeUntil = SystemClock.elapsedRealtime() + ROTATION_SETTLE_MS;
            detail = "首帧已发送，正在确认横屏";
            listener.panelChanged();
            main.post(awaitLandscape);
            return;
        }
        if (automaticPanel) {
            AutoPanel choice = AutoPanel.selected(context);
            if (!listener.canDarken()) { end("仪表连接已结束，已取消关面板"); return; }
            if (choice != AutoPanel.MANUAL) {
                beginCountdown(choice.seconds * 1000L, false);
                return;
            }
        }
        detail = trial ? "已编码原画面，可试关面板 15 秒" : "已有画面发往仪表，确认地图后可关面板";
        listener.panelChanged();
    }
    @Override public void stream(int width, int height, int fps, TestEncoder.Sink sink) throws Exception {
        while (!closed && sink.running()) {
            Segment source = current;
            if (source == null) return;
            TestEncoder.Sink gated = new TestEncoder.Sink() {
                public boolean running() {
                    return !closed && current == source && !source.lockObserved && sink.running();
                }
                public void send(byte[] bytes, boolean picture) throws Exception {
                    if (!running()) return;
                    if (source.pauseId == 0 && !unlocked()) { observedLock(source); return; }
                    if (!running()) return;
                    sink.send(bytes, picture);
                    if (source.pauseId == 0 && picture && !source.pictureSent) {
                        source.pictureSent = true;
                        main.post(() -> { if (current == source) firstPicture(rootCapture && !trial); });
                    }
                }
            };
            try {
                if (source.pauseId != 0) TestEncoder.streamPaused(width, height, fps, gated);
                else if (!unlocked()) observedLock(source);
                else if (source.recorder != null) TestEncoder.streamRoot(source.recorder, width, height, fps, gated);
                else TestEncoder.streamProjection(source.projection, context.getResources().getDisplayMetrics().densityDpi,
                            width, height, fps, gated);
            } catch (Exception failure) {
                if (!closed && source == current && source.pauseId == 0 && !unlocked()) observedLock(source);
                if (!closed && source == current && !source.lockObserved) throw failure;
            }
            synchronized (this) {
                while (!closed && sink.running() && source == current && source.lockObserved) wait(100);
                if (current == source) return;
            }
        }
    }
    void togglePanel() {
        if (!mayToggle()) return;
        if (panel != Panel.LIT) {
            restore("面板已请求恢复，可继续投屏");
            return;
        }
        beginCountdown(COUNTDOWN_MS, false);
    }
    private void beginCountdown(long delayMs, boolean afterTileLandscape) {
        final long confirmedAt = SystemClock.elapsedRealtime();
        if (!unlocked()) { screenOff(); return; }
        PanelController request = new PanelController(context);
        controller = request;
        panel = Panel.AUTHORIZING;
        detail = "请在手机上允许本次 root 面板控制";
        listener.panelChanged();
        panelWorker.execute(() -> {
            try {
                request.prepare();
                main.post(() -> {
                    if (closed || controller != request) return;
                    if (!unlocked()) { screenOff(); return; }
                    if (afterTileLandscape && !isLockedLandscape()) { end("未保持横屏，已取消关面板"); return; }
                    try {
                        // A foreground navigation activity may otherwise reach its normal idle timeout.
                        // This flag does not wake a sleeping device or change lock-screen settings.
                        interactive = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "ZX500RR:MirrorPanel");
                        interactive.acquire();
                        panel = Panel.COUNTDOWN;
                        long now = SystemClock.elapsedRealtime();
                        deadline = (afterTileLandscape ? confirmedAt : now) + delayMs;
                        listener.panelChanged();
                        main.postDelayed(dim, Math.max(0, deadline - now));
                    } catch (RuntimeException e) { panelError(request, e); }
                });
            } catch (Exception e) { main.post(() -> panelError(request, e)); }
        });
    }
    private void darken() {
        PanelController request = controller;
        if (closed || request == null || panel != Panel.COUNTDOWN) return;
        if (!unlocked()) { screenOff(); return; }
        if (!listener.canDarken()) { end("仪表连接已结束，已取消关面板"); return; }
        if (landscapeRotation >= 0 && !isLockedLandscape()) { end("未保持横屏，已取消关面板"); return; }
        panel = Panel.SWITCHING;
        detail = "正在关闭手机面板";
        listener.panelChanged();
        panelWorker.execute(() -> {
            try {
                request.darken();
                main.post(() -> {
                    if (closed || controller != request) return;
                    panel = Panel.DARK;
                    detail = trial ? "面板已关，15 秒后自动结束并恢复" : "手机面板已关，仪表继续共享；按电源键会暂停地图";
                    listener.panelChanged();
                    main.post(checkPanel);
                    if (trial) main.postDelayed(trialEnd, TRIAL_MS);
                });
            } catch (Exception e) { main.post(() -> panelError(request, e)); }
        });
    }
    private final Runnable checkPanel = new Runnable() {
        @Override public void run() {
            if (closed || panel != Panel.DARK) return;
            if (!unlocked()) { screenOff(); return; }
            if (controller == null || !controller.isAlive()) {
                end("面板控制或解锁状态已结束，已请求恢复面板");
                return;
            }
            main.postDelayed(this, 750);
        }
    };
    private void panelError(PanelController request, Exception e) {
        if (!closed && controller == request) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String message = "关面板失败 · " + why;
            restore(message);
            listener.panelFailed(message);
        }
    }
    private void restore(String status) {
        main.removeCallbacks(awaitLandscape);
        main.removeCallbacks(dim);
        main.removeCallbacks(checkPanel);
        main.removeCallbacks(trialEnd);
        if (controller != null) { controller.close(); controller = null; }
        if (interactive != null && interactive.isHeld()) interactive.release();
        interactive = null;
        panel = Panel.LIT;
        detail = status;
        if (!closed) listener.panelChanged();
    }
    private void end(String why) { if (!closed) listener.ended(why); }
    @Override public void close() {
        if (closed) return;
        closed = true;
        Segment old = current;
        setSegment(null);
        main.removeCallbacks(checkSharing);
        restore("");
        try {
            if (old != null) old.close();
        } finally { panelWorker.shutdownNow(); }
    }
}
