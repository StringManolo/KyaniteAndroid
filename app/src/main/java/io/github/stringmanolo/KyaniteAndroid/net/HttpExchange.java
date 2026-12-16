package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.List;

/**
 * One request and its response, as handed to the [HttpHooks]. Bodies are shown decoded (de-chunked and decompressed) when
 * that was possible. A hook can change the headers and the bodies, or block the exchange. Changing a body sends it plain
 * (no Content-Encoding) with a fresh Content-Length.
 */
public final class HttpExchange {
    public final long id;
    public final ConnInfo conn;

    public String method = "", target = "", version = "HTTP/1.1";
    public Headers reqHeaders = new Headers();
    /** The request body as text bytes: decoded if it had a Content-Encoding we understand; empty if there was none or it was not read. */
    public byte[] reqBody = new byte[0];
    /** The request body was not (completely) read, so [reqBody] is only the start of it or empty. */
    public boolean reqBodyPartial;
    /** The Content-Encoding that was undone to make [reqBody], or "". */
    public String reqEncoding = "";

    public int status;
    public String reason = "";
    public Headers respHeaders = new Headers();
    public byte[] respBody = new byte[0];
    public boolean respBodyPartial;
    public String respEncoding = "";

    /** Set by a hook to refuse the exchange: the client gets [blockStatus] and [blockBody], the server gets nothing. */
    public boolean blocked;
    public int blockStatus = 403;
    public String blockBody = "Blocked by the Kyanite firewall.\n";
    public String blockReason = "";
    /** Content-Type of the answer given for a blocked exchange; "" = text/plain. */
    public String blockContentType = "";

    /** Free text from the hooks about what they did with this exchange (rules that matched, what was changed). */
    public final List<String> notes = new ArrayList<String>();

    boolean reqBodyChanged, respBodyChanged;
    public long startedAt = System.currentTimeMillis();

    HttpExchange(long id, ConnInfo conn) { this.id = id; this.conn = conn; }

    public void setReqBody(byte[] b) { reqBody = b; reqBodyChanged = true; }
    public void setRespBody(byte[] b) { respBody = b; respBodyChanged = true; }
    public boolean reqBodyChanged() { return reqBodyChanged; }
    public boolean respBodyChanged() { return respBodyChanged; }

    public String url() {
        String h = reqHeaders.get("Host");
        if (h == null || h.isEmpty()) h = conn.host + (conn.port == (conn.tls ? 443 : 80) ? "" : ":" + conn.port);
        return (conn.tls ? "https://" : "http://") + h + target;
    }

    /** The charset a Content-Type header names, or [def]. */
    static String charsetOf(Headers h, String def) {
        String ct = h.get("Content-Type");
        if (ct == null) return def;
        for (String part : ct.split(";")) {
            String p = part.trim();
            if (p.toLowerCase().startsWith("charset=")) {
                String cs = p.substring(8).trim().replace("\"", "");
                try { new String(new byte[0], cs); return cs; } catch (UnsupportedEncodingException e) { return def; }
            }
        }
        return def;
    }

    /** True for bodies that are text (so a regular expression over them makes sense). */
    static boolean textual(Headers h) {
        String ct = h.get("Content-Type");
        if (ct == null) return true;     // unknown: try, the match is byte-wise anyway
        ct = ct.toLowerCase();
        return ct.startsWith("text/") || ct.contains("json") || ct.contains("xml") || ct.contains("javascript")
            || ct.contains("x-www-form-urlencoded") || ct.contains("yaml") || ct.contains("html") || ct.contains("graphql");
    }

    public String reqText() { return text(reqBody, reqHeaders); }
    public String respText() { return text(respBody, respHeaders); }

    private static String text(byte[] b, Headers h) {
        try { return new String(b, charsetOf(h, "UTF-8")); } catch (UnsupportedEncodingException e) { return new String(b); }
    }

    /** Every header of both sides as text, for a rule that looks at "headers". */
    public List<String> headerLines(boolean request) {
        Headers h = request ? reqHeaders : respHeaders;
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < h.size(); i++) out.add(h.name(i) + ": " + h.value(i));
        return out;
    }
}
