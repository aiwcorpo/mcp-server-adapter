package pl.aiwcorpo.mcp.connector.headers;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The template of the header sent to a foreign server: exactly one {@code {credential}}, at most one {@code {scheme}}, no other brace, printable
 * ASCII, 1 to 256 characters. {@code {credential}} is the value after the scheme of {@code X-MCP-Credential} and {@code {scheme}} is the scheme.
 */
public final class HeaderTemplate {

    private static final Pattern VALID = Pattern.compile("^[ -~]{1,256}$");
    private static final Pattern VISIBLE = Pattern.compile("^[!-~]+$");
    private static final String CREDENTIAL = "{credential}";
    private static final String SCHEME = "{scheme}";

    private HeaderTemplate() {
    }

    public static boolean valid(String template) {
        if (template == null || !VALID.matcher(template).matches()) {
            return false;
        }
        int credential = occurrences(template, CREDENTIAL);
        int scheme = occurrences(template, SCHEME);
        String rest = template.replace(CREDENTIAL, "").replace(SCHEME, "");
        return credential == 1 && scheme <= 1 && rest.indexOf('{') < 0 && rest.indexOf('}') < 0;
    }

    /** Empty when the credential has a character outside {@code [!-~]}: the call is then refused without reaching the foreign server. */
    public static Optional<String> render(String template, String scheme, String credential) {
        if (credential == null || !VISIBLE.matcher(credential).matches()) {
            return Optional.empty();
        }
        return Optional.of(template.replace(SCHEME, scheme).replace(CREDENTIAL, credential));
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }
}
