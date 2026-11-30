package dev.zx500rr.test;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

final class TestEncoder implements AutoCloseable {
    interface Sink extends AvcPackets.Output {
        boolean running();
    }

    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String TAG = "ZX500RR-Encoder";
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
    private MediaCodec codec;
    private Surface input;
    private DashSurface surface;
    private boolean started;
    private boolean partialConfig;
    private long lastPictureNs;

    static void stream(int width, int height, int fps, Sink sink) throws Exception {
        streamDashboard(width,height,fps,sink,false);
    }

    static void streamPaused(int width, int height, int fps, Sink sink) throws Exception {
        streamDashboard(width,height,fps,sink,true);
    }

    private static void streamDashboard(int width, int height, int fps, Sink sink, boolean paused) throws Exception {
        if (width < 16 || height < 16 || width > 2560 || height > 2560
                || (width & 1) != 0 || (height & 1) != 0 || fps < 1 || fps > 60)
            throw new IOException("仪表编码参数无效");
        if (!sink.running()) return;
        try (TestEncoder encoder = open(width, height, fps, false)) {
            encoder.run(fps, sink, paused);
        }
    }

    /** The service owns the projection and ends it on cancellation, revocation, or disconnect. */
    static void streamProjection(MediaProjection projection, int densityDpi, int width, int height,
                                 int fps, Sink sink) throws Exception {
        if (projection == null || densityDpi <= 0 || width != 800 || height != 400 || fps < 1 || fps > 60)
            throw new IOException("仪表屏幕共享参数无效");
        if (!sink.running()) return;
        try (TestEncoder encoder = open(width, height, fps, true)) {
            encoder.mirror(projection, densityDpi, width, height, sink);
        }
    }

    static void streamRoot(InstrumentSession.VideoSource raw, int width, int height,
                           int fps, Sink sink) throws Exception {
        if (width != 800 || height != 400 || fps < 1 || fps > 60)
            throw new IOException("Root 共享的仪表编码参数无效");
        if (!sink.running()) return;
        try (RootFrameBridge.Input source = new RootFrameBridge.Input(raw, width, height, fps, sink)) {
            if (!source.awaitFirst()) return;
            // Give the OS recorder its preferred encoder first. If hardware slots are now
            // occupied, our existing encoder selection can still try a software encoder.
            try (TestEncoder encoder = open(width, height, fps, true);
                 RootFrameBridge bridge = new RootFrameBridge(encoder.input, width, height, fps)) {
                AvcPackets packets = new AvcPackets(sink);
                bridge.pump(source, () -> encoder.drainOutput(packets, sink, 0), encoder.codec::signalEndOfInputStream);
            }
        }
    }

