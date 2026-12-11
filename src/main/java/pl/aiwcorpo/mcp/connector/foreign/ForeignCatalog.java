package pl.aiwcorpo.mcp.connector.foreign;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.config.SchemaLimits;
import pl.aiwcorpo.mcp.connector.schema.SchemaTightener;
import pl.aiwcorpo.mcp.manifest.RiskHint;
import pl.aiwcorpo.mcp.platform.text.TextHygiene;
import pl.aiwcorpo.mcp.platform.text.UntrustedText;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Decides which tools of the foreign server go into the manifest. A tool whose schema cannot be bounded, whose name the contract does not
 * allow, that shares its local name with another one or that declares {@code confirmation_code} is left out, counted and logged; the connector
 * never publishes a tool it cannot validate the arguments of. A tool left out by the selection {@code include} is not a skip.
 */
public final class ForeignCatalog {

    private static final Logger LOG = LoggerFactory.getLogger(ForeignCatalog.class);
    private static final ObjectMapper HINT_READER = new ObjectMapper();
    private static final Pattern TOOL_NAME = Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
    private static final int MAX_NAME = 64;
    private static final int MAX_TITLE = 100;
    private static final String CONFIRMATION_CODE_REASON = "declares confirmation_code, which belongs to the gateway";

    private ForeignCatalog() {
    }

    /**
     * @param include     foreign names that are published; null publishes everything that can be bounded, an empty list nothing
     * @param stripPrefix removed from the foreign name when it starts with it
     */
    public record Selection(Set<String> include, String stripPrefix) {

        public Selection(List<String> include, String stripPrefix) {
            this(include == null ? null : Set.copyOf(include), stripPrefix == null ? "" : stripPrefix);
        }
    }

    /** @param skipped how many entries a rule left out, which {@code ConnectorConfigAck.catalog.skipped} reports */
    public record Built(List<ForeignTool> tools, int skipped) {
    }

    public static Built build(List<ObjectNode> listed, Selection selection, SchemaLimits limits) {
        SchemaTightener tightener = new SchemaTightener(limits);
        record Candidate(ObjectNode tool, String foreignName, String name) {
        }
        List<Candidate> selected = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        for (ObjectNode tool : listed) {
            String foreignName = tool.path("name").asString("");
            if (selection.include() != null && !selection.include().contains(foreignName)) {
                continue;
            }
            String prefix = selection.stripPrefix();
            String name = !prefix.isEmpty() && foreignName.startsWith(prefix) ? foreignName.substring(prefix.length()) : foreignName;
            selected.add(new Candidate(tool, foreignName, name));
            counts.merge(name, 1, Integer::sum);
        }
        List<ForeignTool> tools = new ArrayList<>();
        int skippedCount = 0;
        for (Candidate candidate : selected) {
            String reason = skipReason(candidate.tool(), candidate.name(), counts.get(candidate.name()) > 1);
            SchemaTightener.Result schema = null;
            if (reason == null) {
                schema = tightener.tighten(candidate.tool().get("inputSchema"));
                if (schema.schema().isEmpty()) {
                    reason = String.join("; ", schema.problems());
                } else if (schema.schema().get().path("properties").has("confirmation_code")) {
                    // Flattening a $ref or a one-branch union can surface a property the raw schema did not show.
                    reason = CONFIRMATION_CODE_REASON;
                }
            }
            if (reason != null) {
                skippedCount++;
                skipped(candidate.foreignName(), reason);
                continue;
            }
            JsonNode annotations = candidate.tool().get("annotations");
            String title = titleOf(candidate.tool(), annotations, candidate.name());
            String description = descriptionOf(candidate.tool(), title, limits.descriptionMaxLength());
            tools.add(new ForeignTool(candidate.name(), candidate.foreignName(), title, description, schema.schema().get(),
                    riskHint(annotations, candidate.name())));
        }
        LOG.info("event=foreign_catalog_tools listed={} published={} skipped={}", listed.size(), tools.size(), skippedCount);
        return new Built(List.copyOf(tools), skippedCount);
    }

    private static String skipReason(ObjectNode tool, String name, boolean collides) {
        if (tool.path("inputSchema").path("properties").has("confirmation_code")) {
            return CONFIRMATION_CODE_REASON;
        }
        for (String combinator : List.of("anyOf", "oneOf", "allOf", "not", "if", "then", "else")) {
            if (tool.path("inputSchema").has(combinator)) {
                return "the schema is a " + combinator + " at its root, which cannot be bounded";
            }
        }
        if (name.length() > MAX_NAME || !TOOL_NAME.matcher(name).matches() || name.contains("__")) {
            return "the name is not a snake_case tool name of the contract";
        }
        return collides ? "two tools get the name " + name : null;
    }

    static String riskHint(JsonNode annotations, String name) {
        try {
            com.fasterxml.jackson.databind.JsonNode legacy = annotations == null || !annotations.isObject() ? null
                    : HINT_READER.readTree(annotations.toString());
            return RiskHint.of(legacy, name);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return RiskHint.of(null, name);
        }
    }

    private static String titleOf(ObjectNode tool, JsonNode annotations, String name) {
        for (String candidate : new String[] {tool.path("title").asString(""),
                annotations == null ? "" : annotations.path("title").asString("")}) {
            String text = candidate.strip();
            if (!text.isEmpty() && text.length() <= MAX_TITLE && TextHygiene.firstProblem(text, true) == null) {
                return text;
            }
        }
        return name;
    }

    /**
     * The description is text of the foreign server that is shown to the model. It is cleaned of control and invisible characters and cut;
     * the gateway pins the result by its hash, so an administrator approves the words the model will read.
     */
    private static String descriptionOf(ObjectNode tool, String title, int maxLength) {
        String raw = tool.path("description").asString("");
        String cut = UntrustedText.cut(TextHygiene.normalize(raw), maxLength).strip();
        return cut.isEmpty() ? title : cut;
    }

    private static void skipped(String name, String reason) {
        LOG.warn("event=foreign_tool_skipped tool=\"{}\" reason=\"{}\"", name.replaceAll("[^A-Za-z0-9_.-]", "?"),
                reason.replaceAll("[^\\x20-\\x7E]", "?").replace('"', '\''));
    }
}
