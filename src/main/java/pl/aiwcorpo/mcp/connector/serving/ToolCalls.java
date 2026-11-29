package pl.aiwcorpo.mcp.connector.serving;

import com.networknt.schema.Error;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.catalog.Catalog;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Kind;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Reason;
import pl.aiwcorpo.mcp.connector.registry.ServerConfig;
import pl.aiwcorpo.mcp.connector.registry.ServerRuntime;
import pl.aiwcorpo.mcp.manifest.PolicyDataGate;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import pl.aiwcorpo.mcp.platform.connector.ConnectorAdmission;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.error.McpErrorMapper;
import pl.aiwcorpo.mcp.platform.error.McpErrorMapper.SafeError;
import pl.aiwcorpo.mcp.platform.error.ToolErrorCode;
import pl.aiwcorpo.mcp.platform.guard.RiskLevel;
import pl.aiwcorpo.mcp.platform.observability.AuditLogger;
import pl.aiwcorpo.mcp.platform.security.BackendCredential;
import pl.aiwcorpo.mcp.platform.security.CredentialContext;
import pl.aiwcorpo.mcp.platform.security.CredentialRequiredException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One {@code tools/call} for a foreign server, in the order the contract fixes: the client check against the policy data, the tool in the
 * catalog, the arguments against the bounded schema, the header of the authentication, a place for the server (and for the process), the address
 * rule, the call. Whatever fails before the foreign server is reached never reaches it; whatever fails after is one of a few fixed answers.
 */
final class ToolCalls {