    private static TestEncoder open(int width, int height, int fps, boolean mirror) throws IOException {
        List<MediaCodecInfo> hardware = new ArrayList<>(), software = new ArrayList<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || (Build.VERSION.SDK_INT >= 29 && info.isAlias())) continue;
            for (String type : info.getSupportedTypes()) {
                if (!MIME.equalsIgnoreCase(type)) continue;
                if (Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly()) software.add(info);
                else hardware.add(info);
                break;
            }
        }
        hardware.addAll(software);
        Throwable lastFailure = null;
        for (MediaCodecInfo candidate : hardware) {
            for (boolean requestHigh : new boolean[]{true, false}) {
                MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                if (mirror && Build.VERSION.SDK_INT >= 29)
                    format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
                if (requestHigh) {
                    if ((long)((width+15)/16) * ((height+15)/16) * fps > 40500) continue;
                    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                    format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel3);
                }
                TestEncoder result = new TestEncoder();
                try {
                    MediaCodecInfo.CodecCapabilities caps = candidate.getCapabilitiesForType(MIME);
                    if (!caps.isFormatSupported(format)) continue;
                    if (caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    result.codec = MediaCodec.createByCodecName(candidate.getName());
                    result.codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    result.input = result.codec.createInputSurface();
                    result.codec.start();
                    result.started = true;
                    if (!mirror) result.surface = new DashSurface(result.input, width, height);
                    Log.i(TAG, "编码器 " + candidate.getName() + " " + width + "×" + height + " " + fps + " fps");
                    return result;
                } catch (IOException | RuntimeException e) {
                    lastFailure = e;
                    result.close();
                    Log.w(TAG, candidate.getName() + " 无法开始 " + format, e);
                }
            }
        }
        throw new IOException("没有可用的 H.264 表面编码器（" + width + "×" + height + "）", lastFailure);
    }

    private void run(int fps, Sink sink, boolean paused) throws Exception {
        AvcPackets packets = new AvcPackets((data, picture) -> {
            if (sink.running()) sink.send(data, picture);
            if (picture) lastPictureNs = SystemClock.elapsedRealtimeNanos();
        });
        long start = SystemClock.elapsedRealtimeNanos(), next = start, frame = 0;
        long period = 1_000_000_000L / fps;
        lastPictureNs = start;
        while (sink.running() && !Thread.currentThread().isInterrupted()) {
            drain(packets, sink, 0);
            long now = SystemClock.elapsedRealtimeNanos();
            if (now < next) {
                LockSupport.parkNanos(Math.min(8_000_000L, next - now));
                continue;
            }
            if (now - lastPictureNs > 12_000_000_000L)
                throw new IOException("编码器超过 12 秒没有输出画面");
            if (paused) surface.renderPaused(now);
            else surface.render((now - start) / 1_000_000L, frame++, now);
            next += period;
            if (next <= now) next = now + period;
        }
    }

    private void mirror(MediaProjection projection, int densityDpi, int width, int height, Sink sink)
            throws Exception {
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean revoked = new AtomicBoolean();
        MediaProjection.Callback events = new MediaProjection.Callback() {
            @Override public void onStop() { revoked.set(true); }

            @Override public void onCapturedContentResize(int sourceWidth, int sourceHeight) {
                // Keep the instrument's 800x400 frame. Android fits and centers the shared window.
                Log.i(TAG, "系统共享区域 " + sourceWidth + "×" + sourceHeight);
            }
        };
        projection.registerCallback(events, main);
        VirtualDisplay display = null;
        try {
            // Only one createVirtualDisplay() per user grant, including when the map rotates.
            display = projection.createVirtualDisplay("ZX500RR 导航投屏", width, height, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, main);
            if (display == null) throw new IOException("系统未能创建共享画面");
            AvcPackets packets = new AvcPackets((data, picture) -> {
                if (!sink.running() || revoked.get()) return;
                sink.send(data, picture);
                if (picture) lastPictureNs = SystemClock.elapsedRealtimeNanos();
            });
            long startedAt = SystemClock.elapsedRealtime();
            while (sink.running() && !Thread.currentThread().isInterrupted()) {
                if (revoked.get()) throw new IOException("系统已结束屏幕共享");
                drain(packets, sink, 40_000);
                // A parked, unchanged map may legitimately produce no more frames until it moves.
                if (lastPictureNs == 0 && SystemClock.elapsedRealtime() - startedAt > 30_000)
                    throw new IOException("30 秒内未收到首幅共享画面，请检查是否已打开所选的高德地图");
            }
        } finally {
            try { if (display != null) display.release(); }
            finally { projection.unregisterCallback(events); }
        }
    }

    private void drain(AvcPackets packets, Sink sink, long firstWaitUs) throws Exception {
        if (drainOutput(packets, sink, firstWaitUs) && sink.running())
            throw new IOException("编码器已结束");
    }

    private boolean drainOutput(AvcPackets packets, Sink sink, long firstWaitUs) throws Exception {
        while (sink.running()) {
            int index = codec.dequeueOutputBuffer(info, firstWaitUs);
            firstWaitUs = 0;
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat out = codec.getOutputFormat();
                Log.i(TAG, "输出格式 " + out.getString(MediaFormat.KEY_MIME)
                        + " " + out.getInteger(MediaFormat.KEY_WIDTH) + "×" + out.getInteger(MediaFormat.KEY_HEIGHT));
                for (String key : new String[]{"csd-0", "csd-1"}) {
                    ByteBuffer b = out.getByteBuffer(key);
                    if (b != null) packets.accept(copy(b.duplicate()), true);
                }
                continue;
            }
            if (index < 0) continue;
            int flags = info.flags;
            byte[] bytes = null;
            try {
                if (info.size > 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer == null || info.offset < 0 || info.size > buffer.capacity() - info.offset)
                        throw new IOException("AVC 输出缓冲区无效");
                    buffer.limit(info.offset + info.size);
                    buffer.position(info.offset);
                    bytes = copy(buffer);
                }
            } finally { codec.releaseOutputBuffer(index, false); }
            boolean fragment = (flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0;
            boolean config = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (partial.size() != 0 || fragment) {
                if (bytes != null) {
                    if (bytes.length > AvcPackets.MAX_BYTES - partial.size()) throw new IOException("编码帧过大");
                    partial.write(bytes);
                }
                partialConfig |= config;
                if (!fragment) {
                    packets.accept(partial.toByteArray(), partialConfig);
                    partial.reset();
                    partialConfig = false;
                }
            } else if (bytes != null) {
                packets.accept(bytes, config);
            }
            if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
        }
        return false;
    }

    private static byte[] copy(ByteBuffer b) throws IOException {
        if (b.remaining() > AvcPackets.MAX_BYTES) throw new IOException("AVC 缓冲区过大");
        byte[] data = new byte[b.remaining()];
        b.get(data);
        return data;
    }

    @Override public void close() {
        if (surface != null) surface.close();
        if (codec != null) {
            try { if (started) codec.stop(); }
            catch (RuntimeException e) { Log.w(TAG, "停止编码器时已断开", e); }
            finally { codec.release(); }
        }
        if (input != null) input.release();
    }
}
