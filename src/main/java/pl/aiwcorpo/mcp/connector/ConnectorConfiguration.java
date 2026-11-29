package pl.aiwcorpo.mcp.connector;

import java.time.InstantSource;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pl.aiwcorpo.mcp.connector.config.ConnectorSettings;
import pl.aiwcorpo.mcp.connector.registry.ConnectorServerRegistry;
import pl.aiwcorpo.mcp.connector.tls.ForeignLegProbe;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConnectorSettings.class)
class ConnectorConfiguration {

    @Bean
    TrustedAuthorities trustedAuthorities(ConnectorSettings settings) {
        return new TrustedAuthorities(settings.trustedCas());
    }

    @Bean
    ConnectorServerRegistry connectorRegistry(ConnectorSettings settings, ConnectorPolicyData policyData, TrustedAuthorities authorities) {
        return new ConnectorServerRegistry(InstantSource.system(), policyData, new ForeignLegProbe(authorities), authorities,
                settings.refusedAddresses(), new Budget(settings.maxInFlight(), settings.maxInFlightBytes()));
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
