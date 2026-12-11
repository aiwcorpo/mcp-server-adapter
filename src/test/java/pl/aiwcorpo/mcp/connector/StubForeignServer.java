package pl.aiwcorpo.mcp.connector;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A foreign MCP server for tests: streamable HTTP, answers as JSON or as an event stream, refuses a request without an
 * Authorization header the way mcp-atlassian does, and records what it was asked. Stands in for the real server so that no test needs
 * a container; one separate manual check ran the real image (README, "Demo").
 */
public final class StubForeignServer implements AutoCloseable {

    public static final JsonMapper JSON = JsonMapper.builder().build();

    /** What the stub saw in a {@code tools/call}. */
    public record Call(String tool, JsonNode arguments, String authorization, String requestId, String sessionId) {
    }

    /** What the stub answers to a {@code tools/call}: an HTTP status, and for 200 the JSON-RPC {@code result} or {@code error}. */
    public record Reply(int status, String body) {

        public static Reply text(String text) {
            ObjectNode result = JSON.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", text);
            return result(result);
        }

        public static Reply result(ObjectNode result) {
            return new Reply(200, result.toString());
        }

        public static Reply errorResult(String text) {
            ObjectNode result = JSON.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", text);
            result.put("isError", true);
            return result(result);
        }

        public static Reply rpcError(int code) {
            return new Reply(200, "{\"__rpcError\":" + code + "}");
        }

        public static Reply status(int status) {
            return new Reply(status, "");
        }
    }

    private final HttpServer server;
    private final String host;
    private final String scheme;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final List<String> deletes = new CopyOnWriteArrayList<>();
    private final List<String> unexpectedMethods = new CopyOnWriteArrayList<>();
    private final AtomicInteger sessions = new AtomicInteger();
    private volatile boolean advertisePrimitives;
    private volatile List<ObjectNode> tools = List.of();
    private volatile boolean eventStream = true;
    private volatile boolean requireAuthorization = true;
    private volatile long deleteDelayMillis;
    private volatile Function<Call, Reply> handler = call -> Reply.text("ok");
    private volatile String redirectTo;
    private volatile Stream stream = Stream.NORMAL;
    private volatile String sessionIdToSend;
    private final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();
    private final List<JsonNode> replies = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peakInFlight = new AtomicInteger();
    private volatile String requiredHeader = "Authorization";
    private volatile boolean setCookie;
    private volatile String serverInfoVersion = "1";
    private volatile String serverRequestMethod;
    private volatile int serverRequestCount = 1;
    private volatile long callDelayMillis;
    private volatile int pageSize;
    private volatile String callRequiredHeader;
    private volatile DeleteAnswer deleteAnswer = DeleteAnswer.AT_ONCE;

    /** How the stub treats an event stream: normally, or never sends the response, or sends it and keeps the stream open. */
    public enum Stream {
        NORMAL,
        SILENT_FOR_EVER,
        TRICKLE_FOR_EVER,
        OPEN_AFTER_RESPONSE
    }

    /** How the stub answers the DELETE that ends a session: at once, or with headers and then a body that does not end. */
    public enum DeleteAnswer {
        AT_ONCE,
        OPEN_FOR_EVER,
        TRICKLE_FOR_EVER
    }

    public StubForeignServer() {
        this(InetAddress.getLoopbackAddress().getHostAddress());
    }

    /** Binds the given address, for the tests that go through the address rule and so cannot use loopback. */
    public StubForeignServer(String bindAddress) {
        this(bindAddress, null);
    }

