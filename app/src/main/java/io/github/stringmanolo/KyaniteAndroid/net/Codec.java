package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Undoes Content-Encoding so a body can be read: gzip and deflate always; br (Brotli) and zstd when their libraries are in the
 * app (org.brotli:dec, com.github.luben:zstd-jni), found by name so this class compiles and runs without them.
 */
public final class Codec {
    private static final int MAX_DECODED = 64 << 20;     // a decompression bomb must not eat the memory of the phone

    public static boolean supported(String enc) {
        String e = enc.toLowerCase();
        if (e.equals("identity") || e.equals("gzip") || e.equals("x-gzip") || e.equals("deflate")) return true;
        if (e.equals("br")) return present("org.brotli.dec.BrotliInputStream");
        if (e.equals("zstd")) return present("com.github.luben.zstd.ZstdInputStream");
        return false;
    }

    /** True if every encoding in the list can be decoded. */
    public static boolean allSupported(List<String> encodings) {
        for (String e : encodings) if (!supported(e)) return false;
        return true;
    }

    /** The Accept-Encoding value to ask upstream for when we want to read the answer: only what can be decoded. */
    public static String acceptable() {
        return join(decodable());
    }

    private static List<String> decodable() {
        List<String> l = new ArrayList<String>();
        l.add("gzip"); l.add("deflate");
        if (supported("br")) l.add("br");
        if (supported("zstd")) l.add("zstd");
        return l;
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) { if (sb.length() > 0) sb.append(", "); sb.append(s); }
        return sb.toString();
    }

    /**
     * The Accept-Encoding to send upstream when the answer must be readable: what we can decode AND the program itself accepts, so
     * the program never receives an encoding it did not ask for (a program that sent none, or "identity", must get a plain body).
     * Returns null when nothing can be improved: the header is then left exactly as the program sent it.
     */
    public static String negotiate(String client) {
        if (client == null) return null;
        Set<String> yes = new HashSet<String>(), no = new HashSet<String>();
        boolean star = false;
        for (String part : client.split(",")) {
            String[] kv = part.split(";");
            String enc = kv[0].trim().toLowerCase();
            if (enc.isEmpty()) continue;
            boolean zero = false;
            for (int i = 1; i < kv.length; i++) {
                String q = kv[i].trim().toLowerCase();
                if (q.startsWith("q=")) { try { zero = Double.parseDouble(q.substring(2).trim()) <= 0; } catch (NumberFormatException ignored) { } }
            }
            if (zero) no.add(enc);
            else if (enc.equals("*")) star = true;
            else yes.add(enc);
        }
        List<String> out = new ArrayList<String>();
        for (String c : decodable()) if (yes.contains(c) || (star && !no.contains(c))) out.add(c);
        return out.isEmpty() ? null : join(out);
    }

    /** Decodes [data] that was encoded with [encodings] in that order (so they are undone last to first). */
    public static byte[] decode(byte[] data, List<String> encodings) throws IOException {
        byte[] cur = data;
        for (int i = encodings.size() - 1; i >= 0; i--) cur = decodeOne(cur, encodings.get(i).toLowerCase());
        return cur;
    }

    private static byte[] decodeOne(byte[] in, String enc) throws IOException {
        if (enc.equals("identity")) return in;
        if (enc.equals("gzip") || enc.equals("x-gzip")) return drain(new GZIPInputStream(new ByteArrayInputStream(in)));
        if (enc.equals("deflate")) {
            try {
                return drain(new InflaterInputStream(new ByteArrayInputStream(in)));            // zlib, as the standard says
            } catch (ZipException e) {
                return drain(new InflaterInputStream(new ByteArrayInputStream(in), new Inflater(true)));   // raw, as some servers send
            }
        }
        if (enc.equals("br")) return drain(open("org.brotli.dec.BrotliInputStream", in));
        if (enc.equals("zstd")) return drain(open("com.github.luben.zstd.ZstdInputStream", in));
        throw new IOException("unsupported Content-Encoding: " + enc);
    }

    private static boolean present(String cls) {
        try { Class.forName(cls); return true; } catch (Throwable t) { return false; }
    }

    private static InputStream open(String cls, byte[] in) throws IOException {
        try {
            return (InputStream) Class.forName(cls).getConstructor(InputStream.class).newInstance(new ByteArrayInputStream(in));
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
            throw new IOException(String.valueOf(e.getCause()));
        } catch (Exception e) {
            throw new IOException("decoder not available: " + cls);
        }
    }

    private static byte[] drain(InputStream s) throws IOException {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = s.read(b)) > 0) {
                o.write(b, 0, n);
                if (o.size() > MAX_DECODED) throw new IOException("decoded body too large");
            }
            return o.toByteArray();
        } finally {
            s.close();
        }
    }
}
