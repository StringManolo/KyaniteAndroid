import io.github.stringmanolo.KyaniteAndroid.net.TlsHello;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import javax.net.ssl.*;

/** ClientHellos captured from a real Java client (and, from run.sh, from openssl s_client): args = files to also check. */
public class HelloCheck {
    static int failures = 0;
    static void check(String n, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + n); if (!ok) failures++; }

    static byte[] capture(final String sniHost, final boolean alpn) throws Exception {
        final ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final byte[][] got = new byte[1][];
        Thread t = new Thread(new Runnable() { public void run() { try {
            Socket c = ss.accept(); byte[] b = new byte[16384]; int n = c.getInputStream().read(b); got[0] = Arrays.copyOf(b, n); c.close();
        } catch (Exception e) { } } });
        t.start();
        SSLContext ctx = SSLContext.getDefault();
        Socket raw = new Socket("127.0.0.1", ss.getLocalPort());
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, sniHost == null ? "127.0.0.1" : sniHost, ss.getLocalPort(), true);
        SSLParameters p = s.getSSLParameters();
        if (sniHost != null) p.setServerNames(Arrays.<SNIServerName>asList(new SNIHostName(sniHost)));
        else p.setServerNames(Collections.<SNIServerName>emptyList());
        s.setSSLParameters(p);
        try { s.startHandshake(); } catch (Exception e) { /* the fake server just hangs up */ }
        t.join(5000);
        try { s.close(); } catch (Exception e) { }
        return got[0];
    }

    public static void main(String[] args) throws Exception {
        byte[] b = capture("Www.Example.com", true);
        TlsHello h = TlsHello.parse(b, b.length);
        check("a real Java ClientHello is recognised and the SNI is read (lower-cased)", h.status == TlsHello.OK && "www.example.com".equals(h.serverName));
        check("looksLikeTls on the first 3 bytes", TlsHello.looksLikeTls(b, 3));
        TlsHello part = TlsHello.parse(b, 20);
        check("a short read asks for more bytes", part.status == TlsHello.NEED_MORE);
        part = TlsHello.parse(b, b.length - 1);
        check("a record that is one byte short asks for more", part.status == TlsHello.NEED_MORE);
        byte[] noSni = capture(null, false);
        h = TlsHello.parse(noSni, noSni.length);
        check("a hello without SNI is still OK, with no name", h.status == TlsHello.OK && h.serverName == null);
        byte[] http = "GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes();
        check("plain HTTP is not TLS", TlsHello.parse(http, http.length).status == TlsHello.NOT_TLS && !TlsHello.looksLikeTls(http, http.length));
        byte[] junk = new byte[]{0x16, 0x03, 0x01, 0x00, 0x05, 0x02, 0, 0, 1, 0};     // a ServerHello-shaped record, not a ClientHello
        check("a handshake that is not a ClientHello is rejected", TlsHello.parse(junk, junk.length).status == TlsHello.NOT_TLS);
        byte[] trunc = Arrays.copyOf(b, b.length);
        trunc[3] = 0x3f; trunc[4] = (byte) 0xff;                                         // a lying record length
        check("an absurd record length is rejected, not waited for", TlsHello.parse(trunc, trunc.length).status != TlsHello.OK);
        byte[] mangled = Arrays.copyOf(b, b.length);
        for (int i = 60; i < Math.min(mangled.length, 90); i++) mangled[i] = (byte) 0xff;
        TlsHello m = TlsHello.parse(mangled, mangled.length);               // must not throw whatever the bytes are
        check("mangled bytes never throw", m.status == TlsHello.OK || m.status == TlsHello.NOT_TLS || m.status == TlsHello.NEED_MORE);
        for (String f : args) {
            byte[] c = Files.readAllBytes(Paths.get(f));
            TlsHello o = TlsHello.parse(c, c.length);
            check("openssl ClientHello " + new File(f).getName() + ": SNI=" + o.serverName + " ALPN=" + o.alpn, o.status == TlsHello.OK && "openssl.test".equals(o.serverName) && o.alpn.contains("http/1.1"));
        }
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
