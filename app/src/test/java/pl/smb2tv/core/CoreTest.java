package pl.smb2tv.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    @Test public void md4KnownVectors() { // RFC 1320
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", hex(Crypto.md4(new byte[0])));
        assertEquals("e33b4ddc9c38f2199c3e7b164fcc0536", hex(Crypto.md4(
                "12345678901234567890123456789012345678901234567890123456789012345678901234567890"
                        .getBytes(StandardCharsets.US_ASCII))));
    }

    @Test public void rc4KnownVector() {
        assertEquals("bbf316e8d940af0ad3", hex(Crypto.rc4("Key".getBytes(), "Plaintext".getBytes())));
    }

    @Test public void pathsStayInsideShare() throws IOException {
        File root = tmp.newFolder("root").getCanonicalFile();
        File outside = tmp.newFolder("root-obok");
        Files.createSymbolicLink(new File(root, "link").toPath(), outside.toPath());
        Files.createSymbolicLink(new File(root, "dangling").toPath(), new File(outside, "new").toPath());
        assertEquals(root, Fs.resolve(root, ""));
        assertEquals(new File(root, "a/b"), Fs.resolve(root, "a\\b"));
        for (String bad : new String[] {"..", "..\\root-obok", "a/../../x", "link", "link/x", "dangling", "DANGLING",
                "dangling/x", "a\0b", "x:y", "x*"}) {
            try {
                Fs.resolve(root, bad);
                fail(bad);
            } catch (Fs.BadPathException expected) {
                // dobrze
            }
        }
    }

    @Test public void namesIgnoreCase() throws IOException {
        File root = tmp.newFolder("r").getCanonicalFile();
        File f = new File(root, "Żółw.TXT");
        assertTrue(f.createNewFile());
        assertEquals(f, Fs.resolve(root, "żÓŁW.txt"));
    }

    @Test public void wildcards() {
        assertTrue(Wildcard.matches("*", "x"));
        assertTrue(Wildcard.matches("f*.MKV", "film.1.mkv"));
        assertTrue(Wildcard.matches("a?c", "abc"));
        assertFalse(Wildcard.matches("a?c", "ac"));
        assertFalse(Wildcard.matches("f*.mkv", "film.mp4"));
    }

    @Test public void onlyLocalAddresses() throws IOException {
        assertTrue(LocalNet.isLocal(InetAddress.getByName("192.168.1.7")));
        assertTrue(LocalNet.isLocal(InetAddress.getByName("fd00::1")));
        assertFalse(LocalNet.isLocal(InetAddress.getByName("8.8.8.8")));
        assertTrue(LocalNet.samePrefix(new byte[] {1, 2, 3, 4}, new byte[] {1, 2, 3, 9}, 24));
        assertFalse(LocalNet.samePrefix(new byte[] {1, 2, 3, 4}, new byte[] {9, 2, 3, 4}, 0));
    }

    @Test public void browserLanguages() {
        assertEquals(Arrays.asList("pl-PL", "pl", "en"), WebServer.languages("pl-PL, pl;q=0.9,en;q=0.8"));
        assertTrue(WebServer.languages(null).isEmpty());
        assertEquals("{\"a\":\"\\u003c\\u0022\"}", WebServer.json(Collections.singletonMap("a", "<\"")));
    }

    @Test public void webPageHasAllTexts() throws IOException {
        File res = new File("src/main/res"); // testy działają w katalogu app
        ResTexts texts = new ResTexts(res);
        assertEquals("pl", texts.forLanguages(Arrays.asList("xx", "pl-PL", "en")).get("language"));
        assertEquals("en", texts.forLanguages(Arrays.asList("en-US", "pl")).get("language"));
        Map<String, String> english = texts.forLanguages(Collections.<String>emptyList());
        String html = new String(Files.readAllBytes(
                new File("src/main/resources/pl/smb2tv/core/web.html").toPath()), StandardCharsets.UTF_8);
        assertTrue(html.contains("/*TEXTS*/{}"));
        Matcher used = Pattern.compile("\\bT\\.(\\w+)").matcher(html);
        while (used.find()) assertTrue(used.group(1), english.containsKey(used.group(1)));
        for (File dir : res.listFiles()) {
            File strings = new File(dir, "strings.xml");
            if (!strings.isFile()) continue;
            Map<String, String> m = ResTexts.read(strings);
            assertEquals(dir.getName(), english.keySet(), m.keySet());
            for (String key : english.keySet()) {
                assertEquals(dir.getName() + " " + key, english.get(key).contains("%1$s"), m.get(key).contains("%1$s"));
            }
        }
    }

    @Test public void webTakesNextFreePort() throws Exception {
        try (ServerSocket busy = new ServerSocket(0)) {
            int first = busy.getLocalPort();
            Thread other = new Thread(() -> {
                try {
                    while (true) {
                        try (Socket c = busy.accept()) {
                            c.getInputStream().read();
                            c.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\nobca strona".getBytes(StandardCharsets.US_ASCII));
                        }
                    }
                } catch (IOException e) {
                    // koniec testu
                }
            });
            other.start();
            WebServer web = new WebServer(tmp.getRoot(), new ResTexts(new File("src/main/res")), null);
            assertTrue(web.foreignAt("127.0.0.1", first));
            try {
                web.start(first, first);
                fail("port " + first);
            } catch (IOException expected) {
                // dobrze
            }
            int port = web.start(first, first + 10, "127.0.0.1");
            assertTrue(port > first && port <= first + 10);
            assertEquals(port, web.start(first, first + 10));
            assertFalse(web.foreignAt("127.0.0.1", port));
            web.stop();
            assertFalse(web.foreignAt("127.0.0.1", port));
        }
    }

    @Test public void unfinishedFileKeepsAnnouncedSizeOnlyWhenClosedNormally() throws IOException {
        File f = tmp.newFile();
        OpenFile o = new OpenFile(1, null, f, false, false);
        o.data = new java.io.RandomAccessFile(f, "rw");
        o.writable = true;
        o.setSize(1000);
        o.write(0, new byte[] {1, 2, 3}, 0, 3);
        assertEquals(1000, o.size());
        assertEquals(3, f.length());
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(f.toPath()));
        o.finish();
        assertEquals(1000, f.length());
    }
}
