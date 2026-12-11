package pl.aiwcorpo.mcp.connector.serving;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import pl.aiwcorpo.mcp.connector.catalog.Catalog;
import pl.aiwcorpo.mcp.connector.registry.ConnectorServerRegistry;
import pl.aiwcorpo.mcp.connector.registry.ServerRuntime;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import pl.aiwcorpo.mcp.platform.auth.InternalJwtFilter;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP endpoint of every foreign server, {@code /s/<serverId>/mcp}. The starter has verified the token, answered {@code 409 config_missing},
 * {@code 503 connection_not_approved} and {@code 409 policy_data_stale} by the time a request gets here, and has set the {@code serverId} the token
 * was checked for as a request attribute: the path variable is never read, so no spelling of the path can name another server.
 *
 * <p>The endpoint is stateless: it answers {@code initialize} without opening a session, lists the tools from the catalog and forwards a
 * {@code tools/call} to the foreign server. Resources, prompts and everything else answer {@code -32601}.
 */
@RestController
final class ConnectorMcpController {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectorMcpController.class);
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final String LATEST_PROTOCOL = "2025-06-18";
    private static final Set<String> PROTOCOLS = Set.of("2025-06-18", "2025-03-26", "2024-11-05");

    private final ConnectorServerRegistry registry;
    private final ToolCalls tools;
    private final String version;

    ConnectorMcpController(ConnectorServerRegistry registry, ToolCalls tools,
                           @Value("${aiwcorpo.mcp.platform.manifest.version}") String version) {
        this.registry = registry;
        this.tools = tools;
        this.version = version;
    }

    @PostMapping("/s/{serverId}/mcp")
    ResponseEntity<String> post(@PathVariable String serverId, @RequestBody byte[] body, HttpServletRequest request) {
        String verified = request.getAttribute(InternalJwtFilter.SERVER_ID_ATTRIBUTE) instanceof String id ? id : null;
        Optional<ServerRuntime> runtime = verified == null ? Optional.empty() : registry.runtime(verified);
        if (runtime.isEmpty()) {
            return json(HttpStatus.CONFLICT, "{\"error\":\"config_missing\",\"serverId\":\"" + (verified == null ? "" : verified) + "\"}");
        }
        JsonNode message;
        try {
            message = JSON.readTree(body);
        } catch (RuntimeException e) {
            return rpcError(null, -32700, "Parse error");
        }
        if (message == null || !message.isObject()) {
            return rpcError(null, -32600, "Invalid Request");
        }
        JsonNode id = message.get("id");
        String method = message.path("method").asString("");
        if (method.isEmpty() || id == null || id.isNull()) {
            return ResponseEntity.accepted().build();
        }
        JsonNode params = message.path("params");
        try {
            return switch (method) {
                case "initialize" -> result(id, initialize(params));
                case "ping" -> result(id, JSON.createObjectNode());
                case "tools/list" -> listTools(id, runtime.get());
                case "tools/call" -> call(id, runtime.get(), params);
                default -> rpcError(id, -32601, "Method not found");
            };
        } catch (ToolCalls.ProtocolError e) {
            return rpcError(id, e.code, e.getMessage());
        }
    }

    @RequestMapping(path = "/s/{serverId}/mcp", method = {RequestMethod.GET, RequestMethod.DELETE})
    ResponseEntity<Void> notStreamed() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").build();
    }

    private ObjectNode initialize(JsonNode params) {
        String asked = params.path("protocolVersion").asString("");
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", PROTOCOLS.contains(asked) ? asked : LATEST_PROTOCOL);
        result.putObject("capabilities").putObject("tools").put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "mcp-connector");
        info.put("version", version);
        return result;
    }

    private ResponseEntity<String> listTools(JsonNode id, ServerRuntime runtime) {
        Catalog catalog = runtime.catalog();
        if (catalog == null) {
            return json(HttpStatus.SERVICE_UNAVAILABLE, "{\"error\":\"catalog_pending\"}");
        }
        ObjectNode result = JSON.createObjectNode();
        ArrayNode list = result.putArray("tools");
        catalog.tools().values().stream().sorted(Comparator.comparing(entry -> entry.tool().name())).forEach(entry -> list.add(entry.definition()));
        return result(id, result);
    }

    private ResponseEntity<String> call(JsonNode id, ServerRuntime runtime, JsonNode params) {
        String name = params.path("name").asString("");
        JsonNode arguments = params.path("arguments");
        if (name.isEmpty() || (!arguments.isMissingNode() && !arguments.isObject())) {
            throw new ToolCalls.ProtocolError(-32602, "Invalid params");
        }
        Optional<CallerContext> caller = CallerContext.current();
        if (caller.isEmpty()) {
            LOG.error("event=tool_call_without_caller serverId={}", runtime.config().serverId());
            return json(HttpStatus.UNAUTHORIZED, "{\"error\":\"unauthenticated\"}");
        }
        return result(id, tools.call(runtime, name, arguments.isMissingNode() ? JSON.createObjectNode() : arguments, caller.get()));
    }

    private static ResponseEntity<String> result(JsonNode id, JsonNode result) {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", id);
        envelope.set("result", result);
        return json(HttpStatus.OK, envelope.toString());
    }

    private static ResponseEntity<String> rpcError(JsonNode id, int code, String message) {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (id == null) {
            envelope.putNull("id");
        } else {
            envelope.set("id", id);
        }
        ObjectNode error = envelope.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return json(HttpStatus.OK, envelope.toString());
    }

    private static ResponseEntity<String> json(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
