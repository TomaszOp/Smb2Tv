package pl.smb2tv.core;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

/** Rozpoznaje, czy połączenie pochodzi z sieci lokalnej. */
public final class LocalNet {
    private LocalNet() {}

    public static boolean isLocal(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) return true;
        if (a instanceof Inet4Address && a.isSiteLocalAddress()) return true;
        if (a instanceof Inet6Address && (a.getAddress()[0] & 0xFE) == 0xFC) return true;
        // Sieć domowa z adresami publicznymi (typowe dla IPv6): ta sama podsieć co telewizor.
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia != null && ia.getAddress() != null
                            && samePrefix(ia.getAddress().getAddress(), a.getAddress(), ia.getNetworkPrefixLength())) {
                        return true;
                    }
                }
            }
        } catch (SocketException | NullPointerException e) {
            return false; // brak interfejsów sieciowych
        }
        return false;
    }

    static boolean samePrefix(byte[] x, byte[] y, int bits) {
        // Prefiks krótszy niż /8 (np. 0 z tunelu) oznaczałby "cały internet".
        if (x.length != y.length || bits < 8 || bits > x.length * 8) return false;
        for (int i = 0; i < bits; i++) {
            int mask = 0x80 >> (i & 7);
            if ((x[i >> 3] & mask) != (y[i >> 3] & mask)) return false;
        }
        return true;
    }
}
