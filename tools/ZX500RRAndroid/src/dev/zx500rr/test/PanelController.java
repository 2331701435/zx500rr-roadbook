package dev.zx500rr.test;

import android.content.Context;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** A single session controlling the physical phone panel, independent of the video capture. */
final class PanelController implements AutoCloseable {
    private final String apk;
    private Process process;
    private boolean ready;
    private boolean dark;
    private boolean closed;
    private boolean ended;
    private boolean darkRequested;
    private boolean restored;
    private String error;

    PanelController(Context context) {
        apk = context.getApplicationInfo().sourceDir;
    }

    private Process launch(boolean restoreOnly) throws IOException {
        // Run only the installed APK. No downloaded or app-writable executable is involved.
        String command = "export CLASSPATH='" + apk.replace("'", "'\\''")
                + "'\nexec /system/bin/app_process /system/bin " + PanelGuard.class.getName()
                + (restoreOnly ? " restore" : "");
        return new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
    }

    /** May show the root manager dialog. Does not change the display. Call on a worker. */
    synchronized void prepare() throws IOException {
        if (closed || process != null) throw new IOException("面板控制已取消或已经启动");
        process = launch(false);
        new Thread(this::readReplies, "500RR-panel-replies").start();
        try {
            await(false, 45000);
            new Thread(this::sendHeartbeats, "500RR-panel-heartbeat").start();
        } catch (IOException failure) {
            close();
            throw failure;
        }
    }

    /** Call on a worker after the countdown. The guardian confirms the actual power-mode call. */
    synchronized void darken() throws IOException {
        if (!isAlive()) throw new IOException("面板控制未就绪");
        if (dark) return;
        try {
            darkRequested = true;
            send('D');
            await(true, 4000);
        } catch (IOException failure) {
            close();
            throw failure;
        }
    }

    synchronized boolean isAlive() {
        return ready && !closed && !ended && error == null && process.isAlive();
    }

    private void await(boolean wantDark, long timeout) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        while (!closed && !ended && error == null && !(wantDark ? dark : ready)) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw new IOException("面板控制等待超时");
            try {
                wait(remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("面板控制已取消", interrupted);
            }
        }
        if (error != null) throw new IOException(error);
        if (closed) throw new IOException("面板控制已取消");
        if (ended) throw new IOException("未获得 Root 授权，或系统不支持此面板接口");
    }

    private void send(int value) throws IOException {
        OutputStream pipe = process.getOutputStream();
        pipe.write(value);
        pipe.flush();
    }

    private synchronized void sendHeartbeats() {
        try {
            while (isAlive()) {
                send('H');
                wait(2000);
            }
        } catch (IOException | InterruptedException failure) {
            close();
        }
    }

    private void readReplies() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                synchronized (this) {
                    if ("PANEL READY".equals(line)) ready = true;
                    else if ("PANEL DARK".equals(line)) dark = true;
                    else if ("PANEL RELEASED".equals(line)) restored = true;
                    else if (line.startsWith("PANEL ERROR ")) error = line.substring(12);
                    notifyAll();
                }
            }
        } catch (IOException ignored) {
            // The separate guardian also restores on EOF or missing heartbeats.
        } finally {
            boolean rescue;
            synchronized (this) {
                ended = true;
                rescue = darkRequested && !restored;
                notifyAll();
            }
            try { process.getOutputStream().close(); } catch (IOException ignored) {}
            // If the privileged process itself was killed, request a single restoration.
            // An active guardian in another session owns the exclusive lease and rejects it.
            if (rescue) {
                try {
                    Process recovery = launch(true);
                    recovery.getOutputStream().close();
                    try (BufferedReader log = new BufferedReader(new InputStreamReader(recovery.getInputStream(),
                            StandardCharsets.UTF_8))) {
                        while (log.readLine() != null) { /* drain until recovery exits */ }
                    }
                } catch (IOException ignored) {}
            }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        notifyAll();
        if (process == null || ended) return;
        if (!ready && !darkRequested) {
            process.destroy();
            return;
        }
        try {
            send('X');
        } catch (IOException ignored) {
            // Silence on this pipe makes the guard release without our cooperation.
        }
    }
}