    private static final Logger LOG = LoggerFactory.getLogger(ToolCalls.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String UNAVAILABLE_TEXT = "The backend system is not available right now. Try again later.";
    private static final String GENERIC_TEXT = "The tool could not complete the request.";
    private static final String DENIED_TEXT = "Not authorized for this operation.";

    /** The request is not one a tool can answer: JSON-RPC error with this code. */
    static final class ProtocolError extends RuntimeException {

        final int code;

        ProtocolError(int code, String message) {
            super(message, null, false, false);
            this.code = code;
        }
    }

    private final ConnectorAdmission admission;
    private final ConnectorPolicyData policyData;
    private final ForeignAuthentication authentication;
    private final McpErrorMapper errors;
    private final ForeignFailures failures;
    private final String auditLoggerName;
    private final Map<String, AuditLogger> audits = new ConcurrentHashMap<>();

    ToolCalls(ConnectorAdmission admission, ConnectorPolicyData policyData, ForeignAuthentication authentication, McpErrorMapper errors,
              ForeignFailures failures, String auditLoggerName) {
        this.admission = admission;
        this.policyData = policyData;
        this.authentication = authentication;
        this.errors = errors;
        this.failures = failures;
        this.auditLoggerName = auditLoggerName;
    }

    /** @return the MCP result of the call, with {@code isError} when the tool failed */
    ObjectNode call(ServerRuntime runtime, String toolName, JsonNode arguments, CallerContext caller) {
        ServerConfig config = runtime.config();
        AuditLogger audit = audits.computeIfAbsent(config.serverId(), id -> new AuditLogger(auditLoggerName, id));
        long started = System.nanoTime();
        long argsLength = arguments.toString().getBytes(StandardCharsets.UTF_8).length;
        Catalog catalog = runtime.catalog();
        Catalog.Entry entry = catalog == null ? null : catalog.tools().get(toolName);
        if (catalog != null && entry == null) {
            throw new ProtocolError(-32602, "Unknown tool");
        }
        RiskLevel risk = entry == null ? null : RiskLevel.valueOf(entry.tool().riskHint());
        String credentialType = CredentialContext.typeHeader().orElse(null);
        SafeError failure = null;
        ObjectNode result = null;
        try {
            if (entry == null) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.UNREACHABLE);
            }
            PolicyDataGate.ClientDecision gate = policyData.decide(config.serverId(), true,
                    caller.policyRevision() > 0 ? OptionalLong.of(caller.policyRevision()) : OptionalLong.empty(), "tools/call",
                    caller.client(), Optional.ofNullable(caller.principalType()));
            if (!gate.allowed()) {
                audit.policyDenied(caller, toolName, risk, null, null, null, "policy_forbid", caller.policyRevision(),
                        ToolErrorCode.ACCESS_DENIED.code());
                return error(new SafeError(ToolErrorCode.ACCESS_DENIED.code(), DENIED_TEXT));
            }
            if (!config.connectionUsable()) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.CONNECTION_NOT_APPROVED);
            }
            List<Error> violations = entry.arguments().validate(arguments);
            if (!violations.isEmpty()) {
                throw new IllegalArgumentException("the arguments do not fit the schema");
            }
            Map<String, String> headers = authentication.headers(config, CredentialContext.current());
            try (ConnectorAdmission.Permit ignored = permit(runtime, caller, toolName, risk, argsLength, audit)) {
                if (!runtime.addressAllowed()) {
                    throw new ForeignCallException(Kind.UNAVAILABLE, Reason.ADDRESS_REFUSED);
                }
                JsonNode foreign = runtime.client().callTool(entry.tool().foreignName(), arguments, headers);
                result = success(ForeignResult.render(foreign, config.schemaLimits().resultMaxChars()));
            }
        } catch (Refused refused) {
            return refused.answer;
        } catch (ForeignCallException ex) {
            failures.record(config.serverId(), toolName, caller.requestId(), ex);
            failure = ex.kind() == Kind.UNAUTHORIZED ? errors.map(new CredentialRequiredException(config.system())) : safeError(ex);
        } catch (RuntimeException ex) {
            failure = errors.map(ex);
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        audit.toolCall(caller, toolName, risk, credentialType, failure == null ? "ok" : "error", failure == null ? null : failure.code(),
                latency, argsLength);
        return failure == null ? result : error(failure);
    }

    /** A call that was answered already (no place free); the audit line was written where it was refused. */
    private static final class Refused extends RuntimeException {

        final ObjectNode answer;

        Refused(ObjectNode answer) {
            super(null, null, false, false);
            this.answer = answer;
        }
    }

    private ConnectorAdmission.Permit permit(ServerRuntime runtime, CallerContext caller, String tool, RiskLevel risk, long argsLength,
                                             AuditLogger audit) {
        ConnectorAdmission.Attempt attempt = admission.tryAcquire(runtime.config().serverId(), runtime.config().limits());
        if (!attempt.admitted()) {
            LOG.info("event=foreign_call_refused serverId={} reason={}", runtime.config().serverId(), ConnectorLimits.AUDIT_REASON);
            audit.policyRefused(caller, tool, risk, ConnectorLimits.AUDIT_REASON, ToolErrorCode.UPSTREAM_UNAVAILABLE.code(), argsLength);
            throw new Refused(error(new SafeError(ToolErrorCode.UPSTREAM_UNAVAILABLE.code(), UNAVAILABLE_TEXT)));
        }
        return attempt.permit();
    }

    /** What a client is told when the foreign server fails: a denial and a missing issue give the one fixed text, only an outage is an outage. */
    private SafeError safeError(ForeignCallException ex) {
        return switch (ex.kind()) {
            case DENIED, UNAUTHORIZED -> new SafeError(ToolErrorCode.NOT_FOUND_OR_DENIED.code(), ToolErrorCode.NOT_FOUND_OR_DENIED_MESSAGE);
            case UNAVAILABLE -> new SafeError(ToolErrorCode.UPSTREAM_UNAVAILABLE.code(), UNAVAILABLE_TEXT);
            case OVERSIZE, INTERNAL -> new SafeError(ToolErrorCode.INTERNAL_ERROR.code(), GENERIC_TEXT);
        };
    }

    private static ObjectNode success(String text) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return result;
    }

    static ObjectNode error(SafeError error) {
        ObjectNode body = JSON.createObjectNode();
        body.put("error", error.code());
        body.put("message", error.message());
        error.details().forEach((name, value) -> body.putPOJO(name, value));
        ObjectNode result = success(body.toString());
        result.put("isError", true);
        return result;
    }
}
