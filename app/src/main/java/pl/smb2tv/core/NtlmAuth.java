package pl.smb2tv.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;

/**
 * Logowanie jednego klienta: NTLMSSP, opcjonalnie opakowane w SPNEGO.
 *
 * Wchodzi każdy (dostęp bez hasła). Konto tv/tv istnieje tylko dlatego, że Windows 11 Pro
 * domyślnie odmawia połączeń gościa i wymaga podpisywania pakietów, a do tego potrzebny jest
 * klucz wyliczony z hasła. To nie jest zabezpieczenie.
 */
final class NtlmAuth {
    static final String USER = "tv";
    static final String PASSWORD = "tv";

    enum Result { CONTINUE, ANONYMOUS, GUEST, USER, DENIED }

    private static final byte[] SIG = "NTLMSSP\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] OID_SPNEGO = {0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02};
    private static final byte[] OID_NTLM =
            {0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04, 0x01, (byte) 0x82, 0x37, 0x02, 0x02, 0x0a};

    private static final int F_UNICODE = 0x1, F_TARGET = 0x4, F_SIGN = 0x10, F_SEAL = 0x20, F_NTLM = 0x200,
            F_ALWAYS_SIGN = 0x8000, F_TARGET_SERVER = 0x20000, F_ESS = 0x80000, F_TARGET_INFO = 0x800000,
            F_VERSION = 0x2000000, F_128 = 0x20000000, F_KEY_EXCH = 0x40000000, F_56 = 0x80000000;

    private final byte[] challenge = new byte[8];
    private boolean challenged;
    private boolean spnego;
    /** Lista mechanizmów z pierwszego żetonu; podpisuje się ją na końcu (mechListMIC). */
    private byte[] mechList;

    byte[] reply = new byte[0];
    /** Klucz sesji (16 bajtów) dla konta tv; null dla gościa. */
    byte[] sessionKey;

    /** Żeton SPNEGO wysyłany w odpowiedzi NEGOTIATE: obsługujemy tylko NTLM. */
    static byte[] serverHello() {
        byte[] mechs = der(0xA0, der(0x30, OID_NTLM));
        return der(0x60, concat(OID_SPNEGO, der(0xA0, der(0x30, mechs))));
    }

    Result step(byte[] token) throws IOException {
        int at = indexOf(token, SIG);
        if (at != 0) spnego = true;
        if (spnego && mechList == null) mechList = findMechList(token);
        if (at < 0) {
            // Klient zaproponował najpierw inny mechanizm: prosimy o NTLM.
            reply = negTokenResp(1, true, null, null);
            return Result.CONTINUE;
        }
        byte[] m = Arrays.copyOfRange(token, at, token.length);
        if (m.length < 12) throw new IOException("short NTLM message");
        int type = Buf.r32(m, 8);
        if (type == 1) {
            byte[] c = challengeMessage(m.length >= 16 ? Buf.r32(m, 12) : 0);
            reply = spnego ? negTokenResp(1, true, c, null) : c;
            return Result.CONTINUE;
        }
        if (type != 3 || !challenged) throw new IOException("unexpected NTLM message");
        return authenticate(m, token, at);
    }

    private byte[] challengeMessage(int clientFlags) {
        new SecureRandom().nextBytes(challenge);
        challenged = true;
        byte[] target = Buf.utf16le("SMB2TV");
        Buf info = new Buf(128);
        for (int id : new int[] {2, 1, 4, 3}) info.u16(id).u16(target.length).bytes(target);
        info.u16(7).u16(8).u64(SmbTime.toFileTime(System.currentTimeMillis()));
        info.u32(0);
        int optional = F_SIGN | F_SEAL | F_ESS | F_128 | F_56 | F_KEY_EXCH | F_ALWAYS_SIGN;
        int flags = F_UNICODE | F_TARGET | F_NTLM | F_TARGET_SERVER | F_TARGET_INFO | F_VERSION
                | (clientFlags & optional);
        Buf b = new Buf(256);
        b.bytes(SIG).u32(2);
        b.u16(target.length).u16(target.length).u32(56);
        b.u32(flags).bytes(challenge).zeros(8);
        b.u16(info.len).u16(info.len).u32(56 + target.length);
        b.u8(6).u8(1).u16(7600).zeros(3).u8(15);
        b.bytes(target).bytes(info.b, 0, info.len);
        return b.toBytes();
    }

