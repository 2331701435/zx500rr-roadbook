package dev.zx500rr.test;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.opengl.*;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;

/** A display-independent, recordable EGL window. All graphics objects belong to the sender thread. */
final class DashSurface implements AutoCloseable {
    private static final int BG = 0xff0c161d, PANEL = 0xff172831, INK = 0xfff2f7f5;
    private static final int TEAL = 0xff58e6cb, SUBTLE = 0xffadc1c5, GOLD = 0xffffcc60;
    private final int width, height;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final FloatBuffer vertices;
    private final Bitmap bitmap;
    private final Canvas canvas;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private int texture, program;
    private boolean uploaded;
    private String clock = "";
    private long shownSecond = -1;
    private GuideFrame drawnGuide;
    private Speedometer drawnSpeedometer;
    private final StreetMapRenderer streetMap = new StreetMapRenderer();
    private StaticLayout noticeTitle, noticeDetail;

    DashSurface(Surface target, int width, int height) {
        this.width = width;
        this.height = height;
        bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(bitmap);
        canvas.scale(width / 800f, height / 400f);
        vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        // GLES screen origin is bottom-left. Row zero of our bitmap must appear at the top.
        vertices.put(new float[]{-1,-1,0,1, 1,-1,1,1, -1,1,0,0, 1,1,1,0});
        try { initialize(target); } catch (RuntimeException e) { close(); throw e; }
    }

