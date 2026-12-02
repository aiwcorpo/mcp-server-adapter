package pl.aiwcorpo.mcp.connector.catalog;

import com.networknt.schema.Schema;
import java.time.Instant;
import java.util.Map;
import pl.aiwcorpo.mcp.connector.foreign.ForeignTool;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the connector built from the lists of one foreign server: the manifest as it is served, and for every published tool what a call needs.
 * Immutable; a new build replaces it as a whole.
 *
 * @param skipped   entries a rule left out, as {@code ConnectorConfigAck.catalog.skipped} reports them
 * @param discovery {@code none}, {@code sent} or {@code withheld_until_approval}
 * @param version   the {@code version} of the manifest: the version the foreign server reported, or what {@link ForeignVersion} makes of it
 */
public record Catalog(Instant builtAt, Map<String, Entry> tools, int skipped, String manifest, String discovery, String version) {

    /** One published tool: the foreign definition as bounded, its hash in the manifest and the compiled schema the arguments are checked against. */
    public record Entry(ForeignTool tool, ObjectNode definition, String definitionHash, Schema arguments) {
    }
}
