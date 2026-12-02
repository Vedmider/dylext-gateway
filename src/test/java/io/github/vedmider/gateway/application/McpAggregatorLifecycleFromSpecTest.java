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

/** Authored from specs/S4.7-knowledge-lifecycle.md (dylext repo): the gateway draft lifecycle tools. */
class McpAggregatorLifecycleFromSpecTest {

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
            boolean conflict = ex.getRequestURI().toString().contains("taken");
            respond(ex, conflict ? 409 : 200, conflict ? "{\"detail\":\"document id already exists\"}"
                    : "{\"documentId\":\"d.md\",\"approvalStatus\":\"working\"}");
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
    void draftToolsAreListedAndForwardToTheLifecycleEndpoints() throws Exception {
        McpAggregator a = aggregator(base);
        String list = call(a, "tools/list", "{}").toString();
        assertThat(list).contains("\"save_working_document\"", "\"update_working_document\"",
                "\"promote_document\"");

        JsonNode saved = call(a, "tools/call", "{\"name\":\"save_working_document\",\"arguments\":{\"documentId\":"
                + "\"d.md\",\"content\":\"# D\",\"supersedes\":\"adr-1.md\",\"roles\":[\"eng\"]}}");
        assertThat(lastApi.get()).isEqualTo("POST /api/documents/d.md/working");
        assertThat(json.readTree(lastBody.get()).path("supersedes").asText()).isEqualTo("adr-1.md");
        assertThat(json.readTree(lastBody.get()).has("documentId")).isFalse();
        assertThat(lastRoles.get()).isEqualTo("eng");
        assertThat(saved.path("result").path("content").get(0).path("json").path("approvalStatus").asText())
                .isEqualTo("working");

        call(a, "tools/call", "{\"name\":\"update_working_document\",\"arguments\":{\"documentId\":\"d.md\","
                + "\"content\":\"# D2\"}}");
        assertThat(lastApi.get()).isEqualTo("PUT /api/documents/d.md/working");
        call(a, "tools/call", "{\"name\":\"promote_document\",\"arguments\":{\"documentId\":\"d.md\","
                + "\"to\":\"approved\"}}");
        assertThat(lastApi.get()).isEqualTo("POST /api/documents/d.md/promote");
        assertThat(json.readTree(lastBody.get()).path("to").asText()).isEqualTo("approved");
    }

    @Test
    void anUpstreamRejectionIsAToolErrorWithTheReason() throws Exception {
        JsonNode r = call(aggregator(base), "tools/call", "{\"name\":\"save_working_document\",\"arguments\":"
                + "{\"documentId\":\"taken.md\",\"content\":\"x\"}}");

        assertThat(r.toString()).contains("409").contains("already exists");
    }
}
