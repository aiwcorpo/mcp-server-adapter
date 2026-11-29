package pl.aiwcorpo.mcp.connector.registry;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.catalog.Catalog;
import pl.aiwcorpo.mcp.connector.foreign.ForeignMcpClient;
import pl.aiwcorpo.mcp.connector.tls.ForeignLegProbe;
import pl.aiwcorpo.mcp.connector.tls.ForeignTrust;
import pl.aiwcorpo.mcp.connector.tls.LegObservation;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;

/**
 * Everything that lives and dies with one accepted configuration of a foreign server: the HTTP clients with the TLS trust of that server (never
 * shared with another one, not even under the same host name), the address rule with the list of refusals that came with the push, what the last
 * look at the connection showed and the catalog built from the lists. A new configuration gets a new runtime and the old one is shut down.
 */
public final class ServerRuntime {

    private static final Duration MAX_CONNECT = Duration.ofSeconds(10);

    private final ServerConfig config;
    private final AddressRule rule;
    private final HttpClient http;
    private final HttpClient secretListingHttp;
    private final ForeignMcpClient client;
    private final ForeignMcpClient secretListingClient;

    private volatile LegObservation.Result leg;
    private volatile Instant checkedAt;
    private volatile Catalog catalog;
    private volatile String catalogStatus = "pending";
    private volatile Instant catalogBuiltAt;
    private volatile int catalogSkipped;
    private volatile String discovery;

    /** The address rule of a server refuses what the gateway listed in the push and what the operator listed for the whole process. */
    public static ServerRuntime create(ServerConfig config, List<String> ownRefused, TrustedAuthorities authorities) {
        List<String> refused = new ArrayList<>(config.refusedByGateway());
        refused.addAll(ownRefused);
        return new ServerRuntime(config, new AddressRule(refused), authorities);
    }

    public ServerRuntime(ServerConfig config, AddressRule rule, TrustedAuthorities authorities) {
        this.config = config;
        this.rule = rule;
        Duration connect = config.requestTimeout().compareTo(MAX_CONNECT) < 0 ? config.requestTimeout() : MAX_CONNECT;
        boolean https = config.url().https();
        Approved trust = config.approved();
        boolean named = rule.classifyHost(config.url().host()) instanceof AddressRule.Name;
        String serverName = named && https ? config.url().host() : null;
        ForeignMcpClient.AddressPin pin = named ? () -> ForeignLegProbe.vetted(config.url().host(), rule, connect) : null;
        this.http = ForeignMcpClient.httpClient(connect, ForeignTrust.contextFor(https, trust, config.url().host(), authorities), serverName);
        java.net.URI endpoint = ForeignMcpClient.endpoint(config.url());
        this.client = new ForeignMcpClient(http, endpoint, config.requestTimeout(), config.limits().maxResponseBytes(), pin);
        if (trust == null && config.discovery() != null) {
            this.secretListingHttp = ForeignMcpClient.httpClient(connect,
                    ForeignTrust.contextFor(https, new Approved("ca", null), config.url().host(), authorities), serverName);
            this.secretListingClient = new ForeignMcpClient(secretListingHttp, endpoint, config.requestTimeout(), config.limits().maxResponseBytes(), pin);
        } else {
            this.secretListingHttp = null;
            this.secretListingClient = null;
        }
    }

    public ServerConfig config() {
        return config;
    }

    /** The client for calls and for lists with the approved trust; before approval it trusts the certificate shown and is used without a secret. */
    public ForeignMcpClient client() {
        return client;
    }

    /** The client for a list that carries the discovery header before the connection is approved: only a certificate that passes the {@code ca} check. */
    public ForeignMcpClient listingClient(boolean withSecret) {
        return withSecret && secretListingClient != null ? secretListingClient : client;
    }

    /** Whether the address rule allows the address the host stands for now; asked before every operation on the foreign server. */
    public boolean addressAllowed() {
        Duration limit = config.requestTimeout().compareTo(MAX_CONNECT) < 0 ? config.requestTimeout() : MAX_CONNECT;
        return ForeignLegProbe.allows(config.url(), rule, limit);
    }

    public AddressRule rule() {
        return rule;
    }

    public LegObservation.Result leg() {
        return leg;
    }

    public Instant checkedAt() {
        return checkedAt;
    }

    void observed(LegObservation.Result result, Instant at) {
        this.leg = result;
        this.checkedAt = at;
    }

    public boolean certificateValidatesAsCa() {
        LegObservation.Result seen = leg;
        return seen != null && seen.certificate() != null && seen.certificate().validatesAsCa();
    }

    /** The last catalog that was built, kept while a later build fails; null until the first one. */
    public Catalog catalog() {
        return catalog;
    }

    /** {@code pending}, {@code ready} or {@code failed}, as the acknowledgement reports it. */
    public String catalogStatus() {
        return catalogStatus;
    }

    public Instant catalogBuiltAt() {
        return catalogBuiltAt;
    }

    public int catalogSkipped() {
        return catalogSkipped;
    }

    /** What the acknowledgement says about {@code discovery} once a catalog was tried; null before. */
    public String catalogDiscovery() {
        return discovery;
    }

    public void catalogBuilt(Catalog built) {
        this.catalog = built;
        this.catalogStatus = "ready";
        this.catalogBuiltAt = built.builtAt();
        this.catalogSkipped = built.skipped();
        this.discovery = built.discovery();
    }

    /** Takes over the catalog of the runtime this one replaces, so the manifest keeps answering until the next build ends. */
    void inherit(ServerRuntime previous) {
        Catalog last = previous.catalog;
        if (last != null) {
            catalogBuilt(last);
        }
    }

    public void catalogFailed() {
        this.catalogStatus = "failed";
    }

    void shutDown() {
        http.shutdown();
        if (secretListingHttp != null) {
            secretListingHttp.shutdown();
        }
    }
}
