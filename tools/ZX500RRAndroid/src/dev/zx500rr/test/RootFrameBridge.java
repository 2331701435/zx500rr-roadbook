package dev.zx500rr.test;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Decode all screenrecord reference frames, then render up to the negotiated rate into the encoder. */
final class RootFrameBridge implements AutoCloseable {
    interface Drain { boolean finished() throws Exception; }
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int width, height, fps;
    private final Surface surface;
    private MediaCodec decoder;
    private byte[] sps, pps;
    private boolean configChanged;
    private long originUs = -1, lastSlot = -1, lastInputUs = -1;
    private boolean inputEnded, decoderEnded;

    RootFrameBridge(Surface surface, int width, int height, int fps) {
        this.surface = surface;
        this.width = width;
        this.height = height;
        this.fps = fps;
    }

    private static final class Packet {
        final byte[] bytes;
        final boolean picture;
        final long ptsUs;
        Packet(byte[] bytes, boolean picture) {
            this.bytes = bytes;
            this.picture = picture;
            ptsUs = System.nanoTime() / 1000;
        }
    }

    /** The stock tool may block on an unchanging display. Codec draining must remain independent. */
    static final class Input implements TestEncoder.Sink, AutoCloseable {
        final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<>(4);
        final TestEncoder.Sink output;
        private final CountDownLatch ready = new CountDownLatch(1);
        private final Thread reader;
        volatile boolean cancelled, done;
        volatile Exception error;
        Input(InstrumentSession.VideoSource raw, int width, int height, int fps, TestEncoder.Sink output) {
            this.output = output;
            reader = new Thread(() -> {
                try { raw.stream(width, height, fps, this); }
                catch (Exception e) { error = e; }
                finally { done = true; ready.countDown(); }
            }, "500RR-stock-video");
            reader.setDaemon(true);
            reader.start();
        }
        boolean awaitFirst() throws Exception {
            while (running() && !ready.await(100, TimeUnit.MILLISECONDS)) { /* grant or source end */ }
            if (!running()) return false;
            if (error != null) throw error;
            if (queue.isEmpty()) throw new IOException("系统录屏未提供可解码的画面");
            return true;
        }
        @Override public boolean running() { return !cancelled && output.running(); }
        @Override public void send(byte[] data, boolean picture) throws Exception {
            Packet packet = new Packet(data, picture);
            while (running() && !queue.offer(packet, 50, TimeUnit.MILLISECONDS)) {
                // Apply backpressure without losing reference pictures needed by the decoder.
            }
            ready.countDown();
        }
        @Override public void close() {
            cancelled = true;
            reader.interrupt();
        }
    }
    void pump(Input input, Drain drain, Runnable signalEnd) throws Exception {
        Packet packet = null;
        long lastProgress = SystemClock.elapsedRealtime();
        boolean encoderEnding = false;
        while (input.running()) {
            if (input.error != null) throw input.error;
            if (drain.finished()) {
                if (!encoderEnding) throw new IOException("Root 共享的编码器提前结束");
                return;
            }
            if (!decoderEnded && renderOne()) lastProgress = SystemClock.elapsedRealtime();
            if (decoderEnded && !encoderEnding) {
                signalEnd.run();
                encoderEnding = true;
                lastProgress = SystemClock.elapsedRealtime();
            }
            if (packet == null) packet = input.queue.poll(5, TimeUnit.MILLISECONDS);
            boolean waitForCodec = packet != null || inputEnded;
            if (packet != null) {
                if (submit(packet)) {
                    packet = null;
                    lastProgress = SystemClock.elapsedRealtime();
                }
            } else if (input.done && !inputEnded && input.queue.isEmpty()) {
                if (input.error != null) throw input.error;
                if (decoder == null) throw new IOException("系统录屏未提供可解码的画面");
                waitForCodec = true;
                int index = decoder.dequeueInputBuffer(5_000);
                if (index >= 0) {
                    decoder.queueInputBuffer(index, 0, 0, lastInputUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    inputEnded = true;
                    lastProgress = SystemClock.elapsedRealtime();
                }
            } else if (!waitForCodec) {
                // No device update is normal when the map is stationary.
                lastProgress = SystemClock.elapsedRealtime();
            }
            if (waitForCodec && SystemClock.elapsedRealtime() - lastProgress > 10000)
                throw new IOException("Root 共享视频转码超时。请结束其他录屏，再从高德重新投屏");
        }
    }

    private boolean submit(Packet packet) throws IOException {
        if (!packet.picture) {
            // AnnexBStream emits one normalized four-byte-prefixed parameter set per callback.
            int type = packet.bytes.length > 4 ? packet.bytes[4] & 31 : 0;
            if (type == 7) {
                configChanged |= !Arrays.equals(sps, packet.bytes);
                sps = packet.bytes;
            } else if (type == 8) {
                configChanged |= !Arrays.equals(pps, packet.bytes);
                pps = packet.bytes;
            } else throw new IOException("系统录屏给出了无效的 H.264 参数集");
            return true;
        }
        if (sps == null || pps == null) throw new IOException("系统录屏缺少 H.264 参数集");
        if (decoder == null || configChanged) configure();
        int index = decoder.dequeueInputBuffer(5_000);
        if (index < 0) return false;
        ByteBuffer buffer = decoder.getInputBuffer(index);
        if (buffer == null || buffer.capacity() < packet.bytes.length) throw new IOException("系统录屏单帧过大");
        buffer.clear();
        buffer.put(packet.bytes);
        lastInputUs = Math.max(packet.ptsUs, lastInputUs + 1);
        decoder.queueInputBuffer(index, 0, packet.bytes.length, lastInputUs, 0);
        return true;
    }

    private void configure() throws IOException {
        close();
        decoder = MediaCodec.createDecoderByType(MIME);
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AvcPackets.MAX_BYTES);
        if (Build.VERSION.SDK_INT >= 30 && decoder.getCodecInfo().getCapabilitiesForType(MIME)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        decoder.configure(format, surface, null, 0);
        decoder.start();
        configChanged = false;
    }

    private boolean renderOne() {
        if (decoder == null) return false;
        int index = decoder.dequeueOutputBuffer(info, 0);
        if (index < 0) return false;
        boolean haveFrame = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
        if (haveFrame && originUs < 0) originUs = info.presentationTimeUs;
        long slot = haveFrame ? (info.presentationTimeUs - originUs) * fps / 1_000_000L : -1;
        if (slot > lastSlot) {
            // The destination is the codec input Surface, not the phone's physical display.
            // Consecutive accepted frames are timestamped at least one negotiated frame apart.
            long timeNs = originUs * 1000L + slot * 1_000_000_000L / fps;
            decoder.releaseOutputBuffer(index, timeNs);
            lastSlot = slot;
        } else decoder.releaseOutputBuffer(index, false);
        decoderEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        return true;
    }

    @Override public void close() {
        if (decoder != null) {
            decoder.release();
            decoder = null;
        }
    }
}
