package pl.smb2tv.core;

import java.io.File;

/** Zdarzenia dla ekranu aplikacji. Wywoływane z wątków serwera. */
public interface TransferListener {
    /** Przesłano kolejne bajty pliku (upload = na telewizor). */
    void onBytes(String fileName, long bytes, boolean upload);

    /** Plik został zapisany, przeniesiony albo skasowany. */
    void onFileWritten(File file);
}
