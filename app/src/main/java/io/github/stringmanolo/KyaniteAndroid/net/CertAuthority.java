package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

/**
 * A private certificate authority for the traffic inspection: it makes the certificate of any host name or address on the
 * fly, so that programs which trust this CA accept the connection that Kyanite terminates and re-opens (TLS interception).
 *
 * Certificates are built by hand (X.509 v3, DER) so no external library is needed, and use ECDSA P-256 with SHA-256 (fast to
 * make, accepted by every current TLS client). One key pair is shared by all the leaf certificates: they never leave the
 * device. Pure Java, no Android classes.
 *
 * The CA's private key is the sensitive part: whoever gets it can impersonate any site to programs that trust this CA. The
 * caller stores it protected (see [caPrivateKeyPkcs8]).
 */
public final class CertAuthority {
    private static final String SIG_ALG = "SHA256withECDSA";
    private static final String OID_ECDSA_SHA256 = "1.2.840.10045.4.3.2";
    private static final long DAY = 86400000L;

    /** A certificate chain and its private key, as an SSLContext key manager needs them. */
    public static final class Leaf {
        public final PrivateKey key;
        public final X509Certificate[] chain;
        Leaf(PrivateKey key, X509Certificate[] chain) { this.key = key; this.chain = chain; }
    }

