package pl.aiwcorpo.mcp.connector.foreign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import pl.aiwcorpo.mcp.connector.Fixtures;
import pl.aiwcorpo.mcp.connector.StubForeignServer;
import pl.aiwcorpo.mcp.connector.StubForeignServer.Reply;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class ForeignMcpClientTest {

    private StubForeignServer stub;

    @BeforeEach
    void start() {
        stub = new StubForeignServer().tools(Fixtures.atlassianTools());
    }

    @AfterEach
    void stop() {
        stub.close();
    }

    private ForeignMcpClient client(long maxResponseBytes) {
        return new ForeignMcpClient(ForeignMcpClient.httpClient(Duration.ofSeconds(2), null), URI.create(stub.mcpUrl()), Duration.ofSeconds(5),
                maxResponseBytes);
    }

    private ForeignMcpClient client() {
        return client(1_048_576L);
    }

    private static Map<String, String> token(String value) {
        return Map.of("Authorization", value);
    }

    private static JsonNode args() {
        return Fixtures.tree("{\"issue_key\":\"ABC-1\"}");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void listsToolsFromAnEventStreamAndFromPlainJson(boolean eventStream) {
        stub.eventStream(eventStream);

        ForeignMcpClient.ToolList listed = client().listTools(token("Token discovery"));

        assertThat(listed.tools()).extracting(tool -> tool.get("name").asString()).contains("jira_get_issue", "jira_search");
        assertThat(stub.authorizations()).isNotEmpty().allMatch("Token discovery"::equals);
    }

    @Test
    void readsTheVersionTheServerReportsAndCutsIt() {
        stub.serverInfoVersion("2.3.28");
        assertThat(client().listTools(token("Token discovery")).serverVersion()).isEqualTo("2.3.28");

        stub.serverInfoVersion("x".repeat(500));
        assertThat(client().listTools(token("Token discovery")).serverVersion()).hasSize(ForeignMcpClient.MAX_REPORTED_VERSION);

        stub.serverInfoVersion(null);
        assertThat(client().listTools(token("Token discovery")).serverVersion()).isNull();

        stub.serverInfoVersion("   ");
        assertThat(client().listTools(token("Token discovery")).serverVersion()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void callsAToolWithTheCredentialOfTheUserAndNothingElseOfTheRequest(boolean eventStream) {
        stub.eventStream(eventStream).onCall(call -> Reply.text("{\"key\":\"ABC-1\"}"));

        JsonNode result = client().callTool("jira_get_issue", args(), token("Token alice-pat"));

        assertThat(result.at("/content/0/text").asString()).isEqualTo("{\"key\":\"ABC-1\"}");
        assertThat(stub.calls()).singleElement().satisfies(call -> {
            assertThat(call.tool()).isEqualTo("jira_get_issue");
            assertThat(call.arguments().path("issue_key").asString()).isEqualTo("ABC-1");
            assertThat(call.authorization()).isEqualTo("Token alice-pat");
            assertThat(call.requestId()).isNull();
            assertThat(call.sessionId()).startsWith("stub-session-");
        });
    }

    @Test
    void everyCallOpensItsOwnSessionAndClosesIt() {
        ForeignMcpClient client = client();

        client.callTool("jira_get_issue", args(), token("Token alice-pat"));
        client.callTool("jira_get_issue", args(), token("Token bob-pat"));

        assertThat(stub.calls()).extracting(StubForeignServer.Call::sessionId).doesNotHaveDuplicates();
        assertThat(stub.calls()).extracting(StubForeignServer.Call::authorization).containsExactly("Token alice-pat", "Token bob-pat");
        assertThat(stub.deletedSessions()).hasSize(2);
    }

    @Test
    void anErrorResultAndAJsonRpcErrorAreDenied() {
        stub.onCall(call -> Reply.errorResult("Issue does not exist: ABC-404 at https://jira.corp.test"));
        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class, ex -> {
                    assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.DENIED);
                    assertThat(ex.getMessage()).doesNotContain("ABC-404", "jira.corp.test");
                });

        stub.onCall(call -> Reply.rpcError(-32602));
        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.DENIED));
    }

    @Test
    void unauthorizedAndForbiddenAnswersAreDeniedAndServerErrorsAreUnavailable() {
        stub.onCall(call -> Reply.status(403));
        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class, ex -> {
                    assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.DENIED);
                    assertThat(ex.httpStatus()).isEqualTo(403);
                });

        stub.onCall(call -> Reply.status(500));
        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAVAILABLE));
    }

    @Test
    void aRefusedConnectionIsUnavailable() {
        ForeignMcpClient client = client();
        stub.close();

        assertThatThrownBy(() -> client.callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAVAILABLE));
    }

    @Test
    void aRedirectIsNotFollowedSoTheCredentialStaysAtTheConfiguredAddress() {
        try (StubForeignServer elsewhere = new StubForeignServer().requireAuthorization(false)) {
            stub.redirectCallsTo(elsewhere.url() + "/mcp");

            assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token alice-pat")))
                    .isInstanceOf(ForeignCallException.class);

            assertThat(elsewhere.authorizations()).isEmpty();
        }
    }

    @Test
    void aResponseOverTheLimitIsRefused() {
        stub.onCall(call -> Reply.text("x".repeat(5000)));

        assertThatThrownBy(() -> client(2000).callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.OVERSIZE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAnswerWithMoreTokensThanTheTreeLimitIsMalformedThoughItsBytesFit(boolean eventStream) {
        String content = "{}" + ",{}".repeat(200_000);
        stub.eventStream(eventStream).onCall(call -> new Reply(200, "{\"content\":[" + content + "]}"));

        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class, ex -> {
                    assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAVAILABLE);
                    assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.MALFORMED);
                });
    }

    @Test
    void aResponseWithMoreTokensThanTheParserAllowsIsMalformed() {
        stub.onCall(call -> new Reply(200, "{\"values\":[" + "0,".repeat(150_000) + "0]}"));

        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.MALFORMED));
    }

    @Test
    void anOperationConnectsToTheCheckedAddressAndNamesTheHostInTheHeader() throws Exception {
        URI named = URI.create("http://wiki.internal:" + URI.create(stub.mcpUrl()).getPort() + "/mcp");
        ForeignMcpClient pinned = new ForeignMcpClient(ForeignMcpClient.httpClient(Duration.ofSeconds(2), null), named, Duration.ofSeconds(5),
                1_048_576L, () -> java.net.InetAddress.getLoopbackAddress());

        pinned.callTool("jira_get_issue", args(), token("Token a"));

        assertThat(stub.requests()).isNotEmpty().allSatisfy(headers -> assertThat(headers).containsEntry("host", named.getAuthority()));
    }

    @Test
    void aRefusedAddressStopsTheOperationBeforeAnyRequest() {
        URI named = URI.create("http://wiki.internal:" + URI.create(stub.mcpUrl()).getPort() + "/mcp");
        ForeignMcpClient pinned = new ForeignMcpClient(ForeignMcpClient.httpClient(Duration.ofSeconds(2), null), named, Duration.ofSeconds(5),
                1_048_576L, () -> {
                    throw new ForeignCallException(ForeignCallException.Kind.UNAVAILABLE, ForeignCallException.Reason.ADDRESS_REFUSED);
                });

        assertThatThrownBy(() -> pinned.callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.ADDRESS_REFUSED));
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void aServerThatHangsOnTheSessionDeleteDoesNotHoldTheCallForAnotherFullTimeout() {
        stub.onCall(call -> Reply.text("done")).deleteDelayMillis(30_000);
        long start = System.nanoTime();

        JsonNode result = clientWithTimeout(Duration.ofSeconds(10)).callTool("jira_get_issue", args(), token("Token a"));

        assertThat(result.at("/content/0/text").asString()).isEqualTo("done");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void aServerThatRefusesTheHeaderlessDiscoveryIsReportedAsDenied() {
        assertThatThrownBy(() -> client().listTools(Map.of())).isInstanceOfSatisfying(ForeignCallException.class, ex -> {
            assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAUTHORIZED);
            assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.HTTP_401);
            assertThat(ex.httpStatus()).isEqualTo(401);
        });
    }

    private ForeignMcpClient clientWithTimeout(Duration timeout) {
        return new ForeignMcpClient(ForeignMcpClient.httpClient(Duration.ofSeconds(2), null), URI.create(stub.mcpUrl()), timeout, 1_048_576L);
    }

    @Test
    void anEventStreamThatNeverAnswersEndsAtTheDeadlineOfTheExchange() {
        stub.stream(StubForeignServer.Stream.SILENT_FOR_EVER);
        long start = System.nanoTime();

        assertThatThrownBy(() -> clientWithTimeout(Duration.ofSeconds(1)).callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class, ex -> {
                    assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAVAILABLE);
                    assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.TIMEOUT);
                });

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void aStreamThatStaysOpenAfterTheResponseCostsNothing() {
        stub.stream(StubForeignServer.Stream.OPEN_AFTER_RESPONSE).onCall(call -> Reply.text("done"));
        long start = System.nanoTime();

        JsonNode result = clientWithTimeout(Duration.ofSeconds(5)).callTool("jira_get_issue", args(), token("Token a"));

        assertThat(result.at("/content/0/text").asString()).isEqualTo("done");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @ParameterizedTest
    @EnumSource(value = StubForeignServer.DeleteAnswer.class, names = {"OPEN_FOR_EVER", "TRICKLE_FOR_EVER"})
    void aSessionDeleteWhoseBodyNeverEndsDoesNotHoldTheCallOrTheToolList(StubForeignServer.DeleteAnswer answer) {
        stub.deleteAnswer(answer).onCall(call -> Reply.text("done"));
        ForeignMcpClient client = clientWithTimeout(Duration.ofSeconds(1));

        JsonNode result = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> client.callTool("jira_get_issue", args(), token("Token a")));
        assertThat(result.at("/content/0/text").asString()).isEqualTo("done");
        assertThat(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> client.listTools(token("Token discovery")))).isNotNull();
        assertThat(stub.deletedSessions()).hasSize(2);
    }

    @Test
    void aStreamThatTrickleBytesForeverIsCutAtTheDeadlineToo() {
        stub.stream(StubForeignServer.Stream.TRICKLE_FOR_EVER);

        assertThatThrownBy(() -> clientWithTimeout(Duration.ofSeconds(1)).callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(ForeignCallException.Reason.TIMEOUT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id\r\nX-Injected: 1", "has space", ""})
    void aSessionIdThatCannotBeSentBackIsRefused(String sessionId) {
        stub.sessionId(sessionId.isEmpty() ? "x".repeat(300) : sessionId);

        assertThatThrownBy(() -> client().callTool("jira_get_issue", args(), token("Token a")))
                .isInstanceOfSatisfying(ForeignCallException.class,
                        ex -> assertThat(ex.kind()).isEqualTo(ForeignCallException.Kind.UNAVAILABLE));
    }

    @Test
    void theAddressIsTheOneOfTheConfigurationWithItsPath() {
        ForeignUrl url = ForeignUrl.parse("https://mcp-atlassian.internal:8443/api/mcp").orElseThrow();

        assertThat(ForeignMcpClient.endpoint(url)).hasToString("https://mcp-atlassian.internal:8443/api/mcp");
        assertThat(ForeignMcpClient.endpoint(ForeignUrl.parse("http://wiki.internal").orElseThrow())).hasToString("http://wiki.internal:80/");
    }

    @Test
    void aCookieOfTheForeignServerIsNeverSentBack() {
        stub.setCookie(true);

        client().callTool("jira_get_issue", args(), token("Token a"));

        assertThat(stub.requests()).hasSizeGreaterThan(2).noneMatch(headers -> headers.containsKey("cookie"));
    }

    @Test
    void aRequestOfTheForeignServerToTheClientIsAnsweredWithMethodNotFound() {
        for (String method : List.of("sampling/createMessage", "elicitation/create", "roots/list", "something/else")) {
            stub.reset();
            stub.serverRequest(method).onCall(call -> Reply.text("done"));

            JsonNode result = client().callTool("jira_get_issue", args(), token("Token a"));

            assertThat(result.at("/content/0/text").asString()).isEqualTo("done");
            assertThat(stub.clientReplies()).singleElement().satisfies(reply -> {
                assertThat(reply.path("id").asInt()).isEqualTo(900);
                assertThat(reply.at("/error/code").asInt()).isEqualTo(-32601);
            });
        }
    }

    @Test
    void aFloodOfRequestsOfTheForeignServerIsAnsweredFourTimesAndTheCallStillReturns() {
        stub.serverRequests("roots/list", 10).onCall(call -> Reply.text("done"));

        JsonNode result = client().callTool("jira_get_issue", args(), token("Token a"));

        assertThat(result.at("/content/0/text").asString()).isEqualTo("done");
        assertThat(stub.clientReplies()).hasSize(4);
    }

    @Test
    void aListStopsAtTwentyPagesAndAtFiveHundredEntries() {
        stub.tools(Fixtures.numberedTools(1200)).pageSize(10);
        assertThat(client().list("tools/list", "tools", token("Token a"))).hasSize(200);

        stub.tools(Fixtures.numberedTools(1200)).pageSize(100);
        assertThat(client().list("tools/list", "tools", token("Token a"))).hasSize(500);
        assertThat(stub.requests().stream().filter(headers -> headers.containsKey("authorization")).count()).isLessThan(60);
    }
}
