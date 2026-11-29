package pl.aiwcorpo.mcp.connector.tls;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class CertificateViewTest {

    @Test
    void invisibleAndDirectionalCharactersAreRemovedFromTheTextShownToTheAdministrator() {
        String hostile = "CN=ex‮evil​ample  ,O=\u0085Org￿\uD800";
        CertificateView view = new CertificateView("sha256:00", hostile, hostile, List.of("a‏b.test"), Instant.EPOCH, false).truncated();

        assertThat(view.subject()).isEqualTo("CN=exevilample,O=Org");
        assertThat(view.issuer()).isEqualTo("CN=exevilample,O=Org");
        assertThat(view.sans()).containsExactly("ab.test");
    }

    @Test
    void textThatIsOnlyInvisibleFallsBackToTheMarker() {
        CertificateView view = new CertificateView("sha256:00", "​‮", "", List.of("​"), Instant.EPOCH, false).truncated();

        assertThat(view.subject()).isEqualTo("unknown");
        assertThat(view.sans()).containsExactly("-");
    }
}
