package pl.aiwcorpo.mcp.connector.registry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import pl.aiwcorpo.mcp.connector.catalog.Catalog;
import pl.aiwcorpo.mcp.connector.tls.LegObservation;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Result;
import pl.aiwcorpo.mcp.connector.tls.LegProbe;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;

/** A push is accepted before its probe ends; what the probe outlives must not start catalog builds, and what an accepted push replaces must not lose its catalog. */
class ConnectorServerRegistryRacesTest {

    private static final String SERVER = "mcp-wiki";
    private static final String URL = "https://10.1.2.3/mcp";

    private final List<ServerRuntime> watched = new CopyOnWriteArrayList<>();
    private final CountDownLatch inProbe = new CountDownLatch(1);
    private final CountDownLatch releaseProbe = new CountDownLatch(1);
    private final AtomicInteger probes = new AtomicInteger();

    private ConnectorServerRegistry registry(boolean blockFirstProbe) {
        LegProbe probe = (url, rule, approved, timeout) -> {
            if (blockFirstProbe && probes.incrementAndGet() == 1) {
                inProbe.countDown();
                try {
                    releaseProbe.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new Result(LegObservation.OK, null);
        };
        TrustedAuthorities authorities = TrustedAuthorities.jvmOnly();
        return new ConnectorServerRegistry(InstantSource.system(), new ConnectorPolicyData(), probe, authorities, List.of(), Budget.defaults(),
                config -> ServerRuntime.create(config, List.of(), authorities), new ConnectorServerRegistry.Catalogs() {
                    @Override
                    public void watch(ServerRuntime runtime) {
                        watched.add(runtime);
                    }

                    @Override
                    public void forget(String serverId) {
                        watched.removeIf(runtime -> runtime.config().serverId().equals(serverId));
                    }
                });
    }

    private static byte[] push(long revision) {
        return ConfigBodies.bytes(ConfigBodies.of(SERVER, "wiki", ConfigBodies.CONFIG_ID, revision, URL, false));
    }

    @Test
    void aDeleteDuringTheProbeLeavesNoBuildForTheDeletedServer() throws Exception {
        ConnectorServerRegistry registry = registry(true);
        Thread late = Thread.ofVirtual().start(() -> registry.acceptConfig(SERVER, 1, push(1)));
        assertThat(inProbe.await(5, TimeUnit.SECONDS)).isTrue();

        registry.removeConfig(SERVER, 1);
        releaseProbe.countDown();
        late.join(5_000);

        assertThat(watched).isEmpty();
    }

    @Test
    void aPushThatReplacedTheOneInTheProbeIsTheOnlyOneBuilt() throws Exception {
        ConnectorServerRegistry registry = registry(true);
        Thread late = Thread.ofVirtual().start(() -> registry.acceptConfig(SERVER, 1, push(1)));
        assertThat(inProbe.await(5, TimeUnit.SECONDS)).isTrue();

        registry.acceptConfig(SERVER, 2, push(2));
        releaseProbe.countDown();
        late.join(5_000);

        assertThat(watched).singleElement().satisfies(runtime -> assertThat(runtime.config().revision()).isEqualTo(2));
    }

    @Test
    void aPushThatChangesNothingTheCatalogDependsOnKeepsTheLastCatalog() {
        ConnectorServerRegistry registry = registry(false);
        registry.acceptConfig(SERVER, 1, push(1));
        Catalog built = new Catalog(Instant.parse("2026-11-29T10:00:00Z"), Map.of(), 0, "{}", "none", "1.0.0");
        registry.runtime(SERVER).orElseThrow().catalogBuilt(built);

        registry.acceptConfig(SERVER, 2, ConfigBodies.bytes(ConfigBodies.approved(
                ConfigBodies.of(SERVER, "wiki", ConfigBodies.CONFIG_ID, 2, URL, false), "ca", null)));

        assertThat(registry.runtime(SERVER).orElseThrow().catalog()).isSameAs(built);
        assertThat(registry.manifest(SERVER)).contains("{}");
    }

    @Test
    void aPushThatChangesTheUrlStartsWithoutACatalog() {
        ConnectorServerRegistry registry = registry(false);
        registry.acceptConfig(SERVER, 1, push(1));
        registry.runtime(SERVER).orElseThrow().catalogBuilt(new Catalog(Instant.now(), Map.of(), 0, "{}", "none", "1.0.0"));

        registry.acceptConfig(SERVER, 2, ConfigBodies.bytes(ConfigBodies.of(SERVER, "wiki", ConfigBodies.CONFIG_ID, 2, "https://10.1.2.4/mcp", false)));

        assertThat(registry.runtime(SERVER).orElseThrow().catalog()).isNull();
    }
}
