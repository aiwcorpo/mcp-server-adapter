package pl.aiwcorpo.mcp.connector.tls;

/**
 * What the connector reports about the leg to a foreign server after a push, from what is approved and what the handshake showed. The same
 * decision as {@code foreignObservation} of the contract.
 */
public final class LegObservation {

    public static final String OK = "ok";
    public static final String ADDRESS_REFUSED = "address_refused";
    public static final String UNREACHABLE = "unreachable";
    public static final String TLS_HANDSHAKE_FAILED = "tls_handshake_failed";
    public static final String CERTIFICATE_CHANGED = "certificate_changed";

    private LegObservation() {
    }

    /** {@code tls.approved} of the configuration: {@code mode} is {@code ca}, {@code pinned} or {@code plain}. */
    public record Approved(String mode, String fingerprint) {
    }

    public record Result(String status, CertificateView certificate) {
    }

    /** {@code approved} null means the connection is not approved yet; {@code certificate} null means the handshake did not complete. */
    public static Result decide(Approved approved, CertificateView certificate) {
        if (approved != null && approved.mode().equals("plain")) {
            return new Result(OK, null);
        }
        if (certificate == null) {
            return new Result(TLS_HANDSHAKE_FAILED, null);
        }
        if (approved == null) {
            return new Result(OK, certificate);
        }
        if (approved.mode().equals("pinned")) {
            return new Result(certificate.fingerprint().equals(approved.fingerprint()) ? OK : CERTIFICATE_CHANGED, certificate);
        }
        return new Result(certificate.validatesAsCa() ? OK : CERTIFICATE_CHANGED, certificate);
    }
}
