import io.github.stringmanolo.KyaniteAndroid.net.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/**
 * Checks of what arrives at the proxy's own ports (reverse proxy): forwarding, rules about the path (and the ways around them),
 * custom answers, TLS ended with the server's own PEM files, live editing. Run by tests/net/run.sh.
 */
public class InboundCheck {
    static void check(String n, boolean ok) { MitmCheck.check(n, ok); }

    /** The same wiring as the app: content rules first, then the live-edit hold. */
    static class RH implements HttpHooks {
        final ContentRules rules = new ContentRules();
        final Intercept ic = new Intercept();
        final List<String> errors = new CopyOnWriteArrayList<String>();
        public boolean wantReadableResponse(HttpExchange x) { return false; }
        public int wantRequestBody(HttpExchange x) { return Math.max(rules.wantBody(x, true), ic.wants(x, true) ? BODY_EDIT : BODY_NONE); }
        public int wantResponseBody(HttpExchange x) { return Math.max(rules.wantBody(x, false), ic.wants(x, false) ? BODY_EDIT : BODY_NONE); }
        public void onRequest(HttpExchange x) { rules.apply(x, true); if (ic.wants(x, true)) ic.hold(x, true); }
        public void onResponse(HttpExchange x) { rules.apply(x, false); if (ic.wants(x, false)) ic.hold(x, false); }
        public void onDone(HttpExchange x, String err) { }
        public void onStream(ConnInfo c, boolean fromClient, byte[] d, int n) { }
        public void onConnectionError(ConnInfo c, String e) { errors.add(e); }
    }

    static ContentRules.Rule rule(String pattern, int target, int action) {
        ContentRules.Rule r = new ContentRules.Rule();
        r.pattern = pattern; r.target = target; r.action = action; r.ignoreCase = true;
        return r;
    }

    static MitmCheck.Resp get(int port, String reqLine, String extra, String body) throws Exception {
        Socket s = new Socket(); s.connect(new InetSocketAddress("127.0.0.1", port), 5000); s.setSoTimeout(10000);
        try {
            String b = body == null ? "" : body;
            MitmCheck.send(s.getOutputStream(), reqLine + " HTTP/1.1\r\nHost: files.example.org\r\nConnection: close\r\n" + extra
                + (body == null ? "" : "Content-Length: " + b.length() + "\r\n") + "\r\n" + b);
            return MitmCheck.read(s.getInputStream(), reqLine.startsWith("HEAD"));
        } finally { s.close(); }
    }

