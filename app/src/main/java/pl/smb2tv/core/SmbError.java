package pl.smb2tv.core;

import java.io.File;
import java.io.IOException;

/** Błąd zwracany klientowi SMB jako kod NTSTATUS. */
@SuppressWarnings("serial")
final class SmbError extends Exception {
    static final int OK = 0;
    static final int BUFFER_OVERFLOW = 0x80000005;
    static final int NO_MORE_FILES = 0x80000006;
    static final int INFO_LENGTH_MISMATCH = 0xC0000004;
    static final int INVALID_PARAMETER = 0xC000000D;
    static final int NO_SUCH_FILE = 0xC000000F;
    static final int INVALID_DEVICE_REQUEST = 0xC0000010;
    static final int END_OF_FILE = 0xC0000011;
    static final int MORE_PROCESSING = 0xC0000016;
    static final int ACCESS_DENIED = 0xC0000022;
    static final int BUFFER_TOO_SMALL = 0xC0000023;
    static final int NAME_INVALID = 0xC0000033;
    static final int NAME_NOT_FOUND = 0xC0000034;
    static final int NAME_COLLISION = 0xC0000035;
    static final int PATH_NOT_FOUND = 0xC000003A;
    static final int EAS_NOT_SUPPORTED = 0xC000004F;
    static final int LOGON_FAILURE = 0xC000006D;
    static final int DISK_FULL = 0xC000007F;
    static final int INSUFFICIENT_RESOURCES = 0xC000009A;
    static final int MEDIA_WRITE_PROTECTED = 0xC00000A2;
    static final int IS_A_DIRECTORY = 0xC00000BA;
    static final int NOT_SUPPORTED = 0xC00000BB;
    static final int NETWORK_NAME_DELETED = 0xC00000C9;
    static final int BAD_NETWORK_NAME = 0xC00000CC;
    static final int DIRECTORY_NOT_EMPTY = 0xC0000101;
    static final int NOT_A_DIRECTORY = 0xC0000103;
    static final int CANNOT_DELETE = 0xC0000121;
    static final int FILE_CLOSED = 0xC0000128;
    static final int IO_DEVICE_ERROR = 0xC0000185;
    static final int USER_SESSION_DELETED = 0xC0000203;
    static final int NOT_FOUND = 0xC0000225;
    static final int FILE_TOO_LARGE = 0xC0000904;

    final int status;

    SmbError(int status) {
        super(Integer.toHexString(status));
        this.status = status;
    }

    /** Zwykła odpowiedź dla klienta, stos wywołań jest niepotrzebny. */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }

    /** Java nie podaje errno, zostaje opis z systemu. */
    static SmbError from(IOException e, File f) {
        if (e instanceof Fs.BadPathException) {
            return new SmbError(((Fs.BadPathException) e).outside ? ACCESS_DENIED : NAME_INVALID);
        }
        String m = String.valueOf(e.getMessage());
        if (m.contains("ENOSPC") || m.contains("No space left") || m.contains("EDQUOT")) return new SmbError(DISK_FULL);
        if (m.contains("EFBIG") || m.contains("File too large")) return new SmbError(FILE_TOO_LARGE);
        if (m.contains("EROFS") || m.contains("Read-only file system")) return new SmbError(MEDIA_WRITE_PROTECTED);
        if (m.contains("EACCES") || m.contains("EPERM") || m.contains("ermission denied")
                || m.contains("not permitted")) return new SmbError(ACCESS_DENIED);
        if (f != null && !f.exists()) return new SmbError(NAME_NOT_FOUND);
        return new SmbError(IO_DEVICE_ERROR);
    }
}
