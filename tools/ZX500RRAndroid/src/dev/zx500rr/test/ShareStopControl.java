package dev.zx500rr.test;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;

/** Owns the optional stop button and landscape orientation request for a sharing session. */
final class ShareStopControl implements AutoCloseable {
    static final String PREFERENCE = "floatingStopButton";
    static final String LANDSCAPE_PREFERENCE = "landscapeDuringShare";
    private static final String CORNER_PREFERENCE = "floatingStopGravity";
    private enum Corner {
        TOP_RIGHT("右上角", Gravity.TOP | Gravity.RIGHT),
        TOP_LEFT("左上角", Gravity.TOP | Gravity.LEFT),
        BOTTOM_RIGHT("右下角", Gravity.BOTTOM | Gravity.RIGHT),
        BOTTOM_LEFT("左下角", Gravity.BOTTOM | Gravity.LEFT);

        final String label;
        final int gravity;

        Corner(String label, int gravity) {
            this.label = label;
            this.gravity = gravity;
        }
    }

    static String[] cornerLabels() {
        Corner[] corners = Corner.values();
        String[] labels = new String[corners.length];
        for (int i = 0; i < corners.length; i++) labels[i] = corners[i].label;
        return labels;
    }

    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(MainActivity.class.getSimpleName(), Context.MODE_PRIVATE);
    }

    static int selectedCorner(Context context) {
        int gravity = settings(context).getInt(CORNER_PREFERENCE, Corner.TOP_RIGHT.gravity);
        for (Corner corner : Corner.values()) {
            if (corner.gravity == gravity) return corner.ordinal();
        }
        return Corner.TOP_RIGHT.ordinal();
    }

    static void selectCorner(Context context, int index) {
        Corner corner = Corner.values()[index];
        settings(context).edit().putInt(CORNER_PREFERENCE, corner.gravity).apply();
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AppOpsManager ops;
    private final AppOpsManager.OnOpChangedListener watcher;
    private WindowManager windows;
    private View overlay;
    private boolean watching;

    ShareStopControl(Context context) {
        this(context, null);
    }

    ShareStopControl(Context context, Runnable onPermissionLost) {
        this.context = context;
        ops = context.getSystemService(AppOpsManager.class);
        watcher = (op, pkg) -> main.post(() -> {
            if (overlay != null && !Settings.canDrawOverlays(context)) {
                close();
                if (onPermissionLost != null) onPermissionLost.run();
            }
        });
    }

    boolean show(Runnable stop, boolean landscape) {
        close();
        if (stop == null && !landscape) return false;
        if (!Settings.canDrawOverlays(context))
            throw new IllegalStateException("请允许「500RR 路书」显示在其他应用的上层");
        int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        Context windowContext = context;
        if (Build.VERSION.SDK_INT >= 30) {
            Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) throw new IllegalStateException("找不到主屏幕");
            windowContext = context.createDisplayContext(display).createWindowContext(type, null);
        }
        windows = windowContext.getSystemService(WindowManager.class);
        int size = stop == null ? 1 : WindowManager.LayoutParams.WRAP_CONTENT;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if (stop == null) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                size, size, type, flags, PixelFormat.TRANSLUCENT);
        if (landscape) layout.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        View view;
        if (stop == null) {
            view = new View(windowContext);
            view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            layout.gravity = Gravity.TOP | Gravity.LEFT;
            layout.setTitle("500RR 投屏横屏");
        } else {
            view = stopButton(windowContext, stop);
            layout.gravity = Corner.values()[selectedCorner(context)].gravity;
            int inset = Math.round(4 * windowContext.getResources().getDisplayMetrics().density);
            layout.x = inset;
            layout.y = inset;
            layout.setTitle("500RR 结束投屏");
        }
        ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, context.getPackageName(), watcher);
        watching = true;
        try {
            windows.addView(view, layout);
            overlay = view;
            return true;
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private Button stopButton(Context windowContext, Runnable stop) {
        float density = windowContext.getResources().getDisplayMetrics().density;
        Button view = new Button(new ContextThemeWrapper(windowContext, android.R.style.Theme_Material_Light));
        view.setText("结束");
        view.setContentDescription("结束 500RR 整屏共享");
        view.setAllCaps(false);
        view.setTextSize(14);
        view.setTextColor(0xffffffff);
        view.setBackgroundTintList(ColorStateList.valueOf(0xff006b59));
        view.setMinimumWidth(Math.round(48 * density));
        view.setMinWidth(Math.round(48 * density));
        view.setMinimumHeight(Math.round(48 * density));
        view.setMinHeight(Math.round(48 * density));
        view.setPadding(Math.round(8 * density), 0, Math.round(8 * density), 0);
        view.setOnClickListener(v -> stop.run());
        return view;
    }

    @Override public void close() {
        if (watching) {
            watching = false;
            ops.stopWatchingMode(watcher);
        }
        if (overlay != null) {
            View old = overlay;
            overlay = null;
            old.setOnClickListener(null);
            try { windows.removeViewImmediate(old); }
            catch (IllegalArgumentException ignored) { /* The system already removed the window. */ }
        }
    }
}
