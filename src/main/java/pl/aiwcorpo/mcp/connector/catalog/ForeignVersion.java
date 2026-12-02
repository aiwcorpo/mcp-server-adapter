package pl.aiwcorpo.mcp.connector.catalog;

import java.util.regex.Pattern;

/**
 * The {@code version} of the manifest of a foreign server is the version the foreign server reported in {@code serverInfo} of its initialize
 * result. The schema of the manifest takes a SemVer there and nothing else (no length limit), so a version that is none cannot be written as it
 * is: a leading {@code v} is dropped, and what still does not fit becomes {@code 0.0.0+<text>} with the text cut to the characters of build
 * metadata, so the portal still shows what the server said. A server that reported nothing is {@code 0.0.0}. The version of the connector itself
 * has no field in the manifest (it is closed); it is in {@code serverInfo} of the connector's own endpoint and in the log at start.
 */
public final class ForeignVersion {

    /** {@code SemVer} of {@code common.schema.json}. */
    private static final Pattern SEMVER = Pattern.compile(
            "^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(-[0-9A-Za-z.-]+)?(\\+[0-9A-Za-z.-]+)?$");
    private static final Pattern NOT_METADATA = Pattern.compile("[^0-9A-Za-z.-]");
    private static final int METADATA_MAX = 32;
    public static final String UNKNOWN = "0.0.0";

    private ForeignVersion() {
    }

    /** @param reported {@code serverInfo.version} of the foreign server, or null */
    public static String of(String reported) {
        if (reported == null || reported.isBlank()) {
            return UNKNOWN;
        }
        String text = reported.strip();
        String bare = text.length() > 1 && (text.charAt(0) == 'v' || text.charAt(0) == 'V') ? text.substring(1) : text;
        if (SEMVER.matcher(bare).matches()) {
            return bare;
        }
        String metadata = NOT_METADATA.matcher(text).replaceAll("-");
        return UNKNOWN + "+" + metadata.substring(0, Math.min(metadata.length(), METADATA_MAX));
    }
}
