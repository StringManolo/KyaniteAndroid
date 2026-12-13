package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** HTTP header fields: ordered, names compared case-insensitively, duplicates kept. */
public final class Headers {
    private final List<String[]> items = new ArrayList<String[]>();

    public int size() { return items.size(); }
    public String name(int i) { return items.get(i)[0]; }
    public String value(int i) { return items.get(i)[1]; }

    public String get(String name) {
        for (String[] h : items) if (h[0].equalsIgnoreCase(name)) return h[1];
        return null;
    }
    public boolean has(String name) { return get(name) != null; }

    public List<String> all(String name) {
        List<String> out = new ArrayList<String>();
        for (String[] h : items) if (h[0].equalsIgnoreCase(name)) out.add(h[1]);
        return out;
    }

    public void add(String name, String value) { items.add(new String[]{name, value}); }

    /** Replaces every field called [name] by one (kept where the first was), or adds it. */
    public void set(String name, String value) {
        boolean done = false;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i)[0].equalsIgnoreCase(name)) {
                if (!done) { items.set(i, new String[]{items.get(i)[0], value}); done = true; }
                else { items.remove(i); i--; }
            }
        }
        if (!done) add(name, value);
    }

    public void remove(String name) {
        for (int i = 0; i < items.size(); i++) if (items.get(i)[0].equalsIgnoreCase(name)) { items.remove(i); i--; }
    }

    /** Does a comma separated field (Connection, Transfer-Encoding, Content-Encoding...) contain [token]? */
    public boolean hasToken(String name, String token) {
        for (String v : all(name)) for (String t : v.split(",")) if (t.trim().equalsIgnoreCase(token)) return true;
        return false;
    }

    /** The tokens of a comma separated field, lower-cased, in order. */
    public List<String> tokens(String name) {
        List<String> out = new ArrayList<String>();
        for (String v : all(name)) for (String t : v.split(",")) { String s = t.trim().toLowerCase(); if (!s.isEmpty()) out.add(s); }
        return out;
    }

    public void write(OutputStream o) throws IOException {
        for (String[] h : items) o.write((h[0] + ": " + h[1] + "\r\n").getBytes("ISO-8859-1"));
    }

    public Headers copy() {
        Headers c = new Headers();
        for (String[] h : items) c.add(h[0], h[1]);
        return c;
    }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder();
        for (String[] h : items) sb.append(h[0]).append(": ").append(h[1]).append('\n');
        return sb.toString();
    }
}
