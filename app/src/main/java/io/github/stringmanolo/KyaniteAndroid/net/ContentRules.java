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
    public static final int URL = 1, HEADERS = 2, BODY = 4;
    public static final int NOTE = 0, BLOCK = 1, REPLACE = 2;

    public static final class Rule {
        public String id = "", title = "";
        public boolean enabled = true;
        public boolean request = true, response = false;
        /** Bit mask of URL, HEADERS, BODY. */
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

        Pattern compiled;
        String compileError;

        /** Compiles the pattern; returns an error text or null. */
        public String compile() {
            try { compiled = Pattern.compile(pattern, ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0); compileError = null; }
            catch (PatternSyntaxException e) { compiled = null; compileError = e.getDescription(); }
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

    private static boolean applies(Rule r, HttpExchange x, boolean request) {
        if (!r.enabled || r.compiled == null) return false;
        if (request ? !r.request : !r.response) return false;
        if (!r.host.isEmpty() && !r.host.equals("*") && !glob(r.host.toLowerCase(), x.conn.host.toLowerCase())) return false;
        if (!r.exe.isEmpty() && !r.exe.equals("*")) {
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
                if ((r.target & URL) != 0 && request && x.method != null) {
                    if (hit(r, x, "url", x.url())) { if (r.action == REPLACE) x.target = replace(r, x.target); }
                    if (x.blocked) return;
                }
                if ((r.target & HEADERS) != 0) { applyHeaders(r, x, request); if (x.blocked) return; }
                if ((r.target & BODY) != 0) { applyBody(r, x, request); if (x.blocked) return; }
            } catch (RuntimeException e) {
                x.notes.add("rule \"" + label(r) + "\" skipped: " + e.getMessage());
            }
        }
    }

    private static String label(Rule r) { return r.title.isEmpty() ? r.id : r.title; }

    /** Looks for the pattern in [text]; handles NOTE and BLOCK. True if it matched (REPLACE is done by the caller). */
    private static boolean hit(Rule r, HttpExchange x, String where, String text) {
        if (!find(r, text)) return false;
        x.notes.add("rule \"" + label(r) + "\" matched in " + where);
        if (r.action == BLOCK) {
            x.blocked = true;
            x.blockReason = label(r);
            x.blockBody = "Blocked by the Kyanite firewall: rule \"" + label(r) + "\".\n";
        }
        return true;
    }

    private static boolean find(Rule r, String text) { return r.compiled.matcher(new Guard(text, BUDGET_MS)).find(); }

    private static String replace(Rule r, String text) {
        Matcher m = r.compiled.matcher(new Guard(text, BUDGET_MS));
        return m.replaceAll(r.replacement);
    }

    private static void applyHeaders(Rule r, HttpExchange x, boolean request) {
        Headers h = request ? x.reqHeaders : x.respHeaders;
        Headers out = new Headers();
        boolean changed = false;
        for (int i = 0; i < h.size(); i++) {
            String line = h.name(i) + ": " + h.value(i);
            if (hit(r, x, "header " + h.name(i), line) && r.action == REPLACE) {
                String nl = replace(r, line);
                int c = nl.indexOf(':');
                changed = true;
                if (c > 0) out.add(nl.substring(0, c).trim(), nl.substring(c + 1).trim());          // a replaced header; an empty result removes it
            } else out.add(h.name(i), h.value(i));
            if (x.blocked) return;
        }
        if (changed) { if (request) x.reqHeaders = out; else x.respHeaders = out; }
    }

    private static void applyBody(Rule r, HttpExchange x, boolean request) {
        Headers h = request ? x.reqHeaders : x.respHeaders;
        if (!r.anyType && !HttpExchange.textual(h)) return;
        byte[] body = request ? x.reqBody : x.respBody;
        if (body.length == 0) return;
        boolean partial = request ? x.reqBodyPartial : x.respBodyPartial;
        String cs = HttpExchange.charsetOf(h, "UTF-8");
        String text;
        try { text = new String(body, cs); } catch (UnsupportedEncodingException e) { text = new String(body); }
        if (!hit(r, x, "body", text) || r.action != REPLACE) return;
        if (partial) { x.notes.add("rule \"" + label(r) + "\" could not change the body: it was too big to hold"); return; }
        String nt = replace(r, text);
        if (nt.equals(text)) return;
        byte[] nb;
        try { nb = nt.getBytes(cs); } catch (UnsupportedEncodingException e) { nb = nt.getBytes(); }
        if (request) x.setReqBody(nb); else x.setRespBody(nb);
        x.notes.add("rule \"" + label(r) + "\" changed the body");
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
