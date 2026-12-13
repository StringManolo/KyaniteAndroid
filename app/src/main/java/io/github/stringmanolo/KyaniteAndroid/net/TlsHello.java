package io.github.stringmanolo.KyaniteAndroid.net;

import java.util.ArrayList;
import java.util.List;

/** Reads the start of a TLS connection (the ClientHello) to learn the server name (SNI) and the ALPN protocols offered. */
public final class TlsHello {
    public static final int NEED_MORE = 0, NOT_TLS = 1, OK = 2;

    public int status;
    /** The host name the client wants to talk to, or null if it did not say. */
    public String serverName;
    public final List<String> alpn = new ArrayList<String>();

    private static int u8(byte[] b, int p) { return b[p] & 0xff; }
    private static int u16(byte[] b, int p) { return (u8(b, p) << 8) | u8(b, p + 1); }

    /** Cheap check on the first bytes: could this be a TLS handshake record? */
    public static boolean looksLikeTls(byte[] b, int len) {
        return len >= 3 && u8(b, 0) == 0x16 && u8(b, 1) == 0x03 && u8(b, 2) <= 0x04;
    }

    /** Parses a ClientHello held in one TLS record. NEED_MORE means "read more bytes and call again" (up to 16 KiB). */
    public static TlsHello parse(byte[] b, int len) {
        TlsHello h = new TlsHello();
        h.status = NOT_TLS;
        if (len < 1) { h.status = NEED_MORE; return h; }
        if (!looksLikeTls(b, Math.min(len, 3))) { if (len >= 3 || u8(b, 0) != 0x16) return h; }
        if (len < 5) { h.status = NEED_MORE; return h; }
        int recLen = u16(b, 3);
        if (recLen < 4 || recLen > 16384 + 2048) return h;
        if (len < 5 + recLen) { h.status = NEED_MORE; return h; }
        int p = 5;
        int end = 5 + recLen;
        try {
            if (u8(b, p) != 1) return h;                  // not a ClientHello
            int hsLen = (u8(b, p + 1) << 16) | u16(b, p + 2);
            p += 4;
            if (p + hsLen > end) return h;                // a hello split over several records: not handled
            end = p + hsLen;
            p += 2 + 32;                                   // client_version + random
            p += 1 + u8(b, p);                             // session id
            p += 2 + u16(b, p);                            // cipher suites
            p += 1 + u8(b, p);                             // compression methods
            if (p + 2 > end) { h.status = OK; return h; } // no extensions at all
            int extEnd = p + 2 + u16(b, p);
            p += 2;
            if (extEnd > end) return h;
            while (p + 4 <= extEnd) {
                int type = u16(b, p), l = u16(b, p + 2);
                int q = p + 4;
                if (q + l > extEnd) return h;
                if (type == 0 && l >= 5) {                 // server_name
                    int listEnd = q + 2 + u16(b, q);
                    int r = q + 2;
                    while (r + 3 <= listEnd && r + 3 <= q + l) {
                        int nameType = u8(b, r), nl = u16(b, r + 1);
                        if (r + 3 + nl > q + l) break;
                        if (nameType == 0 && h.serverName == null) h.serverName = new String(b, r + 3, nl, "US-ASCII").toLowerCase();
                        r += 3 + nl;
                    }
                } else if (type == 16 && l >= 2) {          // ALPN
                    int listEnd = q + 2 + u16(b, q);
                    int r = q + 2;
                    while (r < listEnd && r < q + l) {
                        int pl = u8(b, r);
                        if (r + 1 + pl > q + l) break;
                        h.alpn.add(new String(b, r + 1, pl, "US-ASCII"));
                        r += 1 + pl;
                    }
                }
                p = q + l;
            }
            h.status = OK;
            return h;
        } catch (Exception e) {
            h.status = NOT_TLS;
            return h;
        }
    }
}
