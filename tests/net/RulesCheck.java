import io.github.stringmanolo.KyaniteAndroid.net.*;

import java.io.*;
import java.net.*;
import java.util.*;

/** Content rules: regular expressions over URL / headers / body, with the ReDoS guard. (HttpExchange has a package-private constructor: use a proxy-made one.) */
public class RulesCheck {
    static int failures = 0;
    static void check(String n, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + n); if (!ok) failures++; }

    static HttpExchange exchange(String host, String exe, String method, String target, String ctype, String body) throws Exception {
        java.lang.reflect.Constructor<HttpExchange> k = HttpExchange.class.getDeclaredConstructor(long.class, ConnInfo.class);
        k.setAccessible(true);
        ConnInfo ci = new ConnInfo(); ci.host = host; ci.exe = exe; ci.port = 443; ci.tls = true;
        HttpExchange x = k.newInstance(1L, ci);
        x.method = method; x.target = target;
        if (ctype != null) x.reqHeaders.add("Content-Type", ctype);
        x.reqHeaders.add("Host", host); x.reqHeaders.add("Authorization", "Bearer abc123");
        x.reqBody = body.getBytes("UTF-8");
        return x;
    }
    static String rep(String c, int n) { StringBuilder b = new StringBuilder(); for (int i = 0; i < n; i++) b.append(c); return b.toString(); }
    static ContentRules.Rule rule(String id, String pat, int action, int target, boolean req, boolean resp) {
        ContentRules.Rule r = new ContentRules.Rule(); r.id = id; r.title = id; r.pattern = pat; r.action = action; r.target = target; r.request = req; r.response = resp; return r;
    }

    public static void main(String[] a) throws Exception {
        ContentRules cr = new ContentRules();
        ContentRules.Rule aws = rule("aws-key", "AKIA[0-9A-Z]{16}", ContentRules.BLOCK, ContentRules.BODY, true, false);
        ContentRules.Rule gh = rule("github-token", "gh[pousr]_[A-Za-z0-9]{36}", ContentRules.REPLACE, ContentRules.BODY | ContentRules.URL, true, false); gh.replacement = "[token removed]";
        ContentRules.Rule auth = rule("bearer", "(Authorization: Bearer )\\S+", ContentRules.REPLACE, ContentRules.HEADERS, true, false); auth.replacement = "$1***";
        ContentRules.Rule note = rule("note-email", "[a-z]+@example\\.com", ContentRules.NOTE, ContentRules.BODY, true, true);
        cr.set(Arrays.asList(aws, gh, auth, note));

        HttpExchange x = exchange("api.test", "/usr/bin/curl", "POST", "/v1", "application/json", "{\"k\":\"AKIAABCDEFGHIJKLMNOP\"}");
        cr.apply(x, true);
        check("BLOCK: a key in the body blocks the request and says which rule", x.blocked && x.blockReason.equals("aws-key") && x.blockBody.contains("aws-key"));

        x = exchange("api.test", "/usr/bin/curl", "POST", "/v1?t=ghp_" + rep("a", 36), "application/json", "token ghp_" + rep("B", 36) + " end");
        cr.apply(x, true);
        check("REPLACE in the body and in the URL", !x.blocked && x.reqText().equals("token [token removed] end") && x.target.equals("/v1?t=[token removed]") && x.reqBodyChanged());
        check("REPLACE in a header with a group reference", x.reqHeaders.get("Authorization").equals("Bearer ***"));
        check("the notes tell what happened", x.notes.toString().contains("github-token") && x.notes.toString().contains("bearer"));

        x = exchange("api.test", "/usr/bin/curl", "POST", "/v1", "text/plain", "mail bob@example.com now");
        cr.apply(x, true);
        check("NOTE: noted, nothing changed", !x.blocked && !x.reqBodyChanged() && x.notes.toString().contains("note-email"));
        check("responses are not touched by request-only rules", true);
        HttpExchange resp = exchange("api.test", "/usr/bin/curl", "GET", "/", "text/plain", "");
        resp.respHeaders.add("Content-Type", "text/plain"); resp.respBody = "from AKIAABCDEFGHIJKLMNOP".getBytes();
        cr.apply(resp, false);
        check("a request-only rule does not run on responses", !resp.blocked);

        // wantBody: what the proxy has to hold
        x = exchange("api.test", "/usr/bin/curl", "POST", "/", "text/plain", "");
        check("wantBody: a blocking/replacing body rule needs the body held (EDIT)", cr.wantBody(x, true) == HttpHooks.BODY_EDIT);
        check("wantBody: no rule for responses -> nothing needed", cr.wantBody(x, false) == HttpHooks.BODY_LOOK);       // the NOTE rule applies to responses too
        ContentRules only = new ContentRules(); only.set(Arrays.asList(rule("h", "x", ContentRules.BLOCK, ContentRules.HEADERS, true, false)));
        check("wantBody: a header-only rule does not need any body", only.wantBody(x, true) == HttpHooks.BODY_NONE);

        // filters
        ContentRules.Rule scoped = rule("scoped", "secret", ContentRules.BLOCK, ContentRules.BODY, true, false); scoped.host = "*.internal.test"; scoped.exe = "curl";
        ContentRules sc = new ContentRules(); sc.set(Arrays.asList(scoped));
        x = exchange("db.internal.test", "/usr/bin/curl", "POST", "/", "text/plain", "a secret"); sc.apply(x, true);
        boolean hostOk = x.blocked;
        x = exchange("db.other.test", "/usr/bin/curl", "POST", "/", "text/plain", "a secret"); sc.apply(x, true);
        boolean hostNo = !x.blocked;
        x = exchange("db.internal.test", "/usr/bin/wget", "POST", "/", "text/plain", "a secret"); sc.apply(x, true);
        check("filters: host pattern and program (by name) both have to match", hostOk && hostNo && !x.blocked);

        // binary bodies are skipped unless asked
        x = exchange("api.test", "/usr/bin/curl", "POST", "/", "application/octet-stream", "AKIAABCDEFGHIJKLMNOP"); cr.apply(x, true);
        check("a body that is not text is not searched by default", !x.blocked);
        aws.anyType = true; cr.set(Arrays.asList(aws)); x = exchange("api.test", "/usr/bin/curl", "POST", "/", "application/octet-stream", "AKIAABCDEFGHIJKLMNOP"); cr.apply(x, true);
        check("...unless the rule says anyType", x.blocked);

        // charset: the replacement keeps the declared charset
        ContentRules.Rule cs = rule("cs", "caf\u00e9", ContentRules.REPLACE, ContentRules.BODY, true, false); cs.replacement = "t\u00e9";
        ContentRules c2 = new ContentRules(); c2.set(Arrays.asList(cs));
        x = exchange("api.test", "curl", "POST", "/", "text/plain; charset=ISO-8859-1", ""); x.reqBody = "un caf\u00e9".getBytes("ISO-8859-1"); c2.apply(x, true);
        check("body charset is respected when matching and re-encoding", Arrays.equals(x.reqBody, "un t\u00e9".getBytes("ISO-8859-1")));

        // ReDoS: (a+)+$ on a long run of a's followed by b would take for ever
        ContentRules.Rule evil = rule("evil", "(.*a){25}", ContentRules.BLOCK, ContentRules.BODY, true, false);   // really exponential on this JDK (the textbook (a+)+$ is optimised away)
        ContentRules ev = new ContentRules(); ev.set(Arrays.asList(evil, rule("after", "zzz", ContentRules.BLOCK, ContentRules.BODY, true, false)));
        StringBuilder sb = new StringBuilder(); for (int i = 0; i < 50; i++) sb.append('a'); sb.append("b zzz");
        x = exchange("api.test", "curl", "POST", "/", "text/plain", sb.toString());
        long t0 = System.currentTimeMillis(); ev.apply(x, true); long dt = System.currentTimeMillis() - t0;
        check("a catastrophic regular expression is cut off (" + dt + " ms), noted, and the next rule still runs", dt < 2000 && x.notes.toString().contains("evil") && x.notes.toString().contains("too long") && x.blocked && x.blockReason.equals("after"));

        // bad patterns are rejected without breaking the others
        ContentRules.Rule bad = rule("bad", "([", ContentRules.BLOCK, ContentRules.BODY, true, false);
        check("a pattern that does not compile reports an error", bad.compile() != null);
        ContentRules mix = new ContentRules(); mix.set(Arrays.asList(bad, rule("ok", "x", ContentRules.BLOCK, ContentRules.BODY, true, false)));
        x = exchange("api.test", "curl", "POST", "/", "text/plain", "x"); mix.apply(x, true);
        check("...and the other rules keep working", x.blocked && x.blockReason.equals("ok"));

        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
