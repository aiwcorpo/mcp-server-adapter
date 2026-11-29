package pl.aiwcorpo.mcp.connector.tls;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The digest the gateway compares with its own list of authorities: no authority is the SHA-256 of the empty text. */
class TrustedAuthoritiesDigestTest {

    @Test
    void noExtraAuthorityIsTheHashOfTheEmptyText() {
        assertThat(TrustedAuthorities.jvmOnly().digest())
                .isEqualTo("sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }
}
