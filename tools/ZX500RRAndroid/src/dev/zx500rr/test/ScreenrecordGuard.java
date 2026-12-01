package dev.zx500rr.test;

import android.net.LocalServerSocket;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.DataOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** A private pipe to the app owns the lifetime of this one on-device screenrecord session. */
public final class ScreenrecordGuard {
    static final int MAGIC = 0x5a585234;
    static final int CHUNK = 32768;
    static final int FAILURE = -1;
    private static final int CLIP_SECONDS = 180;
    private static final int LEASE_MS = 7000;
    private volatile boolean stopped;
    private Process recorder;

    public static void main(String[] args) {
        int result = 0;
        ScreenrecordGuard session = new ScreenrecordGuard();
        DataOutputStream wire = new DataOutputStream(System.out);
        try {
            if (android.os.Process.myUid() != 0 || args.length > 1
                    || (args.length == 1 && !args[0].matches("[0-3]")))
                throw new IOException("没有取得本次 Root 授权，或横屏方向无效");
            wire.writeInt(MAGIC);
            wire.flush();
            // The app confirms it is still running and unlocked *after* the root prompt.
            if (command(LEASE_MS) == 'S') {
                Thread lease = new Thread(session::watchParent, "500RR-record-owner");
                lease.setDaemon(true);
                lease.start();
                if (args.length == 0) session.record(wire);
                else session.recordLandscape(wire, Integer.parseInt(args[0]));
            }
        } catch (Exception e) {
            result = 1;
            try {
                wire.writeInt(FAILURE);
                wire.writeUTF(e.getMessage() != null ? e.getMessage() : "手机自带录屏工具未能运行");
                wire.flush();
            } catch (IOException ignored) {}
        } finally {
            session.stopRecorder();
        }
        System.exit(result);
    }

    private void recordLandscape(DataOutputStream wire, int angle) throws Exception {
        LocalServerSocket lease;
        try {
            lease = new LocalServerSocket("dev.zx500rr.test.tile-rotation-lease");
        } catch (IOException busy) {
            throw new IOException("上一次横屏会话尚未清理，请稍候再试", busy);
        }
        try (LocalServerSocket exclusive = lease;
                TileRotation rotation = new TileRotation(ScreenrecordGuard::windowCommand)) {
            rotation.lock(angle, () -> stopped);
            if (!stopped) record(wire);
        }
    }

    private static String windowCommand(String... args) throws IOException {
        String[] command = new String[args.length + 2];
        command[0] = "/system/bin/cmd";
        command[1] = "window";
        System.arraycopy(args, 0, command, 2, args.length);
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (InputStream reply = child.getInputStream()) {
            child.getOutputStream().close();
            if (!child.waitFor(2, TimeUnit.SECONDS) || child.exitValue() != 0)
                throw new IOException("此系统无法执行锁定或恢复旋转：" + args[0]);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = reply.read(buffer)) != -1) {
                if (bytes.size() + count > 1024) throw new IOException("旋转命令返回异常");
                bytes.write(buffer, 0, count);
            }
            String value = new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
            if (args.length > 1 && !value.isEmpty()) throw new IOException("旋转命令未成功");
            return value;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("旋转命令已中断", interrupted);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private static int command(int timeout) throws Exception {
        StructPollfd descriptor = new StructPollfd();
        descriptor.fd = FileDescriptor.in;
        descriptor.events = (short) OsConstants.POLLIN;
        if (Os.poll(new StructPollfd[]{descriptor}, timeout) <= 0 ||
                (descriptor.revents & OsConstants.POLLIN) == 0) return -1;
        byte[] value = new byte[1];
        return Os.read(FileDescriptor.in, value, 0, 1) == 1 ? value[0] : -1;
    }

    private void watchParent() {
        try {
            while (command(LEASE_MS) == 'H') { /* each heartbeat renews the short lease */ }
        } catch (Exception ignored) {
            // A closed pipe, timeout or explicit stop all release the native recorder.
        } finally {
            stopRecorder();
        }
    }

    private synchronized Process start(ProcessBuilder command) throws IOException {
        if (stopped) return null;
        recorder = command.start();
        return recorder;
    }

    private synchronized void stopRecorder() {
        stopped = true;
        if (recorder != null) recorder.destroyForcibly();
    }

    private void record(DataOutputStream wire) throws Exception {
        int longLimit = unlimitedSupported() ? 0 : CLIP_SECONDS;
        // Annex B has no size header for its final NAL. A short first clip gives even a
        // perfectly static screen a definite first-image boundary, then we keep streaming.
        int limit = 2;
        byte[] scratch = new byte[CHUNK];
        while (!stopped) {
            long startedAt = SystemClock.elapsedRealtime();
            // AOSP's ordinary non-secure display and AVC encoder. Its sole output is stdout.
            Process child = start(new ProcessBuilder("/system/bin/screenrecord", "--size", "800x400",
                    "--bit-rate", "4000000", "--time-limit", Integer.toString(limit),
                    "--output-format=h264", "-").redirectError(ProcessBuilder.Redirect.INHERIT));
            if (child == null) return;
            long bytes = 0;
            try (InputStream stream = child.getInputStream()) {
                int n;
                while (!stopped && (n = stream.read(scratch)) != -1) {
                    wire.writeInt(n);
                    wire.write(scratch, 0, n);
                    wire.flush();
                    bytes += n;
                }
                if (stopped) return;
                if (!child.waitFor(3, TimeUnit.SECONDS) || child.exitValue() != 0 || bytes == 0 ||
                        limit == 0 || SystemClock.elapsedRealtime() - startedAt < limit * 1000L - 500)
                    throw new IOException("系统录屏提前结束，请检查此机型对 800×400 H.264 的支持");
                // End this complete Annex B stream before starting the next codec configuration.
                wire.writeInt(0);
                wire.flush();
                limit = longLimit;
            } finally {
                synchronized (this) {
                    if (child.isAlive()) child.destroyForcibly();
                    recorder = null;
                }
            }
        }
    }

    private boolean unlimitedSupported() throws Exception {
        Process help = start(new ProcessBuilder("/system/bin/screenrecord", "--help").redirectErrorStream(true));
        if (help == null) return false;
        try (InputStream stream = help.getInputStream()) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int n;
            while (text.size() < 16 * 1024 && (n = stream.read(buffer)) != -1) text.write(buffer, 0, n);
            String usage = new String(text.toByteArray(), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            int option = usage.indexOf("--time-limit");
            if (option < 0) return false;
            int next = usage.indexOf("\n--", option + 2);
            String description = usage.substring(option, next < 0 ? usage.length() : next);
            return description.contains("set to 0");
        } finally {
            synchronized (this) {
                if (help.isAlive()) help.destroyForcibly();
                recorder = null;
            }
        }
    }
}