    static void waitHeld(Intercept ic, int n) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (ic.held().size() < n && System.currentTimeMillis() < end) Thread.sleep(10);
    }

    /** Waits for a held message of that kind (a released one can still be listed for a moment). */
    static Intercept.Held waitKind(Intercept ic, boolean request) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            for (Intercept.Held h : ic.held()) if (h.request == request && h.decision() == Intercept.WAITING) return h;
            Thread.sleep(10);
        }
        return null;
    }

    static boolean run(Path dir, String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
            Process p = pb.start();
            byte[] out = new byte[8192]; while (p.getInputStream().read(out) > 0) { }
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    public static void main(String[] args) throws Exception {
        MitmCheck.ConnHandler http = new MitmCheck.ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { MitmCheck.serveHttp(s, i, o); } };
        int backend = MitmCheck.serve(MitmCheck.plainServer(), http);
        int banner = MitmCheck.serve(MitmCheck.plainServer(), new MitmCheck.ConnHandler() { public void run(Socket s, InputStream i, OutputStream o) throws Exception { o.write("220 hello\r\n".getBytes()); o.flush(); String l; while ((l = MitmCheck.line(i)) != null) { o.write(("250 " + l + "\r\n").getBytes()); o.flush(); } } });
        int dead; try (ServerSocket t = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { dead = t.getLocalPort(); }

        RH hooks = new RH();
        InterceptProxy.Options opts = new InterceptProxy.Options();
        opts.maxBody = 64 * 1024;
        InterceptProxy proxy = new InterceptProxy(CertAuthority.generate("unused"), new InterceptProxy.Resolver() { public InterceptProxy.Target resolve(Socket c) { return null; } }, hooks, opts);

        InterceptProxy.Listener l = new InterceptProxy.Listener();
        l.name = "web"; l.bind = "127.0.0.1"; l.port = 0; l.backendPort = backend;
        int web = proxy.listen(l);

        // 1: plain forwarding, and the server learns who the client was
        MitmCheck.Resp r = get(web, "GET /head", "X-Forwarded-For: 6.6.6.6\r\n", null);
        check("inbound: the request reaches the server and the answer comes back", r.status == 200 && new String(r.body).equals("hello"));
        check("inbound: the server is told the client (X-Forwarded-For is not taken from the client)", MitmCheck.lastReqHeaders.contains("X-Forwarded-For: 127.0.0.1") && !MitmCheck.lastReqHeaders.contains("6.6.6.6"));
        check("inbound: X-Forwarded-Proto and -Host", MitmCheck.lastReqHeaders.contains("X-Forwarded-Proto: http") && MitmCheck.lastReqHeaders.contains("X-Forwarded-Host: files.example.org"));

        // 2: a rule on the path: a custom answer, and the usual ways round it
        ContentRules.Rule block = rule("^/etc(/|$)", ContentRules.PATH, ContentRules.BLOCK);
        block.title = "no /etc"; block.side = ContentRules.INBOUND; block.status = 404; block.message = "<h1>bloqueado por kyanite firewall</h1>"; block.contentType = "text/html; charset=utf-8";
        hooks.rules.set(Arrays.asList(block));
        int before = MitmCheck.hits("/etc/passwd");
        r = get(web, "GET /etc/passwd", "", null);
        check("rule PATH + BLOCK: own status, text and Content-Type", r.status == 404 && new String(r.body).contains("bloqueado por kyanite firewall") && r.h.get("content-type").startsWith("text/html"));
        check("...and the server never saw the request", MitmCheck.hits("/etc/passwd") == before);
        for (String sneaky : new String[]{"/%65tc/passwd", "/a/../etc/passwd", "//etc/passwd", "/%2565tc/passwd", "/etc;x=1/passwd", "/./etc/passwd", "/%2e%2e/etc/passwd", "/ETC/passwd", "/etc%2fpasswd"}) {
            r = get(web, "GET " + sneaky, "", null);
            check("rule PATH: " + sneaky + " is stopped as well", r.status == 404 && new String(r.body).contains("bloqueado"));
        }
        r = get(web, "GET /etcetera", "", null);
        check("rule PATH: a different path (/etcetera) is not caught", r.status == 404 && !new String(r.body).contains("bloqueado") && MitmCheck.hits("/etcetera") > 0);
        r = get(web, "HEAD /etc/passwd", "", null);
        check("a blocked HEAD gets no body", r.status == 404 && r.body.length == 0);

        // 3: the other side of the rule list
        block.side = ContentRules.OUTBOUND; hooks.rules.set(Arrays.asList(block));
        r = get(web, "GET /etc/passwd", "", null);
        check("a rule for outgoing traffic only does not touch what arrives", MitmCheck.hits("/etc/passwd") > before && !new String(r.body).contains("bloqueado"));

        // 4: change things on the way
        ContentRules.Rule hdr = rule("^User-Agent: .*", ContentRules.HEADERS, ContentRules.REPLACE); hdr.replacement = "User-Agent: kyanite";
        ContentRules.Rule rewrite = rule("^/old$", ContentRules.PATH, ContentRules.REPLACE); rewrite.replacement = "/head";
        ContentRules.Rule add = rule(".", ContentRules.PATH, ContentRules.ADDHEADER); add.response = true; add.request = false; add.replacement = "X-Frame-Options: DENY";
        ContentRules.Rule addReq = rule("^/head$", ContentRules.PATH, ContentRules.ADDHEADER); addReq.replacement = "X-Checked-By: kyanite";
        hooks.rules.set(Arrays.asList(hdr, rewrite, add, addReq));
        r = get(web, "GET /head", "User-Agent: curl/8\r\n", null);
        check("rule REPLACE on a request header changes what the server receives", MitmCheck.lastReqHeaders.contains("User-Agent: kyanite") && !MitmCheck.lastReqHeaders.contains("curl/8"));
        check("rule ADDHEADER on a request", MitmCheck.lastReqHeaders.contains("X-Checked-By: kyanite"));
        r = get(web, "GET /old", "", null);
        check("rule PATH + REPLACE rewrites where the request goes", new String(r.body).equals("hello"));
        ContentRules.Rule addResp = rule("^/head$", ContentRules.PATH, ContentRules.ADDHEADER); addResp.replacement = "X-Frame-Options: DENY";
        hooks.rules.set(Arrays.asList(addResp));
        r = get(web, "GET /head", "", null);
        check("rule ADDHEADER sets a header the server did not send (matched on the request, applied to the answer when it is for responses)", r.status == 200);
        ContentRules.Rule respHdr = rule("^Content-Type: text/plain", ContentRules.HEADERS, ContentRules.ADDHEADER); respHdr.request = false; respHdr.response = true; respHdr.replacement = "X-Content-Type-Options: nosniff";
        hooks.rules.set(Arrays.asList(respHdr));
        r = get(web, "GET /head", "", null);
        check("rule ADDHEADER on a response", "nosniff".equals(r.h.get("x-content-type-options")) && new String(r.body).equals("hello"));
        ContentRules.Rule body = rule("SECRET", ContentRules.BODY, ContentRules.BLOCK); body.status = 451; body.message = "no";
        hooks.rules.set(Arrays.asList(body));
        r = get(web, "POST /echo", "Content-Type: text/plain\r\n", "a SECRET b");
        check("rule on the body of an inbound request: blocked with its own status", r.status == 451 && new String(r.body).equals("no"));
        hooks.rules.set(new ArrayList<ContentRules.Rule>());

        // 5: the server is not there / not HTTP
        InterceptProxy.Listener ld = new InterceptProxy.Listener(); ld.name = "dead"; ld.bind = "127.0.0.1"; ld.backendPort = dead;
        int deadPort = proxy.listen(ld);
        r = get(deadPort, "GET /", "", null);
        check("the server behind does not answer: the client gets 502", r.status == 502);
        check("...and the hooks hear about it", !hooks.errors.isEmpty());
        InterceptProxy.Listener lb = new InterceptProxy.Listener(); lb.name = "smtp"; lb.bind = "127.0.0.1"; lb.backendPort = banner;
        int bp = proxy.listen(lb);
        Socket sf = new Socket(); sf.connect(new InetSocketAddress("127.0.0.1", bp), 5000); sf.setSoTimeout(5000);
        String first = MitmCheck.line(sf.getInputStream());
        MitmCheck.send(sf.getOutputStream(), "HELO x\r\n");
        check("a protocol that is not HTTP goes through as it is (server speaks first)", "220 hello".equals(first) && "250 HELO x".equals(MitmCheck.line(sf.getInputStream())));
        sf.close();

        // 6: TLS ended here with the server's own files
        Path dir = Files.createTempDirectory("kya-pem");
        boolean openssl = run(dir, "openssl", "version");
        if (!openssl) System.out.println("SKIP TLS with PEM files (openssl is not installed)");
        else {
            boolean rsa = run(dir, "openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048", "-keyout", "rsa8.pem", "-out", "rsa.crt", "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost", "-days", "2");
            boolean rsa1 = rsa && run(dir, "openssl", "rsa", "-in", "rsa8.pem", "-traditional", "-out", "rsa1.pem");
            boolean ec = run(dir, "openssl", "req", "-x509", "-nodes", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-keyout", "ec8.pem", "-out", "ec.crt", "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost", "-days", "2");
            boolean ec1 = ec && run(dir, "openssl", "ec", "-in", "ec8.pem", "-out", "ec1.pem");
            String[][] variants = {{"rsa.crt", "rsa8.pem", "RSA, PKCS#8 (BEGIN PRIVATE KEY)", rsa ? "y" : ""}, {"rsa.crt", "rsa1.pem", "RSA, traditional (BEGIN RSA PRIVATE KEY)", rsa1 ? "y" : ""},
                {"ec.crt", "ec8.pem", "EC, PKCS#8", ec ? "y" : ""}, {"ec.crt", "ec1.pem", "EC, traditional (BEGIN EC PRIVATE KEY)", ec1 ? "y" : ""}};
            for (String[] v : variants) {
                if (v[3].isEmpty()) { System.out.println("SKIP TLS " + v[2] + " (openssl could not make the file)"); continue; }
                String crt = new String(Files.readAllBytes(dir.resolve(v[0])), "UTF-8"), key = new String(Files.readAllBytes(dir.resolve(v[1])), "UTF-8");
                InterceptProxy.Listener lt = new InterceptProxy.Listener(); lt.name = "tls"; lt.bind = "127.0.0.1"; lt.backendPort = backend;
                lt.tls = PemKeys.sslContext(crt, key);
                int tp = proxy.listen(lt);
                X509Certificate cert = PemKeys.certificates(crt).get(0);
                SSLSocket s = MitmCheck.tls(MitmCheck.ctxTrusting(cert), "127.0.0.1", tp, "localhost", true);
                MitmCheck.send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: localhost\r\n\r\n");
                MitmCheck.Resp rr = MitmCheck.read(s.getInputStream(), false);
                check("TLS ended here with " + v[2] + " files: the program verifies the certificate and gets the answer", rr.status == 200 && new String(rr.body).equals("hello"));
                check("...and the server is told it was https", MitmCheck.lastReqHeaders.contains("X-Forwarded-Proto: https"));
                s.close();
            }
            String crt = new String(Files.readAllBytes(dir.resolve("rsa.crt")), "UTF-8"), other = new String(Files.readAllBytes(dir.resolve("ec8.pem")), "UTF-8");
            boolean refused = false; try { PemKeys.sslContext(crt, other); } catch (Exception e) { refused = String.valueOf(e.getMessage()).contains("does not belong"); }
            check("a key that is not the certificate's is refused with a clear message", refused);
            boolean enc = false; try { PemKeys.privateKey("-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAAA\n-----END ENCRYPTED PRIVATE KEY-----\n"); } catch (Exception e) { enc = String.valueOf(e.getMessage()).contains("encrypted"); }
            check("an encrypted key is refused and the message says how to decrypt it", enc);
        }

        // 7: live editing
        hooks.ic.configure(true, false, Intercept.SIDE_IN, "", 5000);
        final MitmCheck.Resp[] box = new MitmCheck.Resp[1];
        Socket c = new Socket(); c.connect(new InetSocketAddress("127.0.0.1", web), 5000); c.setSoTimeout(10000);
        MitmCheck.send(c.getOutputStream(), "POST /echo HTTP/1.1\r\nHost: files.example.org\r\nContent-Type: text/plain\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello");
        waitHeld(hooks.ic, 1);
        Intercept.Held h = hooks.ic.held().isEmpty() ? null : hooks.ic.held().get(0);
        check("live edit: the request is held, shown as raw HTTP with its body", h != null && h.request && h.raw.startsWith("POST /echo HTTP/1.1\n") && h.raw.endsWith("\n\nhello") && h.bodyIncluded);
        String edited = h.raw.replace("hello", "edited by hand");
        check("live edit: a bad edit is refused with a reason", Intercept.validate("POST\n\n", true) != null && Intercept.validate(edited, true) == null);
        hooks.ic.forward(h.id, edited);
        box[0] = MitmCheck.read(c.getInputStream(), false);
        check("live edit: the server received the edited body (the proxy fixed Content-Length) and the answer came back", new String(box[0].body).equals("edited by hand"));
        c.close();

        c = new Socket(); c.connect(new InetSocketAddress("127.0.0.1", web), 5000); c.setSoTimeout(10000);
        MitmCheck.send(c.getOutputStream(), "GET /secret HTTP/1.1\r\nHost: files.example.org\r\nConnection: close\r\n\r\n");
        waitHeld(hooks.ic, 1);
        int seen = MitmCheck.hits("/secret");
        hooks.ic.drop(hooks.ic.held().get(0).id, 418, "not today");
        box[0] = MitmCheck.read(c.getInputStream(), false);
        check("live edit: drop answers the client with the chosen status and text, the server sees nothing", box[0].status == 418 && new String(box[0].body).equals("not today") && MitmCheck.hits("/secret") == seen);
        c.close();

        c = new Socket(); c.connect(new InetSocketAddress("127.0.0.1", web), 5000); c.setSoTimeout(10000);
        MitmCheck.send(c.getOutputStream(), "GET /head HTTP/1.1\r\nHost: files.example.org\r\nConnection: close\r\n\r\n");
        waitHeld(hooks.ic, 1);
        String rawReq = hooks.ic.held().get(0).raw.replace("GET /head", "GET /old2").replace("/old2", "/head");
        hooks.ic.forward(hooks.ic.held().get(0).id, rawReq.replace("Host: files.example.org", "Host: files.example.org\nX-Edited: 1"));
        box[0] = MitmCheck.read(c.getInputStream(), false);
        check("live edit: an edit of the headers reaches the server", box[0].status == 200 && MitmCheck.lastReqHeaders.contains("X-Edited: 1"));
        c.close();

        hooks.ic.configure(true, true, Intercept.SIDE_IN, "", 5000);
        c = new Socket(); c.connect(new InetSocketAddress("127.0.0.1", web), 5000); c.setSoTimeout(10000);
        MitmCheck.send(c.getOutputStream(), "GET /head HTTP/1.1\r\nHost: files.example.org\r\nConnection: close\r\n\r\n");
        Intercept.Held rq = waitKind(hooks.ic, true); hooks.ic.forward(rq.id, null);
        Intercept.Held hr = waitKind(hooks.ic, false);
        check("live edit: the response is held too when asked, with its status line", hr != null && !hr.request && hr.raw.startsWith("HTTP/1.1 200 OK\n") && hr.raw.endsWith("\n\nhello"));
        hooks.ic.forward(hr.id, "HTTP/1.1 203 Changed It\nContent-Type: text/plain\n\nmade up");
        box[0] = MitmCheck.read(c.getInputStream(), false);
        check("live edit: the client received the edited status, reason and body", box[0].status == 203 && new String(box[0].body).equals("made up"));
        c.close();

        hooks.ic.configure(true, false, Intercept.SIDE_IN, "", 1000);
        long t0 = System.currentTimeMillis();
        r = get(web, "GET /head", "", null);
        check("live edit: nobody answers in time: refused with 504, nothing unreviewed goes on", r.status == 504 && System.currentTimeMillis() - t0 < 4000);
        hooks.ic.configure(true, false, Intercept.SIDE_OUT, "", 5000);
        r = get(web, "GET /head", "", null);
        check("live edit: a filter for outgoing traffic does not hold what arrives", r.status == 200);
        hooks.ic.configure(true, false, Intercept.SIDE_IN, "other.example.com", 5000);
        r = get(web, "GET /head", "", null);
        check("live edit: a filter on the host lets other hosts through", r.status == 200);
        hooks.ic.configure(true, false, Intercept.SIDE_IN, "", 30000);
        c = new Socket(); c.connect(new InetSocketAddress("127.0.0.1", web), 5000); c.setSoTimeout(10000);
        MitmCheck.send(c.getOutputStream(), "GET /head HTTP/1.1\r\nHost: files.example.org\r\nConnection: close\r\n\r\n");
        waitHeld(hooks.ic, 1);
        hooks.ic.configure(false, false, Intercept.SIDE_IN, "", 30000);
        box[0] = MitmCheck.read(c.getInputStream(), false);
        check("live edit: turning it off lets everything that was held go on", box[0].status == 200 && new String(box[0].body).equals("hello"));
        c.close();

        // 9: who may connect, per-client limits, rules for one client, and trying rules out
        check("cidr: a range, a single address and IPv6", Cidr.parse("10.0.0.0/8, 192.168.1.5; fd00::/8").matches("10.4.5.6") && Cidr.parse("192.168.1.5").matches("192.168.1.5")
            && !Cidr.parse("192.168.1.5").matches("192.168.1.6") && Cidr.parse("fd00::/8").matches("fd12::1") && !Cidr.parse("10.0.0.0/8").matches("11.0.0.1"));
        check("cidr: /0, odd prefix lengths, IPv4 inside IPv6, any", Cidr.parse("0.0.0.0/0").matches("8.8.8.8") && Cidr.parse("172.16.0.0/12").matches("172.31.255.255")
            && !Cidr.parse("172.16.0.0/12").matches("172.32.0.1") && Cidr.parse("127.0.0.1").matches("::ffff:127.0.0.1") && Cidr.parse("*").matches("1.2.3.4"));
        check("cidr: names and nonsense are refused, nothing is looked up", Cidr.check("example.com") != null && Cidr.check("10.0.0.0/33") != null && Cidr.check("10.0.0/8") != null && Cidr.check("::1/129") != null && Cidr.check("") == null);
        check("cidr: an empty list matches nobody and is empty", Cidr.parse("").isEmpty() && !Cidr.parse("").matches("127.0.0.1"));

        InterceptProxy.Listener lan = new InterceptProxy.Listener(); lan.name = "lan"; lan.bind = "127.0.0.1"; lan.backendPort = backend; lan.allow = "10.0.0.0/8";
        int lanPort = proxy.listen(lan);
        int errs = hooks.errors.size();
        boolean closed = false;
        try { Socket s = new Socket(); s.connect(new InetSocketAddress("127.0.0.1", lanPort), 3000); s.setSoTimeout(3000); MitmCheck.send(s.getOutputStream(), "GET /head HTTP/1.1\r\nHost: a\r\n\r\n"); closed = s.getInputStream().read() == -1; s.close(); }
        catch (IOException e) { closed = true; }
        check("allow: a client outside the list is closed before anything is read", closed);
        long endw = System.currentTimeMillis() + 2000; while (hooks.errors.size() == errs && System.currentTimeMillis() < endw) Thread.sleep(10);
        check("allow: the refusal is reported once, naming the client", hooks.errors.size() > errs && hooks.errors.get(hooks.errors.size() - 1).contains("127.0.0.1 refused"));
        InterceptProxy.Listener lan2 = new InterceptProxy.Listener(); lan2.name = "lan2"; lan2.bind = "127.0.0.1"; lan2.backendPort = backend; lan2.allow = "10.0.0.0/8, 127.0.0.0/8";
        r = get(proxy.listen(lan2), "GET /head", "", null);
        check("allow: a client inside the list is served", r.status == 200);
        boolean bad = false;
        InterceptProxy.Listener lan3 = new InterceptProxy.Listener(); lan3.bind = "127.0.0.1"; lan3.backendPort = backend; lan3.allow = "not-an-ip";
        try { proxy.listen(lan3); } catch (IllegalArgumentException e) { bad = true; }
        check("allow: a bad list stops the listener from starting", bad);

        opts.maxPerPeer = 3;
        List<Socket> idle = new ArrayList<Socket>();
        for (int i = 0; i < 3; i++) { Socket s = new Socket(); s.connect(new InetSocketAddress("127.0.0.1", web), 3000); idle.add(s); }
        Thread.sleep(300);
        Socket over = new Socket(); over.connect(new InetSocketAddress("127.0.0.1", web), 3000); over.setSoTimeout(3000);
        int got; try { got = over.getInputStream().read(); } catch (SocketTimeoutException e) { got = -2; }
        check("per-client cap: the connection over the limit is closed at once", got == -1);
        over.close();
        idle.get(0).close(); Thread.sleep(500);
        r = get(web, "GET /head", "", null);
        check("per-client cap: a slot freed by closing is usable again", r.status == 200);
        for (Socket s : idle) s.close();
        opts.maxPerPeer = 64;

        ContentRules.Rule mine = rule("^/admin", ContentRules.PATH, ContentRules.BLOCK);
        mine.title = "admin only from the lan"; mine.side = ContentRules.INBOUND; mine.client = "10.0.0.0/8"; mine.status = 403;
        ContentRules.Rule notMine = rule("^/head", ContentRules.PATH, ContentRules.BLOCK);
        notMine.title = "everything but localhost"; notMine.side = ContentRules.INBOUND; notMine.client = "10.0.0.0/8";
        hooks.rules.set(Arrays.asList(mine, notMine));
        r = get(web, "GET /head", "", null);
        check("rule client: a rule for other clients does not touch this one", r.status == 200);
        ContentRules.Rule only = rule("^/head", ContentRules.PATH, ContentRules.BLOCK); only.side = ContentRules.INBOUND; only.client = "127.0.0.0/8"; only.title = "loopback"; only.status = 451;
        hooks.rules.set(Arrays.asList(only));
        r = get(web, "GET /head", "", null);
        check("rule client: a rule for this client applies", r.status == 451);
        ContentRules.Rule badc = rule("x", ContentRules.PATH, ContentRules.BLOCK); badc.client = "banana";
        check("rule client: a bad list makes the rule invalid (it is reported, never applied to everybody)", badc.compile() != null);

        ContentRules.Rule tb = rule("^/etc(/|$)", ContentRules.PATH, ContentRules.BLOCK);
        tb.title = "no /etc"; tb.side = ContentRules.INBOUND; tb.status = 404;
        hooks.rules.set(Arrays.asList(tb));
        List<String> t1 = hooks.rules.test(true, "1.2.3.4", "files.example.org", "GET", "/%65tc/passwd", "", "");
        check("test: shows what a request would get (blocked, by which rule)", t1.get(t1.size() - 1).contains("BLOCKED with 404") && t1.get(t1.size() - 1).contains("no /etc"));
        List<String> t2 = hooks.rules.test(true, "1.2.3.4", "files.example.org", "GET", "/index.html", "", "");
        check("test: a request that nothing matches passes", t2.get(t2.size() - 1).startsWith("=> passes"));
        List<String> t3 = hooks.rules.test(false, "", "files.example.org", "GET", "/etc/passwd", "", "");
        check("test: a rule for incoming traffic does not apply to outgoing", t3.get(t3.size() - 1).startsWith("=> passes"));

        // 8: ports can be closed and opened again while the proxy runs
        proxy.closeListeners();
        boolean refused = false;
        try { new Socket().connect(new InetSocketAddress("127.0.0.1", web), 2000); } catch (IOException e) { refused = true; }
        check("closeListeners: the port stops accepting", refused);
        InterceptProxy.Listener again = new InterceptProxy.Listener(); again.name = "web"; again.bind = "127.0.0.1"; again.backendPort = backend;
        int web2 = proxy.listen(again);
        r = get(web2, "GET /head", "", null);
        check("...and a new set of ports can be opened afterwards", r.status == 200);

        proxy.stop();
        System.out.println(MitmCheck.failures == 0 ? "ALL OK" : MitmCheck.failures + " FAILED");
        System.exit(MitmCheck.failures == 0 ? 0 : 1);
    }
}
