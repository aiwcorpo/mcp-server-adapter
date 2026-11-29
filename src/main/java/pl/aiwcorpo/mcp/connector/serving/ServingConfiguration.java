package pl.aiwcorpo.mcp.connector.serving;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pl.aiwcorpo.mcp.platform.autoconfigure.McpPlatformProperties;
import pl.aiwcorpo.mcp.platform.connector.ConnectorAdmission;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.error.McpErrorMapper;

@Configuration(proxyBeanMethods = false)
class ServingConfiguration {

    @Bean
    ToolCalls toolCalls(ConnectorAdmission admission, ConnectorPolicyData policyData, McpErrorMapper errors,
                        ObjectProvider<MeterRegistry> meters, McpPlatformProperties platform) {
        return new ToolCalls(admission, policyData, ForeignAuthentication.standard(), errors, new ForeignFailures(meters.getIfAvailable()),
                platform.getAuditLoggerName());
    }
}
