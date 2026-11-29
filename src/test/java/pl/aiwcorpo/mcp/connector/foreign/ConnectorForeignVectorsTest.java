package pl.aiwcorpo.mcp.connector.foreign;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import tools.jackson.databind.JsonNode;

/** The decisions of the connection to a foreign server that the contract writes down as vectors; the headers are in the serving tests. */
class ConnectorForeignVectorsTest {

    static Stream<Vector> paging() {
        return ContractVectors.in("connector-foreign").stream().filter(vector -> vector.kind().equals("paging"));
    }

    static Stream<Vector> redirects() {
        return ContractVectors.in("connector-foreign").stream().filter(vector -> vector.kind().equals("redirect"));
    }

    static Stream<Vector> serverRequests() {
        return ContractVectors.in("connector-foreign").stream().filter(vector -> vector.kind().equals("serverRequest"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("paging")
    void aListIsCutAtTwentyPagesAndFiveHundredEntries(Vector vector) {
        JsonNode input = vector.input();
        ForeignMcpClient.Paging decision = ForeignMcpClient.paging(input.get("pages").asInt(), input.get("entries").asInt(),
                input.path("nextCursor").asString(null));

        JsonNode expected = vector.expected();
        assertThat(decision == ForeignMcpClient.Paging.CONTINUE).isEqualTo(expected.get("continue").asBoolean());
        if (expected.has("capped")) {
            assertThat(decision).isEqualTo(expected.get("capped").asString().equals("pages") ? ForeignMcpClient.Paging.CAPPED_PAGES
                    : ForeignMcpClient.Paging.CAPPED_ENTRIES);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("redirects")
    void aRedirectIsAnErrorAndNeverFollowed(Vector vector) {
        var refusal = ForeignMcpClient.refusalFor(vector.input().get("status").asInt());
        assertThat(vector.expected().get("follow").asBoolean()).isFalse();
        if (vector.expected().get("outcome").asString().equals("proceed")) {
            assertThat(refusal).isEmpty();
        } else {
            assertThat(refusal).hasValueSatisfying(error -> assertThat(error.reason()).isEqualTo(ForeignCallException.Reason.HTTP_REDIRECT));
            assertThat(vector.expected().get("reason").asString()).isEqualTo("redirect_refused");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("serverRequests")
    void aRequestOfTheForeignServerIsAnsweredWithMethodNotFoundAndANotificationIgnored(Vector vector) {
        JsonNode input = vector.input();
        boolean notification = input.path("notification").asBoolean(false);
        JsonNode message = ContractVectorsJson.parse(notification ? "{\"jsonrpc\":\"2.0\",\"method\":\"" + input.get("method").asString() + "\"}"
                : "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"" + input.get("method").asString() + "\"}");

        assertThat(ForeignMcpClient.isServerRequest(message)).isEqualTo(!notification);
        if (notification) {
            assertThat(vector.expected().get("ignored").asBoolean()).isTrue();
        } else {
            JsonNode reply = ForeignMcpClient.methodNotFound(message.get("id"));
            assertThat(reply.at("/error/code").asInt()).isEqualTo(vector.expected().at("/reply/error/code").asInt());
            assertThat(reply.at("/error/message").asString()).isEqualTo(vector.expected().at("/reply/error/message").asString());
            assertThat(reply.get("id").asInt()).isEqualTo(5);
        }
    }

    private static final class ContractVectorsJson {

        static JsonNode parse(String json) {
            return pl.aiwcorpo.mcp.connector.Fixtures.tree(json);
        }
    }
}
