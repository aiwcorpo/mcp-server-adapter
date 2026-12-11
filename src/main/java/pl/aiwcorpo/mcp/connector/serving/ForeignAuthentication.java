package pl.aiwcorpo.mcp.connector.serving;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Kind;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Reason;
import pl.aiwcorpo.mcp.connector.headers.HeaderTemplate;
import pl.aiwcorpo.mcp.connector.registry.ServerConfig;
import pl.aiwcorpo.mcp.platform.security.BackendCredential;
import pl.aiwcorpo.mcp.platform.security.CredentialContext;
import pl.aiwcorpo.mcp.platform.security.CredentialRequiredException;
import pl.aiwcorpo.mcp.platform.security.CredentialTypeCheck;

/**
 * The authentication modes the connector can put on a call to a foreign server. A mode is one {@link Mode}. Every mode with a credential gets it
 * from the gateway in {@code X-MCP-Credential} (the broker and the token exchange are the gateway's side) and puts it in the header of the
 * template, so {@code user-secret}, {@code service-account} and {@code token-exchange} share one handler; {@code none} sends no header. A
 * configuration that names a mode nobody registered is refused when a call needs it ({@code internal_error}, reason {@code auth_mode_unsupported}),
 * never sent without a header. A mode that needs more than the template, an added request parameter for instance, is one more class and one more
 * line in {@link #standard()}.
 */
final class ForeignAuthentication {

    private static final Logger LOG = LoggerFactory.getLogger(ForeignAuthentication.class);

    /** One way of authenticating: the header a call carries, from the credential the gateway sent with it. */
    interface Mode {

        String name();

        /** @throws CredentialRequiredException when the user has no credential for the system */
        Map<String, String> headers(ServerConfig.Auth auth, Optional<BackendCredential> credential, String system);
    }

    private final Map<String, Mode> modes;

    ForeignAuthentication(List<Mode> modes) {
        this.modes = modes.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Mode::name, mode -> mode));
    }

    static ForeignAuthentication standard() {
        return new ForeignAuthentication(List.of(new NoHeader(), new CredentialTemplate("user-secret"), new CredentialTemplate("service-account"),
                new CredentialTemplate("token-exchange")));
    }

    Map<String, String> headers(ServerConfig config, Optional<BackendCredential> credential) {
        Mode mode = modes.get(config.auth().mode());
        if (mode == null) {
            throw new ForeignCallException(Kind.INTERNAL, Reason.AUTH_MODE_UNSUPPORTED);
        }
        // The manifest of the server promises its mode as the only accepted credential type, and the starter compares X-MCP-Credential-Type
        // with it only in its policy, which the connector receiver mode does not run. A mode without a credential keeps its own rule (NoHeader).
        if (!config.auth().none()
                && !CredentialTypeCheck.admits(CredentialContext.credentialSent(), CredentialContext.typeHeader().orElse(null),
                        List.of(config.auth().mode()))) {
            LOG.error("event=credential_type_mismatch serverId={} accepted={} header_present={}", config.serverId(), config.auth().mode(),
                    CredentialContext.typeHeader().isPresent());
            throw new ForeignCallException(Kind.INTERNAL, Reason.CREDENTIAL_TYPE_NOT_ACCEPTED);
        }
        return mode.headers(config.auth(), credential, config.system());
    }

    /** No header and no credential: a credential that arrives anyway is not forwarded. */
    private static final class NoHeader implements Mode {

        @Override
        public String name() {
            return "none";
        }

        @Override
        public Map<String, String> headers(ServerConfig.Auth auth, Optional<BackendCredential> credential, String system) {
            return Map.of();
        }
    }

    /** The credential of the call in the header of the template, for a mode whose credential arrives in {@code X-MCP-Credential}. */
    private static final class CredentialTemplate implements Mode {

        private final String name;

        CredentialTemplate(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Map<String, String> headers(ServerConfig.Auth auth, Optional<BackendCredential> credential, String system) {
            BackendCredential present = credential.orElseThrow(() -> new CredentialRequiredException(system));
            String value = HeaderTemplate.render(auth.template(), present.scheme().wireName(), present.value())
                    .orElseThrow(() -> new ForeignCallException(Kind.INTERNAL, Reason.CREDENTIAL_VALUE_INVALID));
            return Map.of(auth.headerName(), value);
        }
    }
}
