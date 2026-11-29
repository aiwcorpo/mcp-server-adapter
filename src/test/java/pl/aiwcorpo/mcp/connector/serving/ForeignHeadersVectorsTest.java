package pl.aiwcorpo.mcp.connector.serving;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException;
import pl.aiwcorpo.mcp.connector.registry.ServerConfig;
import pl.aiwcorpo.mcp.platform.security.BackendCredential;
import tools.jackson.databind.JsonNode;

/**
 * The headers of a call to a foreign server as the contract writes them down: nothing of the request of the gateway is forwarded, only the header
 * of the template. The protocol headers (Content-Type, Accept) are the client's and are checked with its tests; the lists with the discovery
 * header are checked in the serving test, where a catalog is built against a stub that insists on it.
 */
class ForeignHeadersVectorsTest {

    static Stream<Vector> calls() {
        return ContractVectors.in("connector-foreign").stream()
                .filter(vector -> vector.kind().equals("headers") && vector.input().get("kind").asString().equals("call"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("calls")
    void aCallCarriesOnlyTheHeaderOfTheTemplate(Vector vector) {
        JsonNode auth = vector.input().at("/config/auth");
        ServerConfig.Auth config = new ServerConfig.Auth(auth.get("mode").asString(), auth.at("/header/name").asString(null),
                auth.at("/header/template").asString(null));
        Optional<BackendCredential> credential = credentialOf(vector.input().at("/incoming"));
        ForeignAuthentication authentication = ForeignAuthentication.standard();
        ServerConfig server = org.mockito.Mockito.mock(ServerConfig.class);
        org.mockito.Mockito.when(server.auth()).thenReturn(config);
        org.mockito.Mockito.when(server.system()).thenReturn("wiki");

        if (vector.expected().path("refused").asBoolean(false)) {
            assertThatThrownBy(() -> authentication.headers(server, credential)).isInstanceOfSatisfying(ForeignCallException.class,
                    refusal -> assertThat(refusal.reason().label()).isEqualTo(vector.expected().get("auditReason").asString()));
            return;
        }
        Map<String, String> sent = authentication.headers(server, credential);
        JsonNode expected = vector.expected().get("headers");
        sent.forEach((name, value) -> assertThat(expected.path(name).asString(null)).isEqualTo(value));
        expected.propertyNames().forEach(name -> {
            if (!name.equals("Content-Type") && !name.equals("Accept")) {
                assertThat(sent).containsKey(name);
            }
        });
        assertThat(sent.keySet()).noneMatch(name -> name.toLowerCase().startsWith("x-mcp-") || name.equalsIgnoreCase("cookie"));
    }

    private static Optional<BackendCredential> credentialOf(JsonNode incoming) {
        String header = incoming.path("X-MCP-Credential").asString(null);
        if (header == null) {
            return Optional.empty();
        }
        String scheme = header.substring(0, header.indexOf(' '));
        String value = header.substring(header.indexOf(' ') + 1);
        BackendCredential.Type type = BackendCredential.Type.fromWireName(incoming.get("X-MCP-Credential-Type").asString()).orElseThrow();
        return Optional.of(new BackendCredential(BackendCredential.Scheme.fromWireName(scheme).orElseThrow(), value, type));
    }

    @org.junit.jupiter.api.Test
    void aModeNobodyRegisteredIsRefusedNotSentWithoutAHeader() {
        ServerConfig server = org.mockito.Mockito.mock(ServerConfig.class);
        org.mockito.Mockito.when(server.auth()).thenReturn(new ServerConfig.Auth("user-oauth", "Authorization", "Bearer {credential}"));

        assertThatThrownBy(() -> new ForeignAuthentication(java.util.List.of()).headers(server, Optional.empty()))
                .isInstanceOfSatisfying(ForeignCallException.class, refusal -> {
                    assertThat(refusal.kind()).isEqualTo(ForeignCallException.Kind.INTERNAL);
                    assertThat(refusal.reason().label()).isEqualTo("auth_mode_unsupported");
                });
    }
}
