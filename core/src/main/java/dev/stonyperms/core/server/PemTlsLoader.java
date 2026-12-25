package dev.stonyperms.core.server;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads PEM X.509 certificate chains and PKCS#8 private keys into a TLS 1.2+ {@link SSLContext}
 * without requiring external crypto libraries.
 */
final class PemTlsLoader {

    private static final Pattern PRIVATE_KEY_PATTERN = Pattern.compile(
            "-----BEGIN (?:([A-Z0-9 ]+) )?PRIVATE KEY-----([\\s\\S]+?)-----END (?:[A-Z0-9 ]+ )?PRIVATE KEY-----");

    private PemTlsLoader() {
    }

    static SSLContext load(Path certFile, Path keyFile) throws IOException {
        try {
            byte[] certBytes = Files.readAllBytes(certFile);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(certBytes));
            if (certs.isEmpty()) {
                throw new IOException("No X.509 certificates found in " + certFile);
            }

            String keyPem = Files.readString(keyFile, StandardCharsets.UTF_8);
            PrivateKey privateKey = parsePrivateKey(keyPem, keyFile);

            char[] emptyPass = new char[0];
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, emptyPass);
            ks.setKeyEntry("server", privateKey, emptyPass, certs.toArray(new Certificate[0]));

            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, emptyPass);

            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return ctx;
        } catch (GeneralSecurityException error) {
            throw new IOException("Failed to load TLS certificate/key: " + error.getMessage(), error);
        }
    }

    private static PrivateKey parsePrivateKey(String pem, Path keyFile) throws IOException {
        Matcher m = PRIVATE_KEY_PATTERN.matcher(pem);
        if (!m.find()) {
            throw new IOException("No PEM private key block found in " + keyFile);
        }
        String label = m.group(1) == null ? "" : m.group(1).trim();
        if ("RSA".equalsIgnoreCase(label) || "EC".equalsIgnoreCase(label)) {
            throw new IOException("Private key in " + keyFile + " must be PKCS#8 (BEGIN PRIVATE KEY); "
                    + "convert with: openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem");
        }
        String base64 = m.group(2).replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(base64);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        for (String alg : List.of("RSA", "EC", "Ed25519", "Ed448")) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (GeneralSecurityException ignored) {
            }
        }
        throw new IOException("Unsupported PKCS#8 private key algorithm in " + keyFile);
    }
}
