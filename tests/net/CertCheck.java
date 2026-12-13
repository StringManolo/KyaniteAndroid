import io.github.stringmanolo.KyaniteAndroid.net.CertAuthority;

import java.io.*;
import java.nio.file.*;
import java.security.cert.*;
import java.util.*;

/** Builds certificates with the hand-written X.509 code so that `openssl` can judge them (run by tests/net/run.sh). */
public class CertCheck {
    static void pem(Path p, String type, byte[] der) throws IOException {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der);
        Files.write(p, ("-----BEGIN " + type + "-----\n" + b64 + "\n-----END " + type + "-----\n").getBytes());
    }
    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]);
        CertAuthority ca = CertAuthority.generate("Kyanite test CA");
        pem(dir.resolve("ca.pem"), "CERTIFICATE", ca.caCertificateDer());
        CertAuthority.Leaf host = ca.leafFor("example.com");
        CertAuthority.Leaf ip4 = ca.leafFor("93.184.216.34");
        CertAuthority.Leaf ip6 = ca.leafFor("2001:db8::1");
        pem(dir.resolve("host.pem"), "CERTIFICATE", host.chain[0].getEncoded());
        pem(dir.resolve("ip4.pem"), "CERTIFICATE", ip4.chain[0].getEncoded());
        pem(dir.resolve("ip6.pem"), "CERTIFICATE", ip6.chain[0].getEncoded());
        System.out.println("same leaf key reused: " + (host.key == ip4.key));
        System.out.println("cached: " + (ca.leafFor("EXAMPLE.com") == host));
        // restore from the saved bytes and issue something that the original CA's certificate validates
        CertAuthority again = CertAuthority.load(ca.caCertificateDer(), ca.caPrivateKeyPkcs8());
        pem(dir.resolve("host2.pem"), "CERTIFICATE", again.leafFor("restored.test").chain[0].getEncoded());
        // Java's own path validation
        CertPathValidator v = CertPathValidator.getInstance("PKIX");
        PKIXParameters pp = new PKIXParameters(Collections.singleton(new TrustAnchor(ca.caCertificate(), null)));
        pp.setRevocationEnabled(false);
        CertPath cp = CertificateFactory.getInstance("X.509").generateCertPath(Collections.singletonList(host.chain[0]));
        v.validate(cp, pp);
        System.out.println("java PKIX validation: ok");
        System.out.println("leaf valid days: " + (host.chain[0].getNotAfter().getTime() - host.chain[0].getNotBefore().getTime()) / 86400000L);
    }
}
