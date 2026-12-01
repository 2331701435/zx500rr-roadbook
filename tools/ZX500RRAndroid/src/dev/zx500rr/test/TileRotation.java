package dev.zx500rr.test;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Session-owned rotation override. The root recorder releases it even if its parent exits. */
final class TileRotation implements AutoCloseable {
    interface WindowCommand { String run(String... args) throws IOException; }

    private final WindowCommand window;
    private final String previousRotation;
    private final String previousFixed;
    private boolean rotationChanged, fixedChanged;

    TileRotation(WindowCommand window) throws IOException {
        this.window = window;
        previousRotation = window.run("user-rotation");
        previousFixed = window.run("fixed-to-user-rotation");
        if (!("free".equals(previousRotation) || previousRotation.matches("lock [0-3]"))
                || !previousFixed.matches("default|disabled|enabled|enabled_if_no_auto_rotation")) {
            throw new IOException("系统无法读取原旋转设置，未锁定横屏");
        }
    }

    void lock(int angle, BooleanSupplier cancelled) throws IOException {
        if (angle < 0 || angle > 3) throw new IOException("无效的横屏方向");
        if (cancelled.getAsBoolean()) return;
        if (!previousRotation.equals("lock " + angle)) {
            rotationChanged = true;
            window.run("user-rotation", "lock", Integer.toString(angle));
        }
        if (cancelled.getAsBoolean()) return;
        if (!"enabled".equals(previousFixed)) {
            fixedChanged = true;
            window.run("fixed-to-user-rotation", "enabled");
        }
        // On the default display Android applies Settings changes via an async observer.
        for (int attempt = 0; attempt < 8; attempt++) {
            if (cancelled.getAsBoolean()) return;
            if (("lock " + angle).equals(window.run("user-rotation"))
                    && "enabled".equals(window.run("fixed-to-user-rotation"))) return;
            try { Thread.sleep(100); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待横屏锁定已中断", interrupted);
            }
        }
        throw new IOException("系统未确认横屏锁定，未关闭面板");
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        if (fixedChanged) {
            try {
                window.run("fixed-to-user-rotation", previousFixed);
                fixedChanged = false;
            } catch (IOException e) { failure = e; }
        }
        if (rotationChanged) {
            try {
                if ("free".equals(previousRotation)) window.run("user-rotation", "free");
                else window.run("user-rotation", "lock", previousRotation.substring(5));
                rotationChanged = false;
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }
}
