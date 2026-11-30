package dev.zx500rr.test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone JVM fixture. Compile this file with InstrumentSession.java, excluding the Android encoder. */
public class WireTest {
    static final byte[] SPS = hex("000000016764001eacb406419d3505060506d0a135");
    static final byte[] PPS = hex("0000000168ee06f2c0");
    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
    private static void check(boolean result, String what) {
        if (!result) throw new AssertionError(what);
    }
    private static byte[] read(DataInputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    public static void main(String[] args) throws Exception {
        check(Arrays.equals(InstrumentSession.startPacket(1440, 3008), hex("aabbcc040000000004000000c804000a")), "capture #455");
        check(Arrays.equals(InstrumentSession.sizePacket(6, 3008, 1440), hex("aabbcc060000000004000000c00ba005")), "capture #487");
        check(Arrays.equals(InstrumentSession.mediaPacket(SPS, 802), hex("aabbcc00000000001900000022030000000000016764001eacb406419d3505060506d0a135")), "capture #485");
        check(Arrays.equals(InstrumentSession.mediaPacket(PPS, 802), hex("aabbcc00000000000d000000220300000000000168ee06f2c0")), "capture #486");
        byte[] event = InstrumentSession.timeSync(1795782947000L, TimeZone.getTimeZone("GMT+08:00"));
        check(Arrays.equals(event, hex("45590000003f00000000" + "7b2264617461223a7b2274696d655a6f6e65223a2238222c2274696d657374616d70223a2231373935373832393437227d2c2266756e223a2274696d65227d")), "capture #479");

        final InetAddress loop = InetAddress.getByName("127.0.0.1");
        AtomicInteger bindings = new AtomicInteger(), count = new AtomicInteger();
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        CountDownLatch timestamp = new CountDownLatch(1), ack = new CountDownLatch(1);
        try (ServerSocket controls = new ServerSocket(11113, 1, loop);
             ServerSocket videos = new ServerSocket(11111, 1, loop);
             InstrumentSession sender = new InstrumentSession(loop, loop, new InstrumentSession.Observer() {
                 public void frameCount(int n) { count.set(n); }
                 public void status(String text) {
                     if (text.contains("时间反馈")) timestamp.countDown();
                     if (text.contains("ACK")) ack.countDown();
                 }
             }, s -> {
                 check(!s.isBound() && !s.isConnected(), "bind before connect");
                 bindings.incrementAndGet();
             })) {
            controls.setSoTimeout(4000);
            videos.setSoTimeout(4000);
            Thread client = new Thread(() -> {
                try { sender.run(1440, 3008); }
                catch (Exception e) { outcome.set(e); }
            });
            client.start();
            try (Socket ctrl = controls.accept(); Socket video = videos.accept()) {
                ctrl.setSoTimeout(4000);
                video.setSoTimeout(4000);
                DataInputStream media = new DataInputStream(video.getInputStream());
                DataInputStream clock = new DataInputStream(ctrl.getInputStream());
                check(Arrays.equals(read(media, 16), InstrumentSession.startPacket(1440, 3008)), "live handshake");
                byte[] ok = hex("4f4b20039001200390011ed007");
                video.getOutputStream().write(ok, 0, 3);
                Thread.sleep(20);
                video.getOutputStream().write(ok, 3, ok.length - 3);
                check(clock.readUnsignedShort() == 0x4559, "time sync header");
                int clockLength = clock.readInt();
                check(clockLength > 0 && clockLength < 128 && clock.readInt() == 0, "time sync size");
                check(new String(read(clock, clockLength), StandardCharsets.UTF_8).contains("\"fun\":\"time\""), "time sync command");
                int configs = 0, windows = 0, pictures = 0;
                long lastTick = -1;
                while (windows < 2) {
                    byte[] prefix = read(media, 8);
                    check(prefix[0] == (byte) 0xaa && prefix[2] == (byte) 0xcc, "envelope");
                    int len = Integer.reverseBytes(media.readInt());
                    check(len > 0 && len < 4096, "framed payload");
                    byte[] data = read(media, len);
                    if (prefix[3] == 6) {
                        check(Arrays.equals(data, hex("c00ba005")), "window direction");
                        check(configs == 2, "SPS and PPS before window");
                        windows++;
                    } else {
                        check(prefix[3] == 0 && len >= 9, "H.264 frame");
                        long tick = (data[0] & 255L) | ((data[1] & 255L) << 8) | ((data[2] & 255L) << 16) | ((data[3] & 255L) << 24);
                        check(tick >= lastTick && tick < 6000, "elapsed timestamp");
                        lastTick = tick;
                        byte[] au = Arrays.copyOfRange(data, 4, data.length);
                        if (Arrays.equals(au, SPS) || Arrays.equals(au, PPS)) configs++;
                        else { check(Arrays.equals(au, TestEncoder.IDR), "complete access unit"); pictures++; }
                    }
                }
                check(pictures == 6 && count.get() == pictures && bindings.get() == 2, "every completed picture counted before the codec stall, no ACK gate");
                DataOutputStream replies = new DataOutputStream(video.getOutputStream());
                for (String message : new String[]{"{\"ack\":1}", "{\"timestamp\":1000}"}) {
                    byte[] text = message.getBytes(StandardCharsets.UTF_8);
                    replies.write(hex("aabbcc0f00000000"));
                    replies.writeInt(Integer.reverseBytes(text.length));
                    replies.write(text);
                }
                check(ack.await(2, TimeUnit.SECONDS) && timestamp.await(2, TimeUnit.SECONDS), "feedback");
                byte[] end = "{\"fun\":\"mirrorControl\",\"type\":0}".getBytes(StandardCharsets.UTF_8);
                DataOutputStream commands = new DataOutputStream(ctrl.getOutputStream());
                commands.writeShort(0x4559);
                commands.writeInt(end.length);
                commands.writeInt(0);
                commands.write(end);
                client.join(3000);
                check(!client.isAlive() && outcome.get() != null && outcome.get().getMessage().contains("仪表要求结束"), "control stop");
            }
            stopCase(controls, videos, loop, true);
            stopCase(controls, videos, loop, false);
        }
        System.out.println("PASS: 5 original wire records, two bound TCP sockets, split OK, EY time, encoded units, window while codec stalled, silent peer, feedback, receiver stop, cancel partial OK, reject wrong resolution");
    }

    private static void stopCase(ServerSocket controls, ServerSocket videos, InetAddress loop, boolean cancel) throws Exception {
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        try (InstrumentSession session = new InstrumentSession(loop, loop, new InstrumentSession.Observer() {
            public void status(String text) {}
            public void frameCount(int n) { throw new AssertionError("must not start streaming"); }
        })) {
            Thread client = new Thread(() -> {
                try { session.run(1440, 3008); }
                catch (Exception e) { outcome.set(e); }
            });
            client.start();
            try (Socket ctrl = controls.accept(); Socket video = videos.accept()) {
                video.setSoTimeout(2000);
                read(new DataInputStream(video.getInputStream()), 16);
                if (cancel) {
                    video.getOutputStream().write('O');
                    session.close();
                } else {
                    video.getOutputStream().write(hex("4f4b20039001000490011ed007"));
                }
                client.join(1250);
                check(!client.isAlive() && outcome.get() != null, "abort handshake promptly");
                check(outcome.get().getMessage().contains(cancel ? "停止投屏" : "不适用于"), "abort reason");
            }
        }
    }
}

/** Test-only substitute for the platform codec. Frames are fixtures and do not claim hardware coverage. */
final class TestEncoder {
    static final byte[] IDR = {0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33, 0x44};
    interface Sink {
        boolean running();
        void send(byte[] annexB, boolean picture) throws Exception;
    }
    static void stream(int w, int h, int fps, Sink sink) throws Exception {
        if (w != 800 || h != 400 || fps != 30) throw new AssertionError("encoder configuration");
        sink.send(WireTest.SPS, false);
        sink.send(WireTest.PPS, false);
        int pictures = 0;
        while (sink.running()) {
            sink.send(IDR, true);
            Thread.sleep(++pictures == 6 ? 2850 : 60);
        }
    }
}
