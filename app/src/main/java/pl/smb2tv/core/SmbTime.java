package pl.smb2tv.core;

/** Czas w formacie Windows: setki nanosekund od 1601 r. */
final class SmbTime {
    private static final long EPOCH_MS = 11644473600000L;

    private SmbTime() {}

    static long toFileTime(long ms) {
        return (ms + EPOCH_MS) * 10000;
    }

    static long toMillis(long fileTime) {
        return fileTime / 10000 - EPOCH_MS;
    }
}
