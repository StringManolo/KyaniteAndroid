package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509KeyManager;

/**
 * A transparent intercepting proxy. Connections that the firewall redirects here are carried to where they were really going:
 * TLS is terminated with a certificate made by [CertAuthority] for the name the client asked for (programs must trust that CA),
 * and re-established to the real server with its real certificate checked as usual. HTTP/1.x is understood in both directions
 * and passed through [HttpHooks], which can read, change or block it; anything else is carried byte for byte.
 *
 * It does not know where a connection is going by itself: a [Resolver] says (the firewall gives every redirected destination
 * its own local address, so the address the client connected to identifies the destination).
 * Pure Java, no Android classes.
 */
public final class InterceptProxy {
    public static final class Target {
        public final String ip;
        public final int port;
        /** The name this address is known by (from the DNS), or "". */
        public final String name;
        public final ConnInfo info;
        public Target(String ip, int port, String name, ConnInfo info) { this.ip = ip; this.port = port; this.name = name == null ? "" : name; this.info = info; }
    }

    public interface Resolver { Target resolve(Socket client); }

    public static final class Options {
        /** How to open TLS to the real servers. null = the system's trusted certificates. */
        public SSLSocketFactory upstreamFactory;
        /** Bodies bigger than this are passed through without being held (nothing is changed in them). */
        public long maxBody = 8L << 20;
        /** When a body is wanted, ask the server for an encoding that can be undone, and show bodies undone. false = bodies are shown as they travel (compressed). */
        public boolean decompress = true;
        /** false = TLS is carried without being opened (nothing inside it is seen). */
        public boolean interceptTls = true;
        public int connectTimeoutMs = 10000;
        public int idleTimeoutMs = 120000;
    }

    private static final int DETECT_MS = 400;

