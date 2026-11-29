package pl.aiwcorpo.mcp.connector.address;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pl.aiwcorpo.mcp.connector.ContractVectors;
import pl.aiwcorpo.mcp.connector.ContractVectors.Vector;
import tools.jackson.databind.JsonNode;

class AddressRuleVectorsTest {

    static Stream<Vector> vectors() {
        return ContractVectors.in("address-refusal").stream();
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null) {
            array.forEach(value -> values.add(value.asString()));
        }
        return values;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    void followsTheContractVector(Vector vector) {
        AddressRule rule = new AddressRule(strings(vector.input().get("refusedAddresses")));
        JsonNode expected = vector.expected();

        if (vector.input().has("address")) {
            AddressRule.Decision decision = rule.decide(vector.input().get("address").asString());
            assertThat(decision.allowed()).isEqualTo(expected.get("allowed").asBoolean());
            if (expected.has("class")) {
                assertThat(decision.refusalClass()).isEqualTo(expected.get("class").asString());
            }
            if (expected.has("judgedAs")) {
                assertThat(decision.judgedAs()).isEqualTo(expected.get("judgedAs").asString());
            }
        } else if (vector.input().has("resolved")) {
            AddressRule.HostDecision decision = rule.hostDecision(strings(vector.input().get("resolved")));
            assertThat(decision.allowed()).isEqualTo(expected.get("allowed").asBoolean());
            if (expected.has("reason")) {
                assertThat(decision.reason()).isEqualTo(expected.get("reason").asString());
            }
            if (expected.has("address")) {
                assertThat(decision.address()).isEqualTo(expected.get("address").asString());
                assertThat(decision.refusalClass()).isEqualTo(expected.get("class").asString());
            }
        } else {
            String host = ForeignUrl.parse(vector.input().get("url").asString()).orElseThrow().host();
            AddressRule.HostKind kind = rule.classifyHost(host);
            if (expected.has("needsResolution")) {
                assertThat(kind).isEqualTo(new AddressRule.Name(expected.get("host").asString()));
            } else {
                assertThat(kind).isInstanceOf(AddressRule.Literal.class);
                AddressRule.Literal literal = (AddressRule.Literal) kind;
                assertThat(literal.decision().allowed()).isEqualTo(expected.get("allowed").asBoolean());
                if (!expected.get("host").asString().contains(":")) {
                    assertThat(literal.address()).isEqualTo(expected.get("host").asString());
                }
                if (expected.has("class")) {
                    assertThat(literal.decision().refusalClass()).isEqualTo(expected.get("class").asString());
                }
            }
        }
    }

    @Test
    void anIpv4SpellingTheJdkReadsDifferentlyIsMalformed() {
        AddressRule rule = new AddressRule(List.of("10.0.0.0/8"));

        assertThat(rule.classifyHost("0127.0.0.1")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("0100.0100.0100.0200")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("010.0.0.1")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("0x01.2.3.4")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("16909060")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("1.2.3.4")).isInstanceOf(AddressRule.Literal.class);
        AddressRule.HostKind loopback = rule.classifyHost("0177.0.0.1");
        assertThat(loopback).isInstanceOf(AddressRule.Literal.class);
        assertThat(((AddressRule.Literal) loopback).decision().allowed()).isFalse();
    }

    @Test
    void aNumericLastLabelThatIsNotAnAddressIsMalformedAndNeverResolved() {
        AddressRule rule = new AddressRule(List.of());

        assertThat(rule.classifyHost("10.0.0.256")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("wiki.corp.123")).isInstanceOf(AddressRule.Malformed.class);
        assertThat(rule.classifyHost("dead.beef")).isEqualTo(new AddressRule.Name("dead.beef"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "https://user:pw@wiki.corp.local/mcp", "https://wiki.corp.local/mcp?x=1", "https://wiki.corp.local/mcp#f",
            "ftp://wiki.corp.local/mcp", "https://wiki.corp.local:0/mcp", "https://wiki.corp.local:70000/mcp", "https:///mcp",
            "https://wiki.corp.local\\@10.0.0.1/mcp", "https://wiki corp/mcp"})
    void aUrlWithUserInfoAQueryAFragmentOrAnOddHostIsNotAnEndpoint(String url) {
        assertThat(ForeignUrl.parse(url)).isEmpty();
    }

    @Test
    void theEndpointIsSplitIntoSchemeHostPortAndPath() {
        assertThat(ForeignUrl.parse("HTTPS://Wiki.Corp.Local/mcp")).contains(new ForeignUrl("https", "Wiki.Corp.Local", 443, "/mcp"));
        assertThat(ForeignUrl.parse("http://[::1]:8080")).contains(new ForeignUrl("http", "[::1]", 8080, ""));
    }

    @Test
    void anEntryOfTheRefusedListThatIsNoRangeStopsTheStart() {
        assertThatThrownBy(() -> new AddressRule(List.of("10.0.0.0/33"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AddressRule(List.of("corp.local"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(AddressRule.isRange("fd00::/8")).isTrue();
    }
}
