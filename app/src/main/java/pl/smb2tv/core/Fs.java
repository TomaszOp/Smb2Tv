package pl.smb2tv.core;

import java.io.File;
import java.io.IOException;

/** Zamiana ścieżki z sieci na plik. Wynik nigdy nie leży poza udostępnionym katalogiem. */
public final class Fs {
    private Fs() {}

    /** Ścieżka niedozwolona lub wychodząca poza udostępniony katalog. */
    @SuppressWarnings("serial")
    public static final class BadPathException extends IOException {
        public final boolean outside;

        BadPathException(String msg, boolean outside) {
            super(msg);
            this.outside = outside;
        }
    }

    /**
     * @param path ścieżka względem udostępnionego katalogu, człony rozdzielone '\' lub '/'
     */
    public static File resolve(File root, String path) throws IOException {
        File rootReal = root.getCanonicalFile();
        File cur = rootReal;
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.isEmpty()) continue;
            if (part.equals("..") || part.equals(".") || part.indexOf('\0') >= 0) {
                throw new BadPathException("bad component", true);
            }
            cur = child(cur, part);
        }
        if (!isInside(rootReal, cur)) throw new BadPathException("outside of share", true);
        return cur;
    }

    /** Czy plik, po rozwinięciu dowiązań, leży w katalogu root (albo nim jest). */
    public static boolean isInside(File root, File f) throws IOException {
        String r = root.getCanonicalPath();
        String p = f.getCanonicalPath();
        return p.equals(r) || p.startsWith(r.endsWith("/") ? r : r + "/");
    }

    /** Windows nie rozróżnia wielkości liter, a część dysków tak: szukamy pasującej nazwy. */
    private static File child(File dir, String name) throws IOException {
        File exact = new File(dir, name);
        if (exact.exists()) return exact;
        String[] names = dir.list();
        if (names != null) {
            for (String n : names) {
                if (!n.equalsIgnoreCase(name)) continue;
                File f = new File(dir, n);
                // Dowiązanie do nieistniejącego celu: zapis utworzyłby plik tam, dokąd ono prowadzi.
                if (!f.exists()) throw new BadPathException("dangling link", true);
                return f;
            }
        }
        checkNewName(name);
        return exact;
    }

    private static void checkNewName(String name) throws IOException {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || ":*?\"<>|".indexOf(c) >= 0) throw new BadPathException("bad character", false);
        }
    }

    /** Czy nazwę da się pokazać w sieci (separator w nazwie zmieniłby znaczenie ścieżki). */
    public static boolean isListable(String name) {
        return name.indexOf('\\') < 0;
    }
}
