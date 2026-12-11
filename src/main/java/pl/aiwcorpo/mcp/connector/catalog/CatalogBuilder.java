package pl.aiwcorpo.mcp.connector.catalog;

import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCatalog;
import pl.aiwcorpo.mcp.connector.foreign.ForeignMcpClient;
import pl.aiwcorpo.mcp.connector.registry.DiscoveryDecision;
import pl.aiwcorpo.mcp.connector.registry.ServerConfig;
import pl.aiwcorpo.mcp.connector.registry.ServerRuntime;
import pl.aiwcorpo.mcp.platform.connector.ConnectorAdmission;

/**
 * Reads the lists of one foreign server and keeps the result in its runtime. Takes a place of the server like any other operation, so a server
 * that is saturated by calls is not asked for its lists as well, and one that hangs holds one place for at most the request timeout. Resources,
 * resource templates and prompts are not read: the connector does not serve them yet.
 */
public final class CatalogBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(CatalogBuilder.class);

    private final ConnectorAdmission admission;
    private final InstantSource clock;
    private final String contractsVersion;

    public CatalogBuilder(ConnectorAdmission admission, InstantSource clock, String contractsVersion) {
        this.admission = admission;
        this.clock = clock;
        this.contractsVersion = contractsVersion;
    }

    /** @return whether a catalog was built; on false the runtime keeps the last one it had */
    public boolean build(ServerRuntime runtime) {
        ServerConfig config = runtime.config();
        ConnectorAdmission.Attempt attempt = admission.tryAcquire(config.serverId(), config.limits());
        if (!attempt.admitted()) {
            LOG.info("event=catalog_build_skipped serverId={} reason=concurrency_limit", config.serverId());
            runtime.catalogFailed();
            return false;
        }
        try (ConnectorAdmission.Permit ignored = attempt.permit()) {
            if (!runtime.addressAllowed()) {
                LOG.warn("event=catalog_build_failed serverId={} reason=address_refused", config.serverId());
                runtime.catalogFailed();
                return false;
            }
            DiscoveryDecision decision = DiscoveryDecision.decide(config.discovery() != null, config.approved() != null,
                    runtime.certificateValidatesAsCa(), false);
            Map<String, String> headers = decision.sendHeader() ? Map.of(config.discovery().headerName(), config.discovery().headerValue()) : Map.of();
            ForeignMcpClient.ToolList listed;
            try {
                listed = runtime.listingClient(decision.sendHeader() && config.approved() == null).listTools(headers);
            } catch (ForeignCallException ex) {
                if (config.discovery() != null && !decision.sendHeader() && isRefusal(ex)) {
                    // The server refused before it said which version it is: the last known one stays, so the version does not flap.
                    Catalog last = runtime.catalog();
                    Catalog empty = ManifestWriter.write(config, new ForeignCatalog.Built(List.of(), 0), last == null ? null : last.version(),
                            contractsVersion, clock.instant(), decision.discovery());
                    runtime.catalogBuilt(empty);
                    LOG.info("event=catalog_built serverId={} version={} tools=0 discovery={}", config.serverId(), empty.version(),
                            decision.discovery());
                    return true;
                }
                LOG.warn("event=catalog_build_failed serverId={} reason={} status={}", config.serverId(), ex.reason().label(), ex.httpStatus());
                runtime.catalogFailed();
                return false;
            }
            ForeignCatalog.Built built = ForeignCatalog.build(listed.tools(), config.tools(), config.schemaLimits());
            Catalog catalog = ManifestWriter.write(config, built, listed.serverVersion(), contractsVersion, clock.instant(), decision.discovery());
            runtime.catalogBuilt(catalog);
            LOG.info("event=catalog_built serverId={} version={} tools={} skipped={} discovery={}", config.serverId(), catalog.version(),
                    built.tools().size(), built.skipped(), decision.discovery());
            return true;
        } catch (RuntimeException ex) {
            LOG.error("event=catalog_build_failed serverId={} reason=internal exception={}", config.serverId(), ex.getClass().getName());
            runtime.catalogFailed();
            return false;
        }
    }

    private static boolean isRefusal(ForeignCallException ex) {
        return ex.kind() == ForeignCallException.Kind.UNAUTHORIZED || ex.kind() == ForeignCallException.Kind.DENIED;
    }
}
