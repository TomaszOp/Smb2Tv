package pl.smb2tv.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Strona WWW: przeglądanie katalogu, wysyłanie, pobieranie i kasowanie plików. */
public final class WebServer {
    private static final int MAX_HEADER = 16 * 1024;
    private static final int TIMEOUT_MS = 60_000;
    private static final int MAX_LANGUAGES = 10;
    /** Tylko adres IP: nazwa domeny mogłaby zostać podstawiona przez obcą stronę (DNS rebinding). */
    private static final Pattern HOST = Pattern.compile("(localhost|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:.%]+])(:\\d+)?");

    private final TransferListener listener;
    private final Semaphore slots = new Semaphore(16);
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<>());
    private final AtomicLong tempId = new AtomicLong(System.currentTimeMillis());
    private final File root;
    private final WebTexts texts;
    /** Odpowiedź na /api/id. Po niej poznajemy, że pod adresem jest ta strona, a nie obca. */
    private final String id = UUID.randomUUID().toString();
    private ServerSocket socket;

    public WebServer(File root, WebTexts texts, TransferListener listener) {
        this.root = root;
        this.texts = texts;
        this.listener = listener;
    }

    /**
     * Uruchamia stronę na pierwszym wolnym porcie z zakresu.
     *
     * @param addresses adresy, pod którymi strona ma się zgłaszać; sprawdzane po uruchomieniu
     * @return port, na którym strona działa
     */
    public synchronized int start(int first, int last, String... addresses) throws IOException {
        if (socket != null) return socket.getLocalPort();
        IOException problem = null;
        for (int port = first; port <= last; port++) {
            try {
                listen(port);
            } catch (IOException e) {
                problem = e;
                continue;
            }
            boolean foreign = false;
            for (String a : addresses) foreign |= foreignAt(a, port);
            if (!foreign) return port;
            stop();
            problem = new BindException("EADDRINUSE (another page)");
        }
        throw problem;
    }

    /** Czy pod adresem odpowiada ktoś inny, np. gdy system przekierowuje ten port. Brak odpowiedzi to nie dowód. */
    boolean foreignAt(String host, int port) {
        try (Socket c = new Socket()) {
            c.connect(new InetSocketAddress(host, port), 1000);
            c.setSoTimeout(3000);
            c.getOutputStream().write(("GET /api/id HTTP/1.1\r\nHost: " + host + ":" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            StringBuilder answer = new StringBuilder();
            InputStream in = c.getInputStream();
            byte[] buf = new byte[1024];
            try {
                for (int n; answer.length() < 8192 && (n = in.read(buf)) > 0; ) {
                    answer.append(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                    if (answer.indexOf(id) >= 0) return false;
                }
            } catch (IOException e) {
                // Liczy się to, co przyszło do tej pory.
            }
            return answer.length() > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private void listen(int port) throws IOException {
        final ServerSocket s = new ServerSocket();
        try {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(port), 50);
        } catch (IOException e) {
            s.close();
            throw e;
        }
        socket = s;
        Thread t = new Thread(() -> acceptLoop(s), "web-accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        if (socket == null) return;
        SmbServer.closeQuietly(socket);
        socket = null;
        synchronized (clients) {
            for (Socket c : clients) SmbServer.closeQuietly(c);
        }
    }

    private void acceptLoop(ServerSocket s) {
        while (!s.isClosed()) {
            try {
                slots.acquire();
            } catch (InterruptedException e) {
                return;
            }
            Socket c = null;
            try {
                c = s.accept();
                if (!LocalNet.isLocal(c.getInetAddress())) throw new IOException("not local");
                c.setSoTimeout(TIMEOUT_MS);
                final Socket client = c;
                clients.add(client);
                Thread t = new Thread(() -> serve(client), "web-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (c != null) SmbServer.closeQuietly(c);
                slots.release();
                if (c == null && !s.isClosed()) SmbServer.pause(); // np. chwilowy brak deskryptorów
            }
        }
    }

    @SuppressWarnings("serial")
    private static final class HttpError extends Exception {
        final int code;

        HttpError(int code) {
            super(String.valueOf(code));
            this.code = code;
        }

        /** Zwykła odpowiedź dla klienta, stos wywołań jest niepotrzebny. */
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    private static final class Request {
        String method;
        String path;
        final Map<String, String> headers = new HashMap<>();
        InputStream in;
        OutputStream out;
        long length;
    }

    private void serve(Socket c) {
        try {
            Request r = new Request();
            r.in = new BufferedInputStream(c.getInputStream(), 1 << 16);
            r.out = c.getOutputStream();
            try {
                parse(r);
                route(r);
            } catch (HttpError e) {
                reply(r, e.code, "text/plain; charset=utf-8", "" + e.code);
            } catch (Fs.BadPathException e) {
                reply(r, 403, "text/plain; charset=utf-8", "403");
            }
            // Nieodebrane dane powodują reset połączenia, zanim przeglądarka przeczyta odpowiedź.
            c.shutdownOutput();
            c.setSoTimeout(2000);
            byte[] skip = new byte[1 << 16];
            long until = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < until && r.in.read(skip) >= 0) {
                // odrzucamy
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // Klient się rozłączył albo zabrakło pamięci.
        } finally {
            SmbServer.closeQuietly(c);
            clients.remove(c);
            slots.release();
        }
    }

    private static void parse(Request r) throws IOException, HttpError {
        int[] left = {MAX_HEADER};
        String[] first = line(r.in, left).split(" ");
        if (first.length != 3) throw new HttpError(400);
        r.method = first[0];
        int q = first[1].indexOf('?');
        r.path = decode(q < 0 ? first[1] : first[1].substring(0, q));
        while (true) {
            String l = line(r.in, left);
            if (l.isEmpty()) break;
            int i = l.indexOf(':');
            if (i > 0) r.headers.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
        }
        String host = r.headers.get("host");
        if (host == null || !HOST.matcher(host).matches()) throw new HttpError(403);
        String origin = r.headers.get("origin");
        if (origin != null && !origin.equals("http://" + host)) throw new HttpError(403);
        if (r.headers.containsKey("transfer-encoding")) throw new HttpError(411);
        try {
            String n = r.headers.get("content-length");
            r.length = n == null ? -1 : Long.parseLong(n);
        } catch (NumberFormatException e) {
            throw new HttpError(400);
        }
    }

    private static String line(InputStream in, int[] left) throws IOException, HttpError {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        while (true) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            if (--left[0] < 0) throw new HttpError(431);
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String decode(String s) throws HttpError {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream b = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            if (in[i] != '%') {
                b.write(in[i]);
                continue;
            }
            int hi = i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
            int lo = i + 2 < in.length ? Character.digit(in[i + 2], 16) : -1;
            if (hi < 0 || lo < 0) throw new HttpError(400);
            b.write(hi << 4 | lo);
            i += 2;
        }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private void route(Request r) throws IOException, HttpError {
        boolean get = r.method.equals("GET");
        if (get && r.path.equals("/")) {
            page(r);
        } else if (get && r.path.equals("/api/id")) {
            reply(r, 200, "text/plain; charset=utf-8", id);
        } else if (get && r.path.startsWith("/api/list/")) {
            list(r, r.path.substring(10));
        } else if (get && r.path.startsWith("/files/")) {
            download(r, target(r.path.substring(7)));
        } else if (r.method.equals("PUT") && r.path.startsWith("/files/")) {
            requireOwnPage(r);
            upload(r, target(r.path.substring(7)));
        } else if (r.method.equals("DELETE") && r.path.startsWith("/files/")) {
            requireOwnPage(r);
            File f = target(r.path.substring(7));
            if (!f.exists()) throw new HttpError(404);
            if (!f.isFile() || !f.delete()) throw new HttpError(403); // katalogów strona nie kasuje
            listener.onFileWritten(f);
            reply(r, 200, "application/json", "{}");
        } else if (r.method.equals("POST") && r.path.startsWith("/api/mkdir/")) {
            requireOwnPage(r);
            File d = target(r.path.substring(11));
            if (d.exists()) throw new HttpError(409);
            if (!d.mkdir()) throw new HttpError(403);
            reply(r, 200, "application/json", "{}");
        } else {
            throw new HttpError(404);
        }
    }

    /** Obca strona nie może dodać tego nagłówka bez zgody serwera, której nigdy nie udzielamy. */
    private static void requireOwnPage(Request r) throws HttpError {
        if (!"1".equals(r.headers.get("x-smb2tv"))) throw new HttpError(403);
    }

    private File target(String path) throws IOException {
        return Fs.resolve(root, path);
    }

    private void page(Request r) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = WebServer.class.getResourceAsStream("web.html")) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        String html = new String(b.toByteArray(), StandardCharsets.UTF_8);
        String json = json(texts.forLanguages(languages(r.headers.get("accept-language"))));
        reply(r, 200, "text/html; charset=utf-8", html.replace("/*TEXTS*/{}", json));
    }

    /** Przeglądarki podają języki od najważniejszego, więc wag (;q=) nie trzeba porównywać. */
    static List<String> languages(String header) {
        List<String> tags = new ArrayList<>();
        if (header == null) return tags;
        for (String part : header.split(",")) {
            String tag = part.split(";", 2)[0].trim();
            if (!tag.isEmpty() && tags.size() < MAX_LANGUAGES) tags.add(tag);
        }
        return tags;
    }

    static String json(Map<String, String> map) {
        StringBuilder j = new StringBuilder("{");
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (j.length() > 1) j.append(',');
            quote(j, e.getKey());
            j.append(':');
            quote(j, e.getValue());
        }
        return j.append('}').toString();
    }

    private void list(Request r, String path) throws IOException, HttpError {
        StringBuilder j = new StringBuilder("{\"items\":[");
        File d = target(path);
        String[] names = d.list();
        if (names == null) throw new HttpError(404);
        Arrays.sort(names, String.CASE_INSENSITIVE_ORDER);
        boolean first = true;
        for (String n : names) {
            File f = new File(d, n);
            if (!Fs.isListable(n)) continue;
            if (!first) j.append(',');
            first = false;
            item(j, n, f.isDirectory(), f.length());
        }
        j.append("],\"free\":").append(d.getUsableSpace()).append('}');
        reply(r, 200, "application/json; charset=utf-8", j.toString());
    }

    private static void item(StringBuilder j, String name, boolean dir, long size) {
        j.append("{\"n\":");
        quote(j, name);
        j.append(",\"d\":").append(dir).append(",\"s\":").append(dir ? 0 : size).append('}');
    }

    /** Znak '<' też jest zamieniany, żeby tekst nie mógł zamknąć znacznika script. */
    private static void quote(StringBuilder j, String s) {
        j.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\' || c == '<') j.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else j.append(c);
        }
        j.append('"');
    }

    private void download(Request r, File f) throws IOException, HttpError {
        if (!f.isFile()) throw new HttpError(404);
        FileInputStream in;
        try {
            in = new FileInputStream(f);
        } catch (IOException e) {
            throw new HttpError(403);
        }
        try {
            long left = f.length();
            StringBuilder name = new StringBuilder();
            for (byte b : f.getName().getBytes(StandardCharsets.UTF_8)) {
                name.append(String.format(Locale.ROOT, "%%%02X", b & 0xFF));
            }
            head(r, 200, "application/octet-stream", left,
                    "Content-Disposition: attachment; filename*=UTF-8''" + name + "\r\n");
            byte[] buf = new byte[1 << 18];
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) return;
                r.out.write(buf, 0, n);
                left -= n;
                listener.onBytes(f.getName(), n, false);
            }
        } finally {
            in.close();
        }
    }

    private void upload(Request r, File f) throws IOException, HttpError {
        if (r.length < 0) throw new HttpError(411);
        File dir = f.getParentFile();
        if (!dir.isDirectory()) throw new HttpError(404);
        if (f.isDirectory() || (f.exists() && !"1".equals(r.headers.get("x-overwrite")))) throw new HttpError(409);
        if (r.length > dir.getUsableSpace()) throw new HttpError(507);
        if ("100-continue".equalsIgnoreCase(r.headers.get("expect"))) {
            r.out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        // Pod właściwą nazwą plik pojawia się dopiero w całości.
        File tmp = new File(dir, ".upload-" + tempId.incrementAndGet() + ".part");
        boolean done = false;
        try {
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 18];
                long left = r.length;
                while (left > 0) {
                    int n = r.in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new EOFException();
                    try {
                        o.write(buf, 0, n);
                    } catch (IOException e) {
                        throw writeError(e, tmp);
                    }
                    left -= n;
                    listener.onBytes(f.getName(), n, true);
                }
            } catch (EOFException e) {
                throw e;
            } catch (java.io.FileNotFoundException e) {
                throw writeError(e, tmp);
            }
            String m = r.headers.get("x-mtime");
            if (m != null && m.matches("\\d{1,14}")) tmp.setLastModified(Long.parseLong(m));
            if (!tmp.renameTo(f)) throw new HttpError(403);
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
        listener.onFileWritten(f);
        reply(r, 200, "application/json", "{}");
    }

    private static HttpError writeError(IOException e, File f) {
        int s = SmbError.from(e, f).status;
        return new HttpError(s == SmbError.DISK_FULL ? 507 : s == SmbError.FILE_TOO_LARGE ? 413 : 403);
    }

    private static void reply(Request r, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        head(r, code, type, b.length, "");
        r.out.write(b);
    }

    private static void head(Request r, int code, String type, long length, String extra) throws IOException {
        String h = "HTTP/1.1 " + code + " -\r\nContent-Type: " + type + "\r\nContent-Length: " + length
                + "\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
                + "X-Frame-Options: DENY\r\nCross-Origin-Resource-Policy: same-origin\r\n"
                + "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline';"
                + " style-src 'unsafe-inline'\r\n" + extra + "\r\n";
        r.out.write(h.getBytes(StandardCharsets.US_ASCII));
    }
}
