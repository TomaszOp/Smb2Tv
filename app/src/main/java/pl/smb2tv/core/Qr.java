package pl.smb2tv.core;

import java.nio.charset.StandardCharsets;

/**
 * Kod QR w jednym rozmiarze (wersja 3, korekcja L, maska 0): do 53 bajtów, w sam raz na adres.
 * Budowa wzorowana na QR Code generator library, Copyright (c) Project Nayuki, licencja MIT
 * (https://www.nayuki.io/page/qr-code-generator-library), zob. THIRD-PARTY-NOTICES.md.
 */
public final class Qr {
    public static final int SIZE = 29;
    private static final int DATA = 55, ECC = 15;

    private final boolean[][] dark = new boolean[SIZE][SIZE];
    private final boolean[][] fixed = new boolean[SIZE][SIZE];

    private Qr() {}

    /** @return pola [wiersz][kolumna], true = czarne */
    public static boolean[][] encode(String text) {
        byte[] t = text.getBytes(StandardCharsets.ISO_8859_1);
        if (t.length > DATA - 2) throw new IllegalArgumentException("text too long");
        byte[] cw = new byte[DATA + ECC];
        cw[0] = (byte) (0x40 | t.length >> 4);
        cw[1] = (byte) (t.length << 4);
        for (int i = 0; i < t.length; i++) {
            cw[i + 1] |= (byte) ((t[i] & 0xFF) >> 4);
            cw[i + 2] = (byte) (t[i] << 4);
        }
        for (int i = t.length + 2, k = 0; i < DATA; i++, k++) cw[i] = (byte) (k % 2 == 0 ? 0xEC : 0x11);
        ecc(cw);
        Qr q = new Qr();
        q.patterns();
        q.place(cw);
        return q.dark;
    }

    private static int mul(int a, int b) {
        int r = 0;
        for (; b > 0; b >>= 1) {
            if ((b & 1) != 0) r ^= a;
            a = a << 1 ^ (a >= 128 ? 0x11D : 0);
        }
        return r;
    }

    private static void ecc(byte[] cw) {
        int[] gen = new int[ECC]; // bez wiodącej jedynki
        gen[ECC - 1] = 1;
        int root = 1;
        for (int i = 0; i < ECC; i++) {
            for (int j = 0; j < ECC; j++) gen[j] = mul(gen[j], root) ^ (j + 1 < ECC ? gen[j + 1] : 0);
            root = mul(root, 2);
        }
        int[] rem = new int[ECC];
        for (int i = 0; i < DATA; i++) {
            int f = (cw[i] & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ECC - 1);
            rem[ECC - 1] = 0;
            for (int j = 0; j < ECC; j++) rem[j] ^= mul(gen[j], f);
        }
        for (int i = 0; i < ECC; i++) cw[DATA + i] = (byte) rem[i];
    }

    private void set(int row, int col, boolean v) {
        dark[row][col] = v;
        fixed[row][col] = true;
    }

    private void patterns() {
        for (int i = 0; i < SIZE; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        int[][] corners = {{3, 3}, {3, SIZE - 4}, {SIZE - 4, 3}};
        for (int[] c : corners) {
            for (int y = -4; y <= 4; y++) {
                for (int x = -4; x <= 4; x++) {
                    int r = c[0] + y;
                    int k = c[1] + x;
                    int d = Math.max(Math.abs(x), Math.abs(y));
                    if (r >= 0 && r < SIZE && k >= 0 && k < SIZE) set(r, k, d != 2 && d != 4);
                }
            }
        }
        for (int y = -2; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) set(22 + y, 22 + x, Math.max(Math.abs(x), Math.abs(y)) != 1);
        }
        int format = 0x77C4; // korekcja L, maska 0
        for (int i = 0; i < 15; i++) {
            boolean v = (format >> i & 1) != 0;
            // bit 0 leży przy lewym górnym rogu, w wierszu 0
            if (i < 6) set(i, 8, v);
            else if (i < 8) set(i + 1, 8, v);
            else if (i == 8) set(8, 7, v);
            else set(8, 14 - i, v);
            if (i < 8) set(8, SIZE - 1 - i, v);
            else set(SIZE - 15 + i, 8, v);
        }
        set(SIZE - 8, 8, true);
    }

    private void place(byte[] cw) {
        int bit = 0;
        boolean up = true;
        for (int right = SIZE - 1; right > 0; right -= 2) {
            if (right == 6) right--;
            for (int i = 0; i < SIZE; i++) {
                int row = up ? SIZE - 1 - i : i;
                for (int col = right; col > right - 2; col--) {
                    if (fixed[row][col]) continue;
                    boolean v = bit < cw.length * 8 && (cw[bit >> 3] >> (7 - (bit & 7)) & 1) != 0;
                    bit++;
                    dark[row][col] = v ^ (row + col) % 2 == 0;
                }
            }
            up = !up;
        }
    }
}
