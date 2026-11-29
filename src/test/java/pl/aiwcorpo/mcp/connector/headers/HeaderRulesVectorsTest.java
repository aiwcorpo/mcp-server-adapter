package pl.aiwcorpo.mcp.connector.headers;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import tools.jackson.databind.JsonNode;

class HeaderRulesVectorsTest {

    static Stream<Vector> templates() {
        return ContractVectors.in("header-template").stream();
    }

    static Stream<Vector> names() {
        return ContractVectors.in("header-name").stream().filter(vector -> !vector.input().get("use").asString().equals("jwt-header"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("templates")
    void theTemplateAndItsRenderingFollowTheContract(Vector vector) {
        JsonNode input = vector.input();
        if (vector.kind().equals("template")) {
            assertThat(HeaderTemplate.valid(input.get("template").asString())).isEqualTo(vector.expected().get("valid").asBoolean());
        } else {
            Optional<String> value = HeaderTemplate.render(input.get("template").asString(), input.path("scheme").asString(""),
                    input.get("credential").asString());
            if (vector.expected().path("refused").asBoolean(false)) {
                assertThat(value).isEmpty();
            } else {
                assertThat(value).contains(vector.expected().get("value").asString());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("names")
    void theNamesOfTheForeignHeadersFollowTheContract(Vector vector) {
        assertThat(HeaderNameRule.allowedForForeign(vector.input().get("name").asString())).isEqualTo(vector.expected().get("allowed").asBoolean());
    }
}