    private void initialize(Surface target) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] versions = new int[2];
        require(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, versions, 0, versions, 1), "EGL 初始化");
        int[] attrs = {EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT, EGL14.EGL_RED_SIZE,8,
                EGL14.EGL_GREEN_SIZE,8, EGL14.EGL_BLUE_SIZE,8, EGL14.EGL_ALPHA_SIZE,8,
                0x3142,1, EGL14.EGL_NONE}; // EGL_RECORDABLE_ANDROID
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        require(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0, "EGL 编码配置");
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        require(context != EGL14.EGL_NO_CONTEXT, "EGL 上下文");
        window = EGL14.eglCreateWindowSurface(display, configs[0], target, new int[]{EGL14.EGL_NONE}, 0);
        require(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context), "EGL 输入表面");
        int vertex = shader(GLES20.GL_VERTEX_SHADER,
                "attribute vec2 pos,uv;varying vec2 point;void main(){point=uv;gl_Position=vec4(pos,0.,1.);}");
        int fragment = shader(GLES20.GL_FRAGMENT_SHADER,
                "precision mediump float;varying vec2 point;uniform sampler2D frame;void main(){gl_FragColor=texture2D(frame,point);}");
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        require(ok[0] != 0, "着色器链接");
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "frame"), 0);
        int pos = GLES20.glGetAttribLocation(program, "pos");
        int uv = GLES20.glGetAttribLocation(program, "uv");
        // Client arrays stay alive via the member buffer. Android's binding snapshots the pointer position.
        vertices.position(0);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, vertices);
        vertices.position(2);
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, vertices);
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glEnableVertexAttribArray(uv);
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        texture = names[0];
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glViewport(0, 0, width, height);
        require(GLES20.glGetError() == GLES20.GL_NO_ERROR, "编码纹理初始化");
    }

    private static int shader(int kind, String source) {
        int shader = GLES20.glCreateShader(kind);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        require(ok[0] != 0, "着色器编译");
        return shader;
    }

    void render(long elapsedMs, long frame, long presentationNanos) {
        long sec = elapsedMs / 1000;
        boolean secondChanged = shownSecond != sec;
        if (secondChanged) {
            shownSecond = sec;
            clock = String.format(Locale.ROOT, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60);
        }
        GuideFrame guide = GuideFrame.current();
        boolean navigation = guide != null && guide.navigation;
        Speedometer speed = RideService.speedometer;
        if (!uploaded || speed != drawnSpeedometer || secondChanged
                || (speed == null && (!navigation || guide != drawnGuide))) {
            canvas.drawColor(BG);
            RideMap map = RideMap.current;
            if (speed != null) {
                // The bitmap Canvas already uses the 800 x 400 instrument coordinate system.
                speed.draw(canvas, 800, 400);
            } else if (map != null) {
                if (!map.draw(streetMap, canvas, null, true)) drawGuide(guide);
            } else if (!navigation) drawTest(elapsedMs, frame);
            else if (guide.textOnly) drawNotice(guide);
            else drawGuide(guide);
            if (uploaded) GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap);
            else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
                uploaded = true;
            }
            drawnGuide = guide;
            drawnSpeedometer = speed;
        }
        present(presentationNanos);
    }

    // Each pause starts a fresh encoder and texture. The card has no screen or navigation input.
    void renderPaused(long presentationNanos) {
        if (!uploaded) {
            canvas.drawColor(BG);
            text("投屏已暂停", 46, 192, 66, INK, true, 710);
            text("解锁手机后，点「继续共享」", 48, 270, 31, SUBTLE, false, 704);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
            uploaded = true;
        }
        present(presentationNanos);
    }

    private void present(long presentationNanos) {
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        require(GLES20.glGetError() == GLES20.GL_NO_ERROR, "绘制编码画面");
        require(EGLExt.eglPresentationTimeANDROID(display, window, presentationNanos)
                && EGL14.eglSwapBuffers(display, window), "提交编码画面");
    }

    private void drawTest(long elapsedMs, long frame) {
        text("ZX500RR", 36, 60, 32, TEAL, true, 350);
        text("仪表动态测试", 36, 117, 36, INK, true, 700);
        text(clock, 32, 246, 97, INK, true, 708);
        text("帧  " + frame, 38, 302, 31, SUBTLE, false, 720);
        paint.setColor(PANEL);
        canvas.drawRoundRect(38, 337, 762, 365, 14, 14, paint);
        float travel = ((elapsedMs % 4000) / 2000f);
        float left = 38 + 590 * (travel <= 1 ? travel : 2 - travel);
        paint.setColor(GOLD);
        canvas.drawRoundRect(left, 337, left + 134, 365, 14, 14, paint);
    }

    private void drawGuide(GuideFrame guide) {
        text("ZX500RR  ·  路书导航", 29, 47, 24, TEAL, true, 417);
        text(guide.title, 29, 114, 39, INK, true, 412);
        text(guide.distance, 27, 206, 63, INK, true, 416);
        text(guide.detail, 30, 269, 25, SUBTLE, false, 414);
        text(clock, 30, 368, 25, SUBTLE, false, 392);
        paint.setColor(PANEL);
        canvas.drawRoundRect(462, 22, 778, 378, 22, 22, paint);
        canvas.save();
        canvas.clipRect(475, 34, 765, 366);
        float[] xy = guide.routeXY;
        if (xy != null && xy.length >= 4) {
            path.reset();
            boolean started = false;
            for (int i = 0; i + 1 < xy.length; i += 2) {
                float x = 620 + xy[i] * 138, y = 202 + xy[i + 1] * 154;
                if (!Float.isFinite(x) || !Float.isFinite(y)) { started = false; continue; }
                if (started) path.lineTo(x, y); else { path.moveTo(x, y); started = true; }
            }
            paint.setColor(TEAL);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(6);
            paint.setStrokeJoin(Paint.Join.ROUND);
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        if (Float.isFinite(guide.turn)) {
            canvas.translate(620, 202);
            canvas.rotate(guide.turn);
            path.reset();
            path.moveTo(0, -27);
            path.lineTo(17, 16);
            path.lineTo(0, 9);
            path.lineTo(-17, 16);
            path.close();
            paint.setColor(GOLD);
            canvas.drawPath(path, paint);
        } else if (xy != null && xy.length > 0) {
            paint.setColor(GOLD);
            canvas.drawCircle(620, 202, 8, paint);
        }
        canvas.restore();
    }

    private void drawNotice(GuideFrame guide) {
        text(guide.distance, 36, 52, 29, TEAL, true, 540);
        text(clock, 616, 51, 26, SUBTLE, false, 155);
        if (guide != drawnGuide || noticeTitle == null) {
            noticeTitle = noticeBlock(guide.title, 47, INK, true, 2);
            noticeDetail = noticeBlock(guide.detail, 34, SUBTLE, false, 3);
        }
        canvas.save();
        canvas.clipRect(36, 79, 764, 384);
        canvas.translate(36, 83);
        if (!TextUtils.isEmpty(guide.title)) {
            noticeTitle.draw(canvas);
            canvas.translate(0, noticeTitle.getHeight() + 20);
        }
        noticeDetail.draw(canvas);
        canvas.restore();
    }

    private static StaticLayout noticeBlock(String text, float size, int color, boolean bold, int maxLines) {
        String value = text == null ? "" : text;
        TextPaint style = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        style.setTextSize(size);
        style.setColor(color);
        style.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        return StaticLayout.Builder.obtain(value, 0, value.length(), style, 728)
                .setMaxLines(maxLines).setIncludePad(false).setEllipsize(TextUtils.TruncateAt.END)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).build();
    }

    private void text(String value, float x, float y, float size, int color, boolean bold, int width) {
        if (value == null || value.isEmpty()) return;
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        if (paint.measureText(value) > width) {
            int length = paint.breakText(value, true, width - paint.measureText("…"), null);
            if (length > 0 && Character.isHighSurrogate(value.charAt(length - 1))) length--;
            value = value.substring(0, length) + "…";
        }
        canvas.drawText(value, x, y, paint);
    }

    private static void require(boolean ok, String label) {
        if (!ok) throw new IllegalStateException(label + "失败");
    }

    @Override public void close() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (context != EGL14.EGL_NO_CONTEXT && EGL14.eglGetCurrentContext().equals(context)) {
                if (texture != 0) GLES20.glDeleteTextures(1, new int[]{texture}, 0);
                if (program != 0) GLES20.glDeleteProgram(program);
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            }
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
            EGL14.eglReleaseThread();
            display = EGL14.EGL_NO_DISPLAY;
        }
        bitmap.recycle();
    }
}