    /** With a TLS context the stub speaks https; the certificate it shows is the one of the context. */
    public StubForeignServer(String bindAddress, javax.net.ssl.SSLContext tls) {
        try {
            host = bindAddress;
            this.scheme = tls == null ? "http" : "https";
            InetSocketAddress address = new InetSocketAddress(InetAddress.getByName(bindAddress), 0);
            if (tls == null) {
                server = HttpServer.create(address, 0);
            } else {
                HttpsServer secure = HttpsServer.create(address, 0);
                secure.setHttpsConfigurator(new HttpsConfigurator(tls));
                server = secure;
            }
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", this::handle);
        server.start();
    }

    public String url() {
        return scheme + "://" + host + ":" + server.getAddress().getPort();
    }

    /** The address of the MCP endpoint, with its path. */
    public String mcpUrl() {
        return url() + "/mcp";
    }

    /** The header the stub insists on, for a template that is not {@code Authorization}. */
    public StubForeignServer requireHeader(String name) {
        this.requiredHeader = name;
        return this;
    }

    /** Refuses a {@code tools/call} that lacks this header with a 401, while the lists stay open. */
    public StubForeignServer requireHeaderForCalls(String name) {
        this.callRequiredHeader = name;
        return this;
    }

    /** Sets a cookie in the answer to {@code initialize}, to see that it is never sent back. */
    public StubForeignServer setCookie(boolean value) {
        this.setCookie = value;
        return this;
    }

    /** The {@code serverInfo.version} of the initialize result; null leaves it out. */
    public StubForeignServer serverInfoVersion(String value) {
        this.serverInfoVersion = value;
        return this;
    }

    /** Sends a request of the server to the client (this method) before the answer of every {@code tools/call}. */
    public StubForeignServer serverRequest(String method) {
        this.serverRequestMethod = method;
        return this;
    }

    /** Sends this many requests of the server (ids 900 and up) in one answer instead of one. */
    public StubForeignServer serverRequests(String method, int count) {
        this.serverRequestMethod = method;
        this.serverRequestCount = count;
        return this;
    }

    /** Lists tools in pages of this size with a {@code nextCursor}; 0 lists them all at once. */
    public StubForeignServer pageSize(int value) {
        this.pageSize = value;
        return this;
    }

    public StubForeignServer deleteDelayMillis(long value) {
        this.deleteDelayMillis = value;
        return this;
    }

    public StubForeignServer callDelayMillis(long value) {
        this.callDelayMillis = value;
        return this;
    }

    /** The headers of every request, names in lower case, the first value of each. */
    public List<Map<String, String>> requests() {
        return List.copyOf(requests);
    }

    /** Answers the client sent to requests of the server. */
    public List<JsonNode> clientReplies() {
        return List.copyOf(replies);
    }

    public int peakInFlight() {
        return peakInFlight.get();
    }

    public StubForeignServer tools(List<ObjectNode> tools) {
        this.tools = tools;
        return this;
    }

    /**
     * Makes {@code initialize} declare resources, prompts, completions and logging next to tools, the way a server with more than
     * tools does. Survives {@link #reset()}: it describes the server, not one test.
     */
    public StubForeignServer advertisePrimitives(boolean value) {
        this.advertisePrimitives = value;
        return this;
    }

    public StubForeignServer eventStream(boolean value) {
        this.eventStream = value;
        return this;
    }

    public StubForeignServer requireAuthorization(boolean value) {
        this.requireAuthorization = value;
        return this;
    }

    public StubForeignServer onCall(Function<Call, Reply> value) {
        this.handler = value;
        return this;
    }

    public StubForeignServer stream(Stream value) {
        this.stream = value;
        return this;
    }

    public StubForeignServer sessionId(String value) {
        this.sessionIdToSend = value;
        return this;
    }

    public StubForeignServer deleteAnswer(DeleteAnswer value) {
        this.deleteAnswer = value;
        return this;
    }

    public StubForeignServer redirectCallsTo(String location) {
        this.redirectTo = location;
        return this;
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The Authorization header of every request, the discovery ones included. */
    public List<String> authorizations() {
        return List.copyOf(authorizations);
    }

    /** Methods the adapter sent that the stub does not serve: anything beyond initialize, tools/list and tools/call. */
    public List<String> unexpectedMethods() {
        return List.copyOf(unexpectedMethods);
    }

    public List<String> deletedSessions() {
        return List.copyOf(deletes);
    }

    public void reset() {
        calls.clear();
        authorizations.clear();
        requests.clear();
        replies.clear();
        deletes.clear();
        callDelayMillis = 0;
        deleteDelayMillis = 0;
        pageSize = 0;
        callRequiredHeader = null;
        serverRequestMethod = null;
        serverRequestCount = 1;
        handler = call -> Reply.text("ok");
        redirectTo = null;
        stream = Stream.NORMAL;
        sessionIdToSend = null;
        deleteAnswer = DeleteAnswer.AT_ONCE;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            authorizations.add(String.valueOf(authorization));
            Map<String, String> seen = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> seen.put(name.toLowerCase(java.util.Locale.ROOT), values.getFirst()));
            requests.add(seen);
            String required = exchange.getRequestHeaders().getFirst(requiredHeader);
            if ("DELETE".equals(exchange.getRequestMethod())) {
                deletes.add(String.valueOf(exchange.getRequestHeaders().getFirst("Mcp-Session-Id")));
                if (deleteDelayMillis > 0) {
                    try {
                        Thread.sleep(deleteDelayMillis);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (deleteAnswer == DeleteAnswer.AT_ONCE) {
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    holdDeleteOpen(exchange);
                }
                return;
            }
            byte[] raw = exchange.getRequestBody().readAllBytes();
            if (requireAuthorization && required == null) {
                send(exchange, 401, "application/json", "{\"error\": \"Authentication required\"}");
                return;
            }
            JsonNode request = JSON.readTree(new String(raw, StandardCharsets.UTF_8));
            String method = request.path("method").asString("");
            if (method.isEmpty()) {
                replies.add(request);
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            if (method.equals("tools/call") && callRequiredHeader != null && exchange.getRequestHeaders().getFirst(callRequiredHeader) == null) {
                send(exchange, 401, "application/json", "{\"error\": \"Authentication required\"}");
                return;
            }
            switch (method) {
                case "initialize" -> {
                    if (setCookie) {
                        exchange.getResponseHeaders().add("Set-Cookie", "stub=1; Path=/");
                    }
                    exchange.getResponseHeaders().add("Mcp-Session-Id",
                            sessionIdToSend != null ? sessionIdToSend : "stub-session-" + sessions.incrementAndGet());
                    ObjectNode result = JSON.createObjectNode();
                    result.put("protocolVersion", "2025-06-18");
                    ObjectNode capabilities = result.putObject("capabilities");
                    capabilities.putObject("tools");
                    if (advertisePrimitives) {
                        capabilities.putObject("resources");
                        capabilities.putObject("prompts");
                        capabilities.putObject("completions");
                        capabilities.putObject("logging");
                    }
                    ObjectNode info = result.putObject("serverInfo").put("name", "stub");
                    if (serverInfoVersion != null) {
                        info.put("version", serverInfoVersion);
                    }
                    respond(exchange, request, result.toString());
                }
                case "notifications/initialized" -> exchange.sendResponseHeaders(202, -1);
                case "tools/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    int from = pageSize > 0 ? request.path("params").path("cursor").asInt(0) : 0;
                    int to = pageSize > 0 ? Math.min(tools.size(), from + pageSize) : tools.size();
                    result.putArray("tools").addAll(tools.subList(from, to));
                    if (pageSize > 0 && to < tools.size()) {
                        result.put("nextCursor", String.valueOf(to));
                    }
                    respond(exchange, request, result.toString());
                }
                case "tools/call" -> call(exchange, request, authorization);
                default -> {
                    unexpectedMethods.add(method);
                    send(exchange, 400, "application/json", "{}");
                }
            }
        }
    }

    private void call(HttpExchange exchange, JsonNode request, String authorization) throws IOException {
        if (redirectTo != null) {
            exchange.getResponseHeaders().add("Location", redirectTo);
            exchange.sendResponseHeaders(307, -1);
            return;
        }
        Call call = new Call(request.path("params").path("name").asString(""), request.path("params").path("arguments"),
                authorization, exchange.getRequestHeaders().getFirst("X-Request-Id"),
                exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
        calls.add(call);
        int now = inFlight.incrementAndGet();
        peakInFlight.accumulateAndGet(now, Math::max);
        try {
            callAnswered(exchange, request, call);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private void callAnswered(HttpExchange exchange, JsonNode request, Call call) throws IOException {
        if (callDelayMillis > 0) {
            try {
                Thread.sleep(callDelayMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (stream != Stream.NORMAL) {
            streamBadly(exchange, request, handler.apply(call));
            return;
        }
        Reply reply = handler.apply(call);
        if (reply.status() != 200) {
            send(exchange, reply.status(), "application/json", "{\"error\": \"stub failure\"}");
            return;
        }
        respond(exchange, request, reply.body());
    }

    private void holdDeleteOpen(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        try {
            // Bounded, so a test that fails does not leave the thread behind for the rest of the run.
            for (int tick = 0; tick < 300; tick++) {
                if (deleteAnswer == DeleteAnswer.TRICKLE_FOR_EVER) {
                    out.write('x');
                    out.flush();
                }
                Thread.sleep(100);
            }
        } catch (IOException | InterruptedException ex) {
            // The client closed the connection: that is the end of the answer.
        }
    }

    private void streamBadly(HttpExchange exchange, JsonNode request, Reply reply) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        try {
            if (stream == Stream.OPEN_AFTER_RESPONSE) {
                ObjectNode envelope = JSON.createObjectNode();
                envelope.put("jsonrpc", "2.0");
                envelope.set("id", request.get("id"));
                envelope.set("result", JSON.readTree(reply.body()));
                out.write(("event: message\ndata: " + envelope + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            while (true) {
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(stream == Stream.SILENT_FOR_EVER ? 200 : 100);
            }
        } catch (IOException | InterruptedException ex) {
            // The client closed the connection: that is the end of the stream.
        }
    }

    private void respond(HttpExchange exchange, JsonNode request, String result) throws IOException {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", request.get("id"));
        JsonNode body = JSON.readTree(result);
        if (body.has("__rpcError")) {
            envelope.putObject("error").put("code", body.path("__rpcError").asInt()).put("message", "stub error");
        } else {
            envelope.set("result", body);
        }
        if (eventStream) {
            StringBuilder events = new StringBuilder();
            if (serverRequestMethod != null && request.path("method").asString("").equals("tools/call")) {
                for (int i = 0; i < serverRequestCount; i++) {
                    events.append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":").append(900 + i).append(",\"method\":\"")
                            .append(serverRequestMethod).append("\",\"params\":{}}\n\n");
                }
            } else {
                events.append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"level\":\"info\"}}\n\n");
            }
            send(exchange, 200, "text/event-stream", events + "event: message\ndata: " + envelope + "\n\n");
        } else {
            send(exchange, 200, "application/json", envelope.toString());
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
