package dev.zx500rr.test;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One user-approved projection. All panel state changes are serialized on the main looper. */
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
    static final long COUNTDOWN_MS = 8000, TRIAL_MS = 15000;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService panelWorker = Executors.newSingleThreadExecutor();
    private final Listener listener;
    private final MediaProjection projection;
    private final RootScreenSource rootSource;
    private final boolean trial;
    private final PowerManager power;
    private final KeyguardManager keyguard;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() { end("系统已结束屏幕共享"); }
    };
    private final Runnable dim = this::darken;
    private final Runnable trialEnd = () -> end("无车试关已结束，已请求恢复面板");
    private volatile boolean closed;
    private volatile Panel panel = Panel.LIT;
    private PanelController controller;
    private PowerManager.WakeLock interactive;
    private long deadline;
    private String detail = "等待第一帧";
    private boolean hasPicture;

    MirrorRide(Context context, Intent grant, boolean rootCapture, boolean trial, Listener listener) throws IOException {
        this.context = context;
        this.trial = trial;
        this.listener = listener;
        power = context.getSystemService(PowerManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        if (!unlocked()) throw new IOException("请先解锁手机，再开始共享高德");
        if (rootCapture) {
            projection = null;
            rootSource = new RootScreenSource(context);
            detail = "等待系统录屏首帧；首次使用请允许 root";
            main.post(checkSharing);
            return;
        }
        rootSource = null;
        if (grant == null) throw new IOException("请重新选择要共享的画面");
        MediaProjectionManager manager = context.getSystemService(MediaProjectionManager.class);
        projection = manager.getMediaProjection(Activity.RESULT_OK, grant);
        if (projection == null) throw new IOException("系统未允许屏幕共享");
        try { projection.registerCallback(callback, main); }
        catch (RuntimeException e) { projection.stop(); throw e; }
    }

    private boolean unlocked() { return power.isInteractive() && !keyguard.isKeyguardLocked(); }
    private final Runnable checkSharing = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (!unlocked()) { end("手机已锁定，已结束整屏共享"); return; }
            if (!RideService.shareNoticeVisible(context)) { end("运行通知已关闭，整屏共享已停止"); return; }
            main.postDelayed(this, 1500);
        }
    };
    boolean panelDark() { return panel == Panel.DARK; }
    Panel phase() { return panel; }
    boolean mayToggle() { return hasPicture && !closed; }
    String panelStatus() {
        if (panel == Panel.COUNTDOWN) {
            long seconds = Math.max(0, deadline - SystemClock.elapsedRealtime() + 999) / 1000;
            return seconds + " 秒后关面板 · 现在可返回高德";
        }
        return detail;
    }
    void firstPicture(boolean fromTile) {
        if (hasPicture || closed) return;
        hasPicture = true;
        if (fromTile) {
            AutoPanel choice = AutoPanel.selected(context);
            if (!listener.canDarken()) { end("仪表连接已结束，已取消关面板"); return; }
            if (choice != AutoPanel.MANUAL) {
                beginCountdown(choice.seconds * 1000L);
                return;
            }
        }
        detail = trial ? "已编码原画面，可试关面板 15 秒" : "已有画面发往仪表，确认地图后可关面板";
        listener.panelChanged();
    }
    @Override public void stream(int width, int height, int fps, TestEncoder.Sink sink) throws Exception {
        if (closed) return;
        if (rootSource != null) {
            if (!unlocked()) throw new IOException("手机已锁定，无法开始整屏共享");
            TestEncoder.streamRoot(rootSource, width, height, fps, sink);
        } else TestEncoder.streamProjection(projection, context.getResources().getDisplayMetrics().densityDpi,
                width, height, fps, sink);
    }
    void togglePanel() {
        if (!mayToggle()) return;
        if (panel != Panel.LIT) {
            restore("面板已请求恢复，可继续投屏");
            return;
        }
        beginCountdown(COUNTDOWN_MS);
    }
    private void beginCountdown(long delayMs) {
        if (!unlocked()) { end("手机已锁定，请解锁后重新开始"); return; }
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
                    if (!unlocked()) { end("手机已锁定，已取消关面板"); return; }
                    try {
                        // A foreground navigation activity may otherwise reach its normal idle timeout.
                        // This flag does not wake a sleeping device or change lock-screen settings.
                        interactive = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "ZX500RR:MirrorPanel");
                        interactive.acquire();
                        panel = Panel.COUNTDOWN;
                        deadline = SystemClock.elapsedRealtime() + delayMs;
                        listener.panelChanged();
                        main.postDelayed(dim, delayMs);
                    } catch (RuntimeException e) { panelError(request, e); }
                });
            } catch (Exception e) { main.post(() -> panelError(request, e)); }
        });
    }
    private void darken() {
        PanelController request = controller;
        if (closed || request == null || panel != Panel.COUNTDOWN) return;
        if (!unlocked()) { end("系统已锁屏，已取消关面板"); return; }
        if (!listener.canDarken()) { end("仪表连接已结束，已取消关面板"); return; }
        panel = Panel.SWITCHING;
        detail = "正在关闭手机面板";
        listener.panelChanged();
        panelWorker.execute(() -> {
            try {
                request.darken();
                main.post(() -> {
                    if (closed || controller != request) return;
                    panel = Panel.DARK;
                    detail = trial ? "面板已关，15 秒后自动结束并恢复" : "面板已关，按实体电源键可结束并恢复";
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
            if (!unlocked() || controller == null || !controller.isAlive()) {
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
        main.removeCallbacks(checkSharing);
        restore("");
        try {
            if (rootSource != null) rootSource.close();
            if (projection != null) {
                try { projection.unregisterCallback(callback); }
                finally { projection.stop(); }
            }
        } finally { panelWorker.shutdownNow(); }
    }
}
