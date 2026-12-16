package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Rules about what travels inside HTTP: a regular expression looked for in the URL, the headers or the body of requests and/or
 * responses, and what to do when it matches: block the exchange, replace the matched text, or just note it. Rules apply in the
 * order of the list. Pure Java.
 *
 * A regular expression can run for ever on a bad input (catastrophic backtracking); every match here has a time limit and a rule
 * that exceeds it is skipped (and noted), so a rule can never freeze a connection.
 */
public final class ContentRules {
    /** PATH is the request target alone (path and query), also looked at after undoing %xx, "..", "//" and ";params". */
    public static final int URL = 1, HEADERS = 2, BODY = 4, PATH = 8;
    /** BLOCK answers instead of the server (or of the client for a response) with [Rule#status] and [Rule#message]. ADDHEADER sets the header "Name: value" in [Rule#replacement]. */
    public static final int NOTE = 0, BLOCK = 1, REPLACE = 2, ADDHEADER = 3;
    /** Which traffic a rule is for: every exchange, only what programs here send out, or only what arrives at our listeners. */
    public static final int ANY = 0, OUTBOUND = 1, INBOUND = 2;

    public static final class Rule {
        public String id = "", title = "";
        public boolean enabled = true;
        public boolean request = true, response = false;
        /** Bit mask of URL, HEADERS, BODY, PATH. */
        public int target = BODY;
        public String pattern = "";
        public boolean ignoreCase = true;
        public int action = NOTE;
        /** For REPLACE: the replacement; $1, $2 refer to groups. */
        public String replacement = "";
        /** Only for these hosts / programs (patterns with * and ?); "" = any. */
        public String host = "", exe = "";
        /** Also look into bodies that do not look like text (images, archives...). */
        public boolean anyType = false;
        /** ANY, OUTBOUND or INBOUND. */
        public int side = ANY;
        /** For BLOCK: the status of the answer (0 = 403), its text ("" = a note that the firewall blocked it) and its Content-Type ("" = text/plain). */
        public int status = 0;
        public String message = "", contentType = "";
        /** Only for inbound traffic from these clients (a list of addresses/ranges, see [Cidr]); "" = any. */
        public String client = "";
        Cidr clients;

        Pattern compiled;
        String compileError;

        /** Compiles the pattern; returns an error text or null. */
        public String compile() {
            try { compiled = Pattern.compile(pattern, ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0); compileError = null; }
            catch (PatternSyntaxException e) { compiled = null; compileError = e.getDescription(); }
            if (compileError == null) {
                String ce = Cidr.check(client);
                if (ce != null) { compiled = null; compileError = ce; }
                else clients = client.trim().isEmpty() ? null : Cidr.parse(client);
            }
            return compileError;
        }
    }

    private static final long BUDGET_MS = 200;

    private final List<Rule> rules = new ArrayList<Rule>();

    public synchronized void set(List<Rule> newRules) {
        rules.clear();
        for (Rule r : newRules) { if (r.compiled == null && r.compile() != null) continue; rules.add(r); }
    }

    private synchronized List<Rule> snapshot() { return new ArrayList<Rule>(rules); }

    /** The name the exchange is for: what the program asked for, or for inbound traffic the Host the client sent. */
    static String hostOf(HttpExchange x) {
        if (!x.conn.inbound) return x.conn.host;
        String h = x.reqHeaders.get("Host");
        if (h == null || h.trim().isEmpty()) return x.conn.host;
        h = h.trim();
        if (h.startsWith("[")) { int e = h.indexOf(']'); return e > 0 ? h.substring(0, e + 1) : h; }
        int c = h.lastIndexOf(':');
        return c > 0 ? h.substring(0, c) : h;
    }

    private static boolean applies(Rule r, HttpExchange x, boolean request) {
        if (!r.enabled || r.compiled == null) return false;
        if (request ? !r.request : !r.response) return false;
        if (r.side == OUTBOUND && x.conn.inbound) return false;
        if (r.side == INBOUND && !x.conn.inbound) return false;
        if (r.clients != null) {
            if (!x.conn.inbound || !r.clients.matches(x.conn.peerIp)) return false;
        }
        if (!r.host.isEmpty() && !r.host.equals("*") && !glob(r.host.toLowerCase(), hostOf(x).toLowerCase())) return false;
        if (!r.exe.isEmpty() && !r.exe.equals("*")) {
            if (x.conn.inbound) return false;                    // a program is only known for what it sends out
            String e = x.conn.exe;
            String target = r.exe.indexOf('/') >= 0 ? e : e.substring(e.lastIndexOf('/') + 1);
            if (!glob(r.exe, target)) return false;
        }
        return true;
    }

    /** What the proxy should hold of the body: BODY_EDIT if a rule that can change or block by body applies, BODY_LOOK if only notes. */
    public int wantBody(HttpExchange x, boolean request) {
        int best = HttpHooks.BODY_NONE;
        for (Rule r : snapshot()) {
            if (!applies(r, x, request) || (r.target & BODY) == 0) continue;
            if (r.action == NOTE) best = Math.max(best, HttpHooks.BODY_LOOK);
            else return HttpHooks.BODY_EDIT;
        }
        return best;
    }

