import io.github.stringmanolo.KyaniteAndroid.net.*;

import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.net.ssl.*;

/** End-to-end checks of the intercepting proxy against hand-made servers (run by tests/net/run.sh). */
public class MitmCheck {
    static int failures = 0;
    static void check(String n, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + n); if (!ok) failures++; }

    // ------------------------------------------------------------------ small helpers
    static byte[] gzip(byte[] b) throws IOException { ByteArrayOutputStream o = new ByteArrayOutputStream(); GZIPOutputStream g = new GZIPOutputStream(o); g.write(b); g.close(); return o.toByteArray(); }
    static byte[] gunzip(byte[] b) throws IOException { GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(b)); ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] x = new byte[4096]; int n; while ((n = g.read(x)) > 0) o.write(x, 0, n); return o.toByteArray(); }
    static String line(InputStream in) throws IOException { StringBuilder sb = new StringBuilder(); int c; while ((c = in.read()) >= 0) { if (c == '\n') break; if (c != '\r') sb.append((char) c); } return c < 0 && sb.length() == 0 ? null : sb.toString(); }
    static KeyStore trust(X509Certificate... cas) throws Exception { KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType()); ks.load(null); int i = 0; for (X509Certificate c : cas) ks.setCertificateEntry("ca" + i++, c); return ks; }
    static SSLContext ctxTrusting(X509Certificate ca) throws Exception { TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tmf.init(trust(ca)); SSLContext c = SSLContext.getInstance("TLS"); c.init(null, tmf.getTrustManagers(), null); return c; }
    static SSLContext serverCtx(final CertAuthority.Leaf leaf) throws Exception {
        X509KeyManager km = new X509KeyManager() {
            public String[] getClientAliases(String k, Principal[] i) { return null; } public String chooseClientAlias(String[] k, Principal[] i, Socket s) { return null; }
            public String[] getServerAliases(String k, Principal[] i) { return new String[]{"k"}; } public String chooseServerAlias(String k, Principal[] i, Socket s) { return "k"; }
            public X509Certificate[] getCertificateChain(String a) { return leaf.chain; } public PrivateKey getPrivateKey(String a) { return leaf.key; } };
        SSLContext c = SSLContext.getInstance("TLS"); c.init(new KeyManager[]{km}, null, null); return c;
    }

    // ------------------------------------------------------------------ the "real" servers
    static final Map<String, AtomicInteger> hits = new ConcurrentHashMap<String, AtomicInteger>();
    static volatile String lastAcceptEncoding = "", lastReqHeaders = "", lastReqBody = "", wsHeaders = "";
    static void hit(String p) { AtomicInteger a = hits.get(p); if (a == null) { hits.putIfAbsent(p, new AtomicInteger()); a = hits.get(p); } a.incrementAndGet(); }
    static int hits(String p) { AtomicInteger a = hits.get(p); return a == null ? 0 : a.get(); }

    static void chunk(OutputStream o, byte[] b) throws IOException { o.write((Integer.toHexString(b.length) + "\r\n").getBytes()); o.write(b); o.write("\r\n".getBytes()); }

    static void serveHttp(Socket s, InputStream in, OutputStream out) throws IOException {
        while (true) {
            String rl = line(in); if (rl == null) return;
            lastAcceptEncoding = "";
            String[] p = rl.split(" ");
            StringBuilder hs = new StringBuilder(); int cl = 0; String l; boolean upgrade = false;
            while ((l = line(in)) != null && !l.isEmpty()) { hs.append(l).append('\n'); String lo = l.toLowerCase(); if (lo.startsWith("content-length:")) cl = Integer.parseInt(l.substring(15).trim()); if (lo.startsWith("accept-encoding:")) lastAcceptEncoding = l.substring(16).trim(); if (lo.startsWith("upgrade:")) upgrade = true; }
            byte[] body = new byte[cl]; int got = 0; while (got < cl) { int n = in.read(body, got, cl - got); if (n < 0) return; got += n; }
            lastReqHeaders = hs.toString(); lastReqBody = new String(body, "ISO-8859-1");
            String path = p[1]; hit(path);
            if (path.equals("/gzip")) { byte[] g = gzip("hello SECRET world\n".getBytes()); out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\nContent-Length: " + g.length + "\r\n\r\n").getBytes()); out.write(g); }
            else if (path.equals("/chunked")) { out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes()); chunk(out, "Hello ".getBytes()); chunk(out, "chunked ".getBytes()); chunk(out, "SECRET world".getBytes()); out.write("0\r\n\r\n".getBytes()); }
            else if (path.equals("/big")) { out.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes()); byte[] c = new byte[1024]; for (int i = 0; i < 3072; i++) { Arrays.fill(c, (byte) ('a' + i % 26)); chunk(out, c); } out.write("0\r\n\r\n".getBytes()); }
            else if (path.equals("/head")) { out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\n" + (p[0].equals("HEAD") ? "" : "hello")).getBytes()); }
            else if (path.equals("/echo")) { out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes()); out.write(body); }
            else if (path.equals("/close")) { out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\nSECRET body until close".getBytes()); out.flush(); return; }
            else if (path.equals("/br")) { byte[] junk = new byte[50]; new Random(1).nextBytes(junk); out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: br\r\nContent-Length: 50\r\n\r\n").getBytes()); out.write(junk); }
            else if (path.equals("/ws") && upgrade) { wsHeaders = hs.toString(); out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".getBytes()); out.flush(); int c; byte[] b = new byte[4096]; while ((c = in.read(b)) > 0) { out.write(b, 0, c); out.flush(); } return; }
            else out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes());
            out.flush();
        }
    }

    interface ConnHandler { void run(Socket s, InputStream in, OutputStream out) throws Exception; }
    static int serve(final ServerSocket ss, final ConnHandler h) {
        Thread t = new Thread(new Runnable() { public void run() { while (true) try { final Socket s = ss.accept(); new Thread(new Runnable() { public void run() { try { h.run(s, s.getInputStream(), s.getOutputStream()); } catch (Exception e) { } finally { try { s.close(); } catch (IOException x) { } } } }).start(); } catch (IOException e) { return; } } });
        t.setDaemon(true); t.start(); return ss.getLocalPort();
    }
    static ServerSocket tlsServer(SSLContext c) throws Exception { SSLServerSocket s = (SSLServerSocket) c.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")); return s; }
    static ServerSocket plainServer() throws Exception { return new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")); }

    // ------------------------------------------------------------------ hooks used by the checks
    static class Hooks implements HttpHooks {
        volatile int reqMode = BODY_NONE, respMode = BODY_NONE; volatile boolean readable = false;
        volatile String blockIfReqContains = null; volatile String reqFrom = null, reqTo = null; volatile String respFrom = null, respTo = null;
        final List<HttpExchange> done = new CopyOnWriteArrayList<HttpExchange>(); final List<String> errors = new CopyOnWriteArrayList<String>();
        final AtomicLong up = new AtomicLong(), down = new AtomicLong(); final StringBuffer streamText = new StringBuffer();
        public boolean wantReadableResponse(HttpExchange x) { return readable; }
        public int wantRequestBody(HttpExchange x) { return reqMode; }
        public int wantResponseBody(HttpExchange x) { return respMode; }
        public void onRequest(HttpExchange x) { String t = new String(x.reqBody); if (blockIfReqContains != null && t.contains(blockIfReqContains)) { x.blocked = true; x.blockReason = "test"; }
            if (reqFrom != null && !x.reqBodyPartial && reqMode == BODY_EDIT) x.setReqBody(t.replace(reqFrom, reqTo).getBytes()); }
        public void onResponse(HttpExchange x) { if (respFrom != null && !x.respBodyPartial && respMode == BODY_EDIT) x.setRespBody(new String(x.respBody).replace(respFrom, respTo).getBytes()); }
        public void onDone(HttpExchange x, String err) { done.add(x); if (err != null) errors.add(err); }
        public void onStream(ConnInfo c, boolean fromClient, byte[] d, int n) { (fromClient ? up : down).addAndGet(n); streamText.append(new String(d, 0, n)); }
        public void onConnectionError(ConnInfo c, String e) { errors.add(e); }
        HttpExchange last() throws InterruptedException { long end = System.currentTimeMillis() + 2000; while (done.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20); Thread.sleep(50); return done.get(done.size() - 1); }   // onDone runs just after the answer is written
        /** The newest exchange for [target]; waits for it, because onDone runs just after the answer is written (and for an upgrade only when the connection ends). */
        HttpExchange find(String target) throws InterruptedException {
            long end = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < end) {
                for (int i = done.size() - 1; i >= 0; i--) if (done.get(i).target.equals(target)) { Thread.sleep(30); return done.get(i); }
                Thread.sleep(20);
            }
            return null;
        }
        void reset() { reqMode = respMode = BODY_NONE; readable = false; blockIfReqContains = null; reqFrom = respFrom = null; done.clear(); errors.clear(); }
    }

    // ------------------------------------------------------------------ a tiny HTTP client
    static class Resp { int status; Map<String, String> h = new LinkedHashMap<String, String>(); byte[] body = new byte[0]; boolean chunked; }
    static Resp read(InputStream in, boolean head) throws IOException {
        Resp r = new Resp(); String sl = line(in); if (sl == null) throw new EOFException("closed before the response");
        while (sl.startsWith("HTTP/1.1 100")) { while (!line(in).isEmpty()) { } sl = line(in); }
        r.status = Integer.parseInt(sl.split(" ")[1]); String l; while ((l = line(in)) != null && !l.isEmpty()) { int c = l.indexOf(':'); r.h.put(l.substring(0, c).trim().toLowerCase(), l.substring(c + 1).trim()); }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (head || r.status == 204 || r.status == 304) return r;
        if ("chunked".equalsIgnoreCase(r.h.get("transfer-encoding"))) { r.chunked = true; while (true) { int n = Integer.parseInt(line(in).trim(), 16); if (n == 0) { line(in); break; } byte[] c = new byte[n]; int g = 0; while (g < n) g += in.read(c, g, n - g); b.write(c); line(in); } }
        else if (r.h.containsKey("content-length")) { int n = Integer.parseInt(r.h.get("content-length")); byte[] c = new byte[n]; int g = 0; while (g < n) { int k = in.read(c, g, n - g); if (k < 0) throw new EOFException("short body"); g += k; } b.write(c); }
        else { byte[] c = new byte[4096]; int k; while ((k = in.read(c)) > 0) b.write(c, 0, k); }
        r.body = b.toByteArray(); return r;
    }
    static SSLSocket tls(SSLContext ctx, String alias, int port, String sni, boolean verify) throws Exception {
        Socket raw = new Socket(); raw.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); raw.connect(new InetSocketAddress(alias, port), 5000); raw.setSoTimeout(15000);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, sni == null ? alias : sni, port, true);
        SSLParameters p = s.getSSLParameters(); if (verify) p.setEndpointIdentificationAlgorithm("HTTPS");
        if (sni != null) p.setServerNames(Arrays.<SNIServerName>asList(new SNIHostName(sni))); else p.setServerNames(Collections.<SNIServerName>emptyList());
        s.setSSLParameters(p); s.startHandshake(); return s;
    }
    static void send(OutputStream o, String s) throws IOException { o.write(s.getBytes("ISO-8859-1")); o.flush(); }

    public static void main(String[] args) throws Exception {
        final CertAuthority proxyCa = CertAuthority.generate("Kyanite test proxy CA");
        CertAuthority upCa = CertAuthority.generate("Real world CA");
        CertAuthority rogue = CertAuthority.generate("Untrusted CA");

        int tlsHttp = serve(tlsServer(serverCtx(upCa.leafFor("test.local"))), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { serveHttp(s, i, o); } });
        int plainHttp = serve(plainServer(), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { serveHttp(s, i, o); } });
        int tlsRaw = serve(tlsServer(serverCtx(upCa.leafFor("test.local"))), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { String l; while ((l = line(i)) != null) { o.write((l.equals("PING") ? "PONG\n" : "?\n").getBytes()); o.flush(); } } });
        int serverFirst = serve(plainServer(), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { o.write("220 hello\r\n".getBytes()); o.flush(); String l; while ((l = line(i)) != null) { o.write(("250 " + l + "\r\n").getBytes()); o.flush(); } } });
        int rogueTls = serve(tlsServer(serverCtx(rogue.leafFor("test.local"))), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { serveHttp(s, i, o); } });
        int wrongName = serve(tlsServer(serverCtx(upCa.leafFor("other.test"))), new ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { serveHttp(s, i, o); } });

        final Map<String, Integer> ports = new HashMap<String, Integer>();
        ports.put("127.0.0.2", tlsHttp); ports.put("127.0.0.3", plainHttp); ports.put("127.0.0.4", tlsRaw); ports.put("127.0.0.5", serverFirst); ports.put("127.0.0.10", plainHttp); ports.put("127.0.0.11", tlsHttp); ports.put("127.0.0.6", rogueTls); ports.put("127.0.0.7", wrongName);
        final Hooks hooks = new Hooks();
        InterceptProxy.Options opts = new InterceptProxy.Options();
        opts.upstreamFactory = ctxTrusting(upCa.caCertificate()).getSocketFactory();
        opts.maxBody = 64 * 1024;
        InterceptProxy proxy = new InterceptProxy(proxyCa, new InterceptProxy.Resolver() { public InterceptProxy.Target resolve(Socket c) {
            String a = c.getLocalAddress().getHostAddress(); Integer p = ports.get(a); if (p == null) return null;
            // 127.0.0.10 / .11: the program was going to an IPv6 address that nothing answers on (a network without IPv6)
            if (a.equals("127.0.0.10")) return new InterceptProxy.Target("::1", p, "localhost", new ConnInfo());
            if (a.equals("127.0.0.11")) return new InterceptProxy.Target("::1", p, "localhost", new ConnInfo());
            return new InterceptProxy.Target("127.0.0.1", p, "test.local", new ConnInfo()); } }, hooks, opts);
        int pp = proxy.start(0);
        SSLContext client = ctxTrusting(proxyCa.caCertificate());

        // 1: TLS terminated with a certificate for the asked name; the program trusts only the proxy's CA
        SSLSocket s = tls(client, "127.0.0.2", pp, "test.local", true);
        X509Certificate shown = (X509Certificate) s.getSession().getPeerCertificates()[0];
        check("TLS: the program verifies the made-up certificate for test.local (hostname + chain)", shown.getIssuerX500Principal().getName().contains("Kyanite test proxy CA"));
        check("TLS: ALPN was not negotiated, so no HTTP/2 can start", s.getApplicationProtocol() == null || s.getApplicationProtocol().isEmpty());

        // 2: gzip response, looked at: the program gets the bytes untouched, the hook gets the text
        hooks.reset(); hooks.respMode = HttpHooks.BODY_LOOK;
        send(s.getOutputStream(), "GET /gzip HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: gzip\r\n\r\n");
        Resp r = read(s.getInputStream(), false);
        Thread.sleep(100);
        check("LOOK + gzip: the program still gets the compressed body", "gzip".equals(r.h.get("content-encoding")) && new String(gunzip(r.body)).equals("hello SECRET world\n"));
        check("LOOK + gzip: the hook sees the decompressed text and what was undone", new String(hooks.last().respBody).equals("hello SECRET world\n") && hooks.last().respEncoding.equals("gzip"));

        // 3: edit it: the replacement is sent plain with a right Content-Length
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT; hooks.respFrom = "SECRET"; hooks.respTo = "REDACTED";
        send(s.getOutputStream(), "GET /gzip HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("EDIT + gzip: body edited, sent as identity", new String(r.body).equals("hello REDACTED world\n") && !r.h.containsKey("content-encoding") && r.h.get("content-length").equals(String.valueOf(r.body.length)));

        // 4: nothing is changed when no rule applies, even in EDIT mode: the original (compressed) bytes go out again
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT;
        send(s.getOutputStream(), "GET /gzip HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("EDIT with no change: the body is forwarded as the server sent it", "gzip".equals(r.h.get("content-encoding")) && new String(gunzip(r.body)).equals("hello SECRET world\n"));

        // 5: chunked, looked at and edited
        hooks.reset(); hooks.respMode = HttpHooks.BODY_LOOK;
        send(s.getOutputStream(), "GET /chunked HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false); Thread.sleep(100);
        check("LOOK + chunked: framing kept for the program, payload captured for the hook", r.chunked && new String(r.body).equals("Hello chunked SECRET world") && new String(hooks.last().respBody).equals("Hello chunked SECRET world"));
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT; hooks.respFrom = "SECRET"; hooks.respTo = "X";
        send(s.getOutputStream(), "GET /chunked HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("EDIT + chunked: edited and re-framed with a Content-Length", new String(r.body).equals("Hello chunked X world") && !r.chunked && r.h.containsKey("content-length"));

        // 6: keep-alive across all of the above worked on ONE connection; HEAD keeps it usable
        send(s.getOutputStream(), "HEAD /head HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), true);
        check("HEAD: Content-Length is passed but no body is read", r.status == 200 && "5".equals(r.h.get("content-length")));
        hooks.reset();
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("the connection is still in sync after HEAD", new String(r.body).equals("hello"));
        s.close();

        // 7: request body: edit, block, and Expect: 100-continue
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.reqMode = HttpHooks.BODY_EDIT; hooks.reqFrom = "password=hunter2"; hooks.reqTo = "password=***";
        String body = "user=bob&password=hunter2";
        send(s.getOutputStream(), "POST /echo HTTP/1.1\r\nHost: test.local\r\nExpect: 100-continue\r\nContent-Length: " + body.length() + "\r\n\r\n");
        String cont = line(s.getInputStream()); line(s.getInputStream());
        check("Expect: 100-continue is answered by the proxy at once", cont != null && cont.startsWith("HTTP/1.1 100"));
        send(s.getOutputStream(), body);
        r = read(s.getInputStream(), false);
        check("request edit: the server received (and echoed) the edited body, with a fixed Content-Length", new String(r.body).equals("user=bob&password=***") && lastReqBody.equals("user=bob&password=***") && !lastReqHeaders.toLowerCase().contains("expect"));
        hooks.reset(); hooks.reqMode = HttpHooks.BODY_EDIT; hooks.blockIfReqContains = "BLOCKME";
        int before = hits("/echo");
        send(s.getOutputStream(), "POST /echo HTTP/1.1\r\nHost: test.local\r\nContent-Length: 7\r\n\r\nBLOCKME");
        r = read(s.getInputStream(), false);
        check("a blocked request gets 403 and never reaches the server", r.status == 403 && hits("/echo") == before && new String(r.body).contains("Blocked"));
        s.close();

        // 8: big chunked body in EDIT mode with a small limit: passed through intact, not edited
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT; hooks.respFrom = "a"; hooks.respTo = "ZZZ";
        send(s.getOutputStream(), "GET /big HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false); Thread.sleep(100);
        boolean intact = r.body.length == 3072 * 1024; for (int i = 0; intact && i < r.body.length; i += 997) if (r.body[i] != (byte) ('a' + (i / 1024) % 26)) intact = false;
        check("3 MB chunked in EDIT mode over the limit: delivered complete and unmodified (3145728 bytes)", intact && r.chunked);
        check("...and the hook was told it only saw the start", hooks.last().respBodyPartial && hooks.last().respBody.length <= 64 * 1024);
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\n\r\n");
        check("...and the connection is still in sync afterwards", new String(read(s.getInputStream(), false).body).equals("hello"));
        s.close();

        // 9: Connection: close (no length) in EDIT mode; an encoding we cannot undo; Accept-Encoding limited
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT; hooks.respFrom = "SECRET"; hooks.respTo = "ok";
        send(s.getOutputStream(), "GET /close HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("a body delimited by the close is edited and sent with a Content-Length", new String(r.body).equals("ok body until close") && r.h.containsKey("content-length"));
        s.close();
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.respMode = HttpHooks.BODY_LOOK;
        send(s.getOutputStream(), "GET /br HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false); Thread.sleep(100);
        check("an encoding without a decoder (br here): forwarded intact, shown as received", r.body.length == 50 && "br".equals(r.h.get("content-encoding")) && hooks.last().respEncoding.isEmpty() && hooks.last().respBody.length == 50);
        hooks.reset(); hooks.readable = true; hooks.respMode = HttpHooks.BODY_LOOK;
        send(s.getOutputStream(), "GET /gzip HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: gzip, br, zstd, deflate\r\n\r\n");
        read(s.getInputStream(), false);
        check("when the answer must be readable, Accept-Encoding is limited to what can be decoded", lastAcceptEncoding.equals(Codec.acceptable()) && !lastAcceptEncoding.contains("zstd") == !Codec.supported("zstd"));
        s.close();

        // 10: WebSocket upgrade: no compression extension, then a plain stream that the hook sees
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.up.set(0); hooks.down.set(0); hooks.streamText.setLength(0);
        send(s.getOutputStream(), "GET /ws HTTP/1.1\r\nHost: test.local\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: abc\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n");
        String st = line(s.getInputStream()); while (!line(s.getInputStream()).isEmpty()) { }
        send(s.getOutputStream(), "hello-ws\n");
        String echoed = line(s.getInputStream());
        for (int w = 0; w < 100 && !hooks.streamText.toString().contains("hello-ws"); w++) Thread.sleep(20);   // onStream runs just after the bytes are forwarded
        check("WebSocket: 101 passed on, permessage-deflate removed from the request, stream relayed both ways", st.contains("101") && !wsHeaders.toLowerCase().contains("permessage-deflate") && "hello-ws".equals(echoed) && hooks.streamText.toString().contains("hello-ws"));
        s.close();

        // 11: plain HTTP, and protocols that are not HTTP
        Socket plain = new Socket(); plain.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); plain.connect(new InetSocketAddress("127.0.0.3", pp)); plain.setSoTimeout(10000);
        hooks.reset(); hooks.respMode = HttpHooks.BODY_EDIT; hooks.respFrom = "SECRET"; hooks.respTo = "plain-ok";
        send(plain.getOutputStream(), "GET /chunked HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(plain.getInputStream(), false);
        HttpExchange plainX = hooks.find("/chunked");
        check("plain HTTP (no TLS) is intercepted and edited too", new String(r.body).equals("Hello chunked plain-ok world") && plainX != null && !plainX.conn.tls);
        plain.close();
        s = tls(client, "127.0.0.4", pp, "test.local", true);
        send(s.getOutputStream(), "PING\n");
        check("a non-HTTP protocol inside TLS is carried as it is", "PONG".equals(line(s.getInputStream())));
        s.close();
        Socket sf = new Socket(); sf.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); sf.connect(new InetSocketAddress("127.0.0.5", pp)); sf.setSoTimeout(5000);
        long t0 = System.currentTimeMillis(); String banner = line(sf.getInputStream());
        check("a server-first protocol (the client says nothing) gets its banner promptly", "220 hello".equals(banner) && System.currentTimeMillis() - t0 < 3000);
        send(sf.getOutputStream(), "EHLO x\r\n");
        check("...and keeps working both ways", "250 EHLO x".equals(line(sf.getInputStream())));
        sf.close();

        // 12: bad upstream certificates are not hidden from the program
        for (String alias : new String[]{"127.0.0.6", "127.0.0.7"}) {
            hooks.reset();
            boolean failed = false;
            try { SSLSocket bad = tls(client, alias, pp, "test.local", true); send(bad.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\n\r\n"); read(bad.getInputStream(), false); bad.close(); }
            catch (IOException e) { failed = true; }
            Thread.sleep(200);
            check((alias.equals("127.0.0.6") ? "an untrusted server certificate" : "a certificate for another name") + ": the program's connection fails and the hooks hear why", failed && !hooks.errors.isEmpty() && hooks.errors.get(0).contains("upstream TLS"));
        }

        // 13: no SNI: the name comes from the resolver
        hooks.reset();
        SSLSocket nosni = tls(client, "127.0.0.2", pp, null, false);
        String cn = ((X509Certificate) nosni.getSession().getPeerCertificates()[0]).getSubjectX500Principal().getName();
        check("without SNI the certificate is made for the name the resolver gave", cn.contains("test.local"));
        nosni.close();

        // 14: unknown destinations are dropped
        Socket none = new Socket(); none.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); none.connect(new InetSocketAddress("127.0.0.9", pp)); none.setSoTimeout(3000);
        int rd = none.getInputStream().read();
        check("a connection the resolver does not know is closed", rd == -1);
        none.close();

        // 14: the program picked an IPv6 address this network cannot reach: the proxy goes on over IPv4 for it
        hooks.reset();
        Socket v6 = new Socket(); v6.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); v6.connect(new InetSocketAddress("127.0.0.10", pp)); v6.setSoTimeout(10000);
        send(v6.getOutputStream(), "GET /head HTTP/1.1\r\nHost: localhost\r\n\r\n");
        r = read(v6.getInputStream(), false);
        check("plain HTTP to an unreachable IPv6 address falls back to IPv4", new String(r.body).equals("hello"));
        v6.close();
        hooks.reset();
        s = tls(client, "127.0.0.11", pp, "test.local", true);
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\n\r\n");
        r = read(s.getInputStream(), false);
        check("TLS to an unreachable IPv6 address falls back to IPv4 (the name comes from the target)", new String(r.body).equals("hello"));
        s.close();

        // 15: Accept-Encoding is only ever narrowed: the program must not get an encoding it did not ask for
        s = tls(client, "127.0.0.2", pp, "test.local", true);
        hooks.reset(); hooks.readable = true; hooks.respMode = HttpHooks.BODY_LOOK;
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\n\r\n");
        read(s.getInputStream(), false);
        check("readable answer, program sent no Accept-Encoding: none is added", lastAcceptEncoding.isEmpty());
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: identity\r\n\r\n");
        read(s.getInputStream(), false);
        check("readable answer, program asked for identity: it stays identity", lastAcceptEncoding.equals("identity"));
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: deflate\r\n\r\n");
        read(s.getInputStream(), false);
        check("readable answer, program accepts only deflate: gzip is not asked for", lastAcceptEncoding.equals("deflate"));
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: br\r\n\r\n");
        read(s.getInputStream(), false);
        check("readable answer, program accepts only what we cannot decode: header untouched", lastAcceptEncoding.equals("br") || Codec.supported("br"));
        send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: test.local\r\nAccept-Encoding: gzip;q=0, *\r\n\r\n");
        read(s.getInputStream(), false);
        check("readable answer, gzip refused with q=0 and * accepted: gzip is left out", !lastAcceptEncoding.contains("gzip") && lastAcceptEncoding.contains("deflate"));
        s.close();

        proxy.stop();
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
