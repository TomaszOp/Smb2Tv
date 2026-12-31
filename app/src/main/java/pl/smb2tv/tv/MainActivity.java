package pl.smb2tv.tv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import pl.smb2tv.core.Qr;
import pl.smb2tv.core.Share;
import pl.smb2tv.core.SmbServer;
import pl.smb2tv.core.TransferListener;
import pl.smb2tv.core.WebServer;

/** Jedyny ekran. Serwery działają od jego pokazania do zamknięcia. */
public final class MainActivity extends Activity implements TransferListener {
    private static final int SMB_PORT = 4450;
    /** Na części telewizorów port 8080 zajmuje inny program, wtedy strona bierze następny wolny. */
    private static final int WEB_PORT = 8080;
    private static final int WEB_PORT_LAST = 8090;
    private static final String SHARE_NAME = "Download";
    private static final int BUSY_MS = 3000;
    /** Teksty strony WWW; strona zna je pod nazwą zasobu bez przedrostka "web_". */
    private static final int[] WEB_TEXTS = {
        R.string.web_send, R.string.web_new_folder, R.string.web_folder_name, R.string.web_open, R.string.web_download,
        R.string.web_delete, R.string.web_delete_question, R.string.web_replace_question, R.string.web_up,
        R.string.web_free, R.string.web_empty, R.string.web_done, R.string.web_waiting, R.string.web_lost,
        R.string.web_error, R.string.web_error_403, R.string.web_error_404, R.string.web_error_409,
        R.string.web_error_413, R.string.web_error_507,
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    /**
     * Uruchamianie i zatrzymywanie serwerów oraz dotykanie dysków, zawsze po kolei. Wspólny dla kolejnych otwarć
     * ekranu, żeby poprzednie zwolniło porty, zanim następne po nie sięgnie.
     */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final File folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    private final SmbServer smb = new SmbServer(new Share(SHARE_NAME, folder), this);
    private final WebServer web = new WebServer(folder, this::webTexts, this);
    private WifiManager.WifiLock wifiLock;

    private boolean visible;
    /** Czy próba uruchomienia już się zakończyła. */
    private boolean started;
    /** Uruchomienia, na których wynik jeszcze czekamy. */
    private int pending;
    /** Opis kłopotu albo null, gdy serwer działa. Jeden serwer może działać bez drugiego. */
    private String smbProblem;
    private String webProblem;
    private int webPort;
    private boolean folderWritable;
    private String shown;

    // Postęp przesyłania; pisane z wątków serwerów
    private final Object transferLock = new Object();
    private String transferName;
    private boolean transferUpload;
    private long transferBytes;
    private long transferLast;
    // Tylko wątek ekranu
    private long speedBytes;
    private long speedTime;
    private String speedName;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            refreshTransfer();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.main);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SMB2TV");
            wifiLock.setReferenceCounted(false);
        }
        findViewById(R.id.allow).setOnClickListener(v -> askPermission());
        if (!allowed()) askPermission();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        if (wifiLock != null) wifiLock.acquire();
        startServers();
        tick.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isFinishing()) stopServers(); // onStop po zamknięciu potrafi przyjść dopiero po kilku sekundach
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopServers();
        if (wifiLock != null) wifiLock.release();
    }

    // ---- zgoda na pliki ----

    private boolean allowed() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermission() {
        if (Build.VERSION.SDK_INT < 23) return;
        requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (results.length == 0) return; // okienko przerwane, a nie odmowa
        if (allowed()) {
            startServers();
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            // System już nie pokaże okienka: zostają ustawienia aplikacji.
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, R.string.status_no_permission, Toast.LENGTH_LONG).show();
            }
        }
        refreshStatus();
    }

    // ---- serwery ----

    private void startServers() {
        if (!visible || !allowed()) return;
        pending++;
        WORKER.execute(() -> {
            folder.mkdirs();
            boolean writable = canWrite();
            String smbResult = null;
            String webResult = null;
            int port = 0;
            try {
                smb.start(SMB_PORT);
            } catch (IOException e) {
                smbResult = describe(e, "" + SMB_PORT);
            }
            try {
                String ip = findIp();
                port = ip == null ? web.start(WEB_PORT, WEB_PORT_LAST, "127.0.0.1")
                        : web.start(WEB_PORT, WEB_PORT_LAST, "127.0.0.1", ip);
            } catch (IOException e) {
                webResult = describe(e, WEB_PORT + "–" + WEB_PORT_LAST);
            }
            String newSmbProblem = smbResult;
            String newWebProblem = webResult;
            int newWebPort = port;
            ui.post(() -> {
                pending--;
                started = visible;
                smbProblem = newSmbProblem;
                webProblem = newWebProblem;
                webPort = newWebPort;
                folderWritable = writable;
                refreshStatus();
            });
        });
    }

    private String describe(IOException e, String ports) {
        String m = String.valueOf(e.getMessage());
        return m.contains("EADDRINUSE") || m.contains("in use") ? getString(R.string.port_busy, ports)
                : getString(R.string.status_error, ports + ", " + m);
    }

    /** Samo canWrite() bywa na Androidzie zbyt optymistyczne, dlatego naprawdę zakładamy plik. */
    private boolean canWrite() {
        File probe = new File(folder, ".smb2tv-" + System.nanoTime() + ".tmp");
        try {
            return probe.createNewFile();
        } catch (IOException e) {
            return false;
        } finally {
            probe.delete();
        }
    }

    private void stopServers() {
        visible = false;
        started = false;
        ui.removeCallbacks(tick);
        WORKER.execute(() -> {
            smb.stop();
            web.stop();
        });
    }

    private static String findIp() {
        String other = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLinkLocalAddress()) continue;
                    if (ni.getName().startsWith("eth") || ni.getName().startsWith("wlan")) return a.getHostAddress();
                    if (a.isSiteLocalAddress()) other = a.getHostAddress();
                }
            }
        } catch (SocketException | NullPointerException e) {
            return other; // brak interfejsów sieciowych
        }
        return other;
    }

    // ---- język strony WWW ----

    /** Strona mówi językiem przeglądarki, a nie telewizora. Nowy język wymaga tylko katalogu values-xx. */
    private Map<String, String> webTexts(List<String> languages) {
        for (String tag : languages) {
            Locale wanted = Locale.forLanguageTag(tag);
            Resources r = resources(wanted);
            // Gdy brakuje tłumaczenia, Android podaje teksty domyślne i kod języka się nie zgadza.
            String found = Locale.forLanguageTag(r.getString(R.string.language)).getLanguage();
            if (found.equals(wanted.getLanguage())) return webTexts(r);
        }
        return webTexts(resources(Locale.ENGLISH));
    }

    private static Map<String, String> webTexts(Resources r) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("language", r.getString(R.string.language));
        for (int id : WEB_TEXTS) m.put(r.getResourceEntryName(id).substring("web_".length()), r.getString(id));
        return m;
    }

    private Resources resources(Locale locale) {
        Context app = getApplicationContext();
        Configuration c = new Configuration(app.getResources().getConfiguration());
        c.setLocale(locale);
        return app.createConfigurationContext(c).getResources();
    }

    // ---- ekran ----

    private void refreshStatus() {
        TextView status = findViewById(R.id.status);
        boolean allowed = allowed();
        String ip = findIp();
        boolean good = false;
        if (!allowed) {
            status.setText(R.string.status_no_permission);
        } else if (ip == null) {
            status.setText(R.string.status_no_network);
        } else if (!started) {
            status.setText(R.string.status_starting);
        } else if (smbProblem != null && webProblem != null) {
            status.setText(smbProblem + "\n" + webProblem);
        } else {
            status.setText(R.string.status_running);
            good = true;
        }
        status.setTextColor(getColorCompat(good ? R.color.ok : R.color.bad));
        View allow = findViewById(R.id.allow);
        if (allowed == (allow.getVisibility() == View.VISIBLE)) {
            allow.setVisibility(allowed ? View.GONE : View.VISIBLE);
            if (!allowed) allow.requestFocus();
        }
        TextView info = findViewById(R.id.folder);
        info.setText(!good ? "" : !folderWritable ? getString(R.string.folder_error)
                : getString(R.string.folder, Formatter.formatShortFileSize(this, folder.getUsableSpace())));
        info.setTextColor(getColorCompat(good && !folderWritable ? R.color.bad : R.color.muted));
        findViewById(R.id.addresses).setVisibility(good ? View.VISIBLE : View.INVISIBLE);
        String wanted = ip + " " + webPort + " " + smbProblem + " " + webProblem;
        if (good && !wanted.equals(shown)) {
            shown = wanted;
            showAddresses(ip);
        }
        // Gdy port był chwilowo zajęty albo pamięć telewizora jeszcze się nie zamontowała, próbujemy ponownie.
        boolean retry = started && (smbProblem != null || webProblem != null || !folderWritable);
        if (retry && pending == 0) startServers();
    }

    @SuppressWarnings("deprecation")
    private int getColorCompat(int id) {
        return getResources().getColor(id);
    }

    /** Adres serwera albo, na czerwono, powód, dla którego nie działa. */
    private void showAddress(int id, String address, String problem) {
        TextView view = findViewById(id);
        view.setText(problem == null ? address : problem);
        view.setTextColor(getColorCompat(problem == null ? R.color.text : R.color.bad));
    }

    private void showAddresses(String ip) {
        String url = "http://" + ip + ":" + webPort + "/";
        showAddress(R.id.web, url, webProblem);
        showAddress(R.id.smb, "smb://" + ip + ":" + SMB_PORT + "/" + SHARE_NAME, smbProblem);
        showAddress(R.id.windows, "net use Z: \\\\" + ip + "\\" + SHARE_NAME
                + " /tcpport:" + SMB_PORT + " /user:tv tv", smbProblem);
        findViewById(R.id.qr).setVisibility(webProblem == null ? View.VISIBLE : View.INVISIBLE);
        if (webProblem != null) return;
        boolean[][] qr = Qr.encode(url);
        int border = 4;
        int size = Qr.SIZE + 2 * border;
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.WHITE);
        for (int y = 0; y < Qr.SIZE; y++) {
            for (int x = 0; x < Qr.SIZE; x++) if (qr[y][x]) b.setPixel(x + border, y + border, Color.BLACK);
        }
        BitmapDrawable d = new BitmapDrawable(getResources(), b);
        d.setFilterBitmap(false); // ostre krawędzie po powiększeniu
        d.setAntiAlias(false);
        ((ImageView) findViewById(R.id.qr)).setImageDrawable(d);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!busy()) {
            finish();
            return;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.exit_question)
                .setMessage(R.string.exit_note)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.exit, (d, w) -> finish())
                .show()
                .getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus(); // przypadkowe OK nie przerwie kopiowania
    }

    // ---- postęp ----

    private boolean busy() {
        synchronized (transferLock) {
            return transferName != null && SystemClock.elapsedRealtime() - transferLast < BUSY_MS;
        }
    }

    @Override
    public void onBytes(String fileName, long bytes, boolean upload) {
        synchronized (transferLock) {
            if (!fileName.equals(transferName) || upload != transferUpload) {
                transferName = fileName;
                transferUpload = upload;
                transferBytes = 0;
            }
            transferBytes += bytes;
            transferLast = SystemClock.elapsedRealtime();
        }
    }

    @Override
    public void onFileWritten(File file) {
        // Żeby galeria i odtwarzacze telewizora od razu widziały zmianę.
        MediaScannerConnection.scanFile(getApplicationContext(), new String[] {file.getPath()}, null, null);
    }

    private void refreshTransfer() {
        TextView view = findViewById(R.id.transfer);
        String name;
        boolean upload;
        long bytes;
        synchronized (transferLock) {
            name = transferName;
            upload = transferUpload;
            bytes = transferBytes;
        }
        long now = SystemClock.elapsedRealtime();
        if (name == null) {
            view.setText("");
        } else if (busy()) {
            long speed = 0;
            if (name.equals(speedName) && bytes >= speedBytes && now > speedTime) {
                speed = (bytes - speedBytes) * 1000 / (now - speedTime);
            }
            view.setText(getString(upload ? R.string.receiving : R.string.sending, name,
                    Formatter.formatShortFileSize(this, bytes), Formatter.formatShortFileSize(this, speed)));
        } else {
            view.setText(getString(R.string.last_file, name));
        }
        speedName = name;
        speedBytes = bytes;
        speedTime = now;
    }
}
