package pl.smb2tv.core;

import java.io.File;

/** Udostępniony katalog. */
public final class Share {
    public final String name;
    public final File root;

    public Share(String name, File root) {
        this.name = name;
        this.root = root;
    }
}
