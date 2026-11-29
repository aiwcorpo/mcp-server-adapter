package pl.aiwcorpo.mcp.connector.registry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import pl.aiwcorpo.mcp.connector.registry.ConfigDecisions.Version;
import pl.aiwcorpo.mcp.connector.tls.CertificateView;
import pl.aiwcorpo.mcp.connector.tls.LegObservation;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Result;
import pl.aiwcorpo.mcp.connector.tls.TrustedAuthorities;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry.Answer;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The vectors {@code connector-config} of mcp-contracts, for the decisions of the connector (the receiver and gateway reactions are the starter's and the gateway's). */
class ConnectorConfigVectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Stream<Vector> kind(String kind) {
        return ContractVectors.in("connector-config").stream().filter(vector -> vector.kind().equals(kind));
    }

    static Stream<Vector> replacements() {
        return kind("replacement");
    }

    static Stream<Vector> bodyChecks() {
        return kind("bodyCheck");
    }

    static Stream<Vector> ackOutcomes() {
        return kind("ackOutcome");
    }

    static Stream<Vector> observations() {
        return kind("observation");
    }

    static Stream<Vector> discoveries() {
        return kind("discovery");
    }

    static Stream<Vector> terms() {
        return kind("ttl");
    }

    static Stream<Vector> deletes() {
        return kind("delete");
    }

    private static Version version(JsonNode node) {
        return node == null || node.isNull() ? null : new Version(node.get("configId").asString(), node.get("revision").asLong());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("replacements")
    void replacementFollowsTheVector(Vector vector) {
        ConfigDecisions.Replacement result = ConfigDecisions.replacement(version(vector.input().get("held")),
                version(vector.input().get("tombstone")), version(vector.input().get("offered")));

        assertThat(result.accepted()).isEqualTo(vector.expected().get("accepted").asBoolean());
        assertThat(result.revision()).isEqualTo(vector.expected().get("revision").asLong());
        assertThat(result.renewsTtl()).isEqualTo(vector.expected().get("renewsTtl").asBoolean());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bodyChecks")
    void theChecksBeforeTheBodyFollowTheVector(Vector vector) {
        JsonNode body = vector.input().get("body");

        var reason = ConfigDecisions.bodyCheck(vector.input().get("pathServerId").asString(), vector.input().get("prv").asLong(),
                body.get("revision").asLong(), body.get("serverId").asString(), body.get("system").asString());

        if (vector.expected().get("status").asInt() == 200) {
            assertThat(reason).isEmpty();
        } else {
            assertThat(reason).contains(vector.expected().get("reason").asString());
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ackOutcomes")
    void theGatewayReadsAHigherHeldRevisionAsAFailedPush(Vector vector) {
        JsonNode ack = vector.input().get("ack");

        boolean failed = ConfigDecisions.failedPush(vector.input().get("pushed").asLong(), ack.get("accepted").asBoolean(), ack.get("revision").asLong());

        assertThat(failed).isEqualTo(vector.expected().get("outcome").asString().equals("failed"));
    }

    private static CertificateView certificate(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        List<String> sans = new ArrayList<>();
        node.get("sans").forEach(san -> sans.add(san.asString()));
        return new CertificateView(node.get("fingerprint").asString(), node.get("subject").asString(), node.get("issuer").asString(), sans,
                Instant.parse(node.get("notAfter").asString()), node.get("validatesAsCa").asBoolean());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("observations")
    void theLegToTheForeignServerIsReportedAsTheVectorSays(Vector vector) {
        JsonNode approved = vector.input().get("approved");
        JsonNode handshake = vector.input().get("handshake");

        Result result = LegObservation.decide(approved.isNull() ? null : new Approved(approved.get("mode").asString(),
                approved.get("fingerprint").isNull() ? null : approved.get("fingerprint").asString()),
                handshake.get("completed").asBoolean() ? certificate(handshake.get("certificate")) : null);

        assertThat(result.status()).isEqualTo(vector.expected().get("status").asString());
        assertThat(result.certificate()).isEqualTo(certificate(vector.expected().get("certificate")));
    }

    @Test
    void theStringsOfTheCertificateAreCutToTheLimitsOfPendingConnection() {
        Vector vector = kind("truncate").findFirst().orElseThrow();
        JsonNode in = vector.input().get("certificate");
        List<String> sans = new ArrayList<>();
        in.get("sans").forEach(san -> sans.add(san.asString()));

        CertificateView cut = new CertificateView(in.get("fingerprint").asString(), in.get("subject").asString(), in.get("issuer").asString(),
                sans, Instant.parse(in.get("notAfter").asString()), true).truncated();

        assertThat(cut.subject().codePointCount(0, cut.subject().length())).isEqualTo(vector.expected().get("subjectLength").asInt());
        assertThat(cut.subject()).doesNotContainPattern("[\\u0000-\\u001f]");
        assertThat(cut.sans().get(0)).isEqualTo(vector.expected().get("sans").get(0).asString());
        assertThat(cut.sans().get(1).length()).isEqualTo(vector.expected().get("sans").get(1).asInt());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("discoveries")
    void theDiscoveryHeaderLeavesAsTheVectorSays(Vector vector) {
        JsonNode in = vector.input();

        DiscoveryDecision decision = DiscoveryDecision.decide(in.get("hasDiscovery").asBoolean(), in.get("tlsApproved").asBoolean(),
                in.get("validatesAsCa").asBoolean(), in.get("foreignRefusesWithoutHeader").asBoolean());

        assertThat(decision.sendHeader()).isEqualTo(vector.expected().get("sendHeader").asBoolean());
        assertThat(decision.discovery()).isEqualTo(vector.expected().get("discovery").asString());
        assertThat(decision.catalog()).isEqualTo(vector.expected().get("catalog").asString());
    }

    private static final class Clock implements InstantSource {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-27T09:00:00Z"));

        @Override
        public Instant instant() {
            return now.get();
        }

        void advance(Duration by) {
            now.updateAndGet(current -> current.plus(by));
        }
    }

    private final Clock clock = new Clock();
    private final ConnectorPolicyData policyData = new ConnectorPolicyData();
    private final ConnectorServerRegistry registry = new ConnectorServerRegistry(clock, policyData, (url, rule, approved, timeout) -> new Result(LegObservation.OK, null), TrustedAuthorities.jvmOnly(), List.of(), Budget.defaults());

    private Answer push(String configId, long revision) {
        return registry.acceptConfig("mcp-wiki", revision,
                ConfigBodies.bytes(ConfigBodies.of("mcp-wiki", "wiki", configId, revision, "https://wiki.corp.test/mcp", false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("terms")
    void aConfigurationNoPushRenewedIsDroppedAtTheEndOfItsTerm(Vector vector) {
        push(ConfigBodies.CONFIG_ID, 100);
        policyData.accept("mcp-wiki", new PolicyData(7, Optional.empty(), "[]", List.of("claude-code"), List.of()));

        clock.advance(Duration.ofSeconds(vector.input().get("ageSeconds").asLong()));

        assertThat(registry.configHeld("mcp-wiki")).isEqualTo(vector.expected().get("held").asBoolean());
        assertThat(policyData.revision("mcp-wiki").isPresent()).isEqualTo(vector.expected().get("held").asBoolean());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("deletes")
    void aDeleteIsAlways204AndLeavesATombstoneOnlyForAHeldConfiguration(Vector vector) throws Exception {
        boolean held = !vector.input().get("held").isNull();
        if (held) {
            push(vector.input().get("held").get("configId").asString(), vector.input().get("held").get("revision").asLong());
        }

        Answer answer = registry.removeConfig("mcp-wiki", 100);

        assertThat(answer.status()).isEqualTo(vector.expected().get("status").asInt());
        assertThat(registry.configHeld("mcp-wiki")).isFalse();
        long seconds = held ? vector.expected().get("tombstone").get("seconds").asLong() : 0;
        Answer same = push(ConfigBodies.CONFIG_ID, 100);
        assertThat(JSON.readTree(same.json()).get("accepted").asBoolean()).isEqualTo(!held);
        if (held) {
            clock.advance(Duration.ofSeconds(seconds - 1));
            assertThat(JSON.readTree(push(ConfigBodies.CONFIG_ID, 100).json()).get("accepted").asBoolean()).isFalse();
            clock.advance(Duration.ofSeconds(1));
            assertThat(JSON.readTree(push(ConfigBodies.CONFIG_ID, 100).json()).get("accepted").asBoolean()).isTrue();
        }
    }
}
