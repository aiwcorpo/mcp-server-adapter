package pl.aiwcorpo.mcp.connector.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Result;

/** The probe against real listeners: an HTTPS stub with a self-signed certificate, with one signed by a test authority, and a plain HTTP one. */
class ForeignLegProbeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static String address;
    private static TestCertificates certificates;
    private static ForeignStub selfSigned;
    private static ForeignStub signed;
    private static ForeignStub signedForAnotherName;
    private static ForeignStub plain;

    @TempDir
    static Path directory;

    @BeforeAll
    static void startStubs() {
        address = ForeignStub.privateAddress().orElse(null);
        assumeTrue(address != null, "no private IPv4 address on this host: the foreign stub cannot be reached through the address rule");
        certificates = TestCertificates.generate(directory, address);
        selfSigned = ForeignStub.https(address, certificates.selfSigned);
        signed = ForeignStub.https(address, certificates.signed);
        signedForAnotherName = ForeignStub.https(address, certificates.signedForAnotherName);
        plain = ForeignStub.plain(address);
    }

    @AfterAll
    static void stopStubs() {
        for (ForeignStub stub : new ForeignStub[]{selfSigned, signed, signedForAnotherName, plain}) {
            if (stub != null) {
                stub.close();
            }
        }
    }

    private static ForeignUrl url(String text) {
        return ForeignUrl.parse(text).orElseThrow();
    }

    private static Result probe(String url, Approved approved, TrustedAuthorities authorities) {
        return new ForeignLegProbe(authorities).probe(url(url), new AddressRule(List.of()), approved, TIMEOUT);
    }

    @Test
    void readsTheCertificateOfTheServerBeforeAnythingIsApproved() {
        Result result = probe(selfSigned.url("https"), null, TrustedAuthorities.jvmOnly());

        assertThat(result.status()).isEqualTo("ok");
        CertificateView certificate = result.certificate();
        assertThat(certificate.fingerprint()).isEqualTo(TestCertificates.fingerprintOf(certificates.selfSigned));
        assertThat(certificate.subject()).isEqualTo("CN=stub self-signed");
        assertThat(certificate.sans()).containsExactlyInAnyOrder(address, "foreign.test");
        assertThat(certificate.validatesAsCa()).isFalse();
    }

    @Test
    void aPinnedFingerprintIsOkWhenEqualAndCertificateChangedWhenNot() {
        String right = TestCertificates.fingerprintOf(certificates.selfSigned);
        String wrong = "sha256:" + "0".repeat(64);

        assertThat(probe(selfSigned.url("https"), new Approved("pinned", right), TrustedAuthorities.jvmOnly()).status()).isEqualTo("ok");
        assertThat(probe(selfSigned.url("https"), new Approved("pinned", wrong), TrustedAuthorities.jvmOnly()).status())
                .isEqualTo("certificate_changed");
    }

    @Test
    void aCertificateOfATrustedAuthorityValidatesAsCaAndOneOfAnUnknownAuthorityDoesNot() {
        TrustedAuthorities trusting = new TrustedAuthorities(List.of(certificates.authorityPem));

        Result trusted = probe(signed.url("https"), new Approved("ca", null), trusting);
        Result unknown = probe(signed.url("https"), new Approved("ca", null), TrustedAuthorities.jvmOnly());

        assertThat(trusted.status()).isEqualTo("ok");
        assertThat(trusted.certificate().validatesAsCa()).isTrue();
        assertThat(unknown.status()).isEqualTo("certificate_changed");
        assertThat(unknown.certificate().validatesAsCa()).isFalse();
    }

    @Test
    void aTrustedAuthorityDoesNotVouchForAnotherName() {
        TrustedAuthorities trusting = new TrustedAuthorities(List.of(certificates.authorityPem));

        Result result = probe(signedForAnotherName.url("https"), new Approved("ca", null), trusting);

        assertThat(result.status()).isEqualTo("certificate_changed");
        assertThat(result.certificate().validatesAsCa()).isFalse();
    }

    @Test
    void aPlainHttpServerIsOkWithoutACertificateAndFailsTheHandshakeWhenTlsIsExpected() {
        assertThat(probe(plain.url("http"), null, TrustedAuthorities.jvmOnly())).isEqualTo(new Result("ok", null));
        assertThat(probe(plain.url("http"), new Approved("plain", null), TrustedAuthorities.jvmOnly())).isEqualTo(new Result("ok", null));
        assertThat(probe(plain.url("http"), new Approved("pinned", "sha256:" + "0".repeat(64)), TrustedAuthorities.jvmOnly()))
                .isEqualTo(new Result("tls_handshake_failed", null));
        assertThat(probe(plain.url("https"), null, TrustedAuthorities.jvmOnly())).isEqualTo(new Result("tls_handshake_failed", null));
    }

    @Test
    void aClosedPortIsUnreachable() throws IOException {
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(address))) {
            closed = socket.getLocalPort();
        }

        assertThat(probe("https://" + address + ":" + closed + "/mcp", null, TrustedAuthorities.jvmOnly()))
                .isEqualTo(new Result("unreachable", null));
    }

    @Test
    void loopbackNamesAndLiteralsAreRefusedBeforeAnyConnection() {
        ForeignLegProbe probe = new ForeignLegProbe(TrustedAuthorities.jvmOnly());
        AddressRule rule = new AddressRule(List.of());

        assertThat(probe.probe(url("https://127.0.0.1:" + selfSigned.port() + "/mcp"), rule, null, TIMEOUT))
                .isEqualTo(new Result("address_refused", null));
        assertThat(probe.probe(url("https://localhost:" + selfSigned.port() + "/mcp"), rule, null, TIMEOUT))
                .isEqualTo(new Result("address_refused", null));
        assertThat(probe.probe(url("https://0x7f.1:" + selfSigned.port() + "/mcp"), rule, null, TIMEOUT))
                .isEqualTo(new Result("address_refused", null));
    }

    @Test
    void aRangeOfTheOperatorRefusesAnOtherwiseReachableServer() {
        AddressRule rule = new AddressRule(List.of(address + "/32"));

        assertThat(new ForeignLegProbe(TrustedAuthorities.jvmOnly()).probe(url(selfSigned.url("https")), rule, null, TIMEOUT))
                .isEqualTo(new Result("address_refused", null));
    }

    @Test
    void aNameThatDoesNotResolveIsUnreachable() {
        assertThat(probe("https://no-such-host.invalid:8443/mcp", null, TrustedAuthorities.jvmOnly()))
                .isEqualTo(new Result("unreachable", null));
    }
}