    private Result authenticate(byte[] m, byte[] token, int at) throws IOException {
        if (m.length < 64) throw new IOException("short NTLM authenticate");
        byte[] nt = field(m, 20);
        int flags = Buf.r32(m, 60);
        java.nio.charset.Charset cs = (flags & F_UNICODE) != 0
                ? StandardCharsets.UTF_16LE : StandardCharsets.ISO_8859_1;
        String domain = new String(field(m, 28), cs);
        String user = new String(field(m, 36), cs);
        if (!user.equalsIgnoreCase(USER)) {
            reply = spnego ? negTokenResp(0, false, null, null) : new byte[0];
            return user.isEmpty() && nt.length == 0 ? Result.ANONYMOUS : Result.GUEST;
        }
        if (nt.length < 44) return Result.DENIED;
        byte[] ntHash = Crypto.md4(Buf.utf16le(PASSWORD));
        byte[] v2 = Crypto.hmac("HmacMD5", ntHash, Buf.utf16le(user.toUpperCase(Locale.ROOT) + domain));
        byte[] proof = Arrays.copyOf(nt, 16);
        byte[] expected = Crypto.hmac("HmacMD5", v2, challenge, Arrays.copyOfRange(nt, 16, nt.length));
        if (!MessageDigest.isEqual(proof, expected)) return Result.DENIED;
        byte[] key = Crypto.hmac("HmacMD5", v2, proof);
        if ((flags & F_KEY_EXCH) != 0) {
            byte[] enc = field(m, 52);
            if (enc.length != 16) throw new IOException("bad session key");
            key = Crypto.rc4(key, enc);
        }
        sessionKey = key;
        if (!spnego) {
            reply = new byte[0];
        } else {
            // Podpis listy mechanizmów odsyłamy tylko klientowi, który sam go przysłał.
            int afterNtlm = at + ntlmEnd(m);
            boolean clientSentMic = token.length - afterNtlm >= 16;
            byte[] mic = clientSentMic && mechList != null && (flags & F_ESS) != 0
                    ? serverSignature(key, flags, mechList) : null;
            reply = negTokenResp(0, false, null, mic);
        }
        return Result.USER;
    }

    /** NTLMSSP MAC serwera dla numeru sekwencyjnego 0. */
    private static byte[] serverSignature(byte[] key, int flags, byte[] msg) {
        byte[] signKey = Crypto.md5(key,
                ascii("session key to server-to-client signing key magic constant\0"));
        byte[] seq = new byte[4];
        byte[] mac = Arrays.copyOf(Crypto.hmac("HmacMD5", signKey, seq, msg), 8);
        if ((flags & F_KEY_EXCH) != 0) {
            int n = (flags & F_128) != 0 ? 16 : (flags & F_56) != 0 ? 7 : 5;
            byte[] sealKey = Crypto.md5(Arrays.copyOf(key, n),
                    ascii("session key to server-to-client sealing key magic constant\0"));
            mac = Crypto.rc4(sealKey, mac);
        }
        return new Buf(16).u32(1).bytes(mac).bytes(seq).toBytes();
    }

    /** Koniec wiadomości NTLM: najdalszy koniec któregokolwiek z jej pól. */
    private static int ntlmEnd(byte[] m) {
        int end = 64;
        for (int o = 12; o <= 52; o += 8) end = Math.max(end, Buf.r32(m, o + 4) + Buf.r16(m, o));
        return end;
    }

    private static byte[] field(byte[] m, int at) throws IOException {
        int len = Buf.r16(m, at);
        int off = Buf.r32(m, at + 4);
        if (len == 0) return new byte[0];
        if (off < 0 || off > m.length - len) throw new IOException("bad NTLM field");
        return Arrays.copyOfRange(m, off, off + len);
    }

    private static byte[] negTokenResp(int state, boolean mech, byte[] token, byte[] mic) {
        byte[] body = der(0xA0, new byte[] {0x0a, 0x01, (byte) state});
        if (mech) body = concat(body, der(0xA1, OID_NTLM));
        if (token != null) body = concat(body, der(0xA2, der(0x04, token)));
        if (mic != null) body = concat(body, der(0xA3, der(0x04, mic)));
        return der(0xA1, der(0x30, body));
    }

    /** Wycina MechTypeList (SEQUENCE OF OID) z NegTokenInit; null, gdy żeton wygląda inaczej. */
    private static byte[] findMechList(byte[] t) {
        try {
            int[] p = {0, t.length};
            if (!enter(t, p, 0x60)) return null;
            p[0] += OID_SPNEGO.length;
            if (!enter(t, p, 0xA0) || !enter(t, p, 0x30) || !enter(t, p, 0xA0)) return null;
            if (p[1] - p[0] > 1024) return null; // prawdziwa lista ma kilkadziesiąt bajtów
            return Arrays.copyOfRange(t, p[0], p[1]);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Wchodzi do elementu DER o danym znaczniku: p = {początek, koniec zawartości}. */
    private static boolean enter(byte[] t, int[] p, int tag) {
        if ((t[p[0]] & 0xFF) != tag) return false;
        int len = t[p[0] + 1] & 0xFF;
        int start = p[0] + 2;
        if (len >= 0x80) {
            int n = len & 0x7F;
            if (n == 0 || n > 3) return false;
            len = 0;
            for (int i = 0; i < n; i++) len = len << 8 | (t[start++] & 0xFF);
        }
        if (start + len > t.length) return false;
        p[0] = start;
        p[1] = start + len;
        return true;
    }

    private static byte[] der(int tag, byte[] body) {
        Buf b = new Buf(body.length + 6).u8(tag);
        int n = body.length;
        if (n < 0x80) b.u8(n);
        else if (n < 0x100) b.u8(0x81).u8(n);
        else b.u8(0x82).u8(n >> 8).u8(n);
        return b.bytes(body).toBytes();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        return new Buf(a.length + b.length).bytes(a).bytes(b).toBytes();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
