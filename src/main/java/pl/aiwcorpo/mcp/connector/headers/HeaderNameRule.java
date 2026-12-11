package pl.aiwcorpo.mcp.connector.headers;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The names an administrator may pick for the header the connector sends to a foreign server: {@code Authorization}, an {@code X-} name that is
 * not reserved, {@code Api-Key} and {@code Private-Token}. The twin of {@code headerNameDecision} of the contract.
 */
public final class HeaderNameRule {

    private static final Set<String> RESERVED = Set.of("host", "content-type", "content-length", "content-encoding", "transfer-encoding",
            "connection", "upgrade", "expect", "te", "trailer", "keep-alive", "proxy-connection", "proxy-authorization", "proxy-authenticate",
            "cookie", "set-cookie", "accept", "accept-encoding", "cache-control", "pragma", "user-agent", "referer", "origin", "via", "forwarded",
            "mcp-session-id", "mcp-protocol-version", "mcp-name", "last-event-id", "x-request-id", "x-real-ip", "true-client-ip",
            "x-rewrite-url", "x-http-method-override");
    private static final Set<String> RESERVED_PREFIXES = Set.of("x-mcp-", "x-forwarded-", "x-original-");
    private static final Set<String> FOREIGN_EXTRA = Set.of("api-key", "private-token");
    private static final Pattern SYNTAX = Pattern.compile("^[A-Za-z][A-Za-z0-9-]{0,63}$");
    private static final Pattern X_NAME = Pattern.compile("^x-[a-z0-9-]{1,62}$");

    private HeaderNameRule() {
    }

    /** Whether the connector may send a header of this name to a foreign server (the authentication header and the discovery header follow one rule). */
    public static boolean allowedForForeign(String name) {
        if (name == null || !SYNTAX.matcher(name).matches()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("authorization")) {
            return true;
        }
        if (RESERVED.contains(lower) || RESERVED_PREFIXES.stream().anyMatch(lower::startsWith)) {
            return false;
        }
        return X_NAME.matcher(lower).matches() || FOREIGN_EXTRA.contains(lower);
    }
}
