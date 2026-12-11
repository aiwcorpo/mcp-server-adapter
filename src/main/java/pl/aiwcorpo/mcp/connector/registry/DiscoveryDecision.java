package pl.aiwcorpo.mcp.connector.registry;

/**
 * The header of the {@code discovery} file and the catalog before the connection is approved: the header leaves only when the connection is
 * approved or the certificate passes the {@code ca} validation. Otherwise the catalog is built without it, and a foreign server that then refuses
 * the lists gives an empty catalog with {@code withheld_until_approval}; the entries appear as pending after the approval.
 */
public record DiscoveryDecision(boolean sendHeader, String discovery, String catalog) {

    public static DiscoveryDecision decide(boolean hasDiscovery, boolean tlsApproved, boolean validatesAsCa, boolean foreignRefusesWithoutHeader) {
        if (!hasDiscovery) {
            return new DiscoveryDecision(false, "none", "built");
        }
        if (tlsApproved || validatesAsCa) {
            return new DiscoveryDecision(true, "sent", "built");
        }
        return new DiscoveryDecision(false, "withheld_until_approval", foreignRefusesWithoutHeader ? "empty" : "built");
    }
}
