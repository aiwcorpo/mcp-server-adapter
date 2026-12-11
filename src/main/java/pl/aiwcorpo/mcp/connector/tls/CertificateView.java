package pl.aiwcorpo.mcp.connector.tls;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * What the portal shows about the certificate of a foreign server. The strings come from the foreign server, so they are cut to the limits of
 * {@code PendingConnection} and lose control, format (bidi, zero-width), separator, surrogate and unassigned characters here, before they leave the connector.
 */
public record CertificateView(String fingerprint, String subject, String issuer, List<String> sans, Instant notAfter, boolean validatesAsCa) {

    static final int SUBJECT_MAX = 1024;
    static final int ISSUER_MAX = 1024;
    static final int SAN_MAX = 255;
    static final int SANS_MAX = 100;

    private static final int SAN_DNS = 2;
    private static final int SAN_IP = 7;

    public static CertificateView of(X509Certificate certificate, boolean validatesAsCa) {
        return new CertificateView(fingerprint(certificate),
                certificate.getSubjectX500Principal().getName(), certificate.getIssuerX500Principal().getName(),
                names(certificate), certificate.getNotAfter().toInstant().truncatedTo(ChronoUnit.SECONDS), validatesAsCa).truncated();
    }

    /** SHA-256 of the DER encoding, as {@code sha256:<64 lower-case hex digits>}. */
    public static String fingerprint(X509Certificate certificate) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        } catch (NoSuchAlgorithmException | CertificateEncodingException e) {
            throw new IllegalStateException("cannot fingerprint a certificate", e);
        }
    }

    /** DNS and IP subject alternative names, as text. */
    public static List<String> names(X509Certificate certificate) {
        Collection<List<?>> alternatives;
        try {
            alternatives = certificate.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        if (alternatives != null) {
            for (List<?> alternative : alternatives) {
                if (alternative.get(0) instanceof Integer type && (type == SAN_DNS || type == SAN_IP)
                        && alternative.get(1) instanceof String value) {
                    names.add(value);
                }
            }
        }
        return names;
    }

    public CertificateView truncated() {
        return new CertificateView(fingerprint, clean(subject, SUBJECT_MAX, "unknown"), clean(issuer, ISSUER_MAX, "unknown"),
                sans.stream().limit(SANS_MAX).map(san -> clean(san, SAN_MAX, "-")).collect(Collectors.toList()), notAfter, validatesAsCa);
    }

    private static String clean(String text, int max, String whenEmpty) {
        String withoutControls = text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}\\p{Cn}]", "");
        String cut = withoutControls.codePoints().limit(max)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return cut.isEmpty() ? whenEmpty : cut;
    }
}
