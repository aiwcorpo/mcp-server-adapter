package pl.aiwcorpo.mcp.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;
import pl.aiwcorpo.mcp.connector.config.ConnectorProperties;

/** What the production configuration must keep, checked without starting a server. */
class ProductionConfigurationTest {

    @Test
    void theAdapterAsksForNoClientCertificateAndLeavesTlsToTheStarter() throws IOException {
        List<PropertySource<?>> documents = new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));

        // The gateway proves itself with the internal JWT, not with a certificate; the certificate of the adapter comes from MCP_TLS_*, or the
        // starter generates one (CC-249), so the file sets neither the client auth nor a bundle, and no registry identity with a certificate.
        assertThat(documents).allSatisfy(document -> {
            assertThat(document.containsProperty("server.ssl.client-auth")).isFalse();
            assertThat(document.containsProperty("server.ssl.bundle")).isFalse();
            assertThat(document.containsProperty("spring.ssl.bundle.jks.adapter-registry.keystore.location")).isFalse();
            assertThat(document.containsProperty("aiwcorpo.mcp.connector.registry.admin-url")).isFalse();
        });
    }

    @Test
    void noPolicySettingsRemainAndTheServerIdHasNoDefault() throws IOException {
        EnumerablePropertySource<?> base = (EnumerablePropertySource<?>) new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml")).getFirst();

        assertThat(base.getPropertyNames()).noneMatch(key -> key.startsWith("aiwcorpo.mcp.platform.policy"));
        assertThat(base.getPropertyNames()).as("informational and optional (CC-249)").doesNotContain("aiwcorpo.mcp.platform.manifest.internal-url");
        assertThat(String.valueOf(base.getProperty("aiwcorpo.mcp.platform.server-id"))).isEqualTo("${MCP_SERVER_ID:}");
    }

    @Test
    void theVersionOfTheManifestIsTheVersionOfTheBuild() throws IOException {
        PropertySource<?> base = new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml")).getFirst();
        String pom = Files.readString(Path.of("pom.xml"));
        Matcher version = Pattern.compile("</parent>.*?<version>([^<]+)</version>", Pattern.DOTALL).matcher(pom);
        Matcher own = Pattern.compile("<artifactId>mcp-connector</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);

        assertThat(own.find()).isTrue();
        assertThat(version.find()).isTrue();
        assertThat(String.valueOf(base.getProperty("aiwcorpo.mcp.platform.manifest.version"))).isEqualTo(own.group(1));
        assertThat(String.valueOf(base.getProperty("aiwcorpo.mcp.platform.manifest.accepted-credential-types")))
                .isEqualTo("${MCP_ACCEPTED_CREDENTIAL_TYPES:user-secret}");
    }

    @Test
    void devIsReachableOnLoopbackOnly() throws IOException {
        Map<String, Object> dev = (Map<String, Object>) new YamlPropertySourceLoader()
                .load("application-dev.yml", new ClassPathResource("application-dev.yml")).getFirst().getSource();
        assertThat(String.valueOf(dev.get("server.address"))).isEqualTo("127.0.0.1");
    }

    @Test
    void theCredentialOfTheUserTravelsOnlyOverHttpsUnlessTheOperatorOrDevSaysOtherwise() {
        assertThatThrownBy(() -> check("http://mcp-atlassian:8000", false, new MockEnvironment())).hasMessageContaining("https");
        assertThatCode(() -> check("https://mcp-atlassian.internal:8443", false, new MockEnvironment())).doesNotThrowAnyException();
        assertThatCode(() -> check("http://mcp-atlassian:8000", true, new MockEnvironment())).doesNotThrowAnyException();
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        assertThatCode(() -> check("http://127.0.0.1:18931", false, dev)).doesNotThrowAnyException();
    }

    @Test
    void anAddressWithCredentialsOrAQueryIsRefusedInEveryProfile() {
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        assertThatThrownBy(() -> check("https://user:secret@mcp-atlassian:8443", true, dev)).hasMessageContaining("user info");
        assertThatThrownBy(() -> check("https://mcp-atlassian:8443?token=x", true, dev)).hasMessageContaining("query");
        assertThatThrownBy(() -> check("ftp://mcp-atlassian", true, dev)).hasMessageContaining("https");
        assertThatThrownBy(() -> check(null, true, dev)).hasMessageContaining("not set");
    }

    private static void check(String url, boolean allowPlainHttp, MockEnvironment environment) {
        ConnectorConfiguration.requireSafeUrl(new ConnectorProperties.Foreign(url == null ? null : URI.create(url), "/mcp", "Token {credential}",
                "", Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), DataSize.ofMegabytes(1), allowPlainHttp, null),
                environment);
    }

    @Test
    void theAuthorizationFormatMustCarryTheCredentialOfTheUserExactlyOnce() {
        assertThatCode(() -> ConnectorConfiguration.requireSafeFormat("Token {credential}")).doesNotThrowAnyException();
        assertThatCode(() -> ConnectorConfiguration.requireSafeFormat("Bearer {credential}")).doesNotThrowAnyException();
        assertThatThrownBy(() -> ConnectorConfiguration.requireSafeFormat("Token one-fixed-pat-for-everybody")).hasMessageContaining("exactly once");
        assertThatThrownBy(() -> ConnectorConfiguration.requireSafeFormat("Token {credential} {credential}")).hasMessageContaining("exactly once");
        assertThatThrownBy(() -> ConnectorConfiguration.requireSafeFormat("Token {credential}\r\nX-Other: 1")).hasMessageContaining("line break");
        assertThatThrownBy(() -> ConnectorConfiguration.requireSafeFormat(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void thePathOfTheForeignServerCannotMoveTheCredentialToAnotherHost() {
        assertThatThrownBy(() -> checkPath("//elsewhere.internal/mcp")).hasMessageContaining("mcp-path");
        assertThatThrownBy(() -> checkPath("http://elsewhere.internal/mcp")).hasMessageContaining("mcp-path");
        assertThatCode(() -> checkPath("/mcp")).doesNotThrowAnyException();
    }

    private static void checkPath(String path) {
        ConnectorProperties.Foreign foreign = new ConnectorProperties.Foreign(URI.create("https://mcp-atlassian.internal:8443"), path,
                "Token {credential}", "", Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), DataSize.ofMegabytes(1), false,
                null);
        ConnectorConfiguration.requireSafeUrl(foreign, new MockEnvironment());
    }
}
