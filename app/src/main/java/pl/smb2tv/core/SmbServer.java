package pl.smb2tv.core;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Serwer SMB2 (dialekty 2.0.2 i 2.1) bez logowania, tylko dla sieci lokalnej. */
public final class SmbServer {
    private static final int MAX_CONNECTIONS = 24;
    /** Starsze Androidy dają aplikacji tylko 1024 deskryptory. */
    private static final int MAX_OPEN = 512;
    /** Nazwy pamiętane naraz przez wszystkie niedokończone listowania. */
    private static final int MAX_LISTED = 100_000;

    private final TransferListener listener;
    private final Share share;
    private ServerSocket socket;
    private final Set<SmbConnection> connections = new HashSet<>();
    /** Wszystkie otwarte pliki, żeby zmiana nazwy katalogu poprawiła ich ścieżki. */
    private final Set<OpenFile> openFiles = new HashSet<>();
    private final AtomicLong ids = new AtomicLong(new SecureRandom().nextInt(1 << 20) + 1L);
    final byte[] guid = new byte[16];

    public SmbServer(Share share, TransferListener listener) {
        this.share = share;
        this.listener = listener;
        new SecureRandom().nextBytes(guid);
    }

    Share share() {
        return share;
    }

    TransferListener listener() {
        return listener;
    }

    long nextId() {
        return ids.incrementAndGet();
    }

    public synchronized void start(int port) throws IOException {
        if (socket != null) return;
        final ServerSocket s = new ServerSocket();
        try {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port), 50);
        } catch (IOException e) {
            s.close();
            throw e;
        }
        socket = s;
        Thread t = new Thread(() -> acceptLoop(s), "smb-accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        if (socket == null) return;
        closeQuietly(socket);
        socket = null;
        synchronized (connections) {
            for (SmbConnection c : connections) closeQuietly(c.socket);
        }
    }

    private void acceptLoop(ServerSocket s) {
        while (!s.isClosed()) {
            Socket c;
            try {
                c = s.accept();
            } catch (IOException e) {
                if (s.isClosed()) return;
                pause(); // np. chwilowy brak deskryptorów
                continue;
            }
            try {
                if (!LocalNet.isLocal(c.getInetAddress())) {
                    c.close();
                    continue;
                }
                c.setTcpNoDelay(true);
                c.setKeepAlive(true);
                SmbConnection conn = new SmbConnection(this, c);
                synchronized (connections) {
                    // Telefony znikają z sieci bez rozłączenia: ustępuje najdłużej milczące połączenie.
                    if (connections.size() >= MAX_CONNECTIONS) {
                        SmbConnection oldest = null;
                        for (SmbConnection x : connections) {
                            if (oldest == null || x.lastActivity < oldest.lastActivity) oldest = x;
                        }
                        connections.remove(oldest);
                        closeQuietly(oldest.socket);
                    }
                    if (s.isClosed()) {
                        c.close();
                        return;
                    }
                    connections.add(conn);
                }
                Thread t = new Thread(conn, "smb-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                closeQuietly(c);
            }
        }
    }

    void closed(SmbConnection c) {
        synchronized (connections) {
            connections.remove(c);
        }
    }

    void track(OpenFile f, boolean open) {
        synchronized (openFiles) {
            if (open) openFiles.add(f);
            else openFiles.remove(f);
        }
    }

    boolean tooManyOpen() {
        synchronized (openFiles) {
            return openFiles.size() >= MAX_OPEN;
        }
    }

    boolean tooManyListed() {
        long n = 0;
        synchronized (openFiles) {
            for (OpenFile o : openFiles) {
                String[] l = o.listing;
                if (l != null) n += l.length;
            }
        }
        return n >= MAX_LISTED;
    }

    void renamed(File from, File to) {
        String prefix = from.getPath() + "/";
        synchronized (openFiles) {
            for (OpenFile o : openFiles) {
                if (o.file == null) continue;
                if (o.file.equals(from)) o.file = to;
                else if (o.file.getPath().startsWith(prefix)) {
                    o.file = new File(to, o.file.getPath().substring(prefix.length()));
                }
            }
        }
    }

    static void pause() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // i tak już nie korzystamy
        }
    }
}
