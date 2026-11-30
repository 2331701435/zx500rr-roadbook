package dev.zx500rr.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** Converts codec output to one Annex B access unit, with SPS and PPS sent separately. */
final class AvcPackets {
    interface Output {
        void send(byte[] annexB, boolean picture) throws Exception;
    }

    static final int MAX_BYTES = 2 * 1024 * 1024 - 4;
    private static final byte[] PREFIX = {0, 0, 0, 1};
    private final Output output;
    private final ByteArrayOutputStream accessUnit = new ByteArrayOutputStream();
    private byte[] lastSps, lastPps;
    private int lengthSize = 4;
    private boolean configuredLengths;
    private boolean hasPicture;

    AvcPackets(Output output) { this.output = output; }

    void accept(byte[] bytes, boolean config) throws Exception {
        int size = bytes.length;
        if (size == 0) return;
        if (size > MAX_BYTES) throw new IOException("单次 AVC 输出过大");
        if (config && size >= 7 && bytes[0] == 1 && (bytes[4] & 0xfc) == 0xfc
                && (bytes[5] & 0xe0) == 0xe0) {
            lengthSize = 1 + (bytes[4] & 3);
            configuredLengths = true;
            int cursor = readConfigSet(bytes, 6, bytes[5] & 31, 7);
            if (cursor >= size) throw new IOException("AVC 配置缺少 PPS 计数");
            readConfigSet(bytes, cursor + 1, bytes[cursor] & 255, 8);
        } else if (configuredLengths && validLengths(bytes)) {
            readLengths(bytes);
        } else {
            int first = prefixStart(bytes, 0);
            if (first >= 0 && onlyZerosBefore(bytes, first)) {
                int cursor = first;
                while (cursor >= 0) {
                    int start = cursor + (bytes[cursor + 2] == 1 ? 3 : 4);
                    int next = prefixStart(bytes, start);
                    add(bytes, start, next < 0 ? size : next);
                    cursor = next;
                }
            } else if (validLengths(bytes)) {
                readLengths(bytes);
            } else if (config && ((bytes[0] & 31) == 7 || (bytes[0] & 31) == 8)) {
                add(bytes, 0, size);
            } else {
                throw new IOException("编码器给出了无法识别的 AVC 数据");
            }
        }
        if (hasPicture) {
            output.send(accessUnit.toByteArray(), true);
            hasPicture = false;
            accessUnit.reset();
        }
    }

    private int readConfigSet(byte[] b, int at, int count, int expected) throws Exception {
        for (int i = 0; i < count; i++) {
            if (at + 2 > b.length) throw new IOException("AVC 配置被截断");
            int len = (b[at] & 255) << 8 | (b[at + 1] & 255);
            at += 2;
            if (len == 0 || len > b.length - at || (b[at] & 31) != expected)
                throw new IOException("AVC 参数集无效");
            add(b, at, at + len);
            at += len;
        }
        return at;
    }

    private boolean validLengths(byte[] b) {
        int at = 0;
        while (at < b.length) {
            if (lengthSize > b.length - at) return false;
            long len = sizeAt(b, at);
            at += lengthSize;
            if (len < 1 || len > b.length - at || !validNal(b[at])) return false;
            at += (int)len;
        }
        return true;
    }

    private long sizeAt(byte[] b, int at) {
        long value = 0;
        for (int i = 0; i < lengthSize; i++) value = (value << 8) | (b[at + i] & 255);
        return value;
    }

    private void readLengths(byte[] b) throws Exception {
        int at = 0;
        while (at < b.length) {
            int len = (int)sizeAt(b, at);
            at += lengthSize;
            add(b, at, at + len);
            at += len;
        }
    }

    private static boolean onlyZerosBefore(byte[] b, int end) {
        for (int i = 0; i < end; i++) if (b[i] != 0) return false;
        return true;
    }

    private static int prefixStart(byte[] b, int at) {
        for (int i = at; i + 2 < b.length; i++) {
            if (b[i] != 0 || b[i + 1] != 0) continue;
            if (b[i + 2] == 1 || (b[i + 2] == 0 && i + 3 < b.length && b[i + 3] == 1)) return i;
        }
        return -1;
    }

    private static boolean validNal(byte header) {
        int type = header & 31;
        return (header & 128) == 0 && type > 0 && type < 24;
    }

    private void add(byte[] b, int start, int end) throws Exception {
        if (start >= end || !validNal(b[start])) throw new IOException("H.264 NAL 无效");
        int type = b[start] & 31;
        if (type == 7 || type == 8) {
            byte[] unit = Arrays.copyOf(PREFIX, PREFIX.length + end - start);
            System.arraycopy(b, start, unit, PREFIX.length, end - start);
            if (Arrays.equals(unit, type == 7 ? lastSps : lastPps)) return;
            if (type == 7) lastSps = unit; else lastPps = unit;
            output.send(unit, false);
            return;
        }
        if (end - start + PREFIX.length > MAX_BYTES - accessUnit.size())
            throw new IOException("H.264 画面超出长度限制");
        accessUnit.write(PREFIX, 0, PREFIX.length);
        accessUnit.write(b, start, end - start);
        if (type >= 1 && type <= 5) hasPicture = true;
    }
}
