package pl.aiwcorpo.mcp.connector.registry;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Valid {@code ConnectorServerConfig} documents for the tests of the registry and of the endpoint, changed field by field. */
public final class ConfigBodies {

    public static final String CONFIG_ID = "3f0c2a9e-4d4b-4c51-9a53-1e0f0c7d2b11";
    public static final String OTHER_CONFIG_ID = "7a1d5b20-9c3e-4f6a-8b21-0d4e6f8a1c33";
    public static final long REVISION = 1795771800000L;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ConfigBodies() {
    }

    public static ObjectNode wiki(String url, long revision) {
        return of("mcp-wiki", "wiki", CONFIG_ID, revision, url, false);
    }

    public static ObjectNode of(String serverId, String system, String configId, long revision, String url, boolean allowPlainHttp) {
        return (ObjectNode) JSON.readTree("""
                {"configId":"%s","revision":%d,"serverId":"%s","system":"%s",
                 "foreign":{"url":"%s","allowPlainHttp":%s,"tls":{"approved":null}},
                 "auth":{"mode":"user-secret","header":{"name":"Authorization","template":"Bearer {credential}"}},
                 "addressPolicy":{"refused":[]},
                 "tools":{"stripPrefix":"wiki_"},"resources":{},"resourceTemplates":{},"prompts":{},"schemaLimits":{},"limits":{}}
                """.formatted(configId, revision, serverId, system, url, allowPlainHttp));
    }

    public static ObjectNode approved(ObjectNode body, String mode, String fingerprint) {
        ObjectNode tls = (ObjectNode) body.at("/foreign/tls");
        ObjectNode approved = tls.putObject("approved");
        approved.put("mode", mode);
        if (fingerprint == null) {
            approved.putNull("fingerprint");
        } else {
            approved.put("fingerprint", fingerprint);
        }
        return body;
    }

    public static ObjectNode withDiscovery(ObjectNode body) {
        ObjectNode discovery = body.putObject("discovery");
        discovery.put("headerName", "X-Discovery-Key");
        discovery.put("headerValue", "discovery-secret-value");
        return body;
    }

    public static byte[] bytes(JsonNode body) {
        return body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