    private final PrivateKey caKey;
    private final X509Certificate caCert;
    private final KeyPair leafKeys;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Leaf> cache = new LinkedHashMap<String, Leaf>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Leaf> eldest) { return size() > 512; }
    };

    private CertAuthority(PrivateKey caKey, X509Certificate caCert) throws GeneralSecurityException {
        this.caKey = caKey;
        this.caCert = caCert;
        this.leafKeys = newKeyPair();
    }

    // ------------------------------------------------------------------ creating / loading

    /** A brand new CA valid for ten years. [name] goes in its subject, followed by a random suffix. */
    public static CertAuthority generate(String name) throws GeneralSecurityException, IOException {
        SecureRandom rnd = new SecureRandom();
        KeyPair kp = newKeyPair();
        byte[] suffix = new byte[3];
        rnd.nextBytes(suffix);
        String cn = name + " " + hex(suffix);
        byte[] subject = dn(cn);
        long now = System.currentTimeMillis();
        byte[] tbs = tbs(rnd, subject, subject, new Date(now - DAY), new Date(now + 3650 * DAY), kp.getPublic(), kp.getPublic(), true, null);
        X509Certificate cert = parse(sign(tbs, kp.getPrivate()));
        return new CertAuthority(kp.getPrivate(), cert);
    }

    /** Restores a CA saved with [caCertificateDer] and [caPrivateKeyPkcs8]. */
    public static CertAuthority load(byte[] certDer, byte[] pkcs8) throws GeneralSecurityException, IOException {
        X509Certificate cert = parse(certDer);
        PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        return new CertAuthority(key, cert);
    }

    public X509Certificate caCertificate() { return caCert; }
    public byte[] caCertificateDer() throws GeneralSecurityException { return caCert.getEncoded(); }
    /** The private key, PKCS#8 DER. Store it protected; never log it. */
    public byte[] caPrivateKeyPkcs8() { return caKey.getEncoded(); }

    // ------------------------------------------------------------------ leaf certificates

    /** The certificate (and key) to show for [host], a DNS name or an IP literal. Made once and kept for a while. */
    public synchronized Leaf leafFor(String host) throws GeneralSecurityException, IOException {
        String key = host.toLowerCase();
        Leaf l = cache.get(key);
        if (l != null && l.chain[0].getNotAfter().getTime() > System.currentTimeMillis() + DAY) return l;
        long now = System.currentTimeMillis();
        byte[] subject = dn(host.length() > 60 ? host.substring(0, 60) : host);
        byte[] issuer = dn(caCert.getSubjectX500Principal());
        byte[] tbs = tbs(random, subject, issuer, new Date(now - DAY), new Date(now + 7 * DAY), leafKeys.getPublic(), caCert.getPublicKey(), false, host);
        X509Certificate cert = parse(sign(tbs, caKey));
        l = new Leaf(leafKeys.getPrivate(), new X509Certificate[]{cert, caCert});
        cache.put(key, l);
        return l;
    }

    // ------------------------------------------------------------------ X.509 / DER

    private static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        return g.generateKeyPair();
    }

    private static X509Certificate parse(byte[] der) throws GeneralSecurityException {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
    }

    private static byte[] sign(byte[] tbs, PrivateKey key) throws GeneralSecurityException, IOException {
        Signature s = Signature.getInstance(SIG_ALG);
        s.initSign(key);
        s.update(tbs);
        byte[] sig = s.sign();
        return seq(tbs, seq(oid(OID_ECDSA_SHA256)), bitString(sig, 0));
    }

    private static byte[] tbs(SecureRandom rnd, byte[] subject, byte[] issuer, Date from, Date to, PublicKey subjectKey,
                              PublicKey issuerKey, boolean ca, String host) throws GeneralSecurityException, IOException {
        byte[] serial = new byte[9];
        rnd.nextBytes(serial);
        serial[0] &= 0x7f;                 // positive
        serial[0] |= 0x01;                 // and never a leading zero byte that would shorten it
        byte[] spki = subjectKey.getEncoded();
        byte[] ski = sha1(spki);
        byte[] aki = ca ? ski : sha1(issuerKey.getEncoded());

        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        ext.write(extension("2.5.29.14", false, octet(ski)));                                   // subject key id
        ext.write(extension("2.5.29.35", false, seq(tag(0x80, aki))));                          // authority key id
        if (ca) {
            ext.write(extension("2.5.29.19", true, seq(new byte[]{0x01, 0x01, (byte) 0xff})));  // basic constraints: CA
            ext.write(extension("2.5.29.15", true, bitString(new byte[]{0x06}, 1)));            // key cert sign + CRL sign
        } else {
            ext.write(extension("2.5.29.19", false, seq()));                                    // basic constraints: not a CA
            ext.write(extension("2.5.29.15", true, bitString(new byte[]{(byte) 0x80}, 7)));     // digital signature
            ext.write(extension("2.5.29.37", false, seq(oid("1.3.6.1.5.5.7.3.1"))));            // server authentication
            ext.write(extension("2.5.29.17", false, seq(sanName(host))));                       // subject alternative name
        }

        return seq(
            tag(0xa0, integer(BigInteger.valueOf(2))),                       // version 3
            integer(new BigInteger(serial)),
            seq(oid(OID_ECDSA_SHA256)),
            issuer,
            seq(time(from), time(to)),
            subject,
            spki,
            tag(0xa3, seq(ext.toByteArray())));
    }

    /** A dNSName or an iPAddress, whichever [host] is. */
    private static byte[] sanName(String host) throws IOException {
        byte[] ip = ipBytes(host);
        if (ip != null) return tag(0x87, ip);
        return tag(0x82, host.getBytes("US-ASCII"));
    }

    static byte[] ipBytes(String s) {
        if (s.indexOf(':') < 0) {
            String[] p = s.split("\\.", -1);
            if (p.length != 4) return null;
            byte[] b = new byte[4];
            for (int i = 0; i < 4; i++) {
                if (p[i].isEmpty() || p[i].length() > 3) return null;
                for (int k = 0; k < p[i].length(); k++) if (p[i].charAt(k) < '0' || p[i].charAt(k) > '9') return null;
                int v = Integer.parseInt(p[i]);
                if (v > 255) return null;
                b[i] = (byte) v;
            }
            return b;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.')) return null;
        }
        try { return java.net.InetAddress.getByName(s).getAddress(); } catch (Exception e) { return null; }
    }

    private static byte[] extension(String oid, boolean critical, byte[] value) throws IOException {
        return critical ? seq(oid(oid), new byte[]{0x01, 0x01, (byte) 0xff}, octet(value)) : seq(oid(oid), octet(value));
    }

    private static byte[] dn(String cn) throws IOException {
        return seq(set(seq(oid("2.5.4.3"), tag(0x0c, cn.getBytes("UTF-8")))));
    }

    private static byte[] dn(javax.security.auth.x500.X500Principal p) { return p.getEncoded(); }

    private static byte[] time(Date d) throws IOException {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'");
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tag(0x17, f.format(d).getBytes("US-ASCII"));          // UTCTime (valid until 2049)
    }

    private static byte[] sha1(byte[] b) throws GeneralSecurityException { return MessageDigest.getInstance("SHA-1").digest(b); }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }

    // -- minimal DER writer
    private static byte[] tag(int t, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p);
        int n = body.size();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(t);
        if (n < 128) o.write(n);
        else if (n < 256) { o.write(0x81); o.write(n); }
        else if (n < 65536) { o.write(0x82); o.write(n >> 8); o.write(n); }
        else { o.write(0x83); o.write(n >> 16); o.write(n >> 8); o.write(n); }
        o.write(body.toByteArray());
        return o.toByteArray();
    }
    private static byte[] seq(byte[]... p) throws IOException { return tag(0x30, p); }
    private static byte[] set(byte[]... p) throws IOException { return tag(0x31, p); }
    private static byte[] octet(byte[] b) throws IOException { return tag(0x04, b); }
    private static byte[] integer(BigInteger v) throws IOException { return tag(0x02, v.toByteArray()); }
    private static byte[] bitString(byte[] b, int unused) throws IOException {
        byte[] x = new byte[b.length + 1];
        x[0] = (byte) unused;
        System.arraycopy(b, 0, x, 1, b.length);
        return tag(0x03, x);
    }
    private static byte[] oid(String dotted) throws IOException {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int i = 2; i < p.length; i++) {
            long v = Long.parseLong(p[i]);
            byte[] tmp = new byte[10];
            int k = tmp.length;
            tmp[--k] = (byte) (v & 0x7f);
            v >>= 7;
            while (v > 0) { tmp[--k] = (byte) (0x80 | (v & 0x7f)); v >>= 7; }
            o.write(tmp, k, tmp.length - k);
        }
        return tag(0x06, o.toByteArray());
    }
}
