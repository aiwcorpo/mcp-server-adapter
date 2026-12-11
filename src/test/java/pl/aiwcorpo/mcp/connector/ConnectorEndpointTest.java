package pl.aiwcorpo.mcp.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import pl.aiwcorpo.mcp.connector.registry.ConfigBodies;
import pl.aiwcorpo.mcp.connector.tls.CertificateView;
import pl.aiwcorpo.mcp.connector.tls.ForeignStub;
import pl.aiwcorpo.mcp.connector.tls.TestCertificates;
import pl.aiwcorpo.mcp.platform.test.TestGateway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The connector over HTTP, with TestGateway in place of the gateway and HTTPS stubs in place of the foreign servers. The stubs listen on a
 * private address of the host, because the address rule refuses loopback.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class ConnectorEndpointTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SERVER = "mcp-wiki";
    private static final String CONFIG_PATH = "/s/" + SERVER + "/.well-known/mcp-connector-config";
    private static final long REVISION = ConfigBodies.REVISION;

    private static final TestGateway GATEWAY = TestGateway.start(SERVER);
    private static final Path DIRECTORY = directory();
    private static final String ADDRESS = ForeignStub.privateAddress().orElse(null);
    private static final TestCertificates CERTIFICATES = ADDRESS == null ? null : TestCertificates.generate(DIRECTORY, ADDRESS);
    private static final Schema ACK = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(SchemaLocation.of("classpath:mcp-contracts/schemas/connector-config.schema.json#/$defs/ConnectorConfigAck"));

    private static ForeignStub selfSigned;
    private static ForeignStub signed;
    private static ForeignStub plain;

    private static Path directory() {
        try {
            return Files.createTempDirectory("connector-endpoint-test");
        } catch (IOException e) {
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
    static void startStubs() {
        assumeTrue(ADDRESS != null, "no private IPv4 address on this host: the foreign stub cannot pass the address rule");
        selfSigned = ForeignStub.https(ADDRESS, CERTIFICATES.selfSigned);
        signed = ForeignStub.https(ADDRESS, CERTIFICATES.signed);
        plain = ForeignStub.plain(ADDRESS);
    }

    @AfterAll
    static void stopStubs() {
        for (ForeignStub stub : new ForeignStub[]{selfSigned, signed, plain}) {
            if (stub != null) {
                stub.close();
            }
        }
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private String configId;
    private String otherConfigId;

    /** A DELETE leaves a tombstone for 15 minutes, so every test pushes under a configId of its own. */
    @BeforeEach
    void startFromNothing() throws Exception {
        delete(REVISION);
        configId = UUID.randomUUID().toString();
        otherConfigId = UUID.randomUUID().toString();
    }

    private ObjectNode wiki(String url, long revision) {
        return ConfigBodies.of(SERVER, "wiki", configId, revision, url, false);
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

    private Map<String, String> configToken(String serverId, long prv) {
        return GATEWAY.service().use("connector-config").audience(serverId).policyRevision(prv).mint().headers();
    }

    private HttpResponse<String> push(ObjectNode body) throws Exception {
        return push(body, body.get("revision").asLong());
    }

    private HttpResponse<String> push(ObjectNode body, long tokenRevision) throws Exception {
        return send("POST", CONFIG_PATH, configToken(SERVER, tokenRevision), ConfigBodies.bytes(body));
    }

    private HttpResponse<String> delete(long prv) throws Exception {
        return send("DELETE", CONFIG_PATH, configToken(SERVER, prv), null);
    }

    private JsonNode ackOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode ack = JSON.readTree(response.body());
        assertThat(ACK.validate(ack)).as("the acknowledgement must satisfy ConnectorConfigAck: %s", response.body()).isEmpty();
        return ack;
    }

    private String manifestStatusBody() throws Exception {
        HttpResponse<String> response = send("GET", "/s/" + SERVER + "/.well-known/mcp-manifest", Map.of(), null);
        return response.statusCode() + " " + response.body();
    }

    @Test
    void aBodyAnnouncedAboveTheLimitIsRefusedWithoutWaitingForItsBytes() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            StringBuilder request = new StringBuilder("POST /s/" + SERVER + "/mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n");
            GATEWAY.user().audience(SERVER).mint().headers().forEach((name, value) -> request.append(name).append(": ").append(value).append("\r\n"));
            request.append("Content-Type: application/json\r\nContent-Length: 2097152\r\n\r\n");
            out.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertThat(statusLine).startsWith("HTTP/1.1 413");
        }
    }

    private HttpResponse<String> mcp(Consumer<TestGateway.Token> token) throws Exception {
        TestGateway.Token user = GATEWAY.user().audience(SERVER);
        token.accept(user);
        String initialize = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\","
                + "\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
        Map<String, String> headers = new java.util.HashMap<>(user.mint().headers());
        headers.put("Accept", "application/json, text/event-stream");
        return send("POST", "/s/" + SERVER + "/mcp", headers, initialize.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256OfAuthorityFingerprint(Path pem) throws Exception {
        try (InputStream in = Files.newInputStream(pem)) {
            X509Certificate ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(CertificateView.fingerprint(ca).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        }
    }

    @Test
    void aServerWithoutAConfigurationIs409AndAnythingElseIs404() throws Exception {
        assertThat(manifestStatusBody()).isEqualTo("409 {\"error\":\"config_missing\",\"serverId\":\"mcp-wiki\"}");
        assertThat(send("GET", "/s/wiki/.well-known/mcp-manifest", Map.of(), null).statusCode()).isEqualTo(404);
        assertThat(send("GET", "/.well-known/mcp-manifest", Map.of(), null).statusCode()).isEqualTo(404);
        assertThat(mcp(user -> { }).statusCode()).isEqualTo(409);
    }

    @Test
    void aPushIsAnsweredWithTheCertificateOfTheForeignServerAndTheTrustDigest() throws Exception {
        JsonNode ack = ackOf(push(wiki(selfSigned.url("https"), REVISION)));

        assertThat(ack.get("accepted").asBoolean()).isTrue();
        assertThat(ack.get("revision").asLong()).isEqualTo(REVISION);
        assertThat(ack.get("configId").asString()).isEqualTo(configId);
        assertThat(ack.get("trustDigest").asString()).isEqualTo(sha256OfAuthorityFingerprint(CERTIFICATES.authorityPem));
        assertThat(ack.at("/foreign/status").asString()).isEqualTo("ok");
        assertThat(ack.at("/foreign/certificate/fingerprint").asString()).isEqualTo(TestCertificates.fingerprintOf(CERTIFICATES.selfSigned));
        assertThat(ack.at("/foreign/certificate/validatesAsCa").asBoolean()).isFalse();
        assertThat(ack.at("/catalog/status").asString()).isEqualTo("pending");
        assertThat(ack.get("discovery").asString()).isEqualTo("none");
    }

    @Test
    void aCertificateOfTheTrustedAuthorityValidatesAsCa() throws Exception {
        JsonNode ack = ackOf(push(wiki(signed.url("https"), REVISION)));

        assertThat(ack.at("/foreign/certificate/validatesAsCa").asBoolean()).isTrue();
        assertThat(ackOf(push(ConfigBodies.approved(wiki(signed.url("https"), REVISION + 1), "ca", null))).at("/foreign/status")
                .asString()).isEqualTo("ok");
    }

    @Test
    void theManifestWaitsForTheCatalogAndTheMcpEndpointForTheApprovalOfTheConnection() throws Exception {
        ackOf(push(wiki(selfSigned.url("https"), REVISION)));

        assertThat(manifestStatusBody()).isEqualTo("503 {\"error\":\"catalog_pending\"}");
        HttpResponse<String> unapproved = mcp(user -> { });
        assertThat(unapproved.statusCode()).isEqualTo(503);
        assertThat(unapproved.body()).isEqualTo("{\"error\":\"connection_not_approved\"}");

        String fingerprint = TestCertificates.fingerprintOf(CERTIFICATES.selfSigned);
        ackOf(push(ConfigBodies.approved(wiki(selfSigned.url("https"), REVISION + 1), "pinned", fingerprint)));
        assertThat(mcp(user -> { }).statusCode()).isNotIn(409, 503);
    }

    @Test
    void aPinnedFingerprintThatDiffersIsCertificateChanged() throws Exception {
        JsonNode ack = ackOf(push(ConfigBodies.approved(wiki(selfSigned.url("https"), REVISION), "pinned", "sha256:" + "0".repeat(64))));

        assertThat(ack.at("/foreign/status").asString()).isEqualTo("certificate_changed");
        assertThat(ack.at("/foreign/certificate/fingerprint").asString()).isEqualTo(TestCertificates.fingerprintOf(CERTIFICATES.selfSigned));
    }

    @Test
    void aPlainHttpServerNeedsTheFlagAndReportsNoCertificate() throws Exception {
        ObjectNode refused = wiki(plain.url("http"), REVISION);
        HttpResponse<String> response = push(refused);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).isEqualTo("{\"error\":\"config_rejected\",\"reason\":\"schema_invalid\"}");

        ObjectNode allowed = ConfigBodies.of(SERVER, "wiki", configId, REVISION, plain.url("http"), true);
        JsonNode ack = ackOf(push(ConfigBodies.approved(allowed, "plain", null)));
        assertThat(ack.at("/foreign/status").asString()).isEqualTo("ok");
        assertThat(ack.at("/foreign/certificate").isNull()).isTrue();
    }

    @Test
    void aLoopbackServerAndAClosedPortAreReportedNotRejected() throws Exception {
        JsonNode loopback = ackOf(push(wiki("https://127.0.0.1:" + selfSigned.port() + "/mcp", REVISION)));
        assertThat(loopback.at("/foreign/status").asString()).isEqualTo("address_refused");
        assertThat(loopback.at("/foreign/certificate").isNull()).isTrue();

        ObjectNode refusedRange = wiki(selfSigned.url("https"), REVISION + 1);
        ((tools.jackson.databind.node.ArrayNode) refusedRange.at("/addressPolicy/refused")).add(ADDRESS + "/32");
        assertThat(ackOf(push(refusedRange)).at("/foreign/status").asString()).isEqualTo("address_refused");
    }

    @Test
    void theDiscoveryHeaderIsWithheldUntilTheConnectionIsApprovedAndNeverEchoed() throws Exception {
        HttpResponse<String> first = push(ConfigBodies.withDiscovery(wiki(selfSigned.url("https"), REVISION)));
        assertThat(ackOf(first).get("discovery").asString()).isEqualTo("withheld_until_approval");
        assertThat(first.body()).doesNotContain("discovery-secret-value");

        String fingerprint = TestCertificates.fingerprintOf(CERTIFICATES.selfSigned);
        ObjectNode approved = ConfigBodies.approved(ConfigBodies.withDiscovery(wiki(selfSigned.url("https"), REVISION + 1)), "pinned", fingerprint);
        HttpResponse<String> second = push(approved);
        assertThat(ackOf(second).get("discovery").asString()).isEqualTo("sent");
        assertThat(second.body()).doesNotContain("discovery-secret-value");
    }

    @Test
    void aRejectedPushLeavesTheHeldConfigurationAsItWas() throws Exception {
        ackOf(push(wiki(selfSigned.url("https"), REVISION)));
        String url = selfSigned.url("https");

        ObjectNode otherServer = ConfigBodies.of("mcp-other", "other", configId, REVISION + 1, url, false);
        ObjectNode otherSystem = ConfigBodies.of(SERVER, "other", configId, REVISION + 1, url, false);
        ObjectNode noAuth = wiki(url, REVISION + 1);
        noAuth.remove("auth");
        ObjectNode unknownField = wiki(url, REVISION + 1);
        unknownField.put("extra", true);
        ObjectNode overBudget = wiki(url, REVISION + 1);
        ((ObjectNode) overBudget.get("limits")).put("maxConcurrentCalls", 64).put("maxResponseBytes", 16_777_216);
        ObjectNode userInfo = wiki("https://user:pw@" + ADDRESS + "/mcp", REVISION + 1);

        assertRejected(push(wiki(url, REVISION + 1), REVISION), "revision_mismatch");
        assertRejected(push(otherServer), "server_id_mismatch");
        assertRejected(push(otherSystem), "system_mismatch");
        assertRejected(push(noAuth), "schema_invalid");
        assertRejected(push(unknownField), "schema_invalid");
        assertRejected(push(userInfo), "schema_invalid");
        assertRejected(push(overBudget), "limits_over_budget");
        assertRejected(send("POST", CONFIG_PATH, configToken(SERVER, REVISION + 1), "{\"revision\":".getBytes(StandardCharsets.UTF_8)), "schema_invalid");

        JsonNode equal = ackOf(push(wiki(url, REVISION)));
        assertThat(equal.get("accepted").asBoolean()).isFalse();
        assertThat(equal.get("revision").asLong()).isEqualTo(REVISION);
    }

    private static void assertRejected(HttpResponse<String> response, String reason) {
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).get("error").asString()).isEqualTo("config_rejected");
        assertThat(JSON.readTree(response.body()).get("reason").asString()).isEqualTo(reason);
    }

    @Test
    void aBodyOverTheLimitIs413() throws Exception {
        byte[] huge = ("{\"pad\":\"" + "x".repeat(300 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);

        assertThat(send("POST", CONFIG_PATH, configToken(SERVER, REVISION), huge).statusCode()).isEqualTo(413);
    }

    @Test
    void anEqualPushIsNotAcceptedAndAnOtherConfigIdReplaces() throws Exception {
        String url = selfSigned.url("https");
        assertThat(ackOf(push(wiki(url, REVISION + 1))).get("accepted").asBoolean()).isTrue();

        JsonNode equal = ackOf(push(wiki(url, REVISION + 1)));
        JsonNode older = ackOf(push(wiki(url, REVISION)));
        assertThat(equal.get("accepted").asBoolean()).isFalse();
        assertThat(equal.get("revision").asLong()).isEqualTo(REVISION + 1);
        assertThat(equal.at("/foreign/status").asString()).isEqualTo("ok");
        assertThat(older.get("accepted").asBoolean()).isFalse();
        assertThat(older.get("revision").asLong()).isEqualTo(REVISION + 1);

        ObjectNode readded = ConfigBodies.of(SERVER, "wiki", otherConfigId, REVISION, url, false);
        JsonNode replaced = ackOf(push(readded));
        assertThat(replaced.get("accepted").asBoolean()).isTrue();
        assertThat(replaced.get("revision").asLong()).isEqualTo(REVISION);
        assertThat(replaced.get("configId").asString()).isEqualTo(otherConfigId);
    }

    @Test
    void aDeleteIs204LeavesATombstoneAndTheServerAnswers409() throws Exception {
        String url = selfSigned.url("https");
        ackOf(push(wiki(url, REVISION)));

        assertThat(delete(REVISION).statusCode()).isEqualTo(204);
        assertThat(delete(REVISION).statusCode()).isEqualTo(204);
        assertThat(manifestStatusBody()).startsWith("409 ");

        JsonNode late = ackOf(push(wiki(url, REVISION)));
        assertThat(late.get("accepted").asBoolean()).isFalse();
        assertThat(manifestStatusBody()).startsWith("409 ");

        JsonNode readded = ackOf(push(ConfigBodies.of(SERVER, "wiki", otherConfigId, REVISION, url, false)));
        assertThat(readded.get("accepted").asBoolean()).isTrue();
        assertThat(manifestStatusBody()).startsWith("503 ");
    }

    @Test
    void theConfigurationPathAcceptsOnlyItsOwnPurposeAndTheOtherPathsRefuseIt() throws Exception {
        byte[] body = ConfigBodies.bytes(wiki(selfSigned.url("https"), REVISION));

        Map<String, String> callToken = GATEWAY.service().audience(SERVER).policyRevision(REVISION).mint().headers();
        assertThat(send("POST", CONFIG_PATH, callToken, body).statusCode()).isEqualTo(401);
        assertThat(send("POST", CONFIG_PATH, Map.of(), body).statusCode()).isEqualTo(401);
        assertThat(send("POST", CONFIG_PATH, configToken("mcp-other", REVISION), body).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/s/" + SERVER + "/mcp", configToken(SERVER, REVISION), body).statusCode()).isEqualTo(401);
        assertThat(manifestStatusBody()).startsWith("409 ");
    }
}
