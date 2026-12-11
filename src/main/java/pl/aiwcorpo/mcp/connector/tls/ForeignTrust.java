package pl.aiwcorpo.mcp.connector.tls;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;

/**
 * The TLS trust of one foreign server, a context of its own that no other server shares, even under the same host name. The approved mode is
 * the whole rule: {@code ca} wants a chain that ends in a trusted authority and a certificate that names the host, {@code pinned} wants the
 * approved certificate itself. With nothing approved the certificate shown is trusted, which only the catalog build does and without a secret.
 */
public final class ForeignTrust {

    private ForeignTrust() {
    }

    /**
     * @param approved null while the connection is not approved
     * @param host     the host of {@code foreign.url}, as written there
     * @return null for a plain http address, which has no TLS
     */
    public static SSLContext contextFor(boolean https, Approved approved, String host, TrustedAuthorities authorities) {
        if (!https) {
            return null;
        }
        X509ExtendedTrustManager manager;
        if (approved == null) {
            manager = new Rule(chain -> true);
        } else if (approved.mode().equals("ca")) {
            manager = new Rule(chain -> authorities.validates(chain, host));
        } else if (approved.mode().equals("pinned")) {
            String wanted = approved.fingerprint();
            manager = new Rule(chain -> chain.length > 0 && CertificateView.fingerprint(chain[0]).equals(wanted));
        } else {
            manager = new Rule(chain -> false);
        }
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{manager}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no TLS context", e);
        }
    }

    @FunctionalInterface
    private interface ChainRule {

        boolean accepts(X509Certificate[] chain);
    }

    private static final class Rule extends X509ExtendedTrustManager {

        private final ChainRule rule;

        Rule(ChainRule rule) {
            this.rule = rule;
        }

        private void check(X509Certificate[] chain) throws CertificateException {
            if (!rule.accepts(chain)) {
                throw new CertificateException("the certificate is not the one approved");
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("no client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("no client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("no client certificates");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
