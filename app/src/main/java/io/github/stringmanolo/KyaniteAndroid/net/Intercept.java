package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live editing of traffic, in the manner of an intercepting proxy: an exchange that matches the filter is held (the connection
 * waits) until somebody forwards it, edits it and forwards it, or drops it. The person sees and edits the message as raw HTTP
 * text: the first line, the headers, an empty line, the body. Pure Java; the screen that shows it lives in the app.
 *
 * Holding is bounded: after [timeoutMs] the exchange is refused with a 504 (nothing unreviewed goes through while the filter is on).
 */
public final class Intercept {
    public static final int SIDE_ANY = 0, SIDE_OUT = 1, SIDE_IN = 2;
    public static final int WAITING = 0, FORWARD = 1, DROP = 2, TIMEOUT = 3;

    /** One held message. */
    public static final class Held {
        public final long id;
        public final boolean request;
        public final HttpExchange x;
        /** What was shown, and whether the body is part of it (a binary or too big body is not: it goes on untouched). */
        public final String raw;
        public final boolean bodyIncluded;
        public final long since = System.currentTimeMillis();
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int decision = WAITING;
        volatile String edited;
        volatile int dropStatus = 403;
        volatile String dropBody = "";

        Held(long id, boolean request, HttpExchange x, String raw, boolean bodyIncluded) {
            this.id = id; this.request = request; this.x = x; this.raw = raw; this.bodyIncluded = bodyIncluded;
        }

        public int decision() { return decision; }

        public String title() {
            return request ? x.method + " " + x.url() : x.status + " " + x.reason + " · " + x.method + " " + x.url();
        }
    }

    public interface Listener {
        /** A message is waiting. Called from the connection's thread; do not block. */
        void onHeld(Held h);
        /** It was released (decided, timed out or the proxy stopped). */
        void onReleased(Held h);
    }

    private volatile boolean enabled, responses;
    private volatile int side = SIDE_ANY;
    private volatile String host = "";
    private volatile long timeoutMs = 60000;
    private volatile Listener listener;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, Held> held = new LinkedHashMap<Long, Held>();

    public void configure(boolean enabled, boolean alsoResponses, int side, String hostGlob, long timeoutMs) {
        this.enabled = enabled; this.responses = alsoResponses; this.side = side;
        this.host = hostGlob == null ? "" : hostGlob.trim();
        this.timeoutMs = Math.max(1000, timeoutMs);
        if (!enabled) forwardAll();
    }

    public void setListener(Listener l) { listener = l; }

    public boolean enabled() { return enabled; }

    /** Should this message be offered for editing? */
    public boolean wants(HttpExchange x, boolean request) {
        if (!enabled || x.blocked) return false;
        if (!request && !responses) return false;
        if (side == SIDE_OUT && x.conn.inbound) return false;
        if (side == SIDE_IN && !x.conn.inbound) return false;
        if (!host.isEmpty() && !ContentRules.glob(host.toLowerCase(), ContentRules.hostOf(x).toLowerCase())) return false;
        return true;
    }

    public synchronized List<Held> held() { return new ArrayList<Held>(held.values()); }
    public synchronized Held get(long id) { return held.get(id); }

