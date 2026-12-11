package pl.aiwcorpo.mcp.connector.tls;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The authorities the connector trusts for a foreign server approved in {@code ca} mode: the JVM store and the PEM files of
 * {@code MCP_CONNECTOR_TRUSTED_CAS}. The gateway must hold the same extra set; {@link #digest()} is how the two sides compare.
 */
public final class TrustedAuthorities {

    private final List<X509Certificate> extra;
    private final X509TrustManager jvm;
    private final X509TrustManager configured;

    public TrustedAuthorities(List<Path> pemFiles) {
        this.extra = load(pemFiles);
        this.jvm = trustManager(null);
        this.configured = extra.isEmpty() ? null : trustManager(store(extra));
    }

    public static TrustedAuthorities jvmOnly() {
        return new TrustedAuthorities(List.of());
    }

    /**
     * SHA-256 over the sorted fingerprints of the extra authorities, each as {@code sha256:<hex>} and joined by a line feed; no authorities
     * is the hash of the empty text.
     */
    public String digest() {
        List<String> fingerprints = extra.stream().map(CertificateView::fingerprint).sorted().toList();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(String.join("\n", fingerprints).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether the chain ends in a trusted authority and the leaf names {@code host} in a subject alternative name. */
    public boolean validates(X509Certificate[] chain, String host) {
        if (chain.length == 0 || !namesHost(chain[0], host)) {
            return false;
        }
        String authType = chain[0].getPublicKey().getAlgorithm().equals("EC") ? "ECDHE_ECDSA" : "ECDHE_RSA";
        return accepts(jvm, chain, authType) || (configured != null && accepts(configured, chain, authType));
    }

    private static boolean accepts(X509TrustManager manager, X509Certificate[] chain, String authType) {
        try {
            manager.checkServerTrusted(chain, authType);
            return true;
        } catch (CertificateException e) {
            return false;
        }
    }

    static boolean namesHost(X509Certificate leaf, String host) {
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        boolean literal = bare.indexOf(':') >= 0 || bare.matches("[0-9.]+");
        for (String name : CertificateView.names(leaf)) {
            if (literal ? sameAddress(name, bare) : sameName(name, bare)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameAddress(String san, String host) {
        if (!(san.indexOf(':') >= 0 || san.matches("[0-9.]+"))) {
            return false;
        }
        try {
            return InetAddress.getByName(san).equals(InetAddress.getByName(host));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean sameName(String san, String host) {
        String name = san.toLowerCase(Locale.ROOT);
        String wanted = host.toLowerCase(Locale.ROOT);
        if (!name.startsWith("*.")) {
            return name.equals(wanted);
        }
        int firstDot = wanted.indexOf('.');
        return firstDot > 0 && firstDot < wanted.length() - 1 && wanted.substring(firstDot).equals(name.substring(1))
                && name.indexOf('.', 2) > 0;
    }

    private static List<X509Certificate> load(List<Path> files) {
        List<X509Certificate> certificates = new ArrayList<>();
        for (Path file : files) {
            try (InputStream in = Files.newInputStream(file)) {
                for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                    certificates.add((X509Certificate) certificate);
                }
            } catch (IOException | GeneralSecurityException e) {
                throw new IllegalStateException("cannot read the trusted certificate authorities from " + file.getFileName(), e);
            }
        }
        return List.copyOf(certificates);
    }

    private static KeyStore store(List<X509Certificate> certificates) {
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            for (int i = 0; i < certificates.size(); i++) {
                store.setCertificateEntry("ca-" + i, certificates.get(i));
            }
            return store;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static X509TrustManager trustManager(KeyStore store) {
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store);
            for (TrustManager manager : factory.getTrustManagers()) {
                if (manager instanceof X509TrustManager x509) {
                    return x509;
                }
            }
            throw new IllegalStateException("no X509 trust manager");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
