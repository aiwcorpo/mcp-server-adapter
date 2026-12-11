package pl.aiwcorpo.mcp.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import pl.aiwcorpo.mcp.connector.StubForeignServer.Reply;
import pl.aiwcorpo.mcp.connector.catalog.CatalogBuilder;
import pl.aiwcorpo.mcp.connector.registry.ConfigBodies;
import pl.aiwcorpo.mcp.connector.registry.ConnectorServerRegistry;
import pl.aiwcorpo.mcp.connector.tls.ForeignStub;
import pl.aiwcorpo.mcp.connector.tls.TestCertificates;
import pl.aiwcorpo.mcp.manifest.DefinitionHash;
import pl.aiwcorpo.mcp.manifest.ManifestRules;
import pl.aiwcorpo.mcp.platform.connector.ConnectorAdmission;
import pl.aiwcorpo.mcp.platform.manifest.ManifestGenerator;
import pl.aiwcorpo.mcp.platform.test.TestGateway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The connector end to end: the catalog and manifest of a foreign server, the tools of the MCP endpoint, the call through to a stub of the
 * foreign server and the limits that keep one server from starving another. The stubs listen on a private address of the host, because the
 * address rule refuses loopback.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class ConnectorServingTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String WIKI = "mcp-wiki";
    private static final String OTHER = "mcp-other";
    private static final long REVISION = ConfigBodies.REVISION;
    private static final String CLIENT = "wiki-client";

    private static final TestGateway GATEWAY = TestGateway.start(WIKI);
    private static final String ADDRESS = ForeignStub.privateAddress().orElse(null);
    private static final Path DIRECTORY = directory();
    private static final TestCertificates CERTIFICATES = ADDRESS == null ? null : TestCertificates.generate(DIRECTORY, ADDRESS);

    private static Path directory() {
        try {
            return Files.createTempDirectory("connector-serving-test");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("aiwcorpo.mcp.platform.internal-jwt.issuer", () -> TestGateway.ISSUER);
        registry.add("aiwcorpo.mcp.platform.internal-jwt.jwks-uri", GATEWAY::jwksUri);
        registry.add("aiwcorpo.mcp.platform.internal-jwt.replay-store", () -> "memory");
        if (CERTIFICATES != null) {
            registry.add("aiwcorpo.mcp.connector.trusted-cas", () -> CERTIFICATES.authorityPem.toString());
        }
    }

    @BeforeAll
    static void needsAPrivateAddress() {
        assumeTrue(ADDRESS != null, "no private IPv4 address on this host: the foreign stub cannot pass the address rule");
    }

    @LocalServerPort
    int port;

    @Autowired
    ConnectorServerRegistry registry;

    @Autowired
    ConnectorAdmission admission;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<StubForeignServer> stubs = new ArrayList<>();
    private StubForeignServer wiki;
    private String configId;

    @BeforeEach
    void freshServers() throws Exception {
        for (String server : List.of(WIKI, OTHER)) {
            send("DELETE", "/s/" + server + "/.well-known/mcp-connector-config", GATEWAY.service().use("connector-config").audience(server)
                    .policyRevision(REVISION).mint().headers(), null);
        }
        configId = UUID.randomUUID().toString();
        wiki = stub();
        wiki.requireAuthorization(false).tools(Fixtures.atlassianTools()).onCall(call -> Reply.text("{\"key\":\"ABC-1\"}"));
    }

    @AfterEach
    void stopStubs() {
        stubs.forEach(StubForeignServer::close);
        stubs.clear();
    }

    private StubForeignServer stub() {
        StubForeignServer created = new StubForeignServer(ADDRESS);
        stubs.add(created);
        return created;
    }

    private HttpResponse<String> send(String method, String path, Map<String, String> headers, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode config(String server, String system, StubForeignServer foreign) {
        ObjectNode body = ConfigBodies.of(server, system, configId, REVISION, foreign.mcpUrl(), true);
        ConfigBodies.approved(body, "plain", null);
        ((ObjectNode) body.get("tools")).put("stripPrefix", "jira_");
        ((ObjectNode) body.at("/auth/header")).put("template", "Token {credential}");
        return body;
    }

    private JsonNode push(ObjectNode body) throws Exception {
        String server = body.get("serverId").asString();
        HttpResponse<String> response = send("POST", "/s/" + server + "/.well-known/mcp-connector-config",
                GATEWAY.service().use("connector-config").audience(server).policyRevision(body.get("revision").asLong()).mint().headers(),
                ConfigBodies.bytes(body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private void pushPolicyData(String server, List<String> clients) throws Exception {
        pushPolicyData(server, clients, null);
    }

    private void pushPolicyData(String server, List<String> clients, List<String> agentClients) throws Exception {
        String agents = agentClients == null ? "" : ",\"allowedAgentClients\":" + JSON.writeValueAsString(agentClients);
        String body = "{\"revision\":" + REVISION + ",\"scopeMapping\":[],\"overrides\":[],\"allowedClients\":" + JSON.writeValueAsString(clients) + agents + "}";
        HttpResponse<String> response = send("POST", "/s/" + server + "/.well-known/mcp-policy-data",
                GATEWAY.service().use("policy-data").audience(server).policyRevision(REVISION).mint().headers(), body.getBytes(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private HttpResponse<String> manifest(String server) throws Exception {
        return send("GET", "/s/" + server + "/.well-known/mcp-manifest", Map.of(), null);
    }

    private JsonNode waitForManifest(String server) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = manifest(server);
            if (response.statusCode() == 200) {
                return JSON.readTree(response.body());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no catalog for " + server + " within 15 s");
    }

    private void connect(String server, String system, StubForeignServer foreign) throws Exception {
        push(config(server, system, foreign));
        pushPolicyData(server, List.of(CLIENT));
        waitForManifest(server);
    }

    private static Map<String, String> credential(String value) {
        return Map.of("X-MCP-Credential", "Bearer " + value, "X-MCP-Credential-Type", "user-secret");
    }

    private JsonNode rpc(String server, String method, String params, TestGateway.Token token, Map<String, String> extra) throws Exception {
        Map<String, String> headers = new HashMap<>(token.mint().headers());
        headers.putAll(extra);
        headers.put("Accept", "application/json, text/event-stream");
        String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":" + params + "}";
        HttpResponse<String> response = send("POST", "/s/" + server + "/mcp", headers, body.getBytes(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private TestGateway.Token user(String server) {
        return GATEWAY.user().audience(server).client(CLIENT).policyRevision(REVISION);
    }

    private JsonNode call(String server, String tool, String arguments, Map<String, String> extra) throws Exception {
        return rpc(server, "tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}", user(server).tool(tool), extra);
    }

    private static JsonNode errorOf(JsonNode response) {
        assertThat(response.at("/result/isError").asBoolean()).as(response.toString()).isTrue();
        return JSON.readTree(response.at("/result/content/0/text").asString());
    }

    @Test
    void theManifestListsTheToolsWithHintsAndHashesThatTheContractLibraryAgreesWith() throws Exception {
        JsonNode ack = push(config(WIKI, "wiki", wiki));
        assertThat(ack.at("/catalog/status").asString()).isEqualTo("pending");

        JsonNode manifest = waitForManifest(WIKI);

        assertThat(ManifestRules.violations(manifest.toString())).isEmpty();
        assertThat(manifest.get("source").asString()).isEqualTo("adapter");
        assertThat(manifest.at("/credential/acceptedTypes/0").asString()).isEqualTo("user-secret");
        List<String> names = new ArrayList<>();
        manifest.get("tools").forEach(tool -> names.add(tool.get("name").asString()));
        assertThat(names).containsExactlyInAnyOrder("get_issue", "search", "get_transitions", "delete_issue", "add_comment", "transition_issue",
                "get_all_projects");
        for (JsonNode tool : manifest.get("tools")) {
            assertThat(tool.get("definitionHash").asString()).isEqualTo(DefinitionHash.ofManifestTool(manifest.toString(), tool.get("name").asString()));
            assertThat(tool.has("risk")).isFalse();
            assertThat(tool.has("action")).isFalse();
        }
        JsonNode getIssue = tool(manifest, "get_issue");
        assertThat(getIssue.at("/definition/annotations/readOnlyHint").asBoolean()).isTrue();
        assertThat(tool(manifest, "delete_issue").at("/definition/annotations/destructiveHint").asBoolean()).isTrue();

        JsonNode equal = push(config(WIKI, "wiki", wiki));
        assertThat(equal.get("accepted").asBoolean()).isFalse();
        assertThat(equal.at("/catalog/status").asString()).isEqualTo("ready");
        assertThat(equal.at("/catalog/skipped").asInt()).isZero();
        assertThat(equal.at("/catalog/builtAt").isString()).isTrue();
    }

    @Test
    void theManifestCarriesTheVersionOfTheForeignServerAndNotTheOneOfTheConnector() throws Exception {
        wiki.serverInfoVersion("2.3.28");
        push(config(WIKI, "wiki", wiki));
        pushPolicyData(WIKI, List.of(CLIENT));

        JsonNode manifest = waitForManifest(WIKI);

        assertThat(manifest.get("version").asString()).isEqualTo("2.3.28");
        assertThat(ManifestRules.violations(manifest.toString())).isEmpty();
        JsonNode initialize = rpc(WIKI, "initialize", "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{}}", user(WIKI), Map.of());
        assertThat(initialize.at("/result/serverInfo/name").asString()).isEqualTo("mcp-connector");
        assertThat(initialize.at("/result/serverInfo/version").asString()).isNotEqualTo("2.3.28").isNotEmpty();
    }

    @Test
    void theLastKnownVersionStaysWhenTheServerRefusesTheListBeforeItSaysWhichVersionItIs() throws Exception {
        wiki.serverInfoVersion("2.3.28");
        ObjectNode body = config(WIKI, "wiki", wiki);
        ConfigBodies.withDiscovery(body);
        ((ObjectNode) body.at("/foreign/tls")).putNull("approved");
        assertThat(push(body).get("discovery").asString()).isEqualTo("withheld_until_approval");
        pushPolicyData(WIKI, List.of(CLIENT));
        assertThat(waitForManifest(WIKI).get("version").asString()).isEqualTo("2.3.28");

        wiki.requireAuthorization(true).requireHeader("X-Discovery-Key").serverInfoVersion("9.9.9");
        var runtime = registry.runtime(WIKI).orElseThrow();
        boolean built = new CatalogBuilder(admission, java.time.InstantSource.system(), ManifestGenerator.CONTRACTS_VERSION).build(runtime);

        assertThat(built).isTrue();
        assertThat(runtime.catalog().tools()).isEmpty();
        assertThat(runtime.catalog().version()).isEqualTo("2.3.28");
        assertThat(JSON.readTree(manifest(WIKI).body()).get("version").asString()).isEqualTo("2.3.28");
    }

    @Test
    void aVersionThatIsNoSemVerStillGivesAManifestTheContractAccepts() throws Exception {
        wiki.serverInfoVersion("2024.11.05 (nightly)");
        push(config(WIKI, "wiki", wiki));
        pushPolicyData(WIKI, List.of(CLIENT));

        JsonNode manifest = waitForManifest(WIKI);

        assertThat(manifest.get("version").asString()).isEqualTo("0.0.0+2024.11.05--nightly-");
        assertThat(ManifestRules.violations(manifest.toString())).isEmpty();
    }

    @Test
    void aServerThatReportsNoVersionIsZeroZeroZero() throws Exception {
        wiki.serverInfoVersion(null);
        push(config(WIKI, "wiki", wiki));
        pushPolicyData(WIKI, List.of(CLIENT));

        JsonNode manifest = waitForManifest(WIKI);

        assertThat(manifest.get("version").asString()).isEqualTo("0.0.0");
        assertThat(ManifestRules.violations(manifest.toString())).isEmpty();
    }

    private static JsonNode tool(JsonNode manifest, String name) {
        for (JsonNode tool : manifest.get("tools")) {
            if (tool.get("name").asString().equals(name)) {
                return tool;
            }
        }
        throw new AssertionError("no tool " + name);
    }

    @Test
    void toolsListAnswersFromTheCatalogWithoutAskingTheForeignServerAgain() throws Exception {
        connect(WIKI, "wiki", wiki);
        int before = wiki.requests().size();

        JsonNode response = rpc(WIKI, "tools/list", "{}", user(WIKI), Map.of());

        assertThat(response.at("/result/tools")).hasSize(7);
        assertThat(response.at("/result/tools/0/inputSchema/type").asString()).isEqualTo("object");
        assertThat(wiki.requests()).hasSize(before);
    }

    @Test
    void aCallReachesTheForeignServerWithOnlyTheHeaderOfTheTemplate() throws Exception {
        wiki.setCookie(true);
        connect(WIKI, "wiki", wiki);
        int before = wiki.requests().size();
        int sessionsBefore = wiki.deletedSessions().size();

        JsonNode response = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));

        assertThat(response.at("/result/isError").isMissingNode()).isTrue();
        assertThat(JSON.readTree(response.at("/result/content/0/text").asString()).get("kind").asString()).isEqualTo("untrusted-data");
        assertThat(wiki.calls()).singleElement().satisfies(seen -> {
            assertThat(seen.tool()).isEqualTo("jira_get_issue");
            assertThat(seen.authorization()).isEqualTo("Token alice-pat");
        });
        List<Map<String, String>> sent = wiki.requests().subList(before, wiki.requests().size());
        assertThat(sent).isNotEmpty().allSatisfy(headers -> {
            assertThat(headers.keySet()).noneMatch(name -> name.startsWith("x-mcp-"));
            assertThat(headers).doesNotContainKeys("cookie", "x-gateway-token");
            assertThat(headers.get("authorization")).isEqualTo("Token alice-pat");
        });
        assertThat(wiki.deletedSessions()).hasSize(sessionsBefore + 1);
    }

    @Test
    void aCallWithoutACredentialIsCredentialRequiredAndNeverReachesTheForeignServer() throws Exception {
        connect(WIKI, "wiki", wiki);

        JsonNode error = errorOf(call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", Map.of()));

        assertThat(error.get("error").asString()).isEqualTo("credential_required");
        assertThat(error.get("system").asString()).isEqualTo("wiki");
        assertThat(wiki.calls()).isEmpty();
    }

    @Test
    void aForeignServerThatRefusesTheCredentialIsCredentialRequired() throws Exception {
        wiki.requireHeaderForCalls("X-Never-Sent");
        connect(WIKI, "wiki", wiki);

        JsonNode error = errorOf(call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat")));

        assertThat(error.get("error").asString()).isEqualTo("credential_required");
    }

    @Test
    void argumentsOutsideTheBoundedSchemaAndClientsOutsideTheListNeverReachTheForeignServer() throws Exception {
        connect(WIKI, "wiki", wiki);

        JsonNode invalid = errorOf(call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\",\"unknown\":1}", credential("alice-pat")));
        JsonNode missing = errorOf(call(WIKI, "get_issue", "{}", credential("alice-pat")));
        JsonNode stranger = errorOf(rpc(WIKI, "tools/call", "{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}",
                user(WIKI).client("someone-else").tool("get_issue"), credential("alice-pat")));

        assertThat(invalid.get("error").asString()).isEqualTo("invalid_argument");
        assertThat(missing.get("error").asString()).isEqualTo("invalid_argument");
        assertThat(stranger.get("error").asString()).isEqualTo("access_denied");
        assertThat(wiki.calls()).isEmpty();
    }

    @Test
    void aCallOverPlainHttpWithAnApprovalForTlsNeverSendsTheCredential() throws Exception {
        ObjectNode body = config(WIKI, "wiki", wiki);
        ConfigBodies.approved(body, "ca", null);
        push(body);
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);

        Map<String, String> headers = new HashMap<>(user(WIKI).tool("get_issue").mint().headers());
        headers.putAll(credential("alice-pat"));
        headers.put("Accept", "application/json, text/event-stream");
        String request = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}}";
        send("POST", "/s/" + WIKI + "/mcp", headers, request.getBytes(StandardCharsets.UTF_8));

        assertThat(wiki.calls()).isEmpty();
        assertThat(wiki.authorizations()).doesNotContain("Token alice-pat");
    }

    @Test
    void aToolThatIsNotInTheCatalogIsAnInvalidParamsError() throws Exception {
        connect(WIKI, "wiki", wiki);

        JsonNode response = call(WIKI, "not_there", "{}", credential("alice-pat"));

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(wiki.calls()).isEmpty();
    }

    @Test
    void resourcesAndPromptsAreNotServed() throws Exception {
        connect(WIKI, "wiki", wiki);

        for (String method : List.of("resources/list", "resources/templates/list", "prompts/list", "completion/complete", "logging/setLevel")) {
            JsonNode response = rpc(WIKI, method, "{}", user(WIKI), Map.of());
            assertThat(response.at("/error/code").asInt()).as(method).isEqualTo(-32601);
        }
        JsonNode initialize = rpc(WIKI, "initialize", "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{}}", user(WIKI), Map.of());
        assertThat(initialize.at("/result/capabilities").propertyNames()).containsExactly("tools");
    }

    @Test
    void aServerWithoutAuthenticationGetsNoHeaderAndNoCredentialIsForwarded() throws Exception {
        ObjectNode body = config(WIKI, "wiki", wiki);
        body.set("auth", JSON.readTree("{\"mode\":\"none\"}"));
        push(body);
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);

        JsonNode response = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("must-not-travel"));

        assertThat(response.at("/result/isError").isMissingNode()).isTrue();
        assertThat(wiki.authorizations()).allMatch("null"::equals);
        assertThat(JSON.readTree(manifest(WIKI).body()).at("/credential/required").asBoolean()).isFalse();
    }

    @Test
    void aServiceAccountCredentialGoesThroughTheSameTemplate() throws Exception {
        ObjectNode body = config(WIKI, "wiki", wiki);
        ((ObjectNode) body.get("auth")).put("mode", "service-account");
        push(body);
        pushPolicyData(WIKI, List.of(CLIENT));
        assertThat(waitForManifest(WIKI).at("/credential/acceptedTypes/0").asString()).isEqualTo("service-account");

        JsonNode response = rpc(WIKI, "tools/call", "{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}",
                user(WIKI).tool("get_issue"), Map.of("X-MCP-Credential", "Bearer svc-token", "X-MCP-Credential-Type", "service-account"));

        assertThat(response.at("/result/isError").isMissingNode()).isTrue();
        assertThat(wiki.calls()).singleElement().satisfies(seen -> assertThat(seen.authorization()).isEqualTo("Token svc-token"));
    }

    @Test
    void aCredentialOfATypeTheServerDoesNotAcceptIsNotForwarded() throws Exception {
        connect(WIKI, "wiki", wiki);
        assertThat(waitForManifest(WIKI).at("/credential/acceptedTypes/0").asString()).isEqualTo("user-secret");

        JsonNode wrongType = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}",
                Map.of("X-MCP-Credential", "Bearer shared-service-pat", "X-MCP-Credential-Type", "service-account"));
        JsonNode noType = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", Map.of("X-MCP-Credential", "Bearer shared-service-pat"));

        assertThat(errorOf(wrongType).get("error").asString()).isEqualTo("internal_error");
        assertThat(errorOf(noType).get("error").asString()).isEqualTo("internal_error");
        assertThat(wiki.calls()).isEmpty();
        assertThat(wiki.authorizations()).noneMatch(value -> value.contains("shared-service-pat"));
    }

    @Test
    void agentsAreJudgedByTheirOwnListAndNeverReachTheForeignServerOtherwise() throws Exception {
        push(config(WIKI, "wiki", wiki));
        pushPolicyData(WIKI, List.of(CLIENT), List.of("agent-reports"));
        waitForManifest(WIKI);
        String arguments = "{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}";
        Map<String, String> credential = credential("alice-pat");
        String actor = "{\"sub\":\"3b7e1f52-9c0a-4d6e-b8f4-71a2c5d90e13\",\"azp\":\"agent-reports\"}";

        JsonNode agent = rpc(WIKI, "tools/call", arguments, GATEWAY.user().audience(WIKI).client("agent-reports").policyRevision(REVISION)
                .tool("get_issue").extraClaim("pty", "agent"), credential);
        JsonNode delegated = rpc(WIKI, "tools/call", arguments, GATEWAY.user().audience(WIKI).client("agent-reports").policyRevision(REVISION)
                .tool("get_issue").extraClaim("pty", "delegated").extraClaim("act", JSON.readValue(actor, Map.class)), credential);
        assertThat(agent.at("/result/isError").isMissingNode()).as(agent.toString()).isTrue();
        assertThat(delegated.at("/result/isError").isMissingNode()).as(delegated.toString()).isTrue();
        assertThat(wiki.calls()).hasSize(2);

        JsonNode unlisted = rpc(WIKI, "tools/call", arguments, GATEWAY.user().audience(WIKI).client("agent-other").policyRevision(REVISION)
                .tool("get_issue").extraClaim("pty", "agent"), credential);
        JsonNode humanClientAsAgent = rpc(WIKI, "tools/call", arguments, GATEWAY.user().audience(WIKI).client(CLIENT).policyRevision(REVISION)
                .tool("get_issue").extraClaim("pty", "agent"), credential);
        JsonNode agentClientAsHuman = rpc(WIKI, "tools/call", arguments, GATEWAY.user().audience(WIKI).client("agent-reports")
                .policyRevision(REVISION).tool("get_issue"), credential);
        assertThat(unlisted.toString()).contains("access_denied");
        assertThat(humanClientAsAgent.toString()).contains("access_denied");
        assertThat(agentClientAsHuman.toString()).contains("access_denied");
        assertThat(wiki.calls()).as("a refused caller never reaches the foreign server").hasSize(2);

        assertThat(call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential).at("/result/isError").isMissingNode()).isTrue();
        assertThat(wiki.calls()).hasSize(3);
    }

    @Test
    void theDiscoveryHeaderGoesWithTheListsOnlyAndTheCredentialWithTheCallsOnly() throws Exception {
        wiki.requireAuthorization(true).requireHeader("X-Discovery-Key");
        ObjectNode body = config(WIKI, "wiki", wiki);
        ConfigBodies.withDiscovery(body);
        JsonNode ack = push(body);
        assertThat(ack.get("discovery").asString()).isEqualTo("sent");
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);
        wiki.requireAuthorization(false);

        call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));

        List<Map<String, String>> requests = wiki.requests();
        List<Map<String, String>> lists = requests.stream().filter(headers -> headers.containsKey("x-discovery-key")).toList();
        assertThat(lists).isNotEmpty().allSatisfy(headers -> {
            assertThat(headers.get("x-discovery-key")).isEqualTo("discovery-secret-value");
            assertThat(headers).doesNotContainKey("authorization");
        });
        assertThat(requests.stream().filter(headers -> "Token alice-pat".equals(headers.get("authorization"))))
                .isNotEmpty().allSatisfy(headers -> assertThat(headers).doesNotContainKey("x-discovery-key"));
    }

    @Test
    void aSlowServerFillsOnlyItsOwnPlacesAndAnotherServerStaysFast() throws Exception {
        StubForeignServer slow = wiki;
        slow.callDelayMillis(1500);
        StubForeignServer quick = stub().requireAuthorization(false).tools(Fixtures.atlassianTools()).onCall(call -> Reply.text("{\"key\":\"ABC-2\"}"));
        ObjectNode slowConfig = config(WIKI, "wiki", slow);
        ((ObjectNode) slowConfig.get("limits")).put("maxConcurrentCalls", 2);
        push(slowConfig);
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);
        push(config(OTHER, "other", quick));
        pushPolicyData(OTHER, List.of(CLIENT));
        waitForManifest(OTHER);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<JsonNode>> onSlow = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                onSlow.add(CompletableFuture.supplyAsync(() -> callQuietly(WIKI), executor));
            }
            Thread.sleep(300);
            long started = System.nanoTime();
            JsonNode fast = callQuietly(OTHER);
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(fast.at("/result/isError").isMissingNode()).as(fast.toString()).isTrue();
            assertThat(took).isLessThan(Duration.ofMillis(1200));
            List<JsonNode> answers = onSlow.stream().map(CompletableFuture::join).toList();
            long refused = answers.stream().filter(answer -> answer.at("/result/isError").asBoolean()
                    && JSON.readTree(answer.at("/result/content/0/text").asString()).get("error").asString().equals("upstream_unavailable")).count();
            assertThat(refused).isEqualTo(4);
            assertThat(slow.peakInFlight()).isEqualTo(2);
        }
    }

    private JsonNode callQuietly(String server) {
        try {
            return call(server, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aServerThatNeverAnswersAndOneThatAnswersTooMuchAreContainedAndTheOthersGoOn() throws Exception {
        StubForeignServer hanging = wiki.callDelayMillis(8000);
        ObjectNode hangingConfig = config(WIKI, "wiki", hanging);
        ((ObjectNode) hangingConfig.get("limits")).put("requestTimeoutMs", 1000);
        push(hangingConfig);
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);
        StubForeignServer flooding = stub().requireAuthorization(false).tools(Fixtures.atlassianTools()).onCall(call -> Reply.text("x".repeat(200_000)));
        ObjectNode floodConfig = config(OTHER, "other", flooding);
        ((ObjectNode) floodConfig.get("limits")).put("maxResponseBytes", 65536);
        push(floodConfig);
        pushPolicyData(OTHER, List.of(CLIENT));
        waitForManifest(OTHER);

        long started = System.nanoTime();
        JsonNode timedOut = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        JsonNode oversized = call(OTHER, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));

        assertThat(errorOf(timedOut).get("error").asString()).isEqualTo("upstream_unavailable");
        assertThat(took).isLessThan(Duration.ofSeconds(4));
        assertThat(errorOf(oversized).get("error").asString()).isEqualTo("internal_error");
    }

    @Test
    void aMovedServerIsRefusedBeforeTheCallNotAfter() throws Exception {
        connect(WIKI, "wiki", wiki);
        ObjectNode moved = ConfigBodies.of(WIKI, "wiki", configId, REVISION + 1, wiki.mcpUrl(), true);
        ConfigBodies.approved(moved, "plain", null);
        ((ObjectNode) moved.get("tools")).put("stripPrefix", "jira_");
        ((ObjectNode) moved.get("auth").get("header")).put("template", "Token {credential}");
        ((tools.jackson.databind.node.ArrayNode) moved.at("/addressPolicy/refused")).add(ADDRESS + "/32");
        wiki.reset();
        push(moved);
        pushPolicyData(WIKI, List.of(CLIENT));

        JsonNode error = errorOf(rpc(WIKI, "tools/call", "{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}",
                user(WIKI).tool("get_issue").policyRevision(REVISION), credential("alice-pat")));

        assertThat(error.get("error").asString()).isEqualTo("upstream_unavailable");
        assertThat(wiki.calls()).isEmpty();
    }

    private StubForeignServer secure(Path store) {
        StubForeignServer created = new StubForeignServer(ADDRESS, TestCertificates.serverContext(store));
        created.requireAuthorization(false).tools(Fixtures.atlassianTools()).onCall(call -> Reply.text("{\"key\":\"ABC-1\"}"));
        stubs.add(created);
        return created;
    }

    private ObjectNode secureConfig(StubForeignServer foreign, String mode, String fingerprint) {
        ObjectNode body = ConfigBodies.of(WIKI, "wiki", configId, REVISION, foreign.mcpUrl(), false);
        ((ObjectNode) body.get("tools")).put("stripPrefix", "jira_");
        ((ObjectNode) body.at("/auth/header")).put("template", "Token {credential}");
        return mode == null ? body : ConfigBodies.approved(body, mode, fingerprint);
    }

    @Test
    void aPinnedCertificateIsTheOnlyOneTheCallsAcceptAndTheTrustIsNotSharedWithAnotherPin() throws Exception {
        StubForeignServer pinnedServer = secure(CERTIFICATES.selfSigned);
        String right = TestCertificates.fingerprintOf(CERTIFICATES.selfSigned);
        push(secureConfig(pinnedServer, "pinned", right));
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);

        JsonNode served = call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat"));
        assertThat(served.at("/result/isError").isMissingNode()).isTrue();
        assertThat(pinnedServer.calls()).hasSize(1);

        ObjectNode otherPin = ConfigBodies.approved(secureConfig(pinnedServer, null, null), "pinned", TestCertificates.fingerprintOf(CERTIFICATES.signed));
        otherPin.put("revision", REVISION + 1);
        JsonNode ack = push(otherPin);
        assertThat(ack.at("/foreign/status").asString()).isEqualTo("certificate_changed");
        pushPolicyData(WIKI, List.of(CLIENT));
        JsonNode refused = errorOf(rpc(WIKI, "tools/call", "{\"name\":\"get_issue\",\"arguments\":{\"issue_key\":\"ABC-1\"}}",
                user(WIKI).tool("get_issue"), credential("alice-pat")));
        assertThat(refused.get("error").asString()).isEqualTo("upstream_unavailable");
        assertThat(pinnedServer.calls()).hasSize(1);
        assertThat(manifest(WIKI).statusCode()).isEqualTo(503);
    }

    @Test
    void caModeAcceptsAChainOfTheTrustedAuthorityAndRefusesASelfSignedCertificate() throws Exception {
        StubForeignServer signedServer = secure(CERTIFICATES.signed);
        push(secureConfig(signedServer, "ca", null));
        pushPolicyData(WIKI, List.of(CLIENT));
        waitForManifest(WIKI);
        assertThat(call(WIKI, "get_issue", "{\"issue_key\":\"ABC-1\"}", credential("alice-pat")).at("/result/isError").isMissingNode()).isTrue();

        StubForeignServer selfSignedServer = secure(CERTIFICATES.selfSigned);
        ObjectNode other = secureConfig(selfSignedServer, "ca", null);
        other.put("revision", REVISION + 1);
        assertThat(push(other).at("/foreign/status").asString()).isEqualTo("certificate_changed");
        assertThat(selfSignedServer.calls()).isEmpty();
        assertThat(manifest(WIKI).statusCode()).isEqualTo(503);
    }

    @Test
    void beforeTheApprovalOnlyTheCatalogIsBuiltAndNoCallGoesOut() throws Exception {
        StubForeignServer selfSignedServer = secure(CERTIFICATES.selfSigned);
        push(secureConfig(selfSignedServer, null, null));
        pushPolicyData(WIKI, List.of(CLIENT));

        assertThat(waitForManifest(WIKI).get("tools")).hasSize(7);
        HttpResponse<String> response = send("POST", "/s/" + WIKI + "/mcp", new HashMap<>(user(WIKI).tool("get_issue").mint().headers()),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_issue\",\"arguments\":{}}}".getBytes(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"error\":\"connection_not_approved\"}");
        assertThat(selfSignedServer.calls()).isEmpty();
        assertThat(selfSignedServer.requests()).allSatisfy(headers -> assertThat(headers).doesNotContainKey("authorization"));
    }
}
