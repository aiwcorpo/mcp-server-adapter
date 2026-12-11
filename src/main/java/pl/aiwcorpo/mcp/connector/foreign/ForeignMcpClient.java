package pl.aiwcorpo.mcp.connector.foreign;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.function.Consumer;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Kind;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException.Reason;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A minimal client of a foreign MCP server over streamable HTTP. One session per operation: a call opens a session with the
 * Authorization header of the calling user, makes the request and closes it, so no session (and no credential the server
 * kept with it) is ever shared between two users. Redirects are not followed, because a redirect would carry the header to
 * another address.
 *
 * <p>The server answers with JSON or with an event stream. Each exchange has one deadline ({@code request-timeout}) that covers the
 * headers and the body: the request timeout of the HTTP client ends at the headers, so a server that opens an event stream and
 * keeps it open, or trickles bytes, would otherwise hold the thread for ever. A stream is read only up to the response to the request
 * and then closed. Nothing the server says is logged or copied into an exception.
 */
public class ForeignMcpClient {

    /** A foreign server may answer with a document that is cheap to send and costly to parse; the parser stops at this many tokens. */
    private static final int MAX_JSON_TOKENS = 100_000;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxTokenCount(MAX_JSON_TOKENS).build()).build()).build();
    /** The cap of the DELETE that ends a session: the user is not kept waiting for a courtesy. */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);

    static {
        // The Host header names the server while the request goes to the address that was checked; the JDK client refuses to send it
        // unless this is set before its first request. The property is read once, so it is set here and in the container start command.
        if (System.getProperty("jdk.httpclient.allowRestrictedHeaders") == null) {
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        }
    }
    private static final String PROTOCOL_VERSION = "2025-06-18";
        /** What the server puts in these headers is sent back to it, so only visible ASCII of a sane length is accepted. */
    private static final Pattern SESSION_ID = Pattern.compile("^[\\x21-\\x7E]{1,256}$");
    private static final Pattern PROTOCOL = Pattern.compile("^[0-9A-Za-z.-]{1,32}$");
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "foreign-deadline");
        thread.setDaemon(true);
        return thread;
    });

    /** At most this many pages and entries of one list are read; what follows is dropped and the list is kept as far as it went. */
    public static final int MAX_LIST_PAGES = 20;
    public static final int MAX_LIST_ENTRIES = 500;
    /** The version of the server is text of the server: only this much of it is read. */
    public static final int MAX_REPORTED_VERSION = 64;

    private final HttpClient http;
    private final URI endpoint;
    private final Duration requestTimeout;
    private final long maxResponseBytes;
    private final AtomicInteger ids = new AtomicInteger();
    private final AddressPin pin;

    /** The address an operation connects to, chosen and checked at the start of the operation; refuses by throwing {@link ForeignCallException}. */
    @FunctionalInterface
    public interface AddressPin {

        InetAddress current();
    }

    /**
     * @param endpoint         the address every request goes to, always the one of the configuration
     * @param requestTimeout   one deadline per exchange, covering the headers and the body
     * @param maxResponseBytes the most one answer may have
     */
    public ForeignMcpClient(HttpClient http, URI endpoint, Duration requestTimeout, long maxResponseBytes) {
        this(http, endpoint, requestTimeout, maxResponseBytes, null);
    }

    /**
     * @param pin when given, every operation sends its requests to the address it returns and names the host of the endpoint in the {@code Host}
     *            header, so the name is not looked up a second time by the HTTP client between the check and the connection
     */
    public ForeignMcpClient(HttpClient http, URI endpoint, Duration requestTimeout, long maxResponseBytes, AddressPin pin) {
        this.pin = pin;
        this.http = http;
        this.endpoint = endpoint;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
    }

    /** The address of the MCP endpoint as the configuration gives it; scheme, host and port never change after that. */
    public static URI endpoint(ForeignUrl url) {
        String host = canonicalHost(url.host());
        String text = url.scheme() + "://" + host + ":" + url.port() + (url.path().isEmpty() ? "/" : url.path());
        try {
            URI uri = new URI(text);
            if (uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("not a usable address");
            }
            return uri;
        } catch (java.net.URISyntaxException ex) {
            throw new IllegalArgumentException("not a usable address", ex);
        }
    }

    /** An IPv4 literal is written the way the address rule judged it, so the client connects to the address that was checked. */
    private static String canonicalHost(String host) {
        if (host.indexOf(':') < 0 && host.matches(".*[0-9]\\.?")) {
            AddressRule.HostKind kind = new AddressRule(java.util.List.of()).classifyHost(host);
            if (kind instanceof AddressRule.Literal literal) {
                return literal.address();
            }
            if (kind instanceof AddressRule.Malformed) {
                throw new IllegalArgumentException("not a usable address");
            }
        }
        return host;
    }

    /**
     * Builds the HTTP client of one server: no redirects, no cookie handler (so a {@code Set-Cookie} of the foreign server is dropped and no
     * {@code Cookie} is ever sent), HTTP/1.1 (the foreign servers are ordinary ASGI or servlet applications), the TLS context of that server.
     * The context decides trust and the host name itself, so no endpoint identification is added on top.
     */
    public static HttpClient httpClient(Duration connectTimeout, javax.net.ssl.SSLContext tls) {
        return httpClient(connectTimeout, tls, null);
    }

    /** @param serverName the host name to send in the TLS handshake, for a client whose requests go to an address; null to let the client take it from the URI */
    public static HttpClient httpClient(Duration connectTimeout, javax.net.ssl.SSLContext tls, String serverName) {
        HttpClient.Builder builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout);
        if (tls != null) {
            builder.sslContext(tls);
            if (serverName != null) {
                javax.net.ssl.SSLParameters parameters = new javax.net.ssl.SSLParameters();
                parameters.setServerNames(List.of(new javax.net.ssl.SNIHostName(serverName)));
                builder.sslParameters(parameters);
            }
        }
        return builder.build();
    }

    /**
     * The tools the server lists and the version it reported in {@code serverInfo} of its initialize result, with the headers given (the
     * discovery header, for the catalog).
     *
     * @param serverVersion the {@code serverInfo.version} as the server wrote it, cut to {@link #MAX_REPORTED_VERSION} characters; null when it
     *                      reported none
     */
    public record ToolList(List<ObjectNode> tools, String serverVersion) {
    }

    public ToolList listTools(Map<String, String> headers) {
        try (Session session = open(headers)) {
            return new ToolList(list(session, "tools/list", "tools"), session.serverVersion);
        }
    }

    /** What follows a page of a list: more pages, or the end of the list, or a cap that cuts it. */
    public enum Paging {
        CONTINUE,
        END,
        CAPPED_PAGES,
        CAPPED_ENTRIES
    }

    /** After a page: whether to ask for the next one. {@code nextCursor} is what the foreign server offers, null or empty when it offers none. */
    public static Paging paging(int pages, int entries, String nextCursor) {
        if (nextCursor == null || nextCursor.isEmpty()) {
            return Paging.END;
        }
        if (pages >= MAX_LIST_PAGES) {
            return Paging.CAPPED_PAGES;
        }
        return entries >= MAX_LIST_ENTRIES ? Paging.CAPPED_ENTRIES : Paging.CONTINUE;
    }

    /** One list of the server, page by page up to {@link #MAX_LIST_PAGES} pages and {@link #MAX_LIST_ENTRIES} entries. */
    public List<ObjectNode> list(String method, String key, Map<String, String> headers) {
        try (Session session = open(headers)) {
            return list(session, method, key);
        }
    }

    private List<ObjectNode> list(Session session, String method, String key) {
        List<ObjectNode> entries = new ArrayList<>();
        String cursor = null;
        for (int page = 1; ; page++) {
            ObjectNode params = JSON.createObjectNode();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result = session.request(method, params);
            JsonNode list = result.path(key);
            if (!list.isArray()) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
            }
            for (JsonNode entry : list) {
                if (entry.isObject() && entries.size() < MAX_LIST_ENTRIES) {
                    entries.add((ObjectNode) entry);
                }
            }
            cursor = result.path("nextCursor").asString(null);
            if (paging(page, entries.size(), cursor) != Paging.CONTINUE) {
                return entries;
            }
        }
    }

    /**
     * Calls a tool with the given headers (the one header of the auth template).
     *
     * @return the {@code result} of the call
     * @throws ForeignCallException {@code DENIED} when the server answers with an error or an error result, {@code UNAUTHORIZED} when it does not
     *         accept the credential at the transport, {@code UNAVAILABLE} when it cannot be reached or answers nonsense
     */
    public JsonNode callTool(String name, JsonNode arguments, Map<String, String> headers) {
        try (Session session = open(headers)) {
            ObjectNode params = JSON.createObjectNode();
            params.put("name", name);
            params.set("arguments", arguments);
            JsonNode result = session.request("tools/call", params);
            if (result.path("isError").asBoolean(false)) {
                throw new ForeignCallException(Kind.DENIED, Reason.RESULT_ERROR);
            }
            return result;
        }
    }

    private Session open(Map<String, String> headers) {
        Session session = new Session(headers);
        try {
            ObjectNode params = JSON.createObjectNode();
            params.put("protocolVersion", PROTOCOL_VERSION);
            params.putObject("capabilities");
            ObjectNode info = params.putObject("clientInfo");
            info.put("name", "mcp-connector");
            info.put("version", "1");
            JsonNode result = session.request("initialize", params);
            String version = result.path("protocolVersion").asString(PROTOCOL_VERSION);
            if (!PROTOCOL.matcher(version).matches()) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
            }
            session.protocolVersion = version;
            String reported = result.path("serverInfo").path("version").asString(null);
            session.serverVersion = reported == null || reported.isBlank() ? null
                    : reported.strip().substring(0, Math.min(reported.strip().length(), MAX_REPORTED_VERSION));
            session.notifyInitialized();
            return session;
        } catch (RuntimeException ex) {
            session.close();
            throw ex;
        }
    }

    private static final int MAX_REFUSALS_PER_SESSION = 4;

    private final class Session implements AutoCloseable {

        private final Map<String, String> headers;
        private final URI target;
        private final String hostHeader;
        /** One deadline for the whole operation: the handshake, the notification, the request and every answer to the server. */
        private final long deadline = System.nanoTime() + requestTimeout.toNanos();
        private String sessionId;
        private String protocolVersion;
        private String serverVersion;
        private int refusals;

        Session(Map<String, String> headers) {
            this.headers = headers;
            if (pin == null) {
                this.target = endpoint;
                this.hostHeader = null;
            } else {
                InetAddress address = pin.current();
                String host = address.getHostAddress();
                String literal = address instanceof java.net.Inet6Address ? "[" + host.replaceFirst("%.*$", "") + "]" : host;
                this.target = URI.create(endpoint.getScheme() + "://" + literal + ":" + endpoint.getPort()
                        + (endpoint.getRawPath() == null || endpoint.getRawPath().isEmpty() ? "/" : endpoint.getRawPath()));
                this.hostHeader = endpoint.getRawAuthority();
            }
        }

        private Duration remaining() {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.TIMEOUT);
            }
            return Duration.ofNanos(left);
        }

        JsonNode request(String method, ObjectNode params) {
            int id = ids.incrementAndGet();
            ObjectNode message = JSON.createObjectNode();
            message.put("jsonrpc", "2.0");
            message.put("id", id);
            message.put("method", method);
            message.set("params", params);
            Exchange exchange = send(message.toString(), id);
            if (sessionId == null && "initialize".equals(method) && exchange.sessionId != null) {
                if (!SESSION_ID.matcher(exchange.sessionId).matches()) {
                    throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
                }
                sessionId = exchange.sessionId;
            }
            JsonNode response = exchange.response;
            if (response.has("error")) {
                throw new ForeignCallException(Kind.DENIED, Reason.JSONRPC_ERROR);
            }
            JsonNode result = response.get("result");
            if (result == null || !result.isObject()) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
            }
            return result;
        }

        void notifyInitialized() {
            ObjectNode message = JSON.createObjectNode();
            message.put("jsonrpc", "2.0");
            message.put("method", "notifications/initialized");
            send(message.toString(), -1);
        }

        private Exchange send(String body, int id) {
            Duration left = remaining();
            HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(left)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            decorate(request);
            return execute(request.build(), id, left, this::refuseServerRequest);
        }

        /** A request of the foreign server to the client (sampling, elicitation, roots, anything else) is answered with -32601 and never carried out. */
        private void refuseServerRequest(JsonNode serverRequest) {
            // One answer can carry any number of requests; each refusal is a POST, so the rest are ignored past the cap.
            if (refusals >= MAX_REFUSALS_PER_SESSION) {
                return;
            }
            refusals++;
            ObjectNode reply = methodNotFound(serverRequest.get("id"));
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(remaining())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(reply.toString(), StandardCharsets.UTF_8));
                decorate(request);
                http.send(request.build(), HttpResponse.BodyHandlers.discarding());
            } catch (IOException | RuntimeException ex) {
                // The answer is a courtesy; the call goes on without it.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        private void decorate(HttpRequest.Builder request) {
            headers.forEach(request::header);
            if (hostHeader != null) {
                request.header("Host", hostHeader);
            }
            if (sessionId != null) {
                request.header("Mcp-Session-Id", sessionId);
            }
            if (protocolVersion != null) {
                request.header("MCP-Protocol-Version", protocolVersion);
            }
        }

        @Override
        public void close() {
            if (sessionId == null) {
                return;
            }
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(CLOSE_TIMEOUT).DELETE();
                decorate(request);
                // Only the status matters; reading the body would let the server hold the thread by never ending it.
                http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream()).body().close();
            } catch (IOException | RuntimeException ex) {
                // The session ends with the server's own timeout; nothing depends on the DELETE.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Exchange(String sessionId, JsonNode response) {
    }

    /** Sends the request and reads the answer within one deadline. {@code id} below zero is a notification: no body is expected. */
    private Exchange execute(HttpRequest request, int id, Duration limit, Consumer<JsonNode> serverRequests) {
        long deadline = System.nanoTime() + limit.toNanos();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            InputStream stream = response.body();
            AtomicBoolean expired = new AtomicBoolean();
            ScheduledFuture<?> watchdog = DEADLINES.schedule(() -> {
                expired.set(true);
                closeQuietly(stream);
            }, Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            try (InputStream body = new LimitedInputStream(stream, maxResponseBytes)) {
                int status = response.statusCode();
                refuseByStatus(status);
                String sessionId = response.headers().firstValue("Mcp-Session-Id").orElse(null);
                if (id < 0) {
                    return new Exchange(sessionId, null);
                }
                String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                JsonNode answer = contentType.contains("text/event-stream") ? fromEvents(body, id, serverRequests) : fromJson(body, id, serverRequests);
                return new Exchange(sessionId, answer);
            } catch (IOException ex) {
                throw new ForeignCallException(Kind.UNAVAILABLE, expired.get() ? Reason.TIMEOUT : Reason.UNREACHABLE);
            } finally {
                watchdog.cancel(false);
            }
        } catch (HttpTimeoutException ex) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.TIMEOUT);
        } catch (IOException ex) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.UNREACHABLE);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.UNREACHABLE);
        }
    }

    /** What a status of the foreign server means for the operation; empty when it is no refusal. A redirect is an error and never followed. */
    static java.util.Optional<ForeignCallException> refusalFor(int status) {
        try {
            refuseByStatus(status);
            return java.util.Optional.empty();
        } catch (ForeignCallException ex) {
            return java.util.Optional.of(ex);
        }
    }

    private static void refuseByStatus(int status) {
        if (status == 401) {
            throw new ForeignCallException(Kind.UNAUTHORIZED, Reason.HTTP_401, status);
        }
        if (status == 403) {
            throw new ForeignCallException(Kind.DENIED, Reason.HTTP_403, status);
        }
        if (status == 404) {
            throw new ForeignCallException(Kind.DENIED, Reason.HTTP_404, status);
        }
        if (status >= 300 && status < 400) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.HTTP_REDIRECT, status);
        }
        if (status >= 400 && status < 500) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.HTTP_OTHER_4XX, status);
        }
        if (status >= 500) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.HTTP_5XX, status);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ex) {
            // Closing is how the deadline ends a read that does not come back; a failure to close changes nothing.
        }
    }

    private static JsonNode fromJson(InputStream body, int id, Consumer<JsonNode> serverRequests) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        body.transferTo(out);
        String text = out.toString(StandardCharsets.UTF_8);
        if (text.isBlank()) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
        }
        try {
            JsonNode node = JSON.readTree(text);
            if (node.isArray()) {
                JsonNode found = null;
                for (JsonNode element : node) {
                    if (isResponseTo(element, id)) {
                        found = element;
                    } else if (isServerRequest(element)) {
                        serverRequests.accept(element);
                    }
                }
                if (found != null) {
                    return found;
                }
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
            }
            if (!isResponseTo(node, id)) {
                throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
            }
            return node;
        } catch (JacksonException ex) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
        }
    }

    /**
     * Events are separated by a blank line; the {@code data} lines of one event are joined with a newline. Reading stops at the response to
     * the request, so a server that keeps the stream open afterwards costs nothing.
     */
    private static JsonNode fromEvents(InputStream body, int id, Consumer<JsonNode> serverRequests) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                JsonNode node = parseEvent(data, id, serverRequests);
                if (node != null) {
                    return node;
                }
                data.setLength(0);
            } else if (line.startsWith("data:")) {
                String value = line.substring(5);
                if (!data.isEmpty()) {
                    data.append('\n');
                }
                data.append(value.startsWith(" ") ? value.substring(1) : value);
            }
        }
        JsonNode last = parseEvent(data, id, serverRequests);
        if (last == null) {
            throw new ForeignCallException(Kind.UNAVAILABLE, Reason.MALFORMED);
        }
        return last;
    }

    private static JsonNode parseEvent(StringBuilder data, int id, Consumer<JsonNode> serverRequests) {
        if (data.isEmpty()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(data.toString());
            if (isServerRequest(node)) {
                serverRequests.accept(node);
                return null;
            }
            return isResponseTo(node, id) ? node : null;
        } catch (JacksonException ex) {
            // An event that is not JSON is not the response; the next one may be.
            return null;
        }
    }

    /** The answer to a request of the foreign server that the connector does not take: JSON-RPC {@code -32601}. */
    static ObjectNode methodNotFound(JsonNode id) {
        ObjectNode reply = JSON.createObjectNode();
        reply.put("jsonrpc", "2.0");
        reply.set("id", id);
        ObjectNode error = reply.putObject("error");
        error.put("code", -32601);
        error.put("message", "Method not found");
        return reply;
    }

    /** A message with a method and an id wants an answer; one without an id is a notification and is ignored. */
    static boolean isServerRequest(JsonNode node) {
        return node.isObject() && node.path("method").isString() && node.has("id") && !node.get("id").isNull();
    }

    private static boolean isResponseTo(JsonNode node, int id) {
        return node.isObject() && node.path("id").isIntegralNumber() && node.path("id").asInt() == id
                && (node.has("result") || node.has("error"));
    }

    /** Fails the read that goes past the limit; the check is on bytes read, so a slow trickle and a flood are both bounded. */
    private static final class LimitedInputStream extends FilterInputStream {

        private final long limit;
        private long total;

        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                count(count);
            }
            return count;
        }

        private void count(int bytes) {
            total += bytes;
            if (total > limit) {
                throw new ForeignCallException(Kind.OVERSIZE, Reason.OVERSIZE);
            }
        }
    }
}
