package pl.aiwcorpo.mcp.connector.foreign;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import pl.aiwcorpo.mcp.connector.Fixtures;
import pl.aiwcorpo.mcp.connector.config.SchemaLimits;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The tools part of the catalog vectors: which tools are published and how many are skipped. Resources, templates and prompts are not served
 * yet, so what a vector says about them is not checked here.
 */
class ForeignCatalogVectorsTest {

    static Stream<Vector> vectors() {
        return ContractVectors.in("foreign-catalog").stream();
    }

    static Stream<Vector> hints() {
        return ContractVectors.in("risk-hint").stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    void theToolsPublishedAndSkippedFollowTheContract(Vector vector) {
        JsonNode lists = vector.input().get("lists");
        JsonNode config = vector.input().get("config");
        List<ObjectNode> tools = new ArrayList<>();
        Set<String> listedNames = new HashSet<>();
        lists.path("tools").forEach(tool -> {
            tools.add((ObjectNode) tool);
            listedNames.add(tool.get("name").asString());
        });
        List<String> include = null;
        if (config.at("/tools/include").isArray()) {
            include = new ArrayList<>();
            for (JsonNode name : config.at("/tools/include")) {
                include.add(name.asString());
            }
        }
        SchemaLimits defaults = Fixtures.limits();
        SchemaLimits limits = new SchemaLimits(4096, java.util.Map.of(), 100, -2147483648L, 2147483647L, 2000, 1000, 256,
                config.at("/schemaLimits/schemaMaxNodes").asInt(2000), defaults.resultMaxChars());

        ForeignCatalog.Built built = ForeignCatalog.build(tools, new ForeignCatalog.Selection(include, config.at("/tools/stripPrefix").asString("")), limits);

        List<String> published = new ArrayList<>();
        built.tools().forEach(tool -> published.add(tool.name()));
        List<String> expected = new ArrayList<>();
        vector.expected().at("/entries/tools").forEach(name -> expected.add(name.asString()));
        assertThat(published).containsExactlyInAnyOrderElementsOf(expected);
        long expectedSkips = 0;
        for (JsonNode name : vector.expected().get("skippedNames")) {
            if (listedNames.contains(name.asString())) {
                expectedSkips++;
            }
        }
        assertThat(built.skipped()).isEqualTo((int) expectedSkips);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("hints")
    void theRiskHintFollowsTheContract(Vector vector) {
        JsonNode annotations = vector.input().get("annotations");

        String hint = ForeignCatalog.riskHint(annotations, vector.input().get("name").asString());

        assertThat(hint).isEqualTo(vector.expected().get("riskHint").asString());
        assertThat(pl.aiwcorpo.mcp.manifest.RiskHint.annotationsFor(hint).get("destructiveHint"))
                .isEqualTo(vector.expected().at("/annotations/destructiveHint").asBoolean());
    }
}
