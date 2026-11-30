package dev.zx500rr.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Android screenrecord's single-layer AVC byte stream. Pipe reads do not delimit pictures. */
final class AnnexBStream {
    private static final byte[] PREFIX = {0, 0, 0, 1};
    private static final byte[] ZEROS = new byte[128];
    private static final int LIMIT = AvcPackets.MAX_BYTES;

    private final AvcPackets.Output output;
    private final ByteArrayOutputStream nal = new ByteArrayOutputStream();
    private final ByteArrayOutputStream picture = new ByteArrayOutputStream();
    private int zeros;
    private int type;
    private boolean started, finished, sawSps, sawPps, sawIdr, sawPicture;
    private boolean vclInPicture, sliceHeaderSeen;

    AnnexBStream(AvcPackets.Output output) { this.output = output; }

    void feed(byte[] chunk, int length) throws Exception {
        if (finished) throw new IOException("录屏码流已结束");
        if (length < 0 || length > chunk.length) throw new IllegalArgumentException("length");
        int at = 0;
        while (at < length) {
            if (chunk[at] == 0) {
                int start = at++;
                while (at < length && chunk[at] == 0) at++;
                int count = at - start;
                if (count > LIMIT - zeros) throw new IOException("录屏码流的零字节序列过长");
                zeros += count;
            } else if (chunk[at] == 1 && zeros >= 2) {
                if (started) finishNal();
                started = true;
                zeros = 0;
                type = 0;
                sliceHeaderSeen = false;
                nal.reset();
                nal.write(PREFIX, 0, PREFIX.length);
                at++;
            } else {
                if (!started) throw new IOException("系统录屏未输出 Annex B H.264");
                int start = at++;
                while (at < length && chunk[at] != 0) at++;
                if (zeros > LIMIT - nal.size() || at - start > LIMIT - nal.size() - zeros)
                    throw new IOException("单个 H.264 NAL 过大");
                while (zeros > 0) {
                    int count = Math.min(zeros, ZEROS.length);
                    append(ZEROS, 0, count);
                    zeros -= count;
                }
                append(chunk, start, at - start);
            }
        }
    }

    private void append(byte[] data, int at, int count) throws Exception {
        if (type == 0) {
            int header = data[at] & 255;
            type = header & 31;
            if ((header & 0x80) != 0 || !(type == 1 || type == 5 || (type >= 6 && type <= 12)))
                throw new IOException("系统录屏给出了不支持的 H.264 NAL 类型 " + type);
            if (type >= 6 && type <= 9) emitPicture();
            nal.write(header);
            at++;
            count--;
        }
        if (count == 0) return;
        if ((type == 1 || type == 5) && !sliceHeaderSeen) {
            // screenrecord uses raster-ordered AVC slices. The Exp-Golomb code for
            // first_mb_in_slice == 0 is a single one bit. Inspect it as soon as it
            // arrives so slow-changing maps never wait for the entire NEXT slice.
            boolean firstSlice = (data[at] & 0x80) != 0;
            if (firstSlice) emitPicture();
            else if (!vclInPicture) throw new IOException("H.264 图像缺少起始切片");
            if (!sawSps || !sawPps || (!sawIdr && type != 5))
                throw new IOException("系统录屏缺少初始 SPS、PPS 或关键帧");
            sliceHeaderSeen = true;
        }
        nal.write(data, at, count);
    }

    private void finishNal() throws Exception {
        if (type == 0 || ((type == 1 || type == 5) && !sliceHeaderSeen)
                || ((type == 7 || type == 8) && nal.size() <= PREFIX.length + 1))
            throw new IOException("H.264 NAL 不完整");
        if (type == 7 || type == 8) {
            if (type == 7) sawSps = true;
            else sawPps = true;
            output.send(nal.toByteArray(), false);
            return;
        }
        if (nal.size() > LIMIT - picture.size()) throw new IOException("H.264 画面过大");
        nal.writeTo(picture);
        if (type == 1 || type == 5) vclInPicture = true;
        if (type == 5) sawIdr = true;
        if (type == 10 || type == 11) emitPicture();
    }

    private void emitPicture() throws Exception {
        if (!vclInPicture) return;
        output.send(picture.toByteArray(), true);
        picture.reset();
        vclInPicture = false;
        sawPicture = true;
    }

    /** Flush only after a clean recorder exit; an interrupted pipe may end inside a slice. */
    void finish() throws Exception {
        if (finished) return;
        finished = true;
        if (started) finishNal();
        emitPicture();
        if (!sawPicture) throw new IOException("系统录屏没有输出完整图像");
    }
}
