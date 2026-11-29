package pl.aiwcorpo.mcp.connector.registry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.ServerLimits;
import tools.jackson.databind.JsonNode;

/**
 * The configuration of one foreign server as the gateway pushed it, already checked against the contract schema. {@code raw} is kept for
 * the catalog builder and holds {@code discovery.headerValue}, the one secret: it is never printed, logged or written down, so this record has
 * no {@code toString} that shows it.
 */
record ServerConfig(String configId, long revision, String serverId, String system, ForeignUrl url, boolean allowPlainHttp,
                    Approved approved, List<String> refusedByGateway, ServerLimits limits, Duration requestTimeout, boolean hasDiscovery,
                    JsonNode raw) {

    static final int DEFAULT_MAX_CONCURRENT_CALLS = 8;
    static final int DEFAULT_REQUEST_TIMEOUT_MS = 30_000;
    static final long DEFAULT_MAX_RESPONSE_BYTES = 2_097_152L;

    /** Reads a document the schema accepted; null when it breaks a rule the schema cannot state (a URL with user info, an entry that is no range). */
    static ServerConfig read(JsonNode body) {
        ForeignUrl url = ForeignUrl.parse(body.at("/foreign/url").asString("")).orElse(null);
        boolean allowPlainHttp = body.at("/foreign/allowPlainHttp").asBoolean(false);
        if (url == null || (!url.https() && !allowPlainHttp)) {
            return null;
        }
        List<String> refused = new ArrayList<>();
        for (JsonNode entry : body.at("/addressPolicy/refused")) {
            if (!AddressRule.isRange(entry.asString(""))) {
                return null;
            }
            refused.add(entry.asString());
        }
        JsonNode approvedNode = body.at("/foreign/tls/approved");
        Approved approved = approvedNode.isObject()
                ? new Approved(approvedNode.get("mode").asString(), approvedNode.path("fingerprint").isString() ? approvedNode.get("fingerprint").asString() : null)
                : null;
        if (approved != null && approved.mode().equals("pinned") && approved.fingerprint() == null) {
            return null;
        }
        JsonNode limits = body.path("limits");
        ServerLimits serverLimits = new ServerLimits(limits.path("maxConcurrentCalls").asInt(DEFAULT_MAX_CONCURRENT_CALLS),
                limits.path("maxResponseBytes").asLong(DEFAULT_MAX_RESPONSE_BYTES));
        Duration requestTimeout = Duration.ofMillis(limits.path("requestTimeoutMs").asInt(DEFAULT_REQUEST_TIMEOUT_MS));
        return new ServerConfig(body.get("configId").asString(), body.get("revision").asLong(), body.get("serverId").asString(),
                body.get("system").asString(), url, allowPlainHttp, approved, refused, serverLimits, requestTimeout,
                body.has("discovery"), body);
    }

    @Override
    public String toString() {
        return "ServerConfig[" + serverId + " revision " + revision + "]";
    }
}