    /** Is there any rule that reads bodies of responses (so they should be asked for in an encoding that can be undone)? */
    public boolean readsResponses(HttpExchange x) {
        for (Rule r : snapshot()) if (applies(r, x, false) && (r.target & BODY) != 0) return true;
        return false;
    }

    /** Runs the rules on the request ([request] true) or the response of [x]; may change it or set [HttpExchange.blocked]. */
    public void apply(HttpExchange x, boolean request) {
        for (Rule r : snapshot()) {
            if (!applies(r, x, request)) continue;
            try {
                boolean matched = false;
                if ((r.target & URL) != 0 && request && x.method != null) {
                    if (hit(r, x, "url", x.url())) { matched = true; if (r.action == REPLACE) x.target = replace(r, x.target); }
                    if (x.blocked) return;
                }
                if ((r.target & PATH) != 0 && request && x.method != null) {
                    String raw = x.target, norm = normalizePath(raw);
                    boolean h = hit(r, x, "path", raw);
                    if (!h && !x.blocked && !norm.equals(raw)) h = hit(r, x, "path (as the server reads it: " + norm + ")", norm);
                    if (h) { matched = true; if (r.action == REPLACE) x.target = replace(r, x.target); }
                    if (x.blocked) return;
                }
                if ((r.target & HEADERS) != 0) { matched |= applyHeaders(r, x, request); if (x.blocked) return; }
                if ((r.target & BODY) != 0) { matched |= applyBody(r, x, request); if (x.blocked) return; }
                if (matched && r.action == ADDHEADER) addHeader(r, x, request);
            } catch (RuntimeException e) {
                x.notes.add("rule \"" + label(r) + "\" skipped: " + e.getMessage());
            }
        }
    }

    /**
     * What the rules would do with a request that looks like this (nothing is sent anywhere): used to try rules out before relying on them.
     * Returns the lines of what happened, ending with the verdict.
     */
    public List<String> test(boolean inbound, String clientIp, String host, String method, String target, String headerLines, String body) {
        ConnInfo ci = new ConnInfo();
        ci.inbound = inbound; ci.peerIp = clientIp == null ? "" : clientIp; ci.peer = ci.peerIp; ci.host = host == null ? "" : host;
        HttpExchange x = new HttpExchange(0, ci);
        x.method = method; x.target = target; x.version = "HTTP/1.1";
        if (host != null && !host.isEmpty()) x.reqHeaders.set("Host", host);
        if (headerLines != null) for (String l : headerLines.split("\\r?\\n")) { int c = l.indexOf(':'); if (c > 0) x.reqHeaders.set(l.substring(0, c).trim(), l.substring(c + 1).trim()); }
        if (body != null && !body.isEmpty()) x.setReqBody(body.getBytes());
        apply(x, true);
        List<String> out = new ArrayList<String>(x.notes);
        if (x.blocked) out.add("=> BLOCKED with " + x.blockStatus + " by \"" + x.blockReason + "\"");
        else out.add("=> passes" + (x.notes.isEmpty() ? " (no rule matched)" : ""));
        return out;
    }

    private static String label(Rule r) { return r.title.isEmpty() ? r.id : r.title; }

    /** Looks for the pattern in [text]; handles NOTE and BLOCK. True if it matched (REPLACE is done by the caller). */
    private static boolean hit(Rule r, HttpExchange x, String where, String text) {
        if (!find(r, text)) return false;
        x.notes.add("rule \"" + label(r) + "\" matched in " + where);
        if (r.action == BLOCK) {
            x.blocked = true;
            x.blockReason = label(r);
            x.blockStatus = r.status >= 200 && r.status <= 599 ? r.status : 403;
            x.blockBody = r.message.isEmpty() ? "Blocked by the Kyanite firewall: rule \"" + label(r) + "\".\n" : r.message;
            x.blockContentType = r.contentType;
        }
        return true;
    }

    private static boolean find(Rule r, String text) { return r.compiled.matcher(new Guard(text, BUDGET_MS)).find(); }

    private static String replace(Rule r, String text) {
        Matcher m = r.compiled.matcher(new Guard(text, BUDGET_MS));
        return m.replaceAll(r.replacement);
    }

    private static void addHeader(Rule r, HttpExchange x, boolean request) {
        int c = r.replacement.indexOf(':');
        if (c <= 0) { x.notes.add("rule \"" + label(r) + "\" needs a header as \"Name: value\""); return; }
        String name = r.replacement.substring(0, c).trim(), value = r.replacement.substring(c + 1).trim();
        if (name.isEmpty() || name.matches(".*[\\s\\r\\n].*") || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) { x.notes.add("rule \"" + label(r) + "\": not a valid header"); return; }
        (request ? x.reqHeaders : x.respHeaders).set(name, value);
        x.notes.add("rule \"" + label(r) + "\" set the header " + name);
    }

