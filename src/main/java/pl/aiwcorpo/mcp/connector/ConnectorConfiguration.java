package pl.aiwcorpo.mcp.connector;

import java.time.InstantSource;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pl.aiwcorpo.mcp.connector.catalog.CatalogBuilder;
import pl.aiwcorpo.mcp.connector.catalog.CatalogService;
import pl.aiwcorpo.mcp.connector.config.ConnectorSettings;
import pl.aiwcorpo.mcp.connector.registry.ConnectorServerRegistry;
import pl.aiwcorpo.mcp.connector.registry.ServerRuntime;
import pl.aiwcorpo.mcp.connector.tls.ForeignLegProbe;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;
import pl.aiwcorpo.mcp.platform.connector.ConnectorAdmission;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.manifest.ManifestGenerator;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConnectorSettings.class)
class ConnectorConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectorConfiguration.class);

    @Bean
    TrustedAuthorities trustedAuthorities(ConnectorSettings settings) {
        return new TrustedAuthorities(settings.trustedCas());
    }

    @Bean
    ConnectorAdmission connectorAdmission(ConnectorSettings settings) {
        return new ConnectorAdmission(new Budget(settings.maxInFlight(), settings.maxInFlightBytes()));
    }

    @Bean(destroyMethod = "close")
    CatalogService catalogService(ConnectorAdmission admission, @Value("${aiwcorpo.mcp.platform.manifest.version}") String version) {
        // The manifest of a foreign server carries the version of that server; this is the one place that says which connector build runs.
        LOG.info("event=connector_version version={} contractsVersion={}", version, ManifestGenerator.CONTRACTS_VERSION);
        return new CatalogService(new CatalogBuilder(admission, InstantSource.system(), ManifestGenerator.CONTRACTS_VERSION),
                InstantSource.system());
    }

    @Bean
    ConnectorServerRegistry connectorRegistry(ConnectorSettings settings, ConnectorPolicyData policyData, TrustedAuthorities authorities,
                                              CatalogService catalogs) {
        return new ConnectorServerRegistry(InstantSource.system(), policyData, new ForeignLegProbe(authorities), authorities,
                settings.refusedAddresses(), new Budget(settings.maxInFlight(), settings.maxInFlightBytes()),
                config -> ServerRuntime.create(config, settings.refusedAddresses(), authorities), new ConnectorServerRegistry.Catalogs() {
                    @Override
                    public void watch(ServerRuntime runtime) {
                        catalogs.watch(runtime);
                    }

                    @Override
                    public void forget(String serverId) {
                        catalogs.forget(serverId);
                    }
                });
    }

    /** A configuration nobody asks about would keep its policy data past its term; the lookups drop what expired, this drops the rest. */
    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService registrySweeper(ConnectorServerRegistry registry) {
        ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "connector-registry-sweep");
            thread.setDaemon(true);
            return thread;
        });
        sweeper.scheduleWithFixedDelay(registry::sweep, 30, 30, TimeUnit.SECONDS);
        return sweeper;
    }
}
