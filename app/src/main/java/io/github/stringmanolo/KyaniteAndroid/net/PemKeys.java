package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.X509KeyManager;

/**
 * A server's own certificate and key as the usual PEM files (Let's Encrypt, acme.sh, openssl), to end TLS for an inbound port.
 * Keys: "PRIVATE KEY" (PKCS#8, RSA or EC), "RSA PRIVATE KEY" and "EC PRIVATE KEY" (the older, "traditional" forms). An encrypted
 * key is refused with a message that says how to decrypt it.
 */
public final class PemKeys {
    private PemKeys() { }

    public static SSLContext sslContext(String certPem, String keyPem) throws GeneralSecurityException, IOException {
        final List<X509Certificate> chain = certificates(certPem);
        final PrivateKey key = privateKey(keyPem);
        if (chain.isEmpty()) throw new GeneralSecurityException("no certificate found in the certificate file");
        if (!key.getAlgorithm().equals(chain.get(0).getPublicKey().getAlgorithm()))
            throw new GeneralSecurityException("this key does not belong to the first certificate of the file (" + key.getAlgorithm() + " key, " + chain.get(0).getPublicKey().getAlgorithm() + " certificate)");
        try {   // the key must be the one of the first certificate, or every client would fail with a confusing message
            java.security.Signature sg = java.security.Signature.getInstance(key.getAlgorithm().equals("EC") ? "SHA256withECDSA" : "SHA256withRSA");
            sg.initSign(key); sg.update(new byte[]{1, 2, 3});
            byte[] sig = sg.sign();
            sg.initVerify(chain.get(0).getPublicKey()); sg.update(new byte[]{1, 2, 3});
            if (!sg.verify(sig)) throw new GeneralSecurityException("this key does not belong to the first certificate of the file");
        } catch (GeneralSecurityException e) {
            if (String.valueOf(e.getMessage()).contains("does not belong")) throw e;
            // an algorithm this check does not know: let the handshake decide
        }
        X509KeyManager km = new X509KeyManager() {
            public String[] getClientAliases(String k, java.security.Principal[] i) { return null; }
            public String chooseClientAlias(String[] k, java.security.Principal[] i, Socket s) { return null; }
            public String[] getServerAliases(String k, java.security.Principal[] i) { return new String[]{"k"}; }
            public String chooseServerAlias(String k, java.security.Principal[] i, Socket s) { return "k"; }
            public X509Certificate[] getCertificateChain(String a) { return chain.toArray(new X509Certificate[0]); }
            public PrivateKey getPrivateKey(String a) { return key; }
        };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(new KeyManager[]{km}, null, null);
        return sc;
    }

    public static List<X509Certificate> certificates(String pem) throws GeneralSecurityException {
        List<X509Certificate> out = new ArrayList<X509Certificate>();
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        for (byte[] der : blocks(pem, "CERTIFICATE")) {
            Collection<? extends Certificate> c = cf.generateCertificates(new ByteArrayInputStream(der));
            for (Certificate x : c) out.add((X509Certificate) x);
        }
        return out;
    }

    public static PrivateKey privateKey(String pem) throws GeneralSecurityException, IOException {
        if (pem.contains("ENCRYPTED PRIVATE KEY") || pem.contains("Proc-Type: 4,ENCRYPTED"))
            throw new GeneralSecurityException("the key is encrypted: save an unencrypted copy with  openssl pkey -in key.pem -out key-plain.pem");
        byte[] pkcs8 = null;
        List<byte[]> l = blocks(pem, "PRIVATE KEY");
        if (!l.isEmpty()) pkcs8 = l.get(0);
        if (pkcs8 == null) { l = blocks(pem, "RSA PRIVATE KEY"); if (!l.isEmpty()) pkcs8 = wrapRsa(l.get(0)); }
        if (pkcs8 == null) { l = blocks(pem, "EC PRIVATE KEY"); if (!l.isEmpty()) pkcs8 = wrapEc(l.get(0)); }
        if (pkcs8 == null) throw new GeneralSecurityException("no private key found in the key file");
        GeneralSecurityException last = null;
        for (String alg : new String[]{"RSA", "EC"}) {
            try { return KeyFactory.getInstance(alg).generatePrivate(new PKCS8EncodedKeySpec(pkcs8)); }
            catch (GeneralSecurityException e) { last = e; }
        }
        throw new GeneralSecurityException("unsupported key: " + (last == null ? "" : last.getMessage()));
    }

