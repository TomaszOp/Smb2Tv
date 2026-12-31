package pl.smb2tv.core;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Rosnący bufor little-endian do składania pakietów. */
final class Buf {
    byte[] b;
    int len;

    Buf(int cap) {
        b = new byte[cap];
    }

    void need(int n) {
        if (len + n > b.length) b = Arrays.copyOf(b, Math.max(b.length * 2, len + n));
    }

    Buf u8(int v) {
        need(1);
        b[len++] = (byte) v;
        return this;
    }

    Buf u16(int v) {
        return u8(v).u8(v >> 8);
    }

    Buf u32(long v) {
        return u16((int) v).u16((int) (v >> 16));
    }

    Buf u64(long v) {
        return u32(v).u32(v >>> 32);
    }

    Buf bytes(byte[] v) {
        return bytes(v, 0, v.length);
    }

    Buf bytes(byte[] v, int off, int n) {
        need(n);
        System.arraycopy(v, off, b, len, n);
        len += n;
        return this;
    }

    Buf zeros(int n) {
        need(n);
        Arrays.fill(b, len, len + n, (byte) 0);
        len += n;
        return this;
    }

    Buf utf16(String s) {
        return bytes(utf16le(s));
    }

    /** Dopełnia zerami tak, by (len - base) było podzielne przez n. */
    Buf align(int base, int n) {
        int r = (len - base) % n;
        return r == 0 ? this : zeros(n - r);
    }

    void put16(int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
    }

    void put32(int at, long v) {
        put16(at, (int) v);
        put16(at + 2, (int) (v >> 16));
    }

    byte[] toBytes() {
        return Arrays.copyOf(b, len);
    }

    static byte[] utf16le(String s) {
        return s.getBytes(StandardCharsets.UTF_16LE);
    }

    static int r8(byte[] b, int o) {
        return b[o] & 0xFF;
    }

    static int r16(byte[] b, int o) {
        return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8;
    }

    static int r32(byte[] b, int o) {
        return r16(b, o) | r16(b, o + 2) << 16;
    }

    static long r64(byte[] b, int o) {
        return (r32(b, o) & 0xFFFFFFFFL) | (long) r32(b, o + 4) << 32;
    }
}
