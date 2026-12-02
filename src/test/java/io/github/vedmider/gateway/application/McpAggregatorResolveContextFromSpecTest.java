package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S4.6-resolve-context.md (dylext repo): the gateway resolve_context tool. */
class McpAggregatorResolveContextFromSpecTest {

    private HttpServer stub;
    private String base;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> lastApi = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastRoles = new AtomicReference<>();

    @BeforeEach
    void startStub() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/mcp", ex -> respond(ex, 200,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}"));
        stub.createContext("/api", ex -> {
            lastApi.set(ex.getRequestMethod() + " " + ex.getRequestURI());
            try (InputStream in = ex.getRequestBody()) {
                lastBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            List<String> roles = ex.getRequestHeaders().get("X-Roles");
            lastRoles.set(roles == null ? null : String.join(",", roles));
            respond(ex, 200, "{\"sections\":[{\"docId\":\"adr.md\",\"stalenessStatus\":\"staleness_unverified\"}],"
                    + "\"omittedCount\":2,\"stalenessStatus\":\"staleness_unverified\"}");
        });
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private McpAggregator aggregator(String sestacon) {
        return new McpAggregator(new RouteRegistry(base, sestacon), new CircuitBreakerRegistry(5, 10_000),
                new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 5);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private JsonNode call(McpAggregator a, String method, String params) throws Exception {
        return json.readTree(a.handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"" + method + "\",\"params\":"
                + params + "}"));
    }

    @Test
    void resolveContextIsListedAndForwardsTargetsAndRoles() throws Exception {
        McpAggregator a = aggregator(base);
        assertThat(call(a, "tools/list", "{}").toString()).contains("\"resolve_context\"");

        JsonNode r = call(a, "tools/call", "{\"name\":\"resolve_context\",\"arguments\":{\"targetSymbols\":[\"A\"],"
                + "\"targetPaths\":[\"x/B.java\"],\"taskIntent\":\"cache\",\"tokenBudget\":500,"
                + "\"includeWorkingDrafts\":true,\"roles\":[\"eng\"]}}");

        assertThat(lastApi.get()).isEqualTo("POST /api/context/resolve");
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("targetSymbols").get(0).asText()).isEqualTo("A");
        assertThat(sent.path("tokenBudget").asInt()).isEqualTo(500);
        assertThat(sent.path("includeWorkingDrafts").asBoolean()).isTrue();
        assertThat(sent.has("roles")).isFalse();
        assertThat(lastRoles.get()).isEqualTo("eng");
        JsonNode p = r.path("result").path("content").get(0).path("json");
        assertThat(p.path("sections").get(0).path("docId").asText()).isEqualTo("adr.md");
        assertThat(p.path("omittedCount").asInt()).isEqualTo(2);
    }

    @Test
    void sestaconDownYieldsAnEmptyResultWithSestaconUnavailable() throws Exception {
        JsonNode r = call(aggregator("http://127.0.0.1:9"), "tools/call",
                "{\"name\":\"resolve_context\",\"arguments\":{\"taskIntent\":\"x\"}}");

        JsonNode p = r.path("result").path("content").get(0).path("json");
        assertThat(p.path("sections").size()).isZero();
        assertThat(p.path("limitations").toString()).contains("sestacon_unavailable");
        assertThat(p.path("stalenessStatus").asText()).isEqualTo("staleness_unverified");
    }
}
