package com.vidaaremote.app;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * TLS for the TV's broker. The TV uses a self-signed certificate, so server
 * verification is skipped (it only ever talks to an IP on your own network).
 * Newer TVs also require a client certificate; it is loaded from PEM text.
 */
public final class TlsFactory {

    private TlsFactory() { }

    public static SSLSocketFactory create(String certPem, String keyPem) throws Exception {
        KeyManager[] keyManagers = null;
        if (notEmpty(certPem) && notEmpty(keyPem)) {
            keyManagers = buildKeyManagers(certPem, keyPem);
        }
        TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(keyManagers, trustAll, new SecureRandom());
        return ctx.getSocketFactory();
    }

    private static KeyManager[] buildKeyManagers(String certPem, String keyPem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs = cf.generateCertificates(
                new ByteArrayInputStream(certPem.getBytes(StandardCharsets.US_ASCII)));
        if (certs.isEmpty()) throw new IllegalArgumentException("No certificate found in the certificate file");

        PrivateKey key = parsePrivateKey(keyPem);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        char[] pw = "vidaa".toCharArray();
        ks.setKeyEntry("client", key, pw, certs.toArray(new Certificate[0]));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        return kmf.getKeyManagers();
    }

    static PrivateKey parsePrivateKey(String pem) throws Exception {
        if (pem.contains("BEGIN RSA PRIVATE KEY") || pem.contains("BEGIN EC PRIVATE KEY")) {
            throw new IllegalArgumentException(
                    "Key must be PKCS#8 (\"BEGIN PRIVATE KEY\"). Convert with: "
                            + "openssl pkcs8 -topk8 -nocrypt -in key.pem -out key.pkcs8");
        }
        byte[] der = pemBody(pem, "PRIVATE KEY");
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        List<Exception> errors = new ArrayList<>();
        for (String alg : new String[]{"RSA", "EC"}) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (Exception e) {
                errors.add(e);
            }
        }
        throw new IllegalArgumentException("Could not read the private key: " + errors.get(0).getMessage());
    }

    private static byte[] pemBody(String pem, String label) {
        Matcher m = Pattern.compile("-----BEGIN " + label + "-----(.*?)-----END " + label + "-----",
                Pattern.DOTALL).matcher(pem);
        String b64 = m.find() ? m.group(1) : pem; // allow bare base64
        return Base64.getMimeDecoder().decode(b64.replaceAll("\\s", ""));
    }

    private static boolean notEmpty(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