    private final CertAuthority ca;
    private final Resolver resolver;
    private final HttpHooks hooks;
    private final Options opts;
    private final AtomicLong ids = new AtomicLong();
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;
    private final Map<String, SSLContext> contexts = new LinkedHashMap<String, SSLContext>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, SSLContext> e) { return size() > 128; }
    };

    public InterceptProxy(CertAuthority ca, Resolver resolver, HttpHooks hooks, Options opts) {
        this.ca = ca; this.resolver = resolver; this.hooks = hooks; this.opts = opts;
    }

    // ------------------------------------------------------------------ server

    /** Starts accepting on every local address (127.0.0.0/8 included) and returns the port. Only loopback peers are served. */
    public synchronized int start(int port) throws IOException {
        server = new ServerSocket(port, 256, InetAddress.getByName("0.0.0.0"));
        running = true;
        pool = Executors.newCachedThreadPool(new ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t = new Thread(r, "kyanite-mitm"); t.setDaemon(true); return t; }
        });
        pool.execute(new Runnable() { public void run() { acceptLoop(); } });
        return server.getLocalPort();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
        server = null; pool = null;
    }

    private void acceptLoop() {
        ServerSocket ss = server;
        while (running) {
            final Socket c;
            try { c = ss.accept(); } catch (IOException e) { return; }
            if (!c.getInetAddress().isLoopbackAddress()) { closeQuietly(c); continue; }    // the port is open on every interface
            try {
                pool.execute(new Runnable() { public void run() { handle(c); } });
            } catch (RuntimeException e) { closeQuietly(c); return; }
        }
    }

    // ------------------------------------------------------------------ one connection

    private void handle(Socket client) {
        Socket upstream = null;
        ConnInfo ci = new ConnInfo();
        try {
            Target t = resolver.resolve(client);
            if (t == null) return;
            if (t.info != null) ci = t.info;
            ci.ip = t.ip; ci.port = t.port;
            if (ci.host.isEmpty()) ci.host = t.name.isEmpty() ? t.ip : t.name;
            // Protocols where the server speaks first (SMTP, FTP, SSH...) leave the client silent: do not wait for it for long
            client.setSoTimeout(DETECT_MS);
            Wire cw = new Wire(client.getInputStream());
            int first = cw.peekOrTimeout();
            if (first == -1) return;
            client.setSoTimeout(opts.idleTimeoutMs);
            if (first == Wire.TIMEOUT) {
                upstream = openRaw(t);
                relay(cw, client.getOutputStream(), new Wire(upstream.getInputStream()), upstream.getOutputStream(), client, upstream, ci);
                return;
            }

            if (first == 0x16 && opts.interceptTls) {
                byte[] hdr = new byte[5];
                cw.readFully(hdr, 0, 5);
                int len = ((hdr[3] & 0xff) << 8) | (hdr[4] & 0xff);
                if (hdr[1] != 3 || len < 4 || len > 16384 + 2048) { cw.unread(hdr); upstream = openRaw(t); relay(cw, client.getOutputStream(), new Wire(upstream.getInputStream()), upstream.getOutputStream(), client, upstream, ci); return; }
                byte[] rec = new byte[5 + len];
                System.arraycopy(hdr, 0, rec, 0, 5);
                cw.readFully(rec, 5, len);
                TlsHello hello = TlsHello.parse(rec, rec.length);
                if (hello.status != TlsHello.OK) { cw.unread(rec); upstream = openRaw(t); relay(cw, client.getOutputStream(), new Wire(upstream.getInputStream()), upstream.getOutputStream(), client, upstream, ci); return; }

                String host = hello.serverName != null ? hello.serverName : (t.name.isEmpty() ? t.ip : t.name);
                ci.host = host;
                ci.tls = true;
                // the real server first: if its certificate is not good the client must not be told that all is well
                SSLSocket us;
                try {
                    us = openUpstreamTls(t, host);
                } catch (IOException e) {
                    hooks.onConnectionError(ci, "upstream TLS to " + host + " (" + t.ip + ":" + t.port + ") failed: " + e);
                    return;
                }
                upstream = us;
                // Wire may have read beyond the ClientHello. Replay the complete TLS
                // prefix first, then continue reading from the original client socket.
                byte[] rest = cw.buffered();
                InputStream replayInput = new SequenceInputStream(
                    new ByteArrayInputStream(rec),
                    new SequenceInputStream(
                        new ByteArrayInputStream(rest),
                        client.getInputStream()
                    )
                );
                Socket replaySocket = new ReplaySocket(client, replayInput);
                SSLSocket cs;
                try {
                    cs = (SSLSocket) serverContext(host).getSocketFactory().createSocket(
                        replaySocket,
                        client.getInetAddress().getHostAddress(),
                        client.getPort(),
                        true
                    );
                    cs.setUseClientMode(false);
                    cs.startHandshake();
                } catch (Exception e) {
                    hooks.onConnectionError(ci, "TLS with the program failed for " + host + " (does it trust the Kyanite CA?): " + e);
                    return;
                }
                cs.setSoTimeout(opts.idleTimeoutMs);
                serve(new Wire(cs.getInputStream()), cs.getOutputStream(), new Wire(us.getInputStream()), us.getOutputStream(), cs, us, ci);
                return;
            }

            upstream = openRaw(t);
            serve(cw, client.getOutputStream(), new Wire(upstream.getInputStream()), upstream.getOutputStream(), client, upstream, ci);
        } catch (IOException e) {
            if (running) hooks.onConnectionError(ci, e.toString());
        } catch (Exception e) {
            if (running) hooks.onConnectionError(ci, "internal error: " + e);
        } finally {
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private Socket openRaw(Target t) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(t.ip, t.port), opts.connectTimeoutMs);
        s.setSoTimeout(opts.idleTimeoutMs);
        return s;
    }

    private SSLSocket openUpstreamTls(Target t, String host) throws IOException {
        Socket raw = openRaw(t);
        try {
            SSLSocketFactory f = opts.upstreamFactory != null ? opts.upstreamFactory : (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) f.createSocket(raw, host, t.port, true);
            SSLParameters p = s.getSSLParameters();
            if (CertAuthority.ipBytes(host) == null) p.setServerNames(Collections.<javax.net.ssl.SNIServerName>singletonList(new SNIHostName(host)));
            p.setEndpointIdentificationAlgorithm("HTTPS");       // the certificate must be for this name
            s.setSSLParameters(p);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            closeQuietly(raw);
            throw e;
        }
    }

    private synchronized SSLContext serverContext(final String host) throws Exception {
        SSLContext sc = contexts.get(host);
        if (sc != null) return sc;
        final CertAuthority.Leaf leaf = ca.leafFor(host);
        X509KeyManager km = new X509KeyManager() {
            public String[] getClientAliases(String k, java.security.Principal[] i) { return null; }
            public String chooseClientAlias(String[] k, java.security.Principal[] i, Socket s) { return null; }
            public String[] getServerAliases(String k, java.security.Principal[] i) { return new String[]{"k"}; }
            public String chooseServerAlias(String k, java.security.Principal[] i, Socket s) { return "k"; }
            public X509Certificate[] getCertificateChain(String a) { return leaf.chain; }
            public PrivateKey getPrivateKey(String a) { return leaf.key; }
        };
        sc = SSLContext.getInstance("TLS");
        sc.init(new KeyManager[]{km}, null, null);
        contexts.put(host, sc);
        return sc;
    }

    // ------------------------------------------------------------------ protocol detection

    /** HTTP when the connection starts with a request line; otherwise it is carried as it comes. */
    private void serve(Wire cw, OutputStream co, Wire uw, OutputStream uo, Socket cs, Socket us, ConnInfo ci) throws IOException {
        cs.setSoTimeout(DETECT_MS);
        byte[] head = cw.peekBytes(16);
        cs.setSoTimeout(opts.idleTimeoutMs);
        if (looksLikeHttp(head)) httpLoop(cw, co, uw, uo, cs, us, ci);
        else relay(cw, co, uw, uo, cs, us, ci);
    }

    static boolean looksLikeHttp(byte[] b) {
        int i = 0;
        while (i < b.length && b[i] >= 'A' && b[i] <= 'Z') i++;
        return i >= 3 && i < b.length && b[i] == ' ';
    }

    /** Copies both directions until both are done, telling the hooks what went by. */
    private void relay(final Wire cw, final OutputStream co, final Wire uw, final OutputStream uo, final Socket cs, final Socket us, final ConnInfo ci) throws IOException {
        Thread t = new Thread(new Runnable() { public void run() { pipe(cw, uo, true, ci, us); } }, "kyanite-mitm-up");
        t.setDaemon(true);
        t.start();
        pipe(uw, co, false, ci, cs);
        try { t.join(5000); } catch (InterruptedException ignored) { }
    }

    private void pipe(Wire from, OutputStream to, boolean fromClient, ConnInfo ci, Socket peerToHalfClose) {
        byte[] b = new byte[16384];
        try {
            int n;
            while ((n = from.read(b, 0, b.length)) > 0) {
                to.write(b, 0, n);
                to.flush();
                hooks.onStream(ci, fromClient, b, n);
            }
        } catch (IOException ignored) {
        } finally {
            try { peerToHalfClose.shutdownOutput(); } catch (Throwable ignored) { closeQuietly(peerToHalfClose); }
        }
    }

    // ------------------------------------------------------------------ HTTP/1.x

    private enum Framing { NONE, LENGTH, CHUNKED, CLOSE }

    private static final class Head {
        String start;
        Headers headers = new Headers();
    }

    private static Head readHead(Wire w) throws IOException {
        byte[] l;
        do { l = w.readLine(); if (l == null) return null; } while (l.length == 0);       // tolerate blank lines between messages
        Head h = new Head();
        h.start = new String(l, "ISO-8859-1");
        int total = l.length;
        String[] last = null;
        while (true) {
            byte[] line = w.readLine();
            if (line == null) throw new IOException("the head ended before its blank line");
            if (line.length == 0) break;
            total += line.length;
            if (total > 65536) throw new IOException("headers too large");
            String s = new String(line, "ISO-8859-1");
            if ((s.charAt(0) == ' ' || s.charAt(0) == '\t') && h.headers.size() > 0) {      // an obsolete folded line: append it to the last one
                int i = h.headers.size() - 1;
                String name = h.headers.name(i), val = h.headers.value(i) + " " + s.trim();
                h.headers.set(name, val);
                continue;
            }
            int c = s.indexOf(':');
            if (c <= 0) throw new IOException("bad header line");
            h.headers.add(s.substring(0, c).trim(), s.substring(c + 1).trim());
        }
        return h;
    }

    private static long contentLength(Headers h) throws IOException {
        String v = h.get("Content-Length");
        if (v == null) return -1;
        try { long n = Long.parseLong(v.trim().split(",")[0].trim()); if (n < 0) throw new NumberFormatException(); return n; }
        catch (NumberFormatException e) { throw new IOException("bad Content-Length"); }
    }

    private static Framing requestFraming(Headers h) throws IOException {
        if (h.hasToken("Transfer-Encoding", "chunked")) return Framing.CHUNKED;
        long n = contentLength(h);
        return n > 0 ? Framing.LENGTH : Framing.NONE;
    }

    private static Framing responseFraming(String method, int status, Headers h) throws IOException {
        if (method.equals("HEAD") || (status >= 100 && status < 200) || status == 204 || status == 304) return Framing.NONE;
        if (h.hasToken("Transfer-Encoding", "chunked")) return Framing.CHUNKED;
        long n = contentLength(h);
        if (n >= 0) return n == 0 ? Framing.NONE : Framing.LENGTH;
        return Framing.CLOSE;
    }

    /** Where the rest of a body goes when it turned out too big to hold: first the head and the part already read. */
    private interface Spill { OutputStream start(byte[] prefix) throws IOException; }

    /**
     * Reads one body. Wire bytes are copied to [raw] if it is not null (the framing is kept, so the receiver parses it as it was
     * sent). The payload (framing removed) is collected into [capture] up to [limit]. With [spill] and no [raw], a payload that
     * would pass [limit] is handed on instead: [spill] writes what is needed and then the rest is copied raw. Returns true if
     * it went through [spill].
     */
    private static boolean pump(Wire in, Framing f, long length, OutputStream raw, ByteArrayOutputStream capture, long limit, Spill spill) throws IOException {
        OutputStream out = raw;
        byte[] buf = new byte[16384];
        switch (f) {
        case NONE:
            return false;
        case LENGTH:
        case CLOSE: {
            long left = f == Framing.LENGTH ? length : Long.MAX_VALUE;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) { if (f == Framing.CLOSE) break; throw new IOException("the body ended early"); }
                left -= n;
                if (out == null && capture != null && spill != null && capture.size() + n > limit) out = spill.start(capture.toByteArray());
                if (out != null) out.write(buf, 0, n);
                if (capture != null && out == raw) {                  // (after a spill nothing is collected any more)
                    int room = (int) Math.max(0, Math.min(n, limit - capture.size()));
                    if (room > 0) capture.write(buf, 0, room);
                }
            }
            return out != raw;
        }
        case CHUNKED: {
            while (true) {
                byte[] line = in.readLine();
                if (line == null) throw new IOException("the chunked body ended early");
                String sl = new String(line, "ISO-8859-1");
                int semi = sl.indexOf(';');
                long size;
                try { size = Long.parseLong((semi >= 0 ? sl.substring(0, semi) : sl).trim(), 16); }
                catch (NumberFormatException e) { throw new IOException("bad chunk size"); }
                if (size < 0) throw new IOException("bad chunk size");
                if (size > 0 && out == null && capture != null && spill != null && capture.size() + size > limit) out = spill.start(capture.toByteArray());
                if (out != null) { out.write(line); out.write('\r'); out.write('\n'); }
                if (size == 0) {
                    while (true) {                                   // trailers up to the empty line
                        byte[] tl = in.readLine();
                        if (tl == null) throw new IOException("the chunked body ended early");
                        if (out != null) { out.write(tl); out.write('\r'); out.write('\n'); }
                        if (tl.length == 0) break;
                    }
                    return out != raw;
                }
                long left = size;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new IOException("the chunk ended early");
                    left -= n;
                    if (out != null) out.write(buf, 0, n);
                    if (capture != null && out == raw) {
                        int room = (int) Math.max(0, Math.min(n, limit - capture.size()));
                        if (room > 0) capture.write(buf, 0, room);
                    }
                }
                byte[] crlf = in.readLine();                         // the CRLF after the chunk data
                if (crlf == null) throw new IOException("the chunked body ended early");
                if (out != null) { out.write('\r'); out.write('\n'); }
            }
        }
        default:
            return false;
        }
    }

    private static boolean isHttp10(String version) { return version.equals("HTTP/1.0"); }

    private static String keepAliveHeader(Headers h) { String c = h.get("Connection"); return c == null ? "" : c.toLowerCase(); }

    private void httpLoop(Wire cw, OutputStream co, Wire uw, OutputStream uo, Socket cs, Socket us, ConnInfo ci) throws IOException {
        while (true) {
            Head rq = readHead(cw);
            if (rq == null) return;
            HttpExchange x = new HttpExchange(ids.incrementAndGet(), ci);
            String[] p = rq.start.split(" ", 3);
            if (p.length < 3) throw new IOException("bad request line");
            x.method = p[0]; x.target = p[1]; x.version = p[2];
            x.reqHeaders = rq.headers;
            String error = null;
            boolean keep;
            try {
                keep = exchange(cw, co, uw, uo, cs, us, x, ci);
            } catch (IOException e) {
                error = e.toString();
                throw e;
            } finally {
                hooks.onDone(x, error);
            }
            if (!keep) return;
        }
    }

    private static void writeCanned(OutputStream co, int status, String reason, String body, boolean close) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        String head = "HTTP/1.1 " + status + " " + reason + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + b.length
            + "\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n";
        co.write(head.getBytes("ISO-8859-1"));
        co.write(b);
        co.flush();
    }

    private static String reasonFor(int s) { return s == 403 ? "Forbidden" : s == 502 ? "Bad Gateway" : s == 451 ? "Unavailable For Legal Reasons" : "Blocked"; }

    /** Serialises a head: the first line and the headers. */
    private static byte[] headBytes(String first, Headers h) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write((first + "\r\n").getBytes("ISO-8859-1"));
        h.write(o);
        o.write('\r'); o.write('\n');
        return o.toByteArray();
    }

    private void decodeForView(Headers h, byte[] payload, boolean request, HttpExchange x) {
        List<String> encs = h.tokens("Content-Encoding");
        byte[] view = payload;
        String undone = "";
        if (opts.decompress && !encs.isEmpty() && Codec.allSupported(encs)) {
            try {
                view = Codec.decode(payload, encs);
                StringBuilder sb = new StringBuilder();
                for (String e : encs) sb.append(sb.length() == 0 ? "" : ", ").append(e);
                undone = sb.toString();
            } catch (IOException e) {
                view = payload;                         // a body that does not decode is shown as it is
            }
        }
        if (request) { x.reqBody = view; x.reqEncoding = undone; } else { x.respBody = view; x.respEncoding = undone; }
    }

    /** Carries one request and its response. Returns true if the connection can carry another exchange. */
    private boolean exchange(Wire cw, OutputStream co, Wire uw, OutputStream uo, Socket cs, Socket us, HttpExchange x, ConnInfo ci) throws IOException {
        Headers rh = x.reqHeaders;
        boolean upgrade = rh.hasToken("Connection", "upgrade") && rh.has("Upgrade");
        if (upgrade && "websocket".equalsIgnoreCase(rh.get("Upgrade"))) rh.remove("Sec-WebSocket-Extensions");   // no per-message compression: frames stay readable
        if ("100-continue".equalsIgnoreCase(String.valueOf(rh.get("Expect")))) {
            // the body is read before it is sent on, so the client must be told to go ahead now
            co.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("ISO-8859-1"));
            co.flush();
            rh.remove("Expect");
        }
        boolean clientKeep = !keepAliveHeader(rh).contains("close") && (!isHttp10(x.version) || keepAliveHeader(rh).contains("keep-alive"));
        if (!upgrade && opts.decompress && hooks.wantReadableResponse(x)) rh.set("Accept-Encoding", Codec.acceptable());

        // ---------------------------------------------------------------- request
        Framing rf = requestFraming(rh);
        long rlen = contentLength(rh);
        int want = upgrade ? HttpHooks.BODY_NONE : hooks.wantRequestBody(x);
        if (want == HttpHooks.BODY_EDIT && rf == Framing.LENGTH && rlen > opts.maxBody) want = HttpHooks.BODY_NONE;   // too big to hold
        byte[] reqPayload = null;
        boolean reqSpilled = false;

        if (want == HttpHooks.BODY_EDIT) {
            ByteArrayOutputStream cap = new ByteArrayOutputStream();
            final HttpExchange fx = x;
            final OutputStream fuo = uo;
            final Framing ffr = rf;
            reqSpilled = pump(cw, rf, rlen, null, cap, opts.maxBody, new Spill() {
                public OutputStream start(byte[] prefix) throws IOException {
                    // too big to hold: the hooks see the start, the rest goes on untouched
                    fx.reqBody = prefix; fx.reqBodyPartial = true;
                    hooks.onRequest(fx);
                    if (fx.blocked) throw new IOException("a body that is too big to hold cannot be blocked after it started");
                    fuo.write(headBytes(fx.method + " " + fx.target + " " + fx.version, fx.reqHeaders));
                    if (ffr == Framing.CHUNKED) {
                        fuo.write((Integer.toHexString(prefix.length) + "\r\n").getBytes("ISO-8859-1"));
                        fuo.write(prefix);
                        fuo.write("\r\n".getBytes("ISO-8859-1"));
                    } else fuo.write(prefix);
                    return fuo;
                }
            });
            if (!reqSpilled) {
                reqPayload = cap.toByteArray();
                decodeForView(rh, reqPayload, true, x);
                hooks.onRequest(x);
            }
        } else {
            x.reqBodyPartial = rf != Framing.NONE;
            hooks.onRequest(x);                                  // a decision on the head alone
        }

        if (x.blocked) {
            writeCanned(co, x.blockStatus, reasonFor(x.blockStatus), x.blockBody, true);
            return false;
        }

        if (want == HttpHooks.BODY_EDIT) {
            if (!reqSpilled) {
                byte[] body = x.reqBodyChanged ? x.reqBody : reqPayload;
                if (x.reqBodyChanged) rh.remove("Content-Encoding");
                rh.remove("Transfer-Encoding");
                if (body.length > 0 || rf != Framing.NONE || x.reqBodyChanged) rh.set("Content-Length", String.valueOf(body.length));
                uo.write(headBytes(x.method + " " + x.target + " " + x.version, rh));
                uo.write(body);
                uo.flush();
            }
        } else {
            uo.write(headBytes(x.method + " " + x.target + " " + x.version, rh));
            if (want == HttpHooks.BODY_LOOK) {
                ByteArrayOutputStream cap = new ByteArrayOutputStream();
                pump(cw, rf, rlen, uo, cap, opts.maxBody, null);
                x.reqBodyPartial = cap.size() >= opts.maxBody && rf != Framing.NONE;
                decodeForView(rh, cap.toByteArray(), true, x);
            } else {
                pump(cw, rf, rlen, uo, null, 0, null);
            }
        }
        uo.flush();

        // ---------------------------------------------------------------- response
        Head rs;
        while (true) {
            rs = readHead(uw);
            if (rs == null) throw new IOException("the server closed the connection without answering");
            String[] sp = rs.start.split(" ", 3);
            if (sp.length < 2) throw new IOException("bad status line");
            int st;
            try { st = Integer.parseInt(sp[1].trim()); } catch (NumberFormatException e) { throw new IOException("bad status line"); }
            x.status = st; x.reason = sp.length > 2 ? sp[2] : ""; x.respHeaders = rs.headers;
            if (st >= 100 && st < 200 && st != 101) {            // 100 Continue, 103 Early Hints...: on to the client, then the real answer
                co.write(headBytes(rs.start, rs.headers));
                co.flush();
                continue;
            }
            break;
        }
        Headers ph = x.respHeaders;
        String statusLine = "HTTP/1.1 " + x.status + (x.reason.isEmpty() ? "" : " " + x.reason);
        String sp0 = rs.start.split(" ", 2)[0];
        if (sp0.startsWith("HTTP/")) statusLine = sp0 + " " + x.status + (x.reason.isEmpty() ? "" : " " + x.reason);

        if (x.status == 101) {                                   // an upgrade (WebSocket): from here it is a plain stream
            hooks.onResponse(x);
            if (x.blocked) { writeCanned(co, x.blockStatus, reasonFor(x.blockStatus), x.blockBody, true); return false; }
            co.write(headBytes(statusLine, ph));
            co.flush();
            relay(cw, co, uw, uo, cs, us, ci);
            return false;
        }

        Framing pf = responseFraming(x.method, x.status, ph);
        long plen = contentLength(ph);
        int pwant = hooks.wantResponseBody(x);
        if (pwant == HttpHooks.BODY_EDIT && pf == Framing.LENGTH && plen > opts.maxBody) pwant = HttpHooks.BODY_NONE;
        boolean serverKeep = pf != Framing.CLOSE && !keepAliveHeader(ph).contains("close");
        byte[] respPayload = null;
        boolean respSpilled = false;

        if (pwant == HttpHooks.BODY_EDIT) {
            ByteArrayOutputStream cap = new ByteArrayOutputStream();
            final HttpExchange fx = x;
            final OutputStream fco = co;
            final Framing ffr = pf;
            final String fstatus = statusLine;
            respSpilled = pump(uw, pf, plen, null, cap, opts.maxBody, new Spill() {
                public OutputStream start(byte[] prefix) throws IOException {
                    fx.respBody = prefix; fx.respBodyPartial = true;
                    hooks.onResponse(fx);
                    if (fx.blocked) throw new IOException("a body that is too big to hold cannot be blocked after it started");
                    fco.write(headBytes(fstatus, fx.respHeaders));
                    if (ffr == Framing.CHUNKED) {
                        fco.write((Integer.toHexString(prefix.length) + "\r\n").getBytes("ISO-8859-1"));
                        fco.write(prefix);
                        fco.write("\r\n".getBytes("ISO-8859-1"));
                    } else fco.write(prefix);
                    return fco;
                }
            });
            if (!respSpilled) {
                respPayload = cap.toByteArray();
                decodeForView(ph, respPayload, false, x);
                hooks.onResponse(x);
            }
        } else {
            x.respBodyPartial = pf != Framing.NONE;
            hooks.onResponse(x);
        }

        if (x.blocked) {
            writeCanned(co, x.blockStatus, reasonFor(x.blockStatus), x.blockBody, true);
            return false;                                         // what the server was still sending is dropped with the connection
        }

        if (pwant == HttpHooks.BODY_EDIT) {
            if (!respSpilled) {
                if (x.method.equals("HEAD") || pf == Framing.NONE && !x.respBodyChanged) {
                    co.write(headBytes(statusLine, ph));
                    co.flush();
                } else {
                    byte[] body = x.respBodyChanged ? x.respBody : respPayload;
                    if (x.respBodyChanged) ph.remove("Content-Encoding");
                    ph.remove("Transfer-Encoding");
                    ph.set("Content-Length", String.valueOf(body.length));
                    co.write(headBytes(statusLine, ph));
                    co.write(body);
                    co.flush();
                }
            }
        } else {
            co.write(headBytes(statusLine, ph));
            if (pwant == HttpHooks.BODY_LOOK) {
                ByteArrayOutputStream cap = new ByteArrayOutputStream();
                pump(uw, pf, plen, co, cap, opts.maxBody, null);
                x.respBodyPartial = cap.size() >= opts.maxBody && pf != Framing.NONE;
                decodeForView(ph, cap.toByteArray(), false, x);
            } else {
                pump(uw, pf, plen, co, null, 0, null);
            }
            co.flush();
        }
        return clientKeep && serverKeep;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Presents a socket whose input starts with bytes already consumed by Wire,
     * then continues with the original socket's input stream. All socket state
     * and output operations are delegated to the accepted client socket.
     */
    private static final class ReplaySocket extends Socket {
        private final Socket delegate;
        private final InputStream replayInput;

        ReplaySocket(Socket delegate, InputStream replayInput) {
            this.delegate = delegate;
            this.replayInput = replayInput;
        }

        @Override public InputStream getInputStream() {
            return replayInput;
        }

        @Override public OutputStream getOutputStream() throws IOException {
            return delegate.getOutputStream();
        }

        @Override public InetAddress getInetAddress() {
            return delegate.getInetAddress();
        }

        @Override public InetAddress getLocalAddress() {
            return delegate.getLocalAddress();
        }

        @Override public int getPort() {
            return delegate.getPort();
        }

        @Override public int getLocalPort() {
            return delegate.getLocalPort();
        }

        @Override public SocketAddress getRemoteSocketAddress() {
            return delegate.getRemoteSocketAddress();
        }

        @Override public SocketAddress getLocalSocketAddress() {
            return delegate.getLocalSocketAddress();
        }

        @Override public SocketChannel getChannel() {
            return delegate.getChannel();
        }

        @Override public boolean isConnected() {
            return delegate.isConnected();
        }

        @Override public boolean isBound() {
            return delegate.isBound();
        }

        @Override public boolean isClosed() {
            return delegate.isClosed();
        }

        @Override public boolean isInputShutdown() {
            return delegate.isInputShutdown();
        }

        @Override public boolean isOutputShutdown() {
            return delegate.isOutputShutdown();
        }

        @Override public void setSoTimeout(int timeout) throws SocketException {
            delegate.setSoTimeout(timeout);
        }

        @Override public int getSoTimeout() throws SocketException {
            return delegate.getSoTimeout();
        }

        @Override public void setTcpNoDelay(boolean on) throws SocketException {
            delegate.setTcpNoDelay(on);
        }

        @Override public boolean getTcpNoDelay() throws SocketException {
            return delegate.getTcpNoDelay();
        }

        @Override public void setKeepAlive(boolean on) throws SocketException {
            delegate.setKeepAlive(on);
        }

        @Override public boolean getKeepAlive() throws SocketException {
            return delegate.getKeepAlive();
        }

        @Override public void setReuseAddress(boolean on) throws SocketException {
            delegate.setReuseAddress(on);
        }

        @Override public boolean getReuseAddress() throws SocketException {
            return delegate.getReuseAddress();
        }

        @Override public void setSoLinger(boolean on, int linger) throws SocketException {
            delegate.setSoLinger(on, linger);
        }

        @Override public int getSoLinger() throws SocketException {
            return delegate.getSoLinger();
        }

        @Override public void setSendBufferSize(int size) throws SocketException {
            delegate.setSendBufferSize(size);
        }

        @Override public int getSendBufferSize() throws SocketException {
            return delegate.getSendBufferSize();
        }

        @Override public void setReceiveBufferSize(int size) throws SocketException {
            delegate.setReceiveBufferSize(size);
        }

        @Override public int getReceiveBufferSize() throws SocketException {
            return delegate.getReceiveBufferSize();
        }

        @Override public void setTrafficClass(int tc) throws SocketException {
            delegate.setTrafficClass(tc);
        }

        @Override public int getTrafficClass() throws SocketException {
            return delegate.getTrafficClass();
        }

        @Override public void setOOBInline(boolean on) throws SocketException {
            delegate.setOOBInline(on);
        }

        @Override public boolean getOOBInline() throws SocketException {
            return delegate.getOOBInline();
        }

        @Override public void sendUrgentData(int data) throws IOException {
            delegate.sendUrgentData(data);
        }

        @Override public void shutdownInput() throws IOException {
            delegate.shutdownInput();
        }

        @Override public void shutdownOutput() throws IOException {
            delegate.shutdownOutput();
        }

        @Override public void close() throws IOException {
            delegate.close();
        }

        @Override public String toString() {
            return delegate.toString();
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }
}
