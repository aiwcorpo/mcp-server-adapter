package pl.aiwcorpo.mcp.connector.foreign;

import tools.jackson.databind.node.ObjectNode;

/**
 * A tool of the foreign server as the connector publishes it.
 *
 * @param name        the name the platform sees (the foreign name without the configured prefix)
 * @param foreignName the name the foreign server knows
 * @param inputSchema the bounded schema ({@link pl.aiwcorpo.mcp.connector.schema.SchemaTightener}), not the foreign one
 * @param riskHint    {@code READ_ONLY}, {@code UPDATE} or {@code DESTRUCTIVE} from the annotations and the name; only a hint for the
 *                    administrator and for the audit line, the classification of the administrator is the one that counts
 */
public record ForeignTool(String name, String foreignName, String title, String description, ObjectNode inputSchema, String riskHint) {
}
