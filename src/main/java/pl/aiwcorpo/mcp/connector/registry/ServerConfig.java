package pl.aiwcorpo.mcp.connector.registry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import pl.aiwcorpo.mcp.connector.config.SchemaLimits;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCatalog;
import pl.aiwcorpo.mcp.connector.foreign.ForeignMcpClient;
import pl.aiwcorpo.mcp.connector.headers.HeaderNameRule;
import pl.aiwcorpo.mcp.connector.headers.HeaderTemplate;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.ServerLimits;
import tools.jackson.databind.JsonNode;

/**
 * The configuration of one foreign server as the gateway pushed it, already checked against the contract schema. The only secret in it is
 * {@code discovery.headerValue}: it is never printed, logged or written down, so no {@code toString} here shows it.
 *
 * @param refusedByGateway the {@code addressPolicy.refused} of the push; the process adds its own list
 * @param requestTimeout   the deadline of one exchange with the foreign server
 * @param discovery        null when the server needs no header for the lists
 */
public record ServerConfig(String configId, long revision, String serverId, String system, ForeignUrl url, boolean allowPlainHttp,
                           Approved approved, List<String> refusedByGateway, ServerLimits limits, Duration requestTimeout, Auth auth,
                           Discovery discovery, ForeignCatalog.Selection tools, SchemaLimits schemaLimits) {

    static final int DEFAULT_MAX_CONCURRENT_CALLS = 8;
    static final int DEFAULT_REQUEST_TIMEOUT_MS = 30_000;
    static final long DEFAULT_MAX_RESPONSE_BYTES = 2_097_152L;
    static final int DEFAULT_MAX_RESULT_CHARS = 100_000;

    /** How a call authenticates to the foreign server; {@code none} has no header. */
    public record Auth(String mode, String headerName, String template) {

        public boolean none() {
            return mode.equals("none");
        }
    }

    public record Discovery(String headerName, String headerValue) {

        @Override
        public String toString() {
            return "Discovery[" + headerName + "]";
        }
    }

    /** Reads a document the schema accepted; null when it breaks a rule the schema cannot state (a URL with user info, an entry that is no range, a bad template). */
    static ServerConfig read(JsonNode body) {
        ForeignUrl url = ForeignUrl.parse(body.at("/foreign/url").asString("")).orElse(null);
        boolean allowPlainHttp = body.at("/foreign/allowPlainHttp").asBoolean(false);
        if (url == null || (!url.https() && !allowPlainHttp) || !addressable(url)) {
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
        Auth auth = readAuth(body.path("auth"));
        if (auth == null) {
            return null;
        }
        Discovery discovery = null;
        if (body.has("discovery")) {
            String name = body.at("/discovery/headerName").asString("");
            if (!HeaderNameRule.allowedForForeign(name)) {
                return null;
            }
            discovery = new Discovery(name, body.at("/discovery/headerValue").asString(""));
        }
        JsonNode limits = body.path("limits");
        ServerLimits serverLimits = new ServerLimits(limits.path("maxConcurrentCalls").asInt(DEFAULT_MAX_CONCURRENT_CALLS),
                limits.path("maxResponseBytes").asLong(DEFAULT_MAX_RESPONSE_BYTES));
        Duration requestTimeout = Duration.ofMillis(limits.path("requestTimeoutMs").asInt(DEFAULT_REQUEST_TIMEOUT_MS));
        JsonNode selection = body.path("tools");
        List<String> include = null;
        if (selection.path("include").isArray()) {
            include = new ArrayList<>();
            for (JsonNode name : selection.get("include")) {
                include.add(name.asString());
            }
        }
        ForeignCatalog.Selection tools = new ForeignCatalog.Selection(include, selection.path("stripPrefix").asString(""));
        return new ServerConfig(body.get("configId").asString(), body.get("revision").asLong(), body.get("serverId").asString(),
                body.get("system").asString(), url, allowPlainHttp, approved, refused, serverLimits, requestTimeout, auth, discovery, tools,
                schemaLimits(body.path("schemaLimits"), limits.path("maxResultChars").asInt(DEFAULT_MAX_RESULT_CHARS)));
    }

    /**
     * Whether the catalog built for this configuration is still the catalog of the offered one: everything that goes into the entries and their
     * hashes is equal, and the approval only appears or stays (a changed approval is a change of trust, so its catalog is built again from nothing).
     */
    public boolean sameCatalogInputs(ServerConfig other) {
        return (approved == null || approved.equals(other.approved)) && url.equals(other.url) && tools.equals(other.tools) && schemaLimits.equals(other.schemaLimits) && auth.equals(other.auth)
                && system.equals(other.system);
    }

    /**
     * Whether a call may carry a credential to this server: the connection is approved and the approval fits the scheme. Without an approval the
     * client trusts any certificate, and an http address with a {@code ca} or {@code pinned} approval would send the credential in the clear.
     */
    public boolean connectionUsable() {
        if (approved == null) {
            return false;
        }
        return url.https() ? !approved.mode().equals("plain") : approved.mode().equals("plain");
    }

    private static boolean addressable(ForeignUrl url) {
        try {
            ForeignMcpClient.endpoint(url);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Auth readAuth(JsonNode node) {
        String mode = node.path("mode").asString("");
        if (mode.equals("none")) {
            return new Auth(mode, null, null);
        }
        String name = node.at("/header/name").asString("");
        String template = node.at("/header/template").asString("");
        if (!HeaderNameRule.allowedForForeign(name) || !HeaderTemplate.valid(template)) {
            return null;
        }
        return new Auth(mode, name, template);
    }

    /** The defaults are those of adapter 2.x, so the same foreign server gives the same schemas and the same hashes. */
    private static SchemaLimits schemaLimits(JsonNode node, int maxResultChars) {
        Map<String, Integer> byProperty = new HashMap<>();
        node.path("stringMaxLengthByProperty").properties().forEach(entry -> byProperty.put(entry.getKey(), entry.getValue().asInt()));
        return new SchemaLimits(node.path("stringMaxLength").asInt(4096), Map.copyOf(byProperty), node.path("arrayMaxItems").asInt(100),
                node.path("numberMinimum").asLong(-2147483648L), node.path("numberMaximum").asLong(2147483647L),
                node.path("descriptionMaxLength").asInt(2000), node.path("propertyDescriptionMaxLength").asInt(1000),
                node.path("enumValueMaxLength").asInt(256), node.path("schemaMaxNodes").asInt(2000), maxResultChars);
    }

    @Override
    public String toString() {
        return "ServerConfig[" + serverId + " revision " + revision + "]";
    }
}
