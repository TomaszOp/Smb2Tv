package pl.smb2tv.core;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Uchwyt otwarty przez klienta: plik, katalog albo potok srvsvc. */
final class OpenFile implements Closeable {
    final long id;
    final Share share;
    final boolean pipe;
    final boolean directory;
    /** Zmienia się po zmianie nazwy pliku lub katalogu nadrzędnego. */
    volatile File file;

    RandomAccessFile data;
    boolean writable;
    boolean written;
    boolean deleteOnClose;

    /**
     * Rozmiar zapowiedziany przez klienta. Na FAT powiększenie pliku od razu wypełniłoby go zerami,
     * co przy kilku GB trwa dłużej niż limit czasu Windows, dlatego odkładamy to do zamknięcia.
     */
    private long announcedSize = -1;
    /** Czas ustawiony przez klienta; późniejsze zapisy nie mogą go zmienić. */
    private long mtime;

    volatile String[] listing;
    int listingPos;
    boolean listingStarted;
    String pattern;

    byte[] pipeOut = new byte[0];

    OpenFile(long id, Share share, File file, boolean directory, boolean pipe) {
        this.id = id;
        this.share = share;
        this.file = file;
        this.directory = directory;
        this.pipe = pipe;
    }

    long size() {
        return directory || pipe ? 0 : Math.max(file.length(), announcedSize);
    }

    long mtime() {
        return mtime > 0 ? mtime : file.lastModified();
    }

    void setMtime(long ms) {
        mtime = ms;
        file.setLastModified(ms);
    }

    void setSize(long size) throws IOException {
        written = true;
        if (size > data.length()) {
            announcedSize = size;
        } else {
            announcedSize = -1;
            data.setLength(size);
        }
    }

    int read(long offset, byte[] buf, int at, int n) throws IOException {
        if (offset + n > data.length()) materialize();
        data.seek(offset);
        int total = 0;
        while (total < n) {
            int r = data.read(buf, at + total, n - total);
            if (r < 0) break;
            total += r;
        }
        return total;
    }

    void write(long offset, byte[] buf, int at, int n) throws IOException {
        written = true;
        data.seek(offset);
        data.write(buf, at, n);
    }

    private void materialize() throws IOException {
        if (data != null && writable && announcedSize > data.length()) data.setLength(announcedSize);
        announcedSize = -1;
    }

    /** Zamknięcie na życzenie klienta. */
    void finish() throws IOException {
        try {
            if (!deleteOnClose) materialize();
        } finally {
            close();
        }
    }

    /** Także po zerwaniu połączenia: przerwany plik zostaje krótszy, nie udaje kompletnego. */
    @Override
    public void close() throws IOException {
        try {
            if (data != null) data.close();
        } finally {
            data = null;
            if (written && mtime > 0) file.setLastModified(mtime);
            if (deleteOnClose) file.delete();
        }
    }
}
