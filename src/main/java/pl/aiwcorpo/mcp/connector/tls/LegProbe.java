package pl.aiwcorpo.mcp.connector.tls;

import java.time.Duration;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;

/** Looks at the leg from the connector to a foreign server; the seam that keeps the registry testable without a network. */
@FunctionalInterface
public interface LegProbe {

    LegObservation.Result probe(ForeignUrl url, AddressRule rule, LegObservation.Approved approved, Duration timeout);
}
