package dev.zx500rr.test;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/** User-started root capture of the currently unlocked display, with an ephemeral owner lease. */
final class RootScreenSource implements InstrumentSession.VideoSource, AutoCloseable {
    private final String apk;
    private final PowerManager power;
    private final KeyguardManager keyguard;
    private final int landscapeRotation;
    private final Runnable onLocked;
    private boolean used;
    private volatile boolean closed;
    private volatile boolean sawLock;
    private volatile long armedAt;
    private volatile boolean receivedData;
    private volatile String failure;

    RootScreenSource(Context context) {
        this(context, () -> {});
    }

    RootScreenSource(Context context, Runnable onLocked) {
        this(context, onLocked, -1);
    }

    RootScreenSource(Context context, Runnable onLocked, int landscapeRotation) {
        this.landscapeRotation = landscapeRotation;
        apk = context.getApplicationInfo().sourceDir;
        power = context.getSystemService(PowerManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        this.onLocked = onLocked;
    }

    private boolean unlocked() {
        if (sawLock) return false;
        if (power.isInteractive() && !keyguard.isKeyguardLocked()) return true;
        sawLock = true;
        onLocked.run();
        return false;
    }

    @Override public void stream(int width, int height, int fps, TestEncoder.Sink sink) throws Exception {
        if (width != 800 || height != 400 || fps <= 0) throw new IOException("Root 共享的仪表参数不匹配");
        synchronized (this) {
            if (closed || !sink.running()) return;
            if (used) throw new IOException("本次 Root 共享已经使用，请重新开始");
            used = true;
        }
        if (!unlocked()) throw new IOException("解锁手机后才能开始 Root 共享");
        // No executable is copied out to writable storage. Only the guard in our installed APK runs.
        String command = "export CLASSPATH='" + apk.replace("'", "'\\''")
                + "'\nexec /system/bin/app_process /system/bin " + ScreenrecordGuard.class.getName()
                + (landscapeRotation < 0 ? "" : " " + landscapeRotation);
        Process process;
        try { process = new ProcessBuilder("su", "-c", command).start(); }
        catch (IOException e) { throw new IOException("找不到可用的 su，请检查手机的 root 管理器", e); }
        Thread diagnostics = new Thread(() -> drainErrors(process), "500RR-record-diagnostics");
        diagnostics.setDaemon(true);
        diagnostics.start();
        Thread owner = new Thread(() -> supervise(process, sink), "500RR-record-lease");
        owner.setDaemon(true);
        owner.start();
        try (DataInputStream video = new DataInputStream(new BufferedInputStream(process.getInputStream()))) {
            if (video.readInt() != ScreenrecordGuard.MAGIC)
                throw new IOException("未能启动 Root 共享，请检查本次 root 授权");
            if (closed || !sink.running()) return;
            if (!unlocked()) throw new IOException("手机已锁定，已取消共享");
            OutputStream commands = process.getOutputStream();
            commands.write('S');
            commands.flush();
            armedAt = SystemClock.elapsedRealtime();
            byte[] chunk = new byte[ScreenrecordGuard.CHUNK];
            AvcPackets.Output output = (data, picture) -> {
                if (!closed && sink.running() && unlocked()) sink.send(data, picture);
            };
            AnnexBStream parser = new AnnexBStream(output);
            while (!closed && sink.running()) {
                int n = video.readInt();
                if (n == ScreenrecordGuard.FAILURE) throw new IOException(video.readUTF());
                if (n < 0 || n > chunk.length) throw new IOException("Root 录屏数据格式异常");
                if (n == 0) {
                    parser.finish();
                    parser = new AnnexBStream(output);
                } else {
                    video.readFully(chunk, 0, n);
                    receivedData = true;
                    parser.feed(chunk, n);
                }
            }
        } catch (IOException e) {
            if (failure != null) throw new IOException(failure, e);
            if (!closed && sink.running()) {
                if (e instanceof EOFException) throw new IOException(armedAt == 0
                        ? "未取得 Root 授权，请在手机的 root 管理器中检查本应用"
                        : "系统录屏会话已结束", e);
                throw e;
            }
        } finally {
            close();
        }
        if (failure != null) throw new IOException(failure);
    }

    private static void drainErrors(Process process) {
        // Keep platform diagnostics separate from binary video. No screen or root logs are stored.
        try (InputStream errors = process.getErrorStream()) {
            byte[] discard = new byte[1024];
            while (errors.read(discard) != -1) { }
        } catch (IOException ignored) { }
    }

    private void supervise(Process process, TestEncoder.Sink sink) {
        long requestedAt = SystemClock.elapsedRealtime();
        try {
            OutputStream commands = process.getOutputStream();
            while (!closed && sink.running() && process.isAlive()) {
                long now = SystemClock.elapsedRealtime();
                long start = armedAt;
                if (!unlocked()) { failure = "手机已锁定，已结束 Root 共享"; break; }
                if (start == 0 && now - requestedAt > 45000) {
                    failure = "Root 授权等待超时，请检查手机上的授权提示"; break;
                }
                if (start != 0) {
                    if (!receivedData && now - start > 30000) {
                        failure = "系统录屏 30 秒没有输出 H.264，请尝试系统共享模式"; break;
                    }
                    commands.write('H');
                    commands.flush();
                }
                synchronized (this) { if (!closed) wait(600); }
            }
        } catch (IOException ignored) {
            // The video reader reports the guard's error or unexpected exit.
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally {
            try { process.getOutputStream().close(); } catch (IOException ignored) {}
            try {
                if (!process.waitFor(landscapeRotation < 0 ? 2 : 12, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) { process.destroyForcibly(); Thread.currentThread().interrupt(); }
        }
    }

    @Override public synchronized void close() {
        closed = true;
        notifyAll();
    }
}
