package pl.smb2tv.core;

import java.io.File;

/** Serwer uruchamiany na zwykłym komputerze do testów: {@code DevServer PORT_SMB PORT_WWW KATALOG [KATALOG_RES]}. */
public final class DevServer {
    public static void main(String[] a) throws Exception {
        TransferListener none = new TransferListener() {
            @Override public void onBytes(String fileName, long bytes, boolean upload) {}

            @Override public void onFileWritten(File file) {
                System.out.println("written " + file);
            }
        };
        File dir = new File(a[2]);
        SmbServer smb = new SmbServer(new Share("Download", dir), none);
        smb.start(Integer.parseInt(a[0]));
        WebServer web = new WebServer(dir, new ResTexts(new File(a.length > 3 ? a[3] : "app/src/main/res")), none);
        int port = Integer.parseInt(a[1]);
        System.out.println("web " + web.start(port, port + 10, "127.0.0.1"));
        System.out.println("ready");
        Thread.currentThread().join();
    }
}
