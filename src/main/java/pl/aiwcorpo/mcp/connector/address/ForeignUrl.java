package pl.aiwcorpo.mcp.connector.address;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The MCP endpoint of a foreign server, split by hand. {@code java.net.URI} has no host for {@code http://0x7f.1/} and {@code http://2130706433/},
 * which the address rule must still see, so the host is taken from the text and judged by {@link AddressRule#classifyHost}.
 */
public record ForeignUrl(String scheme, String host, int port, String path) {

    private static final Pattern SHAPE = Pattern.compile("(?i)(https?)://(\\[[0-9a-f:.%A-Za-z0-9]+\\]|[^/?#@:\\[\\]\\\\\\s]+)(?::([0-9]{1,5}))?(/[^?#\\s\\\\]*)?");

    /** Empty for anything but a plain http or https URL with a host, an optional port and a path: no user info, query or fragment. */
    public static Optional<ForeignUrl> parse(String text) {
        Matcher match = SHAPE.matcher(text);
        if (!match.matches()) {
            return Optional.empty();
        }
        String scheme = match.group(1).toLowerCase();
        int port = scheme.equals("https") ? 443 : 80;
        if (match.group(3) != null) {
            port = Integer.parseInt(match.group(3));
            if (port < 1 || port > 65535) {
                return Optional.empty();
            }
        }
        String path = match.group(4) == null ? "" : match.group(4);
        return Optional.of(new ForeignUrl(scheme, match.group(2), port, path));
    }

    public boolean https() {
        return scheme.equals("https");
    }
}
