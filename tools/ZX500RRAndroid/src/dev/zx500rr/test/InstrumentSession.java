package dev.zx500rr.test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One user-selected 2025 ZX500RR. Concurrent writers always send whole protocol messages. */
public final class InstrumentSession implements AutoCloseable {
    public interface Observer {
        void status(String message);
        void frameCount(int count);
    }
    public interface Binder { void bind(Socket socket) throws IOException; }
    interface VideoSource {
        void stream(int width, int height, int fps, TestEncoder.Sink sink) throws Exception;
    }

    private static final int MEDIA_PORT = 11111;
    private static final int CONTROL_PORT = 11113;
    private static final int MAX_PAYLOAD = 2 * 1024 * 1024;
    private static final Pattern TIMESTAMP = Pattern.compile("\"timestamp\"\\s*:\\s*\"?([0-9]{1,10})\"?");
    private static final Pattern STOP_EVENT = Pattern.compile("\"fun\"\\s*:\\s*\"mirrorControl\"");
    private static final Pattern STOP_TYPE = Pattern.compile("\"type\"\\s*:\\s*\"?0\"?(?=\\s*[,}])");

    private final InetAddress host, local;
    private final Observer observer;
    private final Binder binder;
    private final Socket control = new Socket(), media = new Socket();
    private final Object writeLock = new Object();
    private final CountDownLatch ready = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;
    private volatile IOException failure;
    private volatile byte[] parameters;
    private volatile long lastVersion, writingSince, startedNanos;
    private volatile boolean resyncRequested;
    private boolean sawAck, sawTimestamp;

    public InstrumentSession(InetAddress host, InetAddress local, Observer observer) {
        this(host, local, observer, null);
    }

    public InstrumentSession(InetAddress host, InetAddress local, Observer observer, Binder binder) {
        this.host = host;
        this.local = local;
        this.observer = observer;
        this.binder = binder;
    }

    public void run(int windowWidth, int windowHeight) throws Exception {
        run(windowWidth, windowHeight, TestEncoder::stream);
    }
    boolean isNegotiatedAndOpen() { return parameters != null && !closed; }

    void run(int windowWidth, int windowHeight, VideoSource video) throws Exception {
        if (!started.compareAndSet(false, true)) throw new IOException("请创建新的仪表会话");
        try {
            byte[] request = startPacket(windowWidth, windowHeight);
            // The secondary-display recorder reports height, width, in the phone's current orientation.
            byte[] window = sizePacket(6, windowHeight, windowWidth);
            checkOpen();
            connect(control, CONTROL_PORT);
            startReader("EY", () -> readControl(control));
            connect(media, MEDIA_PORT);
            startReader("H264", () -> readMedia(media));
            startReader("watchdog", this::watch);
            OutputStream output = media.getOutputStream();
            observer.status("已连接双 TCP 通道，等待仪表 OK");
            for (int attempt = 0; attempt < 8 && parameters == null; attempt++) {
                checkOpen();
                startedNanos = System.nanoTime();
                write(output, request);
                ready.await(750, TimeUnit.MILLISECONDS);
            }
            checkOpen();
            byte[] ok = parameters;
            if (ok == null) throw new SocketTimeoutException("仪表未返回 OK，请检查投屏模式");
            int fps = Math.min(30, ok[8] & 255);
            observer.status("仪表 OK · 800×400 · 协商 " + fps + " fps · 上报码率 " + le16(ok, 9) + " kbit/s");
            write(control.getOutputStream(), timeSync(System.currentTimeMillis(), TimeZone.getDefault()));
            video.stream(800, 400, fps, new TestEncoder.Sink() {
                private int pictures;
                private boolean sentWindow;
                private byte[] sps, pps;

                @Override public boolean running() { return !closed; }

                @Override public void send(byte[] annexB, boolean picture) throws Exception {
                    checkOpen();
                    int prefix = startCode(annexB, 0);
                    if (prefix == 0 || prefix >= annexB.length || annexB.length > MAX_PAYLOAD - 4) {
                        throw new IOException("编码器未输出有效的 Annex B 数据");
                    }
                    int type = annexB[prefix] & 31;
                    if (!picture) {
                        if (type == 7) sps = annexB.clone();
                        if (type == 8) pps = annexB.clone();
                    }
                    long now = System.nanoTime();
                    long tick = TimeUnit.NANOSECONDS.toMillis(now - startedNanos);
                    if (picture && !sentWindow) {
                        write(output, window);
                        sentWindow = true;
                        startReader("窗口上报", () -> windowReports(output, window));
                    }
                    if (resyncRequested && picture) {
                        if (!hasIdr(annexB)) return;
                        if (sps != null) write(output, mediaPacket(sps, tick));
                        if (pps != null) write(output, mediaPacket(pps, tick));
                        resyncRequested = false;
                    }
                    write(output, mediaPacket(annexB, tick));
                    if (picture) observer.frameCount(++pictures);
                }
            });
            checkOpen();
        } catch (Exception e) {
            if (failure != null) throw failure;
            throw e;
        } finally {
            close();
        }
    }

