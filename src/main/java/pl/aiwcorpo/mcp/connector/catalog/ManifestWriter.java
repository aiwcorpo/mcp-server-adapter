package pl.aiwcorpo.mcp.connector.catalog;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCatalog;
import pl.aiwcorpo.mcp.connector.foreign.ForeignTool;
import pl.aiwcorpo.mcp.connector.registry.ServerConfig;
import pl.aiwcorpo.mcp.manifest.DefinitionHash;
import pl.aiwcorpo.mcp.manifest.ManifestRules;
import pl.aiwcorpo.mcp.manifest.RiskHint;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the manifest of a foreign server from what the catalog kept: {@code source: adapter}, no risk and no action (the administrator classifies
 * at approval), {@code resourceRefs} empty, the annotations from the risk hint and a hash over the definition and the fields of the server. The
 * manifest is checked against the rules of the contract before it is served; a violation is a bug here, not a reason to serve it.
 */
public final class ManifestWriter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SchemaRegistry ARGUMENT_SCHEMAS = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private ManifestWriter() {
    }

    /**
     * @param serverVersion {@code serverInfo.version} of the foreign server, null when it is not known; see {@link ForeignVersion}
     * @throws IllegalStateException when the manifest breaks a rule of the contract
     */
    public static Catalog write(ServerConfig config, ForeignCatalog.Built built, String serverVersion, String contractsVersion, Instant builtAt,
                                String discovery) {
        ObjectNode credential = JSON.createObjectNode();
        ArrayNode accepted = credential.put("required", !config.auth().none()).putArray("acceptedTypes");
        if (!config.auth().none()) {
            accepted.add(config.auth().mode());
        }
        ObjectNode manifest = JSON.createObjectNode();
        manifest.put("serverId", config.serverId());
        String version = ForeignVersion.of(serverVersion);
        manifest.put("version", version);
        manifest.put("contractsVersion", contractsVersion);
        manifest.put("system", config.system());
        manifest.put("source", "adapter");
        manifest.set("credential", credential);
        manifest.putArray("resourceTypes");
        ArrayNode tools = manifest.putArray("tools");
        Map<String, Catalog.Entry> entries = new LinkedHashMap<>();
        for (ForeignTool tool : sorted(built.tools())) {
            ObjectNode definition = JSON.createObjectNode();
            definition.put("name", tool.name());
            definition.put("title", tool.title());
            definition.put("description", tool.description());
            definition.set("inputSchema", tool.inputSchema());
            definition.set("annotations", JSON.valueToTree(RiskHint.annotationsFor(tool.riskHint())));
            ObjectNode entry = JSON.createObjectNode();
            entry.put("name", tool.name());
            entry.putArray("resourceRefs");
            entry.set("definition", definition);
            String hash = DefinitionHash.compute(definition.toString(), entry.toString(), config.system(), credential.toString());
            entry.put("definitionHash", hash);
            tools.add(entry);
            entries.put(tool.name(), new Catalog.Entry(tool, definition, hash, compile(tool)));
        }
        List<String> violations = ManifestRules.violations(manifest.toString());
        if (!violations.isEmpty()) {
            throw new IllegalStateException("the manifest of " + config.serverId() + " breaks " + violations);
        }
        return new Catalog(builtAt, Map.copyOf(entries), built.skipped(), manifest.toString(), discovery, version);
    }

    private static List<ForeignTool> sorted(List<ForeignTool> tools) {
        return tools.stream().sorted(java.util.Comparator.comparing(ForeignTool::name)).toList();
    }

    private static Schema compile(ForeignTool tool) {
        Schema schema = ARGUMENT_SCHEMAS.getSchema(tool.inputSchema().toString());
        schema.initializeValidators();
        return schema;
    }
}
