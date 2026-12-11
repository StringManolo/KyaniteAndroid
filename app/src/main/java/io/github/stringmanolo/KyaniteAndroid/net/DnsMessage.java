package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Just enough of the DNS wire format (RFC 1035) to relay queries and learn "this address belongs to this name" from the
 * answers: the question, and the A / AAAA / CNAME records of the answer section. Pure Java, no Android classes, so it can be
 * tested on a desktop JDK.
 */
public final class DnsMessage {
    public static final int A = 1, CNAME = 5, AAAA = 28;

    public static final class Record {
        public final String name;
        public final int type;
        public final long ttl;
        /** For A / AAAA: the address as text; for CNAME: the target name. */
        public final String data;
        /** For A / AAAA: the raw address bytes (4 or 16); otherwise null. */
        public final byte[] address;

        Record(String name, int type, long ttl, String data, byte[] address) {
            this.name = name; this.type = type; this.ttl = ttl; this.data = data; this.address = address;
        }
    }

    public final int id;
    public final int flags;
    /** First question (lower case, no trailing dot) and its type; "" / 0 if the message has no question. */
    public final String qname;
    public final int qtype;
    public final List<Record> answers;

    private DnsMessage(int id, int flags, String qname, int qtype, List<Record> answers) {
        this.id = id; this.flags = flags; this.qname = qname; this.qtype = qtype; this.answers = answers;
    }

    public int rcode() { return flags & 0xF; }
    public boolean isResponse() { return (flags & 0x8000) != 0; }
    public boolean truncated() { return (flags & 0x0200) != 0; }

    private static int u8(byte[] b, int p) { return b[p] & 0xff; }
    private static int u16(byte[] b, int p) { return (u8(b, p) << 8) | u8(b, p + 1); }
    private static long u32(byte[] b, int p) { return ((long) u16(b, p) << 16) | u16(b, p + 2); }

    /** Reads a (possibly compressed) name at pos; next[0] receives the position after it. Guards against pointer loops. */
    private static String readName(byte[] b, int len, int pos, int[] next) throws IOException {
        StringBuilder sb = new StringBuilder();
        int p = pos;
        int jumps = 0;
        boolean jumped = false;
        int after = -1;
        while (true) {
            if (p >= len) throw new IOException("name runs past the packet");
            int l = u8(b, p);
            if (l == 0) { p++; break; }
            if ((l & 0xC0) == 0xC0) {
                if (p + 1 >= len) throw new IOException("truncated pointer");
                if (++jumps > 64) throw new IOException("compression loop");
                int target = ((l & 0x3F) << 8) | u8(b, p + 1);
                if (!jumped) { after = p + 2; jumped = true; }
                if (target >= len) throw new IOException("pointer outside the packet");
                p = target;
                continue;
            }
            if ((l & 0xC0) != 0) throw new IOException("bad label");
            if (p + 1 + l > len) throw new IOException("label runs past the packet");
            if (sb.length() + l + 1 > 255) throw new IOException("name too long");
            if (sb.length() > 0) sb.append('.');
            for (int i = 0; i < l; i++) {
                char c = (char) u8(b, p + 1 + i);
                sb.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
            }
            p += 1 + l;
        }
        next[0] = jumped ? after : p;
        return sb.toString();
    }