    /** Holds [x] until it is decided, then applies the decision to it (edits it, or sets it as blocked). Blocks the caller. */
    public void hold(HttpExchange x, boolean request) {
        boolean bodyIncluded = bodyEditable(x, request);
        Held h = new Held(ids.incrementAndGet(), request, x, render(x, request, bodyIncluded), bodyIncluded);
        synchronized (this) { held.put(h.id, h); }
        Listener l = listener;
        if (l != null) try { l.onHeld(h); } catch (RuntimeException ignored) { }
        try {
            if (!h.latch.await(timeoutMs, TimeUnit.MILLISECONDS) && h.decision == WAITING) h.decision = TIMEOUT;
        } catch (InterruptedException e) {
            h.decision = DROP; h.dropBody = "Interrupted.\n";
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) { held.remove(h.id); }
            if (l != null) try { l.onReleased(h); } catch (RuntimeException ignored) { }
        }
        switch (h.decision) {
            case FORWARD:
                String ed = h.edited;
                if (ed != null && !ed.equals(h.raw)) {
                    String err = validate(ed, request);
                    if (err != null) { x.notes.add("edit ignored: " + err); }
                    else { applyEdit(x, request, ed, h.bodyIncluded); x.notes.add("edited by the user"); }
                } else x.notes.add("forwarded by the user");
                break;
            case DROP:
                x.blocked = true; x.blockReason = "dropped by the user";
                x.blockStatus = h.dropStatus; x.blockBody = h.dropBody.isEmpty() ? "Dropped by the user (Kyanite firewall).\n" : h.dropBody;
                x.blockContentType = "";
                break;
            default:
                x.blocked = true; x.blockReason = "not reviewed in time";
                x.blockStatus = 504; x.blockBody = "Kyanite firewall: this message was held for review and nobody answered in time.\n";
                x.blockContentType = "";
        }
    }

    /** Lets a held message go on, with [editedRaw] if it is not null (checked first: see [validate]). */
    public void forward(long id, String editedRaw) {
        Held h = get(id);
        if (h == null) return;
        h.edited = editedRaw; h.decision = FORWARD; h.latch.countDown();
    }

    /** Refuses a held message: the other side gets [status] and [body] instead. */
    public void drop(long id, int status, String body) {
        Held h = get(id);
        if (h == null) return;
        h.dropStatus = status >= 200 && status <= 599 ? status : 403; h.dropBody = body == null ? "" : body;
        h.decision = DROP; h.latch.countDown();
    }

    public void forwardAll() { for (Held h : held()) forward(h.id, null); }

    // ------------------------------------------------------------------ the raw text

    private static boolean bodyEditable(HttpExchange x, boolean request) {
        Headers h = request ? x.reqHeaders : x.respHeaders;
        byte[] b = request ? x.reqBody : x.respBody;
        boolean partial = request ? x.reqBodyPartial : x.respBodyPartial;
        if (partial || !HttpExchange.textual(h)) return false;
        String cs = HttpExchange.charsetOf(h, "UTF-8");
        try { return java.util.Arrays.equals(new String(b, cs).getBytes(cs), b); } catch (UnsupportedEncodingException e) { return false; }
    }

    static String render(HttpExchange x, boolean request, boolean withBody) {
        StringBuilder sb = new StringBuilder();
        Headers h = request ? x.reqHeaders : x.respHeaders;
        if (request) sb.append(x.method).append(' ').append(x.target).append(' ').append(x.version).append('\n');
        else sb.append("HTTP/1.1 ").append(x.status).append(x.reason.isEmpty() ? "" : " " + x.reason).append('\n');
        for (int i = 0; i < h.size(); i++) sb.append(h.name(i)).append(": ").append(h.value(i)).append('\n');
        sb.append('\n');
        if (withBody) sb.append(request ? x.reqText() : x.respText());
        return sb.toString();
    }

    /** Is [raw] a message the proxy can send? Returns what is wrong with it, or null. */
    public static String validate(String raw, boolean request) {
        try { parse(raw, request, null); return null; } catch (IllegalArgumentException e) { return e.getMessage(); }
    }

    private static final class Parsed { String a, b, c; Headers headers = new Headers(); String body; boolean hasBody; }

    private static Parsed parse(String raw, boolean request, Parsed unused) {
        String text = raw.replace("\r\n", "\n");
        int cut = text.indexOf("\n\n");
        String head = cut >= 0 ? text.substring(0, cut) : text;
        Parsed p = new Parsed();
        p.hasBody = cut >= 0;
        p.body = cut >= 0 ? text.substring(cut + 2) : "";
        String[] lines = head.split("\n", -1);
        String first = lines[0].trim();
        if (first.isEmpty()) throw new IllegalArgumentException(request ? "the request line is empty" : "the status line is empty");
        String[] f = first.split(" +", 3);
        if (request) {
            if (f.length < 2) throw new IllegalArgumentException("the request line must be: METHOD TARGET [VERSION]");
            if (!f[0].matches("[A-Za-z]{1,20}")) throw new IllegalArgumentException("the method is not valid");
            if (f[1].matches(".*[\\x00-\\x20\\x7f].*")) throw new IllegalArgumentException("the target has spaces or control characters");
            p.a = f[0]; p.b = f[1]; p.c = f.length > 2 ? f[2].trim() : "HTTP/1.1";
            if (!p.c.matches("HTTP/1\\.[01]")) throw new IllegalArgumentException("the version must be HTTP/1.0 or HTTP/1.1");
        } else {
            if (f.length < 2) throw new IllegalArgumentException("the status line must be: HTTP/1.1 CODE [REASON]");
            int code;
            try { code = Integer.parseInt(f[1]); } catch (NumberFormatException e) { throw new IllegalArgumentException("the status code is not a number"); }
            if (code < 200 || code > 599) throw new IllegalArgumentException("the status code must be 200-599");
            p.a = f[0]; p.b = f[1]; p.c = f.length > 2 ? f[2].trim() : "";
        }
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i];
            if (l.trim().isEmpty()) continue;
            int c = l.indexOf(':');
            if (c <= 0) throw new IllegalArgumentException("header line without a name: " + l.trim());
            String name = l.substring(0, c).trim();
            if (!name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) throw new IllegalArgumentException("not a header name: " + name);
            p.headers.add(name, l.substring(c + 1).trim());
        }
        return p;
    }

    private static void applyEdit(HttpExchange x, boolean request, String raw, boolean bodyIncluded) {
        Parsed p = parse(raw, request, null);
        if (request) { x.method = p.a; x.target = p.b; x.version = p.c; x.reqHeaders = p.headers; }
        else { x.status = Integer.parseInt(p.b); x.reason = p.c; x.respHeaders = p.headers; }
        if (!bodyIncluded) return;
        Headers h = request ? x.reqHeaders : x.respHeaders;
        String cs = HttpExchange.charsetOf(h, "UTF-8");
        String old = request ? x.reqText() : x.respText();
        if (p.body.equals(old)) return;
        byte[] nb;
        try { nb = p.body.getBytes(cs); } catch (UnsupportedEncodingException e) { nb = p.body.getBytes(); }
        if (request) x.setReqBody(nb); else x.setRespBody(nb);
    }
}
