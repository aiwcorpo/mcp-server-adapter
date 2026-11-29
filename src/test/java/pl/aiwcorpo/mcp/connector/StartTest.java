package pl.aiwcorpo.mcp.connector;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import pl.aiwcorpo.mcp.connector.registry.ConnectorServerRegistry;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class StartTest {

    @Autowired
    ConnectorRegistry registry;

    @Test
    void startsInMultiServerModeWithItsRegistryAndNoServerId() {
        assertThat(registry).isInstanceOf(ConnectorServerRegistry.class);
        assertThat(registry.configHeld("mcp-wiki")).isFalse();
    }
}
