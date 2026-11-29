package pl.aiwcorpo.mcp.connector.config;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The settings of the process, from the environment. Everything about a foreign server comes from the configuration the gateway pushes.
 *
 * @param maxInFlight      operations in flight in the process, shared by all servers
 * @param maxInFlightBytes bytes those operations may reserve
 * @param refusedAddresses ranges the connector never connects to, added to the list the gateway sends with each server
 * @param trustedCas       PEM files of authorities trusted besides the JVM store, for foreign servers approved in {@code ca} mode
 */
@ConfigurationProperties("aiwcorpo.mcp.connector")
public record ConnectorSettings(@DefaultValue("64") int maxInFlight, @DefaultValue("268435456") long maxInFlightBytes,
                                @DefaultValue List<String> refusedAddresses, @DefaultValue List<Path> trustedCas) {
}