    public static DnsMessage parse(byte[] b, int len) throws IOException {
        if (len < 12) throw new IOException("short packet");
        int id = u16(b, 0), flags = u16(b, 2);
        int qd = u16(b, 4), an = u16(b, 6);
        int[] next = new int[1];
        int pos = 12;
        String qname = "";
        int qtype = 0;
        for (int i = 0; i < qd; i++) {
            String n = readName(b, len, pos, next);
            pos = next[0];
            if (pos + 4 > len) throw new IOException("truncated question");
            if (i == 0) { qname = n; qtype = u16(b, pos); }
            pos += 4;
        }
        List<Record> answers = new ArrayList<Record>();
        for (int i = 0; i < an; i++) {
            String n = readName(b, len, pos, next);
            pos = next[0];
            if (pos + 10 > len) throw new IOException("truncated record");
            int type = u16(b, pos);
            long ttl = u32(b, pos + 4);
            int rdlen = u16(b, pos + 8);
            pos += 10;
            if (pos + rdlen > len) throw new IOException("truncated rdata");
            if (type == A && rdlen == 4) {
                byte[] a = new byte[4];
                System.arraycopy(b, pos, a, 0, 4);
                answers.add(new Record(n, type, ttl, (a[0] & 0xff) + "." + (a[1] & 0xff) + "." + (a[2] & 0xff) + "." + (a[3] & 0xff), a));
            } else if (type == AAAA && rdlen == 16) {
                byte[] a = new byte[16];
                System.arraycopy(b, pos, a, 0, 16);
                answers.add(new Record(n, type, ttl, InetAddress.getByAddress(a).getHostAddress(), a));
            } else if (type == CNAME) {
                answers.add(new Record(n, type, ttl, readName(b, len, pos, next), null));
            }
            pos += rdlen;
        }
        return new DnsMessage(id, flags, qname, qtype, answers);
    }

    /**
     * An answer made here (not by a real server) to [query]: same id and question, QR and RA set, the given response code
     * and no records. Used for policy answers (NXDOMAIN, REFUSED) and for failures (SERVFAIL, FORMERR). Returns null if the
     * packet is too short to even have an id.
     */
    public static byte[] errorResponse(byte[] query, int len, int rcode) {
        if (len < 2) return null;
        int end = 12;
        if (len >= 12) {
            // copy the question section if it parses, otherwise answer without it
            try {
                int qd = u16(query, 4);
                int[] next = new int[1];
                int pos = 12;
                for (int i = 0; i < qd; i++) {
                    readName(query, len, pos, next);
                    pos = next[0] + 4;
                    if (pos > len) throw new IOException("truncated");
                }
                end = pos;
            } catch (IOException e) {
                end = 12;
            }
        }
        byte[] out = new byte[Math.max(end, 12)];
        if (len >= 12) System.arraycopy(query, 0, out, 0, Math.min(end, len));
        else System.arraycopy(query, 0, out, 0, 2);
        int rd = len >= 3 ? (u8(query, 2) & 0x01) : 0;           // keep Recursion Desired
        out[2] = (byte) (0x80 | rd);                              // QR=1, opcode 0
        out[3] = (byte) (0x80 | (rcode & 0xF));                   // RA=1
        boolean hasQuestion = end > 12;
        out[4] = 0; out[5] = (byte) (hasQuestion ? Math.min(u16(query, 4), 255) : 0);
        out[6] = out[7] = out[8] = out[9] = out[10] = out[11] = 0;
        return out;
    }

    /** A stable text key for an IP literal ("1.2.3.4", "2001:db8::1", "::ffff:1.2.3.4"), or null if it is not one. */
    public static String ipKey(String literal) {
        if (literal == null || literal.isEmpty()) return null;
        boolean v4 = literal.indexOf(':') < 0;
        if (v4) {
            // strictly a.b.c.d: InetAddress would also take "1.2.3" or a plain number (old inet_aton forms)
            String[] parts = literal.split("\\.", -1);
            if (parts.length != 4) return null;
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3) return null;
                for (int i = 0; i < part.length(); i++) if (part.charAt(i) < '0' || part.charAt(i) > '9') return null;
                if (Integer.parseInt(part) > 255) return null;
            }
        }
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            boolean ok = v4 ? (c >= '0' && c <= '9') || c == '.'
                            : (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
            if (!ok) return null;
        }
        try {
            return key(InetAddress.getByName(literal).getAddress());
        } catch (Exception e) {
            return null;
        }
    }

    public static String key(byte[] addr) {
        StringBuilder sb = new StringBuilder();
        for (byte x : addr) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }
}
