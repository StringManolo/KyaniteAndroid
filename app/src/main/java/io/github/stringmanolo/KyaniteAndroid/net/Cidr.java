package io.github.stringmanolo.KyaniteAndroid.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * A list of IP ranges ("10.0.0.0/8, 192.168.1.5, fd00::/8, ::1"), separated by commas, spaces or semicolons. Only literal addresses
 * are accepted (a name is never looked up). "*" or "any" matches everything; "" matches nothing. Pure Java.
 */
public final class Cidr {
    private final List<byte[]> nets = new ArrayList<byte[]>();
    private final List<Integer> bits = new ArrayList<Integer>();
    private boolean any;

    private Cidr() { }

    /** Parses [text]; throws IllegalArgumentException naming the entry that is not valid. */
    public static Cidr parse(String text) {
        Cidr c = new Cidr();
        if (text == null) return c;
        for (String part : text.trim().split("[,;\\s]+")) {
            if (part.isEmpty()) continue;
            if (part.equals("*") || part.equalsIgnoreCase("any")) { c.any = true; continue; }
            String addr = part;
            int len = -1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                addr = part.substring(0, slash);
                try { len = Integer.parseInt(part.substring(slash + 1)); } catch (NumberFormatException e) { throw new IllegalArgumentException("not a valid range: " + part); }
            }
            byte[] b = literal(addr);
            if (b == null) throw new IllegalArgumentException("not a valid address or range: " + part);
            if (len < 0) len = b.length * 8;
            if (len > b.length * 8) throw new IllegalArgumentException("not a valid range: " + part);
            c.nets.add(b);
            c.bits.add(len);
        }
        return c;
    }

    /** True if [text] is a valid list (what [parse] accepts). */
    public static String check(String text) {
        try { parse(text); return null; } catch (IllegalArgumentException e) { return e.getMessage(); }
    }

    public boolean isEmpty() { return !any && nets.isEmpty(); }

    public boolean matches(String ip) {
        if (any) return true;
        byte[] b = literal(ip);
        if (b == null) return false;
        for (int i = 0; i < nets.size(); i++) if (inside(nets.get(i), bits.get(i), b)) return true;
        return false;
    }

    private static boolean inside(byte[] net, int len, byte[] ip) {
        if (net.length != ip.length) return false;
        int full = len / 8, rest = len % 8;
        for (int i = 0; i < full; i++) if (net[i] != ip[i]) return false;
        if (rest == 0) return true;
        int mask = (0xff << (8 - rest)) & 0xff;
        return (net[full] & mask) == (ip[full] & mask);
    }

    /** The bytes of a literal IPv4/IPv6 address (an IPv4-mapped IPv6 one counts as IPv4), or null. No DNS is ever used. */
    static byte[] literal(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);                  // a zone id (fe80::1%wlan0)
        if (s.isEmpty()) return null;
        boolean v6 = s.indexOf(':') >= 0;
        if (!v6) {
            if (!s.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return null;
        } else if (!s.matches("[0-9A-Fa-f:.]+")) return null;
        try { return InetAddress.getByName(s).getAddress(); } catch (UnknownHostException e) { return null; }
    }
}
