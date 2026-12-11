package pl.aiwcorpo.mcp.connector.address;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The address rule for foreign servers, as the gateway applies it to the URL of a server: loopback, link-local (which holds the cloud
 * metadata address), unspecified, multicast and broadcast addresses are refused, private ranges are allowed, an IPv6 address that carries an
 * IPv4 address is judged as that IPv4 address, and the operator's ranges are added. Pinned by {@code test-vectors/address-refusal}.
 *
 * <p>Only literals are parsed here; a host name is resolved by the caller and every resolved address goes through {@link #hostDecision}.
 */
public final class AddressRule {

    private static final Pattern DOTTED_QUAD = Pattern.compile("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}");
    private static final List<String> METADATA_V4 = List.of("100.100.100.200", "192.0.0.192");

    private final List<Range> refused;

    /** @param refused addresses and CIDR blocks, as in {@code MCP_CONNECTOR_REFUSED_ADDRESSES}; an entry that is neither fails here */
    public AddressRule(List<String> refused) {
        List<Range> ranges = new ArrayList<>();
        for (String entry : refused) {
            if (!entry.isBlank()) {
                ranges.add(Range.parse(entry.trim()));
            }
        }
        this.refused = List.copyOf(ranges);
    }

    /** Fails with {@link IllegalArgumentException} when an entry of the list is neither an address nor a CIDR block. */
    public static void requireRanges(List<String> refused) {
        new AddressRule(refused);
    }

    /** Validates one entry of a refused list without keeping it. */
    public static boolean isRange(String entry) {
        try {
            Range.parse(entry.trim());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public record Decision(boolean allowed, String refusalClass, String judgedAs) {

        static final Decision ALLOWED = new Decision(true, null, null);

        static Decision refused(String refusalClass) {
            return new Decision(false, refusalClass, null);
        }
    }

    public record HostDecision(boolean allowed, String reason, String address, String refusalClass) {
    }

    /** The decision for one address given as text. */
    public Decision decide(String text) {
        Decision builtIn = builtIn(text);
        if (!builtIn.allowed() || refused.isEmpty()) {
            return builtIn;
        }
        int[] bytes = literal(text);
        if (refused.stream().anyMatch(range -> range.contains(bytes))) {
            return Decision.refused("refused_by_configuration");
        }
        int[] embedded = bytes.length == 16 ? embeddedV4(bytes) : null;
        if (embedded != null && refused.stream().anyMatch(range -> range.contains(embedded))) {
            return new Decision(false, "refused_by_configuration", dotted(embedded));
        }
        return builtIn;
    }

    /** Every resolved address of a host is checked; one refused address refuses the host. */
    public HostDecision hostDecision(List<String> resolved) {
        for (String address : resolved) {
            Decision decision = decide(address);
            if (!decision.allowed()) {
                return new HostDecision(false, "address_refused", address, decision.refusalClass());
            }
        }
        return resolved.isEmpty() ? new HostDecision(false, "host_not_resolved", null, null) : new HostDecision(true, null, null, null);
    }

    /** What the host of a URL is: an address literal (judged at once) or a name that must be resolved. */
    public sealed interface HostKind permits Literal, Name, Malformed {
    }

    public record Literal(String address, Decision decision) implements HostKind {
    }

    public record Name(String host) implements HostKind {
    }

    public record Malformed() implements HostKind {
    }

    /**
     * Classifies the host of a URL the way the WHATWG URL parser reads it: {@code 127.1}, {@code 0x7f.1} and {@code 2130706433} all denote
     * 127.0.0.1, so a host whose last label is a number is an IPv4 literal, or malformed, and never a name to resolve.
     */
    public HostKind classifyHost(String host) {
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (bare.indexOf(':') >= 0) {
            if (literal(bare) == null) {
                return new Malformed();
            }
            return new Literal(bare, decide(bare));
        }
        String lastLabel = bare.endsWith(".") ? bare.substring(0, bare.length() - 1) : bare;
        lastLabel = lastLabel.substring(lastLabel.lastIndexOf('.') + 1);
        if (lastLabel.matches("[0-9]+|0[xX][0-9a-fA-F]*")) {
            int[] quad = whatwgIpv4(bare);
            if (quad == null) {
                return new Malformed();
            }
            String text = dotted(quad);
            Decision decision = decide(text);
            if (decision.allowed() && !DOTTED_QUAD.matcher(bare).matches()) {
                // The JDK reads 0127.0.0.1 as 127.0.0.1 and this rule as 87.0.0.1; an allowed address is only trusted in the one spelling both agree on.
                return new Malformed();
            }
            return new Literal(text, decision);
        }
        return new Name(bare);
    }

    private static int[] whatwgIpv4(String host) {
        String text = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        String[] parts = text.split("\\.", -1);
        if (parts.length == 0 || parts.length > 4) {
            return null;
        }
        long[] numbers = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            Long value = ipv4Number(parts[i]);
            if (value == null) {
                return null;
            }
            numbers[i] = value;
        }
        for (int i = 0; i < numbers.length - 1; i++) {
            if (numbers[i] > 255) {
                return null;
            }
        }
        long last = numbers[numbers.length - 1];
        if (last >= Math.pow(256, 5 - numbers.length)) {
            return null;
        }
        long ipv4 = last;
        for (int i = 0; i < numbers.length - 1; i++) {
            ipv4 += numbers[i] * (long) Math.pow(256, 3 - i);
        }
        return new int[]{(int) (ipv4 >> 24) & 0xff, (int) (ipv4 >> 16) & 0xff, (int) (ipv4 >> 8) & 0xff, (int) ipv4 & 0xff};
    }

    private static Long ipv4Number(String part) {
        if (part.isEmpty()) {
            return null;
        }
        try {
            if (part.length() >= 2 && (part.startsWith("0x") || part.startsWith("0X"))) {
                return part.length() == 2 ? 0L : Long.parseLong(part.substring(2), 16);
            }
            if (part.length() >= 2 && part.startsWith("0")) {
                return Long.parseLong(part.substring(1), 8);
            }
            return Long.parseLong(part, 10);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Decision builtIn(String text) {
        int[] bytes = literal(text);
        if (bytes == null) {
            return Decision.refused("not_an_address");
        }
        if (bytes.length == 4) {
            String cls = classifyV4(bytes);
            return cls == null ? Decision.ALLOWED : Decision.refused(cls);
        }
        int[] embedded = embeddedV4(bytes);
        if (embedded != null) {
            String cls = classifyV4(embedded);
            return cls == null ? Decision.ALLOWED : new Decision(false, cls, dotted(embedded));
        }
        int[] sixToFour = metadataIn6to4(bytes);
        if (sixToFour != null) {
            String cls = classifyV4(sixToFour);
            return new Decision(false, cls == null ? "metadata" : cls, dotted(sixToFour));
        }
        if (Arrays.stream(bytes).allMatch(b -> b == 0)) {
            return Decision.refused("unspecified");
        }
        if (Arrays.stream(bytes, 0, 15).allMatch(b -> b == 0) && bytes[15] == 1) {
            return Decision.refused("loopback");
        }
        if (bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80) {
            return Decision.refused("link_local");
        }
        if (bytes[0] == 0xff) {
            return Decision.refused("multicast");
        }
        int[] awsV6 = {0xfd, 0x00, 0x0e, 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54};
        if (Arrays.equals(bytes, awsV6)) {
            return Decision.refused("metadata");
        }
        return Decision.ALLOWED;
    }

    private static String classifyV4(int[] b) {
        String text = dotted(b);
        if (METADATA_V4.contains(text)) {
            return "metadata";
        }
        if (b[0] == 127) {
            return "loopback";
        }
        if (b[0] == 169 && b[1] == 254) {
            return "link_local";
        }
        if (b[0] == 0) {
            return "unspecified";
        }
        if (b[0] >= 224 && b[0] <= 239) {
            return "multicast";
        }
        if (b[0] == 255 && b[1] == 255 && b[2] == 255 && b[3] == 255) {
            return "broadcast";
        }
        return null;
    }

    private static int[] embeddedV4(int[] b) {
        boolean zeroTen = Arrays.stream(b, 0, 10).allMatch(x -> x == 0);
        if (zeroTen && b[10] == 0xff && b[11] == 0xff) {
            return Arrays.copyOfRange(b, 12, 16);
        }
        boolean zeroTwelve = Arrays.stream(b, 0, 12).allMatch(x -> x == 0);
        boolean tailZero = b[12] == 0 && b[13] == 0 && b[14] == 0;
        if (zeroTwelve && !(tailZero && b[15] == 0) && !(tailZero && b[15] == 1)) {
            return Arrays.copyOfRange(b, 12, 16);
        }
        if (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b && Arrays.stream(b, 4, 12).allMatch(x -> x == 0)) {
            return Arrays.copyOfRange(b, 12, 16);
        }
        return null;
    }

    private static int[] metadataIn6to4(int[] b) {
        if (b[0] != 0x20 || b[1] != 0x02) {
            return null;
        }
        int[] v4 = Arrays.copyOfRange(b, 2, 6);
        String text = dotted(v4);
        return text.equals("169.254.169.254") || METADATA_V4.contains(text) ? v4 : null;
    }

    private static String dotted(int[] v4) {
        return v4[0] + "." + v4[1] + "." + v4[2] + "." + v4[3];
    }

    /** Bytes of an address literal (4 or 16), or null when the text is not one. A zone after {@code %} is ignored. */
    static int[] literal(String text) {
        if (text == null) {
            return null;
        }
        if (text.indexOf(':') < 0) {
            if (!DOTTED_QUAD.matcher(text).matches()) {
                return null;
            }
            int[] bytes = Arrays.stream(text.split("\\.")).mapToInt(Integer::parseInt).toArray();
            return Arrays.stream(bytes).allMatch(b -> b <= 255) ? bytes : null;
        }
        int zone = text.indexOf('%');
        if (zone == 0 || (zone > 0 && zone == text.length() - 1)) {
            return null;
        }
        return ipv6(zone < 0 ? text : text.substring(0, zone));
    }

    private static int[] ipv6(String text) {
        int[] tail = null;
        String head = text;
        int lastColon = text.lastIndexOf(':');
        String last = text.substring(lastColon + 1);
        if (last.indexOf('.') >= 0) {
            int[] v4 = literal(last);
            if (v4 == null || v4.length != 4) {
                return null;
            }
            tail = new int[]{(v4[0] << 8) | v4[1], (v4[2] << 8) | v4[3]};
            head = text.substring(0, lastColon + 1) + "0:0";
        }
        int gap = head.indexOf("::");
        if (gap >= 0 && head.indexOf("::", gap + 1) >= 0) {
            return null;
        }
        List<Integer> left = groups(gap < 0 ? head : head.substring(0, gap));
        List<Integer> right = gap < 0 ? List.of() : groups(head.substring(gap + 2));
        if (left == null || right == null) {
            return null;
        }
        List<Integer> all = new ArrayList<>(left);
        if (gap >= 0) {
            int missing = 8 - left.size() - right.size();
            if (missing < 1) {
                return null;
            }
            for (int i = 0; i < missing; i++) {
                all.add(0);
            }
            all.addAll(right);
        }
        if (all.size() != 8) {
            return null;
        }
        if (tail != null) {
            all.set(6, tail[0]);
            all.set(7, tail[1]);
        }
        int[] bytes = new int[16];
        for (int i = 0; i < 8; i++) {
            bytes[2 * i] = all.get(i) >> 8;
            bytes[2 * i + 1] = all.get(i) & 0xff;
        }
        return bytes;
    }

    private static List<Integer> groups(String part) {
        if (part.isEmpty()) {
            return List.of();
        }
        List<Integer> groups = new ArrayList<>();
        for (String group : part.split(":", -1)) {
            if (!group.matches("[0-9a-fA-F]{1,4}")) {
                return null;
            }
            groups.add(Integer.parseInt(group, 16));
        }
        return groups;
    }

    private record Range(int[] base, int bits) {

        static Range parse(String entry) {
            int slash = entry.indexOf('/');
            String address = slash < 0 ? entry : entry.substring(0, slash);
            int[] bytes = literal(address);
            if (bytes == null || address.indexOf('%') >= 0) {
                throw new IllegalArgumentException("not an address range: " + entry);
            }
            int bits = bytes.length * 8;
            if (slash >= 0) {
                String prefix = entry.substring(slash + 1);
                if (!prefix.matches("[0-9]{1,3}")) {
                    throw new IllegalArgumentException("not an address range: " + entry);
                }
                bits = Integer.parseInt(prefix);
                if (bits > bytes.length * 8) {
                    throw new IllegalArgumentException("not an address range: " + entry);
                }
            }
            return new Range(bytes, bits);
        }

        boolean contains(int[] bytes) {
            if (bytes.length != base.length) {
                return false;
            }
            for (int i = 0; i < bits; i++) {
                int mask = 0x80 >> (i % 8);
                if ((bytes[i / 8] & mask) != (base[i / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
