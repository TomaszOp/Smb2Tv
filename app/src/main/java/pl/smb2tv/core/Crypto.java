package pl.smb2tv.core;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Algorytmy wymagane przez NTLM. MD4 i RC4 nie zawsze są dostępne w systemie, więc są tutaj. */
final class Crypto {
    private Crypto() {}

    static byte[] hmac(String alg, byte[] key, byte[]... parts) {
        try {
            Mac m = Mac.getInstance(alg);
            m.init(new SecretKeySpec(key, alg));
            for (byte[] p : parts) m.update(p);
            return m.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] md5(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("MD5");
            for (byte[] p : parts) d.update(p);
            return d.digest();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] rc4(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = i;
        for (int i = 0, j = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xFF)) & 0xFF;
            int t = s[i];
            s[i] = s[j];
            s[j] = t;
        }
        byte[] out = new byte[data.length];
        for (int n = 0, i = 0, j = 0; n < data.length; n++) {
            i = (i + 1) & 0xFF;
            j = (j + s[i]) & 0xFF;
            int t = s[i];
            s[i] = s[j];
            s[j] = t;
            out[n] = (byte) (data[n] ^ s[(s[i] + s[j]) & 0xFF]);
        }
        return out;
    }

    static byte[] md4(byte[] in) {
        int padded = ((in.length + 8) / 64 + 1) * 64;
        byte[] m = new byte[padded];
        System.arraycopy(in, 0, m, 0, in.length);
        m[in.length] = (byte) 0x80;
        long bits = in.length * 8L;
        for (int i = 0; i < 8; i++) m[padded - 8 + i] = (byte) (bits >>> (8 * i));
        int a = 0x67452301, b = 0xEFCDAB89, c = 0x98BADCFE, d = 0x10325476;
        int[] order2 = {0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15};
        int[] order3 = {0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15};
        int[][] shifts = {{3, 7, 11, 19}, {3, 5, 9, 13}, {3, 9, 11, 15}};
        for (int off = 0; off < padded; off += 64) {
            int aa = a, bb = b, cc = c, dd = d;
            for (int i = 0; i < 48; i++) {
                int round = i / 16;
                int f;
                int k;
                int add;
                if (round == 0) {
                    f = (b & c) | (~b & d);
                    k = i;
                    add = 0;
                } else if (round == 1) {
                    f = (b & c) | (b & d) | (c & d);
                    k = order2[i - 16];
                    add = 0x5A827999;
                } else {
                    f = b ^ c ^ d;
                    k = order3[i - 32];
                    add = 0x6ED9EBA1;
                }
                int t = Integer.rotateLeft(a + f + Buf.r32(m, off + 4 * k) + add, shifts[round][i % 4]);
                a = d;
                d = c;
                c = b;
                b = t;
            }
            a += aa;
            b += bb;
            c += cc;
            d += dd;
        }
        return new Buf(16).u32(a).u32(b).u32(c).u32(d).toBytes();
    }
}
