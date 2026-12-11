package pl.aiwcorpo.mcp.connector.registry;

import java.util.Optional;

/**
 * The pure rules of the configuration push, pinned by {@code test-vectors/connector-config}: what a pushed configuration replaces, and
 * which checks precede the look at the body.
 */
public final class ConfigDecisions {

    /** Term of a configuration that no push renewed, and of the tombstone a DELETE leaves. */
    public static final long TTL_SECONDS = 900;

    private ConfigDecisions() {
    }

    /** A configuration or tombstone, as far as the rule needs it. */
    public record Version(String configId, long revision) {
    }

    /** {@code revision} is the one the connector holds after the push; {@code renewsTtl} says whether the push extends the term. */
    public record Replacement(boolean accepted, long revision, boolean renewsTtl) {
    }

    /**
     * A configuration with another {@code configId} replaces the held one whatever its revision (a re-add must not meet an old configuration
     * because a clock went back); with the same {@code configId} only a strictly higher revision does. A tombstone refuses the same
     * {@code configId} with a revision that is not higher, so a late push does not bring a removed server back.
     */
    public static Replacement replacement(Version held, Version tombstone, Version offered) {
        if (held == null) {
            if (tombstone != null && tombstone.configId().equals(offered.configId()) && offered.revision() <= tombstone.revision()) {
                return new Replacement(false, tombstone.revision(), false);
            }
            return new Replacement(true, offered.revision(), true);
        }
        if (!held.configId().equals(offered.configId()) || offered.revision() > held.revision()) {
            return new Replacement(true, offered.revision(), true);
        }
        return new Replacement(false, held.revision(), offered.revision() == held.revision());
    }

    /** Why a body is refused before its content is looked at; empty when it passes. */
    public static Optional<String> bodyCheck(String pathServerId, long tokenRevision, long revision, String serverId, String system) {
        if (tokenRevision != revision) {
            return Optional.of("revision_mismatch");
        }
        if (!serverId.equals(pathServerId)) {
            return Optional.of("server_id_mismatch");
        }
        if (!serverId.equals("mcp-" + system)) {
            return Optional.of("system_mismatch");
        }
        return Optional.empty();
    }

    /** The gateway reads an answer with {@code accepted: false} and a revision above the one it pushed as a failed push. */
    public static boolean failedPush(long pushedRevision, boolean accepted, long answeredRevision) {
        return !accepted && answeredRevision > pushedRevision;
    }
}
