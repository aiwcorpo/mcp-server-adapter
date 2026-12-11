package pl.aiwcorpo.mcp.connector.registry;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.catalog.Catalog;
import pl.aiwcorpo.mcp.connector.registry.ConfigDecisions.Replacement;
import pl.aiwcorpo.mcp.connector.registry.ConfigDecisions.Version;
import pl.aiwcorpo.mcp.connector.tls.CertificateView;
import pl.aiwcorpo.mcp.connector.tls.LegProbe;
import pl.aiwcorpo.mcp.connector.tls.LegObservation;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The configurations of the foreign servers, pushed by the gateway and kept in memory only. Nothing here survives a restart or is written
 * to disk: after one, every server answers {@code 409 config_missing} until the gateway pushes again, which it does at once.
 *
 * <p>A configuration lives 15 minutes from its last accepted or equal push; a DELETE leaves a tombstone for as long. The starter routes the
 * requests, checks the token and drops the policy data of a deleted server; this class decides what a push does and what it answers.
 */
public final class ConnectorServerRegistry implements ConnectorRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectorServerRegistry.class);

    /** Largest body of a push; the filter of the starter also refuses a larger one, this keeps the rule next to the parsing. */
    static final int MAX_BODY_BYTES = 256 * 1024;
    private static final Duration TERM = Duration.ofSeconds(ConfigDecisions.TTL_SECONDS);
    private static final Duration MAX_PROBE = Duration.ofSeconds(10);
    private static final String SCHEMA = "classpath:mcp-contracts/schemas/connector-config.schema.json";

    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final Schema CONFIG_SCHEMA = schema(SCHEMA);

    private final Object lock = new Object();
    private final Map<String, Held> held = new HashMap<>();
    private final Map<String, Tombstone> tombstones = new HashMap<>();

    private final InstantSource clock;
    private final ConnectorPolicyData policyData;
    private final LegProbe probe;
    private final TrustedAuthorities authorities;
    private final List<String> ownRefused;
    private final Budget budget;
    private final Function<ServerConfig, ServerRuntime> runtimes;
    private final Catalogs catalogs;

    /** What the registry asks of the catalog builder: start building for a runtime, stop for a server. */
    public interface Catalogs {

        void watch(ServerRuntime runtime);

        void forget(String serverId);
    }

    public ConnectorServerRegistry(InstantSource clock, ConnectorPolicyData policyData, LegProbe probe, TrustedAuthorities authorities,
                                   List<String> ownRefused, Budget budget, Function<ServerConfig, ServerRuntime> runtimes, Catalogs catalogs) {
        this.clock = clock;
        this.policyData = policyData;
        this.probe = probe;
        this.authorities = authorities;
        this.ownRefused = List.copyOf(ownRefused);
        this.budget = budget;
        this.runtimes = runtimes;
        this.catalogs = catalogs;
        AddressRule.requireRanges(this.ownRefused);
    }

    /** A registry that builds no catalogs, for the tests of the push itself. */
    public ConnectorServerRegistry(InstantSource clock, ConnectorPolicyData policyData, LegProbe probe, TrustedAuthorities authorities,
                                   List<String> ownRefused, Budget budget) {
        this(clock, policyData, probe, authorities, ownRefused, budget,
                config -> ServerRuntime.create(config, ownRefused, authorities), new Catalogs() {
                    @Override
                    public void watch(ServerRuntime runtime) {
                    }

                    @Override
                    public void forget(String serverId) {
                    }
                });
    }

    /** The runtime of a server that has a configuration now; the application serves its calls from it. */
    public Optional<ServerRuntime> runtime(String serverId) {
        synchronized (lock) {
            Held current = heldNow(serverId);
            return current == null ? Optional.empty() : Optional.of(current.runtime);
        }
    }

    private static Schema schema(String location) {
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(SchemaLocation.of(location));
        schema.initializeValidators();
        return schema;
    }

    private static final class Held {
        final ServerConfig config;
        final ServerRuntime runtime;
        volatile Instant renewedAt;

        Held(ServerConfig config, ServerRuntime runtime, Instant renewedAt) {
            this.config = config;
            this.runtime = runtime;
            this.renewedAt = renewedAt;
        }
    }

    private record Tombstone(Version version, Instant until) {
    }

    @Override
    public boolean configHeld(String serverId) {
        synchronized (lock) {
            return heldNow(serverId) != null;
        }
    }

    @Override
    public boolean connectionApproved(String serverId) {
        synchronized (lock) {
            Held current = heldNow(serverId);
            return current != null && current.config.approved() != null;
        }
    }

    /** Empty until a catalog of the server was built, which answers {@code 503 catalog_pending}; a failed rebuild leaves the last good manifest. */
    @Override
    public Optional<String> manifest(String serverId) {
        synchronized (lock) {
            Held current = heldNow(serverId);
            Catalog catalog = current == null ? null : current.runtime.catalog();
            return catalog == null ? Optional.empty() : Optional.of(catalog.manifest());
        }
    }

    @Override
    public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
        if (body == null || body.length > MAX_BODY_BYTES) {
            return new Answer(413, null);
        }
        ServerConfig config;
        try {
            config = parse(serverId, tokenRevision, body);
        } catch (Rejected rejected) {
            LOG.info("event=connector_config_rejected serverId={} reason={}", serverId, rejected.reason);
            return new Answer(400, "{\"error\":\"config_rejected\",\"reason\":\"" + rejected.reason + "\"}");
        }
        Held accepted;
        Replacement decision;
        Held current;
        synchronized (lock) {
            current = heldNow(serverId);
            Tombstone tombstone = tombstoneNow(serverId);
            decision = ConfigDecisions.replacement(current == null ? null : new Version(current.config.configId(), current.config.revision()),
                    tombstone == null ? null : tombstone.version(), new Version(config.configId(), config.revision()));
            if (decision.accepted()) {
                ServerRuntime created = runtimes.apply(config);
                if (current != null && current.config.sameCatalogInputs(config)) {
                    created.inherit(current.runtime);
                }
                accepted = new Held(config, created, clock.instant());
                Held replaced = held.put(serverId, accepted);
                if (replaced != null) {
                    replaced.runtime.shutDown();
                }
                tombstones.remove(serverId);
            } else {
                accepted = decision.renewsTtl() ? current : null;
                if (accepted != null) {
                    accepted.renewedAt = clock.instant();
                }
            }
        }
        if (accepted != null) {
            observe(accepted);
            if (decision.accepted()) {
                watchIfStillHeld(serverId, accepted);
            }
        }
        LOG.info("event=connector_config_push serverId={} revision={} accepted={}", serverId, config.revision(), decision.accepted());
        Held answering = accepted != null ? accepted : current;
        return new Answer(200, ack(config, decision, answering).toString());
    }

    /** The probe takes seconds; a push that replaced this one or a delete that ended it in the meantime must not get a build for a runtime that is gone. */
    private void watchIfStillHeld(String serverId, Held accepted) {
        synchronized (lock) {
            if (heldNow(serverId) == accepted) {
                catalogs.watch(accepted.runtime);
            }
        }
    }

    @Override
    public Answer removeConfig(String serverId, long tokenRevision) {
        synchronized (lock) {
            Held current = heldNow(serverId);
            if (current != null) {
                held.remove(serverId);
                drop(serverId, current);
                tombstones.put(serverId, new Tombstone(new Version(current.config.configId(), current.config.revision()),
                        clock.instant().plus(TERM)));
            }
        }
        LOG.info("event=connector_config_removed serverId={}", serverId);
        return new Answer(204, null);
    }

    /** Drops what a term has ended; the requests of a dropped server are {@code 409 config_missing}. Called on a timer and on every lookup. */
    public void sweep() {
        synchronized (lock) {
            for (String serverId : List.copyOf(held.keySet())) {
                heldNow(serverId);
            }
            Instant now = clock.instant();
            tombstones.values().removeIf(tombstone -> !now.isBefore(tombstone.until()));
        }
    }

    private Held heldNow(String serverId) {
        Held current = held.get(serverId);
        if (current != null && !clock.instant().isBefore(current.renewedAt.plus(TERM))) {
            held.remove(serverId);
            drop(serverId, current);
            policyData.forget(serverId);
            LOG.info("event=connector_config_expired serverId={}", serverId);
            return null;
        }
        return current;
    }

    private void drop(String serverId, Held dropped) {
        catalogs.forget(serverId);
        dropped.runtime.shutDown();
    }

    private Tombstone tombstoneNow(String serverId) {
        Tombstone tombstone = tombstones.get(serverId);
        if (tombstone != null && !clock.instant().isBefore(tombstone.until())) {
            tombstones.remove(serverId);
            return null;
        }
        return tombstone;
    }

    private void observe(Held target) {
        ServerConfig config = target.config;
        Duration limit = config.requestTimeout().compareTo(MAX_PROBE) < 0 ? config.requestTimeout() : MAX_PROBE;
        target.runtime.observed(probe.probe(config.url(), target.runtime.rule(), config.approved(), limit), clock.instant());
    }

    private ObjectNode ack(ServerConfig offered, Replacement decision, Held answering) {
        ObjectNode ack = JSON.createObjectNode();
        ack.put("revision", decision.revision());
        ack.put("accepted", decision.accepted());
        ack.put("configId", offered.configId());
        ack.put("trustDigest", authorities.digest());
        LegObservation.Result leg = answering == null ? null : answering.runtime.leg();
        ObjectNode foreign = ack.putObject("foreign");
        foreign.put("status", leg == null ? LegObservation.UNREACHABLE : leg.status());
        foreign.put("checkedAt", (answering == null || answering.runtime.checkedAt() == null ? clock.instant() : answering.runtime.checkedAt())
                .truncatedTo(ChronoUnit.SECONDS).toString());
        if (leg == null || leg.certificate() == null) {
            foreign.putNull("certificate");
        } else {
            CertificateView certificate = leg.certificate();
            ObjectNode node = foreign.putObject("certificate");
            node.put("fingerprint", certificate.fingerprint());
            node.put("subject", certificate.subject());
            node.put("issuer", certificate.issuer());
            ArrayNode sans = node.putArray("sans");
            certificate.sans().forEach(sans::add);
            node.put("notAfter", certificate.notAfter().toString());
            node.put("validatesAsCa", certificate.validatesAsCa());
        }
        ObjectNode catalog = ack.putObject("catalog");
        ServerRuntime runtime = answering == null ? null : answering.runtime;
        catalog.put("status", runtime == null ? "pending" : runtime.catalogStatus());
        if (runtime == null || runtime.catalogBuiltAt() == null) {
            catalog.putNull("builtAt");
        } else {
            catalog.put("builtAt", runtime.catalogBuiltAt().truncatedTo(ChronoUnit.SECONDS).toString());
        }
        catalog.put("skipped", runtime == null ? 0 : runtime.catalogSkipped());
        ServerConfig active = answering == null ? offered : answering.config;
        String built = runtime == null ? null : runtime.catalogDiscovery();
        ack.put("discovery", built != null ? built : discovery(active, leg));
        return ack;
    }

    private static String discovery(ServerConfig config, LegObservation.Result leg) {
        boolean validatesAsCa = leg != null && leg.certificate() != null && leg.certificate().validatesAsCa();
        return DiscoveryDecision.decide(config.discovery() != null, config.approved() != null, validatesAsCa, false).discovery();
    }

    private ServerConfig parse(String serverId, long tokenRevision, byte[] body) {
        JsonNode document;
        try {
            document = JSON.readTree(body);
        } catch (RuntimeException e) {
            throw new Rejected("schema_invalid");
        }
        if (document == null || !document.isObject()) {
            throw new Rejected("schema_invalid");
        }
        JsonNode revision = document.get("revision");
        JsonNode bodyServerId = document.get("serverId");
        JsonNode system = document.get("system");
        if (revision == null || !revision.isIntegralNumber() || !revision.canConvertToLong() || bodyServerId == null || !bodyServerId.isString()
                || system == null || !system.isString()) {
            throw new Rejected("schema_invalid");
        }
        Optional<String> refused = ConfigDecisions.bodyCheck(serverId, tokenRevision, revision.asLong(), bodyServerId.asString(), system.asString());
        if (refused.isPresent()) {
            throw new Rejected(refused.get());
        }
        List<Error> violations = CONFIG_SCHEMA.validate(document);
        ServerConfig config = violations.isEmpty() ? ServerConfig.read(document) : null;
        if (config == null) {
            throw new Rejected("schema_invalid");
        }
        if (!ConnectorLimits.fitsBudget(config.limits(), budget)) {
            throw new Rejected(ConnectorLimits.LIMITS_OVER_BUDGET);
        }
        return config;
    }

    private static final class Rejected extends RuntimeException {

        final String reason;

        Rejected(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }
}