    private static boolean applyHeaders(Rule r, HttpExchange x, boolean request) {
        Headers h = request ? x.reqHeaders : x.respHeaders;
        Headers out = new Headers();
        boolean changed = false, matched = false;
        for (int i = 0; i < h.size(); i++) {
            String line = h.name(i) + ": " + h.value(i);
            boolean m = hit(r, x, "header " + h.name(i), line);
            matched |= m;
            if (m && r.action == REPLACE) {
                String nl = replace(r, line);
                int c = nl.indexOf(':');
                changed = true;
                if (c > 0) out.add(nl.substring(0, c).trim(), nl.substring(c + 1).trim());          // a replaced header; an empty result removes it
            } else out.add(h.name(i), h.value(i));
            if (x.blocked) return matched;
        }
        if (changed) { if (request) x.reqHeaders = out; else x.respHeaders = out; }
        return matched;
    }

    private static boolean applyBody(Rule r, HttpExchange x, boolean request) {
        Headers h = request ? x.reqHeaders : x.respHeaders;
        if (!r.anyType && !HttpExchange.textual(h)) return false;
        byte[] body = request ? x.reqBody : x.respBody;
        if (body.length == 0) return false;
        boolean partial = request ? x.reqBodyPartial : x.respBodyPartial;
        String cs = HttpExchange.charsetOf(h, "UTF-8");
        String text;
        try { text = new String(body, cs); } catch (UnsupportedEncodingException e) { text = new String(body); }
        if (!hit(r, x, "body", text)) return false;
        if (r.action != REPLACE) return true;
        if (partial) { x.notes.add("rule \"" + label(r) + "\" could not change the body: it was too big to hold"); return true; }
        String nt = replace(r, text);
        if (nt.equals(text)) return true;
        byte[] nb;
        try { nb = nt.getBytes(cs); } catch (UnsupportedEncodingException e) { nb = nt.getBytes(); }
        if (request) x.setReqBody(nb); else x.setRespBody(nb);
        x.notes.add("rule \"" + label(r) + "\" changed the body");
        return true;
    }

    /**
     * The path as a server will most likely read it: query kept apart, %xx undone (up to three times, for "%2565"), "\\" as "/",
     * ";params" dropped from every segment, "//" and "/./" collapsed, ".." resolved. A rule that blocks "/etc" must not be passed by
     * "/%65tc", "/a/../etc" or "//etc".
     */
    static String normalizePath(String target) {
        String q = "", p = target;
        int i = p.indexOf('?');
        if (i >= 0) { q = p.substring(i); p = p.substring(0, i); }
        if (p.startsWith("http://") || p.startsWith("https://")) { int s = p.indexOf('/', p.indexOf("//") + 2); p = s < 0 ? "/" : p.substring(s); }
        for (int n = 0; n < 3; n++) { String d = pctDecode(p); if (d.equals(p)) break; p = d; }
        p = p.replace('\\', '/').replace("\0", "");
        List<String> out = new ArrayList<String>();
        for (String seg : p.split("/", -1)) {
            int sc = seg.indexOf(';');
            if (sc >= 0) seg = seg.substring(0, sc);
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) { if (!out.isEmpty()) out.remove(out.size() - 1); continue; }
            out.add(seg);
        }
        StringBuilder sb = new StringBuilder("/");
        for (int k = 0; k < out.size(); k++) { if (k > 0) sb.append('/'); sb.append(out.get(k)); }
        if (!out.isEmpty() && p.endsWith("/")) sb.append('/');
        return sb.append(q).toString();
    }

    private static String pctDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        try {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length() && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                    o.write(Character.digit(s.charAt(i + 1), 16) * 16 + Character.digit(s.charAt(i + 2), 16));
                    i += 2;
                } else o.write(String.valueOf(c).getBytes("UTF-8"));
            }
            return o.toString("UTF-8");
        } catch (java.io.IOException e) { return s; }
    }

    // ------------------------------------------------------------------ pieces

    /** Shell-like wildcards: * any run, ? one character. */
    static boolean glob(String p, String s) {
        int pi = 0, si = 0, star = -1, mark = 0;
        while (si < s.length()) {
            if (pi < p.length() && p.charAt(pi) == '*') { star = pi++; mark = si; }
            else if (pi < p.length() && (p.charAt(pi) == '?' || p.charAt(pi) == s.charAt(si))) { pi++; si++; }
            else if (star >= 0) { pi = star + 1; si = ++mark; }
            else return false;
        }
        while (pi < p.length() && p.charAt(pi) == '*') pi++;
        return pi == p.length();
    }

    /** A CharSequence that gives up (throws) when matching it takes longer than the budget. */
    private static final class Guard implements CharSequence {
        private final String s;
        private final long deadline;
        private int calls;

        Guard(String s, long budgetMs) { this.s = s; this.deadline = System.currentTimeMillis() + budgetMs; }

        public char charAt(int i) {
            if ((++calls & 0x3ff) == 0 && System.currentTimeMillis() > deadline) throw new IllegalStateException("regular expression took too long");
            return s.charAt(i);
        }
        public int length() { return s.length(); }
        public CharSequence subSequence(int a, int b) { return new Guard(s.substring(a, b), 0 < deadline ? Math.max(1, deadline - System.currentTimeMillis()) : 1); }
        @Override public String toString() { return s; }
    }
}
