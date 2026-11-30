package dev.zx500rr.test;

import android.net.LocalServerSocket;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Single-purpose, parent-pipe controlled entry point of the installed APK, run via app_process. */
public final class PanelGuard {
    private static final int LEASE_MS = 8000;
    private static final int OFF = 0;
    private static final int NORMAL = 2;

    public static void main(String[] args) {
        int status = 0;
        try {
            if (Process.myUid() != 0) throw new IOException("未获得 Root 授权");
            run(args.length == 1 && "restore".equals(args[0]));
        } catch (Throwable failure) {
            status = 1;
            Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            String message = cause instanceof IOException ? cause.getMessage()
                    : "本机不支持此面板控制（" + cause.getClass().getSimpleName() + "）";
            reply("ERROR " + message);
        }
        // Finish this standalone VM while its platform class loaders are still live.
        System.exit(status);
    }

    private static void run(boolean recoveryOnly) throws Exception {
        // Binding without accepting connections gives all helper processes one exclusive lease.
        LocalServerSocket lease;
        try {
            lease = new LocalServerSocket("dev.zx500rr.test.physical-panel-lease");
        } catch (IOException busy) {
            throw new IOException("上一次面板会话尚未结束", busy);
        }
        try {
            PhysicalPanel panel = new PhysicalPanel();
            if (recoveryOnly) {
                panel.restoreIfAwake();
                return;
            }
            if (!panel.isInteractive()) throw new IOException("请先在手机上解锁并亮屏");
            Thread hook = new Thread(() -> {
                try { panel.release(); } catch (Exception ignored) {}
            }, "500RR-panel-cleanup");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                reply("READY");
                watch(panel);
            } finally {
                panel.release();
                reply("RELEASED");
                Runtime.getRuntime().removeShutdownHook(hook);
            }
        } finally {
            lease.close();
        }
    }

    private static void watch(PhysicalPanel panel) throws Exception {
        StructPollfd pipe = new StructPollfd();
        pipe.fd = FileDescriptor.in;
        pipe.events = (short) OsConstants.POLLIN;
        StructPollfd[] descriptors = {pipe};
        byte[] commands = new byte[32];
        long deadline = SystemClock.elapsedRealtime() + LEASE_MS;
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0 || Os.poll(descriptors, (int) remaining) == 0) return;
            if ((pipe.revents & (OsConstants.POLLHUP | OsConstants.POLLERR | OsConstants.POLLNVAL)) != 0) return;
            int count = Os.read(FileDescriptor.in, commands, 0, commands.length);
            if (count == 0) return;
            for (int i = 0; i < count; i++) {
                if (commands[i] == 'H') {
                    deadline = SystemClock.elapsedRealtime() + LEASE_MS;
                } else if (commands[i] == 'D') {
                    panel.darken();
                    reply("DARK");
                } else {
                    return;
                }
            }
        }
    }

    private static void reply(String message) {
        System.out.println("PANEL " + message);
        System.out.flush();
    }

    private static final class PhysicalPanel {
        private static Class<?> displayControl;
        private final Method setPowerMode;
        private final IBinder token;
        private final Object power;
        private final Method interactive;
        private boolean assigned;

        PhysicalPanel() throws Exception {
            Class<?> surface = Class.forName("android.view.SurfaceControl");
            setPowerMode = surface.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            token = internalDisplay(surface);
            if (token == null) throw new IOException("未找到手机内置面板");

            Class<?> services = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) services.getMethod("getService", String.class).invoke(null, "power");
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            power = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            Class<?> api = Class.forName("android.os.IPowerManager");
            Method selected;
            try {
                selected = api.getMethod("isDisplayInteractive", int.class);
            } catch (NoSuchMethodException legacy) {
                selected = api.getMethod("isInteractive");
            }
            interactive = selected;
        }

        boolean isInteractive() throws Exception {
            if (interactive.getParameterTypes().length == 0) return (Boolean) interactive.invoke(power);
            return (Boolean) interactive.invoke(power, 0);
        }

        synchronized void darken() throws Exception {
            if (assigned) return;
            if (!isInteractive()) throw new IOException("手机已锁屏或进入休眠，未关闭面板");
            // Arm cleanup before calling the compositor in case the call fails partway.
            assigned = true;
            setPowerMode.invoke(null, token, OFF);
        }

        synchronized void release() throws Exception {
            if (assigned) restoreIfAwake();
            assigned = false;
        }

        void restoreIfAwake() throws Exception {
            // If the system actually slept, its next ordinary wake owns the physical display.
            // Releasing the lease must not wake or unlock a sleeping device.
            if (isInteractive()) setPowerMode.invoke(null, token, NORMAL);
        }

        private static IBinder internalDisplay(Class<?> surface) throws Exception {
            if (Build.VERSION.SDK_INT < 29) {
                return (IBinder) surface.getMethod("getBuiltInDisplay", int.class).invoke(null, 0);
            }
            try {
                return (IBinder) surface.getMethod("getInternalDisplayToken").invoke(null);
            } catch (NoSuchMethodException absent) {
                // New releases moved physical display enumeration into the system-server classpath.
                Class<?> enumeration = surface;
                try {
                    surface.getMethod("getPhysicalDisplayIds");
                } catch (NoSuchMethodException moved) {
                    enumeration = loadDisplayControl();
                }
                long[] ids = (long[]) enumeration.getMethod("getPhysicalDisplayIds").invoke(null);
                if (ids == null || ids.length != 1) {
                    throw new IOException("不能唯一确定内置面板，请断开其他显示器");
                }
                return (IBinder) enumeration.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
            }
        }

        // Android's platform class and JNI library must use the same class-loader namespace.
        // See Genymobile/scrcpy's DisplayControl wrapper for the platform ABI.
        private static Class<?> loadDisplayControl() throws Exception {
            String framework = Os.getenv("SYSTEMSERVERCLASSPATH");
            if (framework == null || framework.isEmpty()) framework = "/system/framework/services.jar";
            Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = factory.getMethod("createClassLoader", String.class, String.class, String.class,
                    ClassLoader.class, int.class, boolean.class, String.class);
            ClassLoader loader = (ClassLoader) create.invoke(null, framework, null, null,
                    ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> display = loader.loadClass("com.android.server.display.DisplayControl");
            Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            load.setAccessible(true);
            load.invoke(Runtime.getRuntime(), display, "android_servers");
            displayControl = display;
            return displayControl;
        }
    }
}
