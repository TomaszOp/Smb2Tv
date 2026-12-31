package pl.smb2tv.core;

/** Minimalna usługa RPC srvsvc: dzięki niej komputer widzi, że udostępniony jest Download. */
final class SrvSvc {
    private static final int MAX_FRAG = 4280;
    private static final byte[] NDR32 = {0x04, 0x5d, (byte) 0x88, (byte) 0x8a, (byte) 0xeb, 0x1c, (byte) 0xc9, 0x11,
            (byte) 0x9f, (byte) 0xe8, 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60, 0x02, 0x00, 0x00, 0x00};

    private SrvSvc() {}

    /** @return odpowiedź na jeden pakiet DCE/RPC; pusta, gdy pakiet jest nieprawidłowy */
    static byte[] handle(byte[] in, Share share) {
        if (in.length < 24 || in[0] != 5) return new byte[0];
        int type = in[2] & 0xFF;
        int callId = Buf.r32(in, 12);
        try {
            if (type == 11 || type == 14) return bindAck(in, type == 11 ? 12 : 15, callId);
            if (type == 0) return response(in, callId, share);
        } catch (IndexOutOfBoundsException e) {
            return fault(callId, 0x000006F7); // RPC_X_BAD_STUB_DATA
        }
        return fault(callId, 0x1C010002);
    }

    private static Buf header(int type, int flags, int callId) {
        return new Buf(512).u8(5).u8(0).u8(type).u8(flags).u32(0x10).u16(0).u16(0).u32(callId);
    }

    private static byte[] finish(Buf b) {
        b.put16(8, b.len);
        return b.toBytes();
    }

    private static byte[] bindAck(byte[] in, int type, int callId) {
        Buf b = header(type, 3, callId);
        b.u16(MAX_FRAG).u16(MAX_FRAG).u32(0x53F0);
        b.u16(13).bytes("\\PIPE\\srvsvc".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).u8(0);
        b.align(0, 4);
        int n = in[24] & 0xFF;
        b.u8(n).zeros(3);
        int p = 28;
        for (int i = 0; i < n; i++) {
            int syntaxes = in[p + 2] & 0xFF;
            p += 24;
            boolean ok = false;
            for (int s = 0; s < syntaxes; s++, p += 20) {
                boolean same = true;
                for (int k = 0; k < 20; k++) same &= in[p + k] == NDR32[k];
                ok |= same;
            }
            if (ok) b.u16(0).u16(0).bytes(NDR32);
            else b.u16(2).u16(2).zeros(20); // odrzucone: nieobsługiwany format (np. NDR64)
        }
        return finish(b);
    }

    private static byte[] fault(int callId, int status) {
        return finish(header(3, 3, callId).u32(32).u16(0).u16(0).u32(status).u32(0));
    }

    private static byte[] response(byte[] in, int callId, Share share) {
        int ctx = Buf.r16(in, 20);
        int op = Buf.r16(in, 22);
        Buf stub = new Buf(1024);
        if (op == 15) {
            // NetShareEnumAll: nazwa serwera, potem poziom szczegółowości
            int p = skipString(in, 24);
            int level = Buf.r32(in, p);
            if (level != 0 && level != 1) {
                stub.u32(level).u32(level).u32(0).u32(0).u32(0).u32(124); // ERROR_INVALID_LEVEL
            } else {
                shareEnum(stub, level, share);
            }
        } else if (op == 21) {
            stub.u32(101).u32(0x20000).u32(500).u32(0x20004).u32(6).u32(1).u32(0x00809003).u32(0x20008);
            string(stub, "SMB2TV");
            string(stub, "SMB2TV");
            stub.u32(0);
        } else {
            return fault(callId, 0x1C010002); // nca_op_rng_error
        }
        return finish(header(2, 3, callId).u32(stub.len).u16(ctx).u16(0).bytes(stub.b, 0, stub.len));
    }

    private static void shareEnum(Buf s, int level, Share share) {
        int n = 2; // udział i IPC$
        s.u32(level).u32(level).u32(0x20000).u32(n).u32(0x20004).u32(n);
        int ref = 0x20008;
        for (int i = 0; i < n; i++) {
            s.u32(ref);
            ref += 4;
            if (level == 1) {
                s.u32(i < n - 1 ? 0 : 0x80000003L).u32(ref);
                ref += 4;
            }
        }
        for (int i = 0; i < n; i++) {
            string(s, i < n - 1 ? share.name : "IPC$");
            if (level == 1) string(s, "");
        }
        s.u32(n).u32(0).u32(0);
    }

    private static void string(Buf s, String v) {
        s.u32(v.length() + 1).u32(0).u32(v.length() + 1).utf16(v).u16(0).align(0, 4);
    }

    private static int skipString(byte[] in, int p) {
        if (Buf.r32(in, p) == 0) return p + 4;
        int count = Buf.r32(in, p + 12);
        if (count < 0 || count > in.length) throw new IndexOutOfBoundsException();
        return (p + 16 + count * 2 + 3) & ~3;
    }
}