    private void connect(Socket socket, int port) throws IOException {
        observer.status("连接 " + host.getHostAddress() + " · TCP " + port);
        try {
            if (binder != null) binder.bind(socket);
            if (local != null) socket.bind(new InetSocketAddress(local, 0));
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), 4000);
        } catch (IOException e) {
            throw new IOException("TCP " + port + " 连接失败：" + e.getMessage(), e);
        }
    }

    private void write(OutputStream out, byte[] packet) throws IOException {
        synchronized (writeLock) {
            checkOpen();
            writingSince = System.nanoTime();
            try {
                out.write(packet);
            } finally {
                writingSince = 0;
            }
        }
    }

    private void windowReports(OutputStream out, byte[] window) throws Exception {
        // Independent of frame arrival: the reference sender still reports if encoding temporarily stalls.
        while (!closed) {
            Thread.sleep(2000);
            if (!closed) write(out, window);
        }
    }

    private interface Reader { void run() throws Exception; }

    private void startReader(String name, Reader reader) {
        Thread thread = new Thread(() -> {
            try {
                reader.run();
            } catch (Exception e) {
                fail(new IOException(name + "：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e));
            }
        }, "zx500rr-" + name);
        thread.setDaemon(true);
        thread.start();
    }

    private void watch() throws Exception {
        while (!closed) {
            Thread.sleep(300);
            long now = System.nanoTime(), write = writingSince, version = lastVersion;
            if (write != 0 && now - write > TimeUnit.SECONDS.toNanos(8)) {
                throw new SocketTimeoutException("写入仪表超时");
            }
            if (version != 0 && now - version > TimeUnit.SECONDS.toNanos(12)) {
                throw new SocketTimeoutException("仪表版本心跳中断");
            }
        }
    }

    private static int firstByte(Socket socket, DataInputStream input) throws IOException {
        // A silent peer is valid. Once a message starts, bound the wait for its remaining bytes.
        socket.setSoTimeout(0);
        int first = input.read();
        if (first < 0) throw new EOFException("仪表已关闭连接");
        socket.setSoTimeout(5000);
        return first;
    }

    private void readMedia(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        while (!closed) {
            int first = firstByte(socket, in), second = in.readUnsignedByte();
            if (first == 'O' && second == 'K') {
                byte[] ok = new byte[11];
                in.readFully(ok);
                int pw = even(le16(ok, 0)), ph = even(le16(ok, 2));
                int w = even(le16(ok, 4)), h = even(le16(ok, 6)), fps = ok[8] & 255;
                if (pw < 16 || ph < 16 || pw > 2560 || ph > 2560 || w != 800 || h != 400 ||
                        fps < 1 || fps > 120 || le16(ok, 9) == 0) {
                    throw new IOException("仪表 OK 参数不适用于 2025 ZX500RR（横屏 " + w + "×" + h + "）");
                }
                if (parameters != null && !Arrays.equals(parameters, ok)) throw new IOException("仪表协商参数改变");
                parameters = ok;
                ready.countDown();
            } else if (first == 'T' && second == 'P') {
                in.readFully(new byte[13]);
            } else if (first == 0xaa && second == 0xbb && in.readUnsignedByte() == 0xcc && in.readUnsignedByte() == 15) {
                in.readInt();
                int length = Integer.reverseBytes(in.readInt());
                if (length < 0 || length > 4096) throw new IOException("仪表反馈长度异常");
                byte[] text = new byte[length];
                in.readFully(text);
                if (length > 0 && length < 50) feedback(new String(text, StandardCharsets.UTF_8));
            } else {
                throw new IOException("无法识别仪表视频响应");
            }
        }
    }

    private void feedback(String text) {
        if (text.contains("ver")) {
            boolean first = lastVersion == 0;
            lastVersion = System.nanoTime();
            if (first) observer.status("已收到仪表版本心跳");
        } else if (text.contains("ack")) {
            if (!sawAck) observer.status("已收到仪表应用层 ACK");
            sawAck = true;
        } else {
            Matcher match = TIMESTAMP.matcher(text);
            if (!match.find()) return;
            long peer = Long.parseLong(match.group(1));
            if (peer > 0xffffffffL) return;
            if (!sawTimestamp) observer.status("已收到仪表视频时间反馈");
            sawTimestamp = true;
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            if (peer != 0 && Math.abs((long) (int) (elapsed - peer)) > 2000) resyncRequested = true;
        }
    }

    private void readControl(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        while (!closed) {
            if (firstByte(socket, in) != 'E' || in.readUnsignedByte() != 'Y') throw new IOException("EY 帧头异常");
            int jsonLength = in.readInt(), extra = in.readInt();
            if (jsonLength <= 0 || jsonLength > 65536 || extra < 0 || extra > MAX_PAYLOAD) throw new IOException("EY 长度异常");
            byte[] json = new byte[jsonLength];
            in.readFully(json);
            if (extra > 0) {
                byte[] discard = new byte[Math.min(4096, extra)];
                while (extra > 0) {
                    int n = Math.min(discard.length, extra);
                    in.readFully(discard, 0, n);
                    extra -= n;
                }
            }
            String event = new String(json, StandardCharsets.UTF_8);
            if (STOP_EVENT.matcher(event).find() && STOP_TYPE.matcher(event).find()) throw new IOException("仪表要求结束投屏");
        }
    }

    private void checkOpen() throws IOException {
        if (failure != null) throw failure;
        if (closed) throw new IOException("已停止投屏");
    }

    private synchronized void fail(IOException problem) {
        if (!closed) {
            failure = problem;
            close();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        ready.countDown();
        try { media.close(); } catch (IOException ignored) {}
        try { control.close(); } catch (IOException ignored) {}
    }

    static byte[] startPacket(int width, int height) throws IOException {
        if (width < 1 || height < 1 || width > 65535 || height > 65535) throw new IOException("手机窗口尺寸异常");
        int small = Math.min(width, height), large = Math.max(width, height);
        if (large > 2560) { small = (small * 2560 / large) & ~1; large = 2560; }
        if (small == 0) throw new IOException("手机窗口宽高比异常");
        return sizePacket(4, small, large);
    }

    static byte[] sizePacket(int function, int width, int height) {
        byte[] p = packet(function, 4);
        p[12] = (byte) width; p[13] = (byte) (width >> 8);
        p[14] = (byte) height; p[15] = (byte) (height >> 8);
        return p;
    }

    static byte[] mediaPacket(byte[] annexB, long tick) {
        byte[] p = packet(0, annexB.length + 4);
        putLe32(p, 12, (int) tick);
        System.arraycopy(annexB, 0, p, 16, annexB.length);
        return p;
    }

    static byte[] timeSync(long now, TimeZone tz) throws IOException {
        String text = "{\"data\":{\"timeZone\":\"" + tz.getRawOffset() / 3600000 +
                "\",\"timestamp\":\"" + now / 1000 + "\"},\"fun\":\"time\"}";
        byte[] json = text.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(10 + json.length);
        DataOutputStream data = new DataOutputStream(bytes);
        data.writeShort(0x4559); data.writeInt(json.length); data.writeInt(0); data.write(json);
        return bytes.toByteArray();
    }

    private static byte[] packet(int function, int size) {
        byte[] p = new byte[12 + size];
        p[0] = (byte) 0xaa; p[1] = (byte) 0xbb; p[2] = (byte) 0xcc; p[3] = (byte) function;
        putLe32(p, 8, size);
        return p;
    }

    private static void putLe32(byte[] p, int at, int n) {
        for (int i = 0; i < 4; i++) p[at + i] = (byte) (n >>> (i * 8));
    }

    private static int le16(byte[] p, int at) { return (p[at] & 255) | ((p[at + 1] & 255) << 8); }
    private static int even(int n) { return (n + 1) & ~1; }
    private static int startCode(byte[] p, int at) {
        if (at + 2 >= p.length || p[at] != 0 || p[at + 1] != 0) return 0;
        if (p[at + 2] == 1) return 3;
        return at + 3 < p.length && p[at + 2] == 0 && p[at + 3] == 1 ? 4 : 0;
    }

    private static boolean hasIdr(byte[] p) {
        for (int at = 0; at + 3 < p.length; at++) {
            int prefix = startCode(p, at);
            if (prefix != 0 && at + prefix < p.length && (p[at + prefix] & 31) == 5) return true;
        }
        return false;
    }
}