    /** The DER bytes of every "-----BEGIN label-----" block of [pem], in order. */
    static List<byte[]> blocks(String pem, String label) throws GeneralSecurityException {
        List<byte[]> out = new ArrayList<byte[]>();
        Matcher m = Pattern.compile("-----BEGIN " + Pattern.quote(label) + "-----(.*?)-----END " + Pattern.quote(label) + "-----", Pattern.DOTALL).matcher(pem);
        while (m.find()) {
            String b64 = m.group(1).replaceAll("(?m)^[A-Za-z0-9-]+:.*$", "").replaceAll("\\s", "");
            out.add(base64(b64));
        }
        return out;
    }

    /** Standard Base64 (java.util.Base64 needs Android 8, the app supports Android 7). */
    private static byte[] base64(String s) throws GeneralSecurityException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26 : c >= '0' && c <= '9' ? c - '0' + 52 : c == '+' ? 62 : c == '/' ? 63 : -1;
            if (c == '=') break;
            if (v < 0) throw new GeneralSecurityException("damaged PEM (not Base64)");
            acc = (acc << 6) | v; bits += 6;
            if (bits >= 8) { bits -= 8; o.write((acc >> bits) & 0xff); }
        }
        return o.toByteArray();
    }

    // ------------------------------------------------------------------ DER

    private static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        for (byte[] p : parts) c.write(p, 0, p.length);
        byte[] body = c.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        if (body.length < 128) o.write(body.length);
        else if (body.length < 256) { o.write(0x81); o.write(body.length); }
        else if (body.length < 65536) { o.write(0x82); o.write(body.length >> 8); o.write(body.length & 0xff); }
        else { o.write(0x83); o.write(body.length >> 16); o.write((body.length >> 8) & 0xff); o.write(body.length & 0xff); }
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    private static final byte[] OID_RSA = {0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x01};
    private static final byte[] OID_EC = {0x06, 0x07, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x02, 0x01};

    private static byte[] wrapRsa(byte[] pkcs1) {
        return tlv(0x30, new byte[]{0x02, 0x01, 0x00}, tlv(0x30, OID_RSA, new byte[]{0x05, 0x00}), tlv(0x04, pkcs1));
    }

    /** SEC1 "EC PRIVATE KEY": SEQ { INT 1, OCTET STRING key, [0] { curve OID }, [1] { public key } }. */
    private static byte[] wrapEc(byte[] sec1) throws GeneralSecurityException {
        int[] seq = header(sec1, 0);
        int p = seq[1];
        int[] ver = header(sec1, p); p = ver[1] + ver[2];
        int[] priv = header(sec1, p); p = priv[1] + priv[2];
        if (p >= sec1.length || (sec1[p] & 0xff) != 0xA0) throw new GeneralSecurityException("this EC key does not say which curve it uses: convert it with  openssl pkcs8 -topk8 -nocrypt");
        int[] par = header(sec1, p);
        byte[] oid = java.util.Arrays.copyOfRange(sec1, par[1], par[1] + par[2]);
        return tlv(0x30, new byte[]{0x02, 0x01, 0x00}, tlv(0x30, OID_EC, oid), tlv(0x04, sec1));
    }

    /** {tag, offset of the content, length of the content} of the element at [pos]. */
    private static int[] header(byte[] b, int pos) throws GeneralSecurityException {
        if (pos + 2 > b.length) throw new GeneralSecurityException("damaged key");
        int tag = b[pos] & 0xff, len = b[pos + 1] & 0xff, off = pos + 2;
        if (len >= 0x80) {
            int n = len & 0x7f;
            if (n < 1 || n > 3 || pos + 2 + n > b.length) throw new GeneralSecurityException("damaged key");
            len = 0;
            for (int i = 0; i < n; i++) len = (len << 8) | (b[pos + 2 + i] & 0xff);
            off = pos + 2 + n;
        }
        if (off + len > b.length) throw new GeneralSecurityException("damaged key");
        return new int[]{tag, off, len};
    }
}
