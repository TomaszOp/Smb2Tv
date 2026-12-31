package pl.smb2tv.core;

import static pl.smb2tv.core.Buf.r16;
import static pl.smb2tv.core.Buf.r32;
import static pl.smb2tv.core.Buf.r64;
import static pl.smb2tv.core.Buf.r8;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Jedno połączenie klienta. Polecenia są wykonywane po kolei, w jednym wątku. */
final class SmbConnection implements Runnable {
    private static final int MAX_IO = 1 << 20;
    private static final int MAX_FRAME = MAX_IO + (1 << 16);
    private static final int MAX_CREDITS = 512;
    private static final int MAX_OPEN = 256;
    private static final int HDR = 64;
    private static final int FLAG_RESPONSE = 1, FLAG_RELATED = 4, FLAG_SIGNED = 8;
    private static final int ALL_ACCESS = 0x001F01FF;

    private static final int NEGOTIATE = 0, SESSION_SETUP = 1, LOGOFF = 2, TREE_CONNECT = 3, TREE_DISCONNECT = 4,
            CREATE = 5, CLOSE = 6, FLUSH = 7, READ = 8, WRITE = 9, LOCK = 10, IOCTL = 11, CANCEL = 12, ECHO = 13,
            QUERY_DIRECTORY = 14, CHANGE_NOTIFY = 15, QUERY_INFO = 16, SET_INFO = 17;
    /** Długość stałej części żądania dla kolejnych poleceń. */
    private static final int[] MIN_BODY = {36, 24, 4, 8, 4, 56, 24, 24, 48, 48, 48, 56, 4, 4, 32, 32, 40, 32};

    private static final class Session {
        NtlmAuth auth;
        boolean ready;
        byte[] key;
        boolean mustSign;
        final Map<Integer, Tree> trees = new HashMap<>();
    }

    private static final class Tree {
        final Share share; // null = IPC$

        Tree(Share share) {
            this.share = share;
        }
    }

    final Socket socket;
    volatile long lastActivity = System.nanoTime();
    private final SmbServer server;
    private final Map<Long, Session> sessions = new HashMap<>();
    private final Map<Long, OpenFile> opens = new HashMap<>();

    private byte[] in = new byte[1 << 16];
    private Buf out = new Buf(1 << 16);
    private int credits = 1;
    private int dialect;
    /** Parametry z NEGOTIATE, które klient może później sprawdzić (ochrona przed podmianą). */
    private byte[] negotiated;

    // Bieżące polecenie
    private int body;
    private int end;
    private Session session;
    private long sessionId;
    private Tree tree;
    private int treeId;
    private long relatedFile;

    SmbConnection(SmbServer server, Socket socket) {
        this.server = server;
        this.socket = socket;
    }

    @Override
    public void run() {
        try {
            InputStream is = socket.getInputStream();
            OutputStream os = socket.getOutputStream();
            byte[] head = new byte[4];
            while (true) {
                readFully(is, head, 4);
                int len = r8(head, 1) << 16 | r8(head, 2) << 8 | r8(head, 3);
                if (head[0] != 0) {
                    if (r8(head, 0) == 0x85 && len == 0) continue;
                    return;
                }
                if (len < 32 || len > MAX_FRAME) return;
                if (in.length < len) in = new byte[Math.min(MAX_FRAME, Math.max(len, in.length * 2))];
                readFully(is, in, len);
                lastActivity = System.nanoTime();
                out.len = 0;
                out.zeros(4);
                if (!frame(len)) return;
                if (out.len > 4) {
                    int n = out.len - 4;
                    out.b[1] = (byte) (n >> 16);
                    out.b[2] = (byte) (n >> 8);
                    out.b[3] = (byte) n;
                    os.write(out.b, 0, out.len);
                    lastActivity = System.nanoTime();
                }
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // Rozłączenie, uszkodzony pakiet albo brak pamięci: kończymy to połączenie, a nie całą aplikację.
        } finally {
            for (OpenFile f : new ArrayList<>(opens.values())) {
                drop(f);
                SmbServer.closeQuietly(f);
            }
            SmbServer.closeQuietly(socket);
            server.closed(this);
        }
    }

    private static void readFully(InputStream is, byte[] b, int n) throws IOException {
        int got = 0;
        while (got < n) {
            int r = is.read(b, got, n - got);
            if (r < 0) throw new EOFException();
            got += r;
        }
    }

    private boolean frame(int len) throws IOException {
        if (r32(in, 0) == 0x424D53FF) return smb1Negotiate(len);
        int pos = 0;
        int previousStart = -1;
        byte[] previousKey = null;
        int status = 0;
        while (true) {
            if (len - pos < HDR || r32(in, pos) != 0x424D53FE) return false;
            int next = r32(in, pos + 20);
            if (next != 0 && (next < HDR || (next & 7) != 0 || next > len - pos)) return false;
            end = next == 0 ? len : pos + next;
            int cmd = r16(in, pos + 12);
            int flags = r32(in, pos + 16);
            if (cmd != CANCEL) {
                int start = 4 + (previousStart < 0 ? 0 : (out.len - 4 + 7) & ~7);
                if (previousStart >= 0) {
                    out.align(4, 8);
                    out.put32(previousStart + 20, start - previousStart);
                    sign(previousStart, previousKey);
                }
                boolean related = (flags & FLAG_RELATED) != 0;
                status = one(pos, start, cmd, flags, related, status);
                if (status == DISCONNECT) return false;
                previousStart = start;
                previousKey = responseKey;
            }
            if (next == 0) break;
            pos += next;
        }
        if (previousStart >= 0) sign(previousStart, previousKey);
        return true;
    }

    private static final int DISCONNECT = -1;
    /** Klucz, którym trzeba podpisać bieżącą odpowiedź; null = bez podpisu. */
    private byte[] responseKey;

    private int one(int pos, int start, int cmd, int flags, boolean related, int previousStatus) throws IOException {
        body = pos + HDR;
        int charge = Math.max(1, r16(in, pos + 6));
        int wanted = Math.max(1, r16(in, pos + 14));
        credits = Math.max(0, credits - charge);
        int grant = Math.min(wanted, MAX_CREDITS - credits);
        if (grant < 1) grant = credits == 0 ? 1 : 0;
        credits += grant;

        if (!related) {
            sessionId = r64(in, pos + 40);
            session = sessions.get(sessionId);
            treeId = r32(in, pos + 36);
            tree = session == null ? null : session.trees.get(treeId);
            relatedFile = -1;
        }
        // Znaczniki odpowiedzi wpisujemy na końcu, bo SESSION_SETUP i TREE_CONNECT nadają identyfikatory.
        out.u32(0x424D53FE).u16(HDR).u16(r16(in, pos + 6)).u32(0).u16(cmd).u16(grant);
        out.u32(FLAG_RESPONSE | (related ? FLAG_RELATED : 0)).u32(0);
        out.u64(r64(in, pos + 24)).u32(0).u32(0).u64(0).zeros(16);

        responseKey = null;
        int status;
        try {
            if (cmd >= MIN_BODY.length) throw new SmbError(SmbError.NOT_SUPPORTED);
            if (end - body < MIN_BODY[cmd]) throw new SmbError(SmbError.INVALID_PARAMETER);
            if (dialect == 0 && cmd != NEGOTIATE) return DISCONNECT;
            if (cmd != NEGOTIATE && cmd != SESSION_SETUP && cmd != ECHO) {
                if (session == null || !session.ready) throw new SmbError(SmbError.USER_SESSION_DELETED);
                checkSignature(pos, flags);
            } else if (cmd == SESSION_SETUP && session != null && session.key != null && (flags & FLAG_SIGNED) != 0) {
                checkSignature(pos, flags);
            }
            // Jeden pakiet może zawierać setki odczytów po 1 MB, a odpowiedź powstaje w pamięci.
            if (start > MAX_FRAME) throw new SmbError(SmbError.INSUFFICIENT_RESOURCES);
            if (related && previousStatus < 0 && previousStatus != SmbError.BUFFER_OVERFLOW) {
                throw new SmbError(previousStatus);
            }
            if (cmd > TREE_CONNECT && cmd != ECHO && cmd != CANCEL) {
                if (tree == null) throw new SmbError(SmbError.NETWORK_NAME_DELETED);
            }
            status = dispatch(cmd);
            if (status == DISCONNECT) return DISCONNECT;
        } catch (SmbError e) {
            status = e.status;
            out.len = start + HDR;
            out.u16(9).u16(0).u32(0).u8(0);
        }
        out.put32(start + 8, status);
        out.put32(start + 36, treeId);
        out.put32(start + 40, sessionId);
        out.put32(start + 44, sessionId >>> 32);
        return status;
    }

    private void checkSignature(int pos, int flags) throws SmbError {
        if (session.key == null) return;
        if ((flags & FLAG_SIGNED) == 0) {
            if (session.mustSign) throw new SmbError(SmbError.ACCESS_DENIED);
            return;
        }
        responseKey = session.key;
        byte[] got = Arrays.copyOfRange(in, pos + 48, pos + 64);
        Arrays.fill(in, pos + 48, pos + 64, (byte) 0);
        if (!MessageDigest.isEqual(got, mac(session.key, in, pos, end - pos))) {
            throw new SmbError(SmbError.ACCESS_DENIED);
        }
    }

    private void sign(int start, byte[] key) {
        if (key == null) return;
        out.put32(start + 16, r32(out.b, start + 16) | FLAG_SIGNED);
        System.arraycopy(mac(key, out.b, start, out.len - start), 0, out.b, start + 48, 16);
    }

    private static byte[] mac(byte[] key, byte[] b, int off, int n) {
        try {
            javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
            m.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            m.update(b, off, n);
            return Arrays.copyOf(m.doFinal(), 16);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private int dispatch(int cmd) throws SmbError, IOException {
        switch (cmd) {
            case NEGOTIATE: return negotiate();
            case SESSION_SETUP: return sessionSetup();
            case LOGOFF: return logoff();
            case TREE_CONNECT: return treeConnect();
            case TREE_DISCONNECT: return treeDisconnect();
            case CREATE: return create();
            case CLOSE: return close();
            case FLUSH: return flush();
            case READ: return read();
            case WRITE: return write();
            case LOCK:
                // Blokad nie prowadzimy; odmowa psułaby programy, które blokują plik tylko z ostrożności.
                find(body + 8);
                return empty();
            case IOCTL: return ioctl();
            case ECHO: return empty();
            case QUERY_DIRECTORY: return queryDirectory();
            case QUERY_INFO: return queryInfo();
            case SET_INFO: return setInfo();
            case CHANGE_NOTIFY:
            default: throw new SmbError(SmbError.NOT_SUPPORTED);
        }
    }

    private int empty() {
        out.u16(4).u16(0);
        return SmbError.OK;
    }

    // ---- połączenie i logowanie ----

    /** Klient zaczyna od SMB1 i w nim pyta o SMB2. Samego SMB1 nie obsługujemy. */
    private boolean smb1Negotiate(int len) {
        if (dialect != 0 || len < 36 || r8(in, 4) != 0x72) return false;
        String s = new String(in, 35, len - 35, StandardCharsets.ISO_8859_1);
        int d = s.contains("SMB 2.???") ? 0x02FF : s.contains("SMB 2.002") ? 0x0202 : 0;
        if (d == 0) return false;
        dialect = d;
        out.u32(0x424D53FE).u16(HDR).u16(0).u32(0).u16(NEGOTIATE).u16(1).u32(FLAG_RESPONSE).zeros(HDR - 20);
        negotiateBody();
        return true;
    }

    private int negotiate() throws SmbError {
        if (dialect != 0 && dialect != 0x02FF) return DISCONNECT;
        int n = r16(in, body + 2);
        if (n == 0 || end - body < 36 + 2 * n) throw new SmbError(SmbError.INVALID_PARAMETER);
        int best = 0;
        for (int i = 0; i < n; i++) {
            int d = r16(in, body + 36 + 2 * i);
            if ((d == 0x0202 || d == 0x0210) && d > best) best = d;
        }
        if (best == 0) throw new SmbError(SmbError.NOT_SUPPORTED);
        dialect = best;
        negotiated = new Buf(24).bytes(in, body + 8, 4).bytes(in, body + 12, 16).bytes(in, body + 4, 2).toBytes();
        negotiateBody();
        return SmbError.OK;
    }

    private int capabilities() {
        return dialect == 0x0210 ? 4 : 0; // LARGE_MTU
    }

    private int maxIo() {
        return dialect == 0x0210 ? MAX_IO : 1 << 16;
    }

    private void negotiateBody() {
        byte[] token = NtlmAuth.serverHello();
        out.u16(65).u16(1).u16(dialect).u16(0).bytes(server.guid).u32(capabilities());
        out.u32(maxIo()).u32(maxIo()).u32(maxIo());
        out.u64(SmbTime.toFileTime(System.currentTimeMillis())).u64(0);
        out.u16(HDR + 64).u16(token.length).u32(0).bytes(token);
    }

    private int sessionSetup() throws SmbError {
        byte[] token = slice(r16(in, body + 12), r16(in, body + 14));
        if (session == null) {
            if (sessionId != 0) throw new SmbError(SmbError.USER_SESSION_DELETED);
            if (sessions.size() >= 64) throw new SmbError(SmbError.INSUFFICIENT_RESOURCES);
            session = new Session();
            sessionId = server.nextId();
            sessions.put(sessionId, session);
        }
        if (session.auth == null) session.auth = new NtlmAuth();
        NtlmAuth auth = session.auth;
        NtlmAuth.Result r;
        try {
            r = auth.step(token);
        } catch (IOException | IndexOutOfBoundsException e) {
            r = NtlmAuth.Result.DENIED;
        }
        int sessionFlags = 0;
        int status = SmbError.OK;
        switch (r) {
            case CONTINUE:
                status = SmbError.MORE_PROCESSING;
                break;
            case DENIED:
                session.auth = null;
                if (!session.ready) sessions.remove(sessionId);
                throw new SmbError(SmbError.LOGON_FAILURE);
            case ANONYMOUS:
                sessionFlags = 2;
                break;
            case GUEST:
                sessionFlags = 1;
                break;
            default:
                if (session.key == null) session.key = auth.sessionKey;
                session.mustSign = (r8(in, body + 3) & 2) != 0;
                responseKey = session.key;
        }
        if (status == SmbError.OK) {
            session.ready = true;
            session.auth = null;
        }
        out.u16(9).u16(sessionFlags).u16(HDR + 8).u16(auth.reply.length).bytes(auth.reply);
        return status;
    }

    private int logoff() {
        for (Tree t : session.trees.values()) closeAll(t);
        sessions.remove(sessionId);
        session = null;
        return empty();
    }

    private int treeConnect() throws SmbError {
        String path = string(r16(in, body + 4), r16(in, body + 6));
        String name = path.substring(path.lastIndexOf('\\') + 1);
        Tree t = null;
        if (name.equalsIgnoreCase("IPC$")) {
            t = new Tree(null);
        } else {
            Share s = server.share();
            if (s.name.equalsIgnoreCase(name) && s.root.isDirectory()) t = new Tree(s);
        }
        if (t == null) throw new SmbError(SmbError.BAD_NETWORK_NAME);
        if (session.trees.size() >= 256) throw new SmbError(SmbError.INSUFFICIENT_RESOURCES);
        treeId = (int) server.nextId();
        tree = t;
        session.trees.put(treeId, t);
        out.u16(16).u8(t.share == null ? 2 : 1).u8(0).u32(0x30).u32(0).u32(ALL_ACCESS);
        return SmbError.OK;
    }

    private int treeDisconnect() {
        closeAll(tree);
        session.trees.remove(treeId);
        return empty();
    }

    private void closeAll(Tree t) {
        for (OpenFile f : new ArrayList<>(opens.values())) {
            if (owner.get(f.id) == t) {
                drop(f);
                SmbServer.closeQuietly(f);
            }
        }
    }

    // ---- uchwyty ----

    private final Map<Long, Tree> owner = new HashMap<>();

    private void add(OpenFile f) {
        opens.put(f.id, f);
        owner.put(f.id, tree);
        server.track(f, true);
        relatedFile = f.id;
    }

    private void drop(OpenFile f) {
        opens.remove(f.id);
        owner.remove(f.id);
        server.track(f, false);
    }

    private OpenFile find(int at) throws SmbError {
        long id = r64(in, at + 8);
        if (id == -1) id = relatedFile;
        OpenFile f = opens.get(id);
        if (f == null || owner.get(id) != tree) throw new SmbError(SmbError.FILE_CLOSED);
        relatedFile = id;
        return f;
    }

    private byte[] slice(int off, int len) throws SmbError {
        int from = body - HDR + off;
        if (len == 0) return new byte[0];
        if (off < HDR || len < 0 || from < 0 || len > end - from) throw new SmbError(SmbError.INVALID_PARAMETER);
        return Arrays.copyOfRange(in, from, from + len);
    }

    private String string(int off, int len) throws SmbError {
        return new String(slice(off, len), StandardCharsets.UTF_16LE);
    }

    private int create() throws SmbError {
        int access = r32(in, body + 24);
        int disposition = r32(in, body + 36);
        int options = r32(in, body + 40);
        String name = string(r16(in, body + 44), r16(in, body + 46));
        if (opens.size() >= MAX_OPEN || server.tooManyOpen()) throw new SmbError(SmbError.INSUFFICIENT_RESOURCES);
        if (tree.share == null) {
            String p = name.startsWith("\\") ? name.substring(1) : name;
            if (!p.equalsIgnoreCase("srvsvc")) throw new SmbError(SmbError.NAME_NOT_FOUND);
            OpenFile f = new OpenFile(server.nextId(), null, null, false, true);
            add(f);
            out.u16(89).u8(0).u8(0).u32(1).zeros(48).u32(0x80).u32(0).u64(f.id).u64(f.id).u32(0).u32(0);
            return SmbError.OK;
        }
        if (disposition < 0 || disposition > 5) throw new SmbError(SmbError.INVALID_PARAMETER);
        File file = null;
        try {
            file = Fs.resolve(tree.share.root, name);
            boolean exists = file.exists();
            boolean wantDir = (options & 0x1) != 0;
            boolean wantFile = (options & 0x40) != 0;
            boolean isRoot = file.equals(tree.share.root.getCanonicalFile());
            int action;
            if (exists) {
                if (disposition == 2) throw new SmbError(SmbError.NAME_COLLISION);
                boolean dir = file.isDirectory();
                if (dir && wantFile) throw new SmbError(SmbError.IS_A_DIRECTORY);
                if (!dir && wantDir) throw new SmbError(SmbError.NOT_A_DIRECTORY);
                boolean overwrite = disposition == 0 || disposition >= 4;
                if (dir && overwrite) throw new SmbError(SmbError.NAME_COLLISION);
                action = overwrite ? (disposition == 0 ? 0 : 3) : 1;
            } else {
                if (!file.getParentFile().isDirectory()) throw new SmbError(SmbError.PATH_NOT_FOUND);
                if (disposition == 1 || disposition == 4) throw new SmbError(SmbError.NAME_NOT_FOUND);
                action = 2;
                if (wantDir && !file.mkdir()) {
                    throw new SmbError(file.exists() ? SmbError.NAME_COLLISION : SmbError.ACCESS_DENIED);
                }
            }
            boolean dir = file.isDirectory();
            if ((options & 0x1000) != 0 && isRoot) throw new SmbError(SmbError.CANNOT_DELETE);
            OpenFile f = new OpenFile(server.nextId(), tree.share, file, dir, false);
            if (!dir) openData(f, access, action);
            f.deleteOnClose = (options & 0x1000) != 0;
            add(f);
            out.u16(89).u8(0).u8(0).u32(action);
            times(f).u64(f.size()).u64(f.size()).u32(attributes(f.file, dir)).u32(0);
            out.u64(f.id).u64(f.id).u32(0).u32(0);
            return SmbError.OK;
        } catch (IOException e) {
            throw SmbError.from(e, null);
        }
    }

    private static void openData(OpenFile f, int access, int action) throws IOException {
        boolean maximum = (access & 0x02000000) != 0;
        boolean write = action != 1 || (access & (0x2 | 0x4 | 0x40000000 | 0x10000000)) != 0;
        boolean read = (access & (0x1 | 0x20 | 0x80000000 | 0x20000000)) != 0;
        if (write || maximum) {
            try {
                f.data = new RandomAccessFile(f.file, "rw");
                f.writable = true;
                if (action == 0 || action == 3) f.setSize(0);
                if (action == 2) f.written = true;
            } catch (IOException e) {
                if (write) throw e;
            }
        }
        if (f.data == null && (read || maximum)) f.data = new RandomAccessFile(f.file, "r");
    }

    private int close() throws SmbError {
        OpenFile f = find(body + 8);
        boolean details = (r16(in, body + 2) & 1) != 0 && !f.pipe;
        drop(f);
        relatedFile = f.id;
        try {
            f.finish();
        } catch (IOException e) {
            throw SmbError.from(e, f.file);
        }
        if (f.written && !f.deleteOnClose) server.listener().onFileWritten(f.file);
        out.u16(60).u16(details ? 1 : 0).u32(0);
        if (details && f.file.exists()) {
            times(f).u64(f.size()).u64(f.size()).u32(attributes(f.file, f.directory));
        } else {
            out.zeros(52);
        }
        return SmbError.OK;
    }

    private int flush() throws SmbError {
        OpenFile f = find(body + 8);
        try {
            if (f.data != null && f.writable) f.data.getFD().sync();
        } catch (IOException e) {
            throw SmbError.from(e, f.file);
        }
        return empty();
    }

    private int read() throws SmbError {
        int n = r32(in, body + 4);
        long offset = r64(in, body + 8);
        OpenFile f = find(body + 16);
        if (n < 0 || n > maxIo() || offset < 0) throw new SmbError(SmbError.INVALID_PARAMETER);
        int start = out.len;
        out.u16(17).u8(HDR + 16).u8(0).u32(0).u32(0).u32(0);
        int got;
        int status = SmbError.OK;
        if (f.pipe) {
            byte[] data = takePipe(f, n);
            if (f.pipeOut.length > 0) status = SmbError.BUFFER_OVERFLOW;
            out.bytes(data);
            got = data.length;
        } else {
            if (f.directory) throw new SmbError(SmbError.INVALID_DEVICE_REQUEST);
            if (f.data == null) throw new SmbError(SmbError.ACCESS_DENIED);
            out.need(n);
            try {
                got = f.read(offset, out.b, out.len, n);
            } catch (IOException e) {
                throw SmbError.from(e, f.file);
            }
            if (got < Math.max(n == 0 ? 0 : 1, r32(in, body + 32))) throw new SmbError(SmbError.END_OF_FILE);
            out.len += got;
            server.listener().onBytes(f.file.getName(), got, false);
        }
        out.put32(start + 4, got);
        return status;
    }

    private int write() throws SmbError {
        int off = body - HDR + r16(in, body + 2);
        int n = r32(in, body + 4);
        long offset = r64(in, body + 8);
        OpenFile f = find(body + 16);
        if (n < 0 || n > maxIo() || (n > 0 && (off < body || n > end - off)) || offset < 0) {
            throw new SmbError(SmbError.INVALID_PARAMETER);
        }
        if (f.pipe) {
            f.pipeOut = SrvSvc.handle(Arrays.copyOfRange(in, off, off + n), server.share());
        } else {
            if (f.directory) throw new SmbError(SmbError.INVALID_DEVICE_REQUEST);
            if (!f.writable) throw new SmbError(SmbError.ACCESS_DENIED);
            try {
                f.write(offset, in, off, n);
            } catch (IOException e) {
                throw SmbError.from(e, f.file);
            }
            server.listener().onBytes(f.file.getName(), n, true);
        }
        out.u16(17).u16(0).u32(n).u32(0).u32(0);
        return SmbError.OK;
    }

    private static byte[] takePipe(OpenFile f, int max) {
        int n = Math.min(max, f.pipeOut.length);
        byte[] r = Arrays.copyOf(f.pipeOut, n);
        f.pipeOut = Arrays.copyOfRange(f.pipeOut, n, f.pipeOut.length);
        return r;
    }

    private int ioctl() throws SmbError {
        int code = r32(in, body + 4);
        byte[] input = slice(r32(in, body + 24), r32(in, body + 28));
        int max = r32(in, body + 44);
        byte[] result;
        int status = SmbError.OK;
        if (code == 0x00140204) { // VALIDATE_NEGOTIATE_INFO
            if (negotiated != null && (input.length < 22 || !Arrays.equals(negotiated, Arrays.copyOf(input, 22)))) {
                return DISCONNECT;
            }
            result = new Buf(24).u32(capabilities()).bytes(server.guid).u16(1).u16(dialect).toBytes();
        } else if (code == 0x0011C017) { // PIPE_TRANSCEIVE
            OpenFile f = find(body + 8);
            if (!f.pipe) throw new SmbError(SmbError.INVALID_DEVICE_REQUEST);
            f.pipeOut = SrvSvc.handle(input, server.share());
            result = takePipe(f, Math.max(0, Math.min(max, 1 << 16)));
            if (f.pipeOut.length > 0) status = SmbError.BUFFER_OVERFLOW;
        } else if (code == 0x00060194 || code == 0x000601B0) { // odwołania DFS
            throw new SmbError(SmbError.NOT_FOUND);
        } else {
            throw new SmbError(SmbError.INVALID_DEVICE_REQUEST);
        }
        out.u16(49).u16(0).u32(code).bytes(in, body + 8, 16);
        out.u32(HDR + 48).u32(0).u32(HDR + 48).u32(result.length).u32(0).u32(0).bytes(result);
        return status;
    }

    // ---- listowanie ----

    private int queryDirectory() throws SmbError {
        int cls = r8(in, body + 2);
        int flags = r8(in, body + 3);
        OpenFile f = find(body + 8);
        String pattern = string(r16(in, body + 24), r16(in, body + 26));
        int max = r32(in, body + 28);
        if (!f.directory) throw new SmbError(SmbError.INVALID_PARAMETER);
        if (max < 0 || max > maxIo()) throw new SmbError(SmbError.INVALID_PARAMETER);
        if (cls != 1 && cls != 2 && cls != 3 && cls != 12 && cls != 37 && cls != 38) {
            throw new SmbError(SmbError.NOT_SUPPORTED);
        }
        if (f.listing == null || (flags & 0x11) != 0) {
            if (f.pattern == null || (flags & 0x10) != 0 || !pattern.isEmpty()) {
                f.pattern = pattern.isEmpty() ? "*" : pattern;
            }
            f.listing = null;
            if (server.tooManyListed()) throw new SmbError(SmbError.INSUFFICIENT_RESOURCES);
            f.listing = list(f);
            f.listingPos = 0;
            f.listingStarted = false;
        }
        int start = out.len;
        out.u16(9).u16(HDR + 8).u32(0);
        int data = out.len;
        int last = -1;
        while (f.listingPos < f.listing.length) {
            String name = f.listing[f.listingPos];
            int at = last < 0 ? data : data + ((out.len - data + 7) & ~7);
            int size = entryFixed(cls) + 2 * name.length();
            if (at - data + size > max) {
                if (last < 0) throw new SmbError(SmbError.INFO_LENGTH_MISMATCH);
                break;
            }
            f.listingPos++;
            File e = name.equals(".") || name.equals("..") ? f.file : new File(f.file, name);
            long mtime = e.lastModified();
            if (mtime == 0 && !e.exists()) continue; // zniknął w międzyczasie
            if (last >= 0) {
                out.align(data, 8);
                out.put32(last, at - last);
            }
            last = at;
            entry(cls, e, name, mtime);
            if ((flags & 2) != 0) break;
        }
        if (last < 0) {
            f.listing = new String[0]; // koniec: lista nie jest już potrzebna
            f.listingPos = 0;
            throw new SmbError(f.listingStarted ? SmbError.NO_MORE_FILES : SmbError.NO_SUCH_FILE);
        }
        f.listingStarted = true;
        out.put32(start + 4, out.len - data);
        return SmbError.OK;
    }

    private static String[] list(OpenFile f) throws SmbError {
        String[] names = f.file.list();
        if (names == null) throw new SmbError(SmbError.ACCESS_DENIED);
        List<String> r = new ArrayList<>(names.length + 2);
        if (Wildcard.matches(f.pattern, ".")) r.add(".");
        if (Wildcard.matches(f.pattern, "..")) r.add("..");
        for (String n : names) {
            if (Fs.isListable(n) && Wildcard.matches(f.pattern, n)) r.add(n);
        }
        return r.toArray(new String[0]);
    }

    private static int entryFixed(int cls) {
        switch (cls) {
            case 1: return 64;
            case 2: return 68;
            case 3: return 94;
            case 12: return 12;
            case 37: return 104;
            default: return 80;
        }
    }

    private void entry(int cls, File e, String name, long mtime) {
        boolean dir = e.isDirectory();
        long size = dir ? 0 : e.length();
        byte[] n = Buf.utf16le(name);
        out.u32(0).u32(0);
        if (cls != 12) {
            long t = SmbTime.toFileTime(mtime);
            out.u64(t).u64(t).u64(t).u64(t).u64(size).u64(size).u32(attributes(e, dir));
        }
        out.u32(n.length);
        if (cls != 1 && cls != 12) out.u32(0);
        if (cls == 3 || cls == 37) out.u8(0).u8(0).zeros(24);
        if (cls == 37) out.u16(0);
        if (cls == 38) out.u32(0);
        if (cls == 37 || cls == 38) out.u64(index(e));
        out.bytes(n);
    }

    private static int attributes(File f, boolean dir) {
        return (dir ? 0x10 : 0x20) | (f.getName().startsWith(".") ? 0x2 : 0);
    }

    private static long index(File f) {
        long h = 1125899906842597L;
        String p = f.getPath();
        for (int i = 0; i < p.length(); i++) h = 31 * h + p.charAt(i);
        return h == 0 ? 1 : h;
    }

    private Buf times(OpenFile f) {
        long t = SmbTime.toFileTime(f.mtime());
        return out.u64(t).u64(t).u64(t).u64(t);
    }

    // ---- informacje ----

    private int queryInfo() throws SmbError {
        int type = r8(in, body + 2);
        int cls = r8(in, body + 3);
        int max = r32(in, body + 4);
        OpenFile f = find(body + 24);
        if (f.pipe) throw new SmbError(SmbError.NOT_SUPPORTED);
        Buf saved = out;
        Buf r = new Buf(256);
        boolean variable = false;
        try {
            out = r; // pomocnicze metody piszą do out
            if (type == 1) variable = fileInfo(f, cls);
            else if (type == 2) variable = fsInfo(f, cls);
            else if (type == 3) everyone(r);
            else throw new SmbError(SmbError.NOT_SUPPORTED);
        } finally {
            out = saved;
        }
        int n = r.len;
        int status = SmbError.OK;
        if (max < 0 || n > max) {
            if (type == 3) {
                out.u16(9).u16(0).u32(4).u32(n);
                return SmbError.BUFFER_TOO_SMALL;
            }
            if (!variable || max < 8) throw new SmbError(SmbError.INFO_LENGTH_MISMATCH);
            n = max;
            status = SmbError.BUFFER_OVERFLOW;
        }
        out.u16(9).u16(HDR + 8).u32(n).bytes(r.b, 0, n);
        return status;
    }

    /** @return czy odpowiedź kończy się nazwą, którą wolno uciąć */
    private boolean fileInfo(OpenFile f, int cls) throws SmbError {
        long size = f.size();
        int attr = attributes(f.file, f.directory);
        byte[] name = Buf.utf16le(relative(f));
        switch (cls) {
            case 4:
                times(f).u32(attr).u32(0);
                return false;
            case 5:
                standard(f, size);
                return false;
            case 6:
                out.u64(index(f.file));
                return false;
            case 7:
                out.u32(0);
                return false;
            case 8:
                out.u32(ALL_ACCESS);
                return false;
            case 9:
                out.u32(name.length).bytes(name);
                return true;
            case 14:
                out.u64(0);
                return false;
            case 16:
            case 17:
                out.u32(0);
                return false;
            case 18:
                times(f).u32(attr).u32(0);
                standard(f, size);
                out.u64(index(f.file)).u32(0).u32(ALL_ACCESS).u64(0).u32(0).u32(0);
                out.u32(name.length).bytes(name);
                return true;
            case 22:
                if (!f.directory) {
                    byte[] s = Buf.utf16le("::$DATA");
                    out.u32(0).u32(s.length).u64(size).u64(size).bytes(s);
                }
                return true;
            case 28:
                out.u64(size).u16(0).u8(0).u8(0).u8(0).zeros(3);
                return false;
            case 34:
                times(f).u64(size).u64(size).u32(attr).u32(0);
                return false;
            case 35:
                out.u32(attr).u32(0);
                return false;
            case 21:
                throw new SmbError(SmbError.NAME_NOT_FOUND);
            default:
                throw new SmbError(SmbError.NOT_SUPPORTED);
        }
    }

    private void standard(OpenFile f, long size) {
        out.u64(size).u64(size).u32(1).u8(f.deleteOnClose ? 1 : 0).u8(f.directory ? 1 : 0).u16(0);
    }

    private static String relative(OpenFile f) throws SmbError {
        try {
            String root = f.share.root.getCanonicalPath();
            String p = f.file.getPath();
            String rel = p.length() > root.length() ? p.substring(root.length()) : "";
            if (!rel.startsWith("/")) rel = "/" + rel;
            return rel.replace('/', '\\');
        } catch (IOException e) {
            throw SmbError.from(e, f.file);
        }
    }

    private boolean fsInfo(OpenFile f, int cls) throws SmbError {
        File root = f.share.root;
        long unit = 4096;
        long total = root.getTotalSpace() / unit;
        long free = root.getUsableSpace() / unit;
        switch (cls) {
            case 1: {
                byte[] label = Buf.utf16le(f.share.name);
                out.u64(0).u32(index(root)).u32(label.length).u8(0).u8(0).bytes(label);
                return true;
            }
            case 3:
                out.u64(total).u64(free).u32(8).u32(512);
                return false;
            case 4:
                out.u32(7).u32(0x20);
                return false;
            case 5: {
                byte[] fs = Buf.utf16le("NTFS"); // część programów Windows sprawdza tę nazwę przed plikami > 4 GB
                out.u32(0x6).u32(255).u32(fs.length).bytes(fs);
                return true;
            }
            case 7:
                out.u64(total).u64(free).u64(free).u32(8).u32(512);
                return false;
            case 11:
                out.u32(512).u32(4096).u32(4096).u32(4096).u32(3).u32(0).u32(0);
                return false;
            default:
                throw new SmbError(SmbError.NOT_SUPPORTED);
        }
    }

    /** Deskryptor zabezpieczeń: właściciel i pełny dostęp dla wszystkich (S-1-1-0). */
    private static void everyone(Buf r) {
        byte[] sid = {1, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0};
        r.u8(1).u8(0).u16(0x8004).u32(20).u32(32).u32(0).u32(44);
        r.bytes(sid).bytes(sid);
        r.u8(2).u8(0).u16(28).u16(1).u16(0);
        r.u8(0).u8(3).u16(20).u32(ALL_ACCESS).bytes(sid);
    }

    // ---- zmiany ----

    private int setInfo() throws SmbError {
        int type = r8(in, body + 2);
        int cls = r8(in, body + 3);
        byte[] d = slice(r16(in, body + 8), r32(in, body + 4));
        OpenFile f = find(body + 16);
        if (f.pipe || type != 1) throw new SmbError(SmbError.NOT_SUPPORTED);
        try {
            switch (cls) {
                case 4:
                    min(d, 36);
                    long t = r64(d, 16);
                    if (t > 0) f.setMtime(SmbTime.toMillis(t));
                    break;
                case 10:
                case 65:
                    min(d, 20);
                    int n = r32(d, 16);
                    if (n <= 0 || n > d.length - 20) throw new SmbError(SmbError.INVALID_PARAMETER);
                    rename(f, new String(d, 20, n, StandardCharsets.UTF_16LE), (d[0] & 1) != 0);
                    break;
                case 13:
                case 64:
                    min(d, 1);
                    markDeleted(f, (d[0] & 1) != 0);
                    break;
                case 14:
                case 16:
                    break;
                case 19:
                case 20:
                    min(d, 8);
                    resize(f, r64(d, 0), cls == 19);
                    break;
                case 15:
                    throw new SmbError(SmbError.EAS_NOT_SUPPORTED);
                default:
                    throw new SmbError(SmbError.NOT_SUPPORTED);
            }
        } catch (IOException e) {
            throw SmbError.from(e, f.file);
        }
        out.u16(2);
        return SmbError.OK;
    }

    private static void min(byte[] d, int n) throws SmbError {
        if (d.length < n) throw new SmbError(SmbError.INFO_LENGTH_MISMATCH);
    }

    private void resize(OpenFile f, long size, boolean allocationOnly) throws SmbError, IOException {
        if (size < 0) throw new SmbError(SmbError.INVALID_PARAMETER);
        if (f.directory) throw new SmbError(SmbError.INVALID_DEVICE_REQUEST);
        if (!f.writable) throw new SmbError(SmbError.ACCESS_DENIED);
        // Lepiej odmówić od razu niż po godzinie kopiowania.
        if (size - f.data.length() > f.file.getUsableSpace()) throw new SmbError(SmbError.DISK_FULL);
        if (!allocationOnly || size < f.data.length()) f.setSize(size);
    }

    private void markDeleted(OpenFile f, boolean delete) throws SmbError, IOException {
        if (delete) {
            if (f.file.equals(f.share.root.getCanonicalFile())) throw new SmbError(SmbError.CANNOT_DELETE);
            if (f.directory) {
                String[] names = f.file.list();
                if (names == null) throw new SmbError(SmbError.ACCESS_DENIED);
                if (names.length > 0) throw new SmbError(SmbError.DIRECTORY_NOT_EMPTY);
            }
            if (!f.file.getParentFile().canWrite()) throw new SmbError(SmbError.CANNOT_DELETE);
        }
        f.deleteOnClose = delete;
    }

    private void rename(OpenFile f, String path, boolean replace) throws SmbError, IOException {
        File root = f.share.root.getCanonicalFile();
        if (f.file.equals(root)) throw new SmbError(SmbError.ACCESS_DENIED);
        File from = f.file;
        File found = Fs.resolve(root, path);
        String wanted = path.substring(path.lastIndexOf('\\') + 1);
        // Zmiana samej wielkości liter: "found" wskazuje wtedy na ten sam plik.
        boolean caseOnly = found.getParentFile().equals(from.getParentFile())
                && found.getName().equalsIgnoreCase(from.getName())
                && !(found.exists() && listsBoth(from.getParentFile(), from.getName(), found.getName()));
        File to = caseOnly ? new File(from.getParentFile(), wanted) : found;
        if (to.equals(from)) return;
        if (!to.getParentFile().isDirectory()) throw new SmbError(SmbError.PATH_NOT_FOUND);
        if (!caseOnly && to.exists()) {
            if (!replace) throw new SmbError(SmbError.NAME_COLLISION);
            if (to.isDirectory()) throw new SmbError(SmbError.ACCESS_DENIED);
        }
        if (!from.renameTo(to)) throw new SmbError(SmbError.ACCESS_DENIED);
        server.renamed(from, to);
        if (!f.directory) server.listener().onFileWritten(to);
    }

    private static boolean listsBoth(File dir, String a, String b) {
        if (a.equals(b)) return false;
        String[] names = dir.list();
        if (names == null) return false;
        List<String> l = Arrays.asList(names);
        return l.contains(a) && l.contains(b);
    }
}
