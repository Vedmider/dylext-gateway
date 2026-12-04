package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S5.16-workflow-linked-knowledge.md (dylext repo), UC-G16.1-G16.5. */
class McpAggregatorWorkflowKnowledgeFromSpecTest {

    private static final String PREPARE = "{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"content\":[{\"type\":\"text\","
            + "\"json\":{\"analysisId\":\"a1\",\"repoId\":\"fx\",\"repoRevision\":\"r1\",\"status\":\"complete\","
            + "\"payload\":{\"targets\":[{\"id\":\"fx:src/fx/PgStore.java:fx.PgStore\",\"name\":\"PgStore\"}],"
            + "\"evidence\":[]},\"limitations\":[]}}],\"tokens\":{\"calls\":1}}}";
    private static final String EXPLAIN = "{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"content\":[{\"type\":\"text\","
            + "\"json\":{\"analysisId\":\"a2\",\"repoId\":\"fx\",\"repoRevision\":\"r1\",\"status\":\"complete\","
            + "\"payload\":{\"symbol\":{\"kind\":\"CLASS\",\"sig\":\"public class PgStore\",\"at\":"
            + "\"src/fx/PgStore.java:2-6\"},\"evidence\":[]}}}]}}";

    private HttpServer stub;
    private String base;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger resolveCalls = new AtomicInteger();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastRoles = new AtomicReference<>();
    private volatile int resolveStatus = 200;
    private volatile long resolveDelayMs = 0;
    private volatile String prepareResponse = PREPARE;

    @BeforeEach
    void startStub() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        stub.createContext("/mcp", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(ex, 200, body.contains("explain_symbol") ? EXPLAIN : prepareResponse);
        });
        stub.createContext("/api/context/resolve", ex -> {
            resolveCalls.incrementAndGet();
            try (InputStream in = ex.getRequestBody()) {
                lastBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            List<String> roles = ex.getRequestHeaders().get("X-Roles");
            lastRoles.set(roles == null ? null : String.join(",", roles));
            try {
                Thread.sleep(resolveDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(ex, resolveStatus, "{\"sections\":[{\"docId\":\"fx.md\",\"matchedBy\":\"symbol\"}],"
                    + "\"omittedCount\":0,\"stalenessStatus\":\"fresh\"}");
        });
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private McpAggregator aggregator() {
        return new McpAggregator(new RouteRegistry(base, base), new CircuitBreakerRegistry(5, 10_000),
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

    private JsonNode envelope(String tool, String args) throws Exception {
        JsonNode r = json.readTree(aggregator().handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"));
        return r.path("result").path("content").get(0).path("json");
    }

    @Test
    void linkedDocsAreAttachedWithinBudget() throws Exception {
        JsonNode e = envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\"}");

        assertThat(e.path("linkedKnowledge").path("sections").get(0).path("docId").asText()).isEqualTo("fx.md");
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("repoId").asText()).isEqualTo("fx");
        assertThat(sent.path("targetSymbols").toString()).contains("fx:src/fx/PgStore.java:fx.PgStore");
        assertThat(sent.path("targetPaths").toString()).contains("src/fx/PgStore.java");
        assertThat(sent.path("tokenBudget").asInt()).isEqualTo(400);
    }

    @Test
    void explainUsesTheSymbolAndItsPath() throws Exception {
        JsonNode e = envelope("explain_symbol", "{\"repo\":\"fx\",\"symbol\":\"PgStore\",\"knowledgeBudget\":120}");

        assertThat(e.path("linkedKnowledge").path("sections").size()).isEqualTo(1);
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("targetSymbols").toString()).contains("PgStore");
        assertThat(sent.path("targetPaths").toString()).contains("src/fx/PgStore.java");
        assertThat(sent.path("tokenBudget").asInt()).isEqualTo(120);
    }

    @Test
    void optOutMakesNoSestaconCall() throws Exception {
        JsonNode e = envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\",\"knowledge\":false}");

        assertThat(resolveCalls.get()).isZero();
        assertThat(e.has("linkedKnowledge")).isFalse();
    }

    @Test
    void sestaconDownOrSlowGivesKnowledgeUnavailable() throws Exception {
        resolveStatus = 503;
        JsonNode down = envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\"}");
        resolveStatus = 200;
        resolveDelayMs = 2500;
        long t0 = System.nanoTime();
        JsonNode slow = envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\"}");
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(down.path("limitations").toString()).contains("knowledge_unavailable");
        assertThat(down.path("payload").path("targets").size()).isEqualTo(1);
        assertThat(slow.path("limitations").toString()).contains("knowledge_unavailable");
        assertThat(ms).as("bounded by the 1.5 s knowledge timeout").isLessThan(2400);
    }

    @Test
    void rolesAndDraftsAreForwardedOnlyWhenGiven() throws Exception {
        envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\",\"roles\":[\"eng\"]}");
        assertThat(lastRoles.get()).isEqualTo("eng");
        assertThat(json.readTree(lastBody.get()).has("includeWorkingDrafts")).isFalse();

        envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\",\"includeWorkingDrafts\":true}");
        assertThat(json.readTree(lastBody.get()).path("includeWorkingDrafts").asBoolean()).isTrue();
    }

    @Test
    void contractVersion2UrisAreSentAsLegacyIdsAndPaths() throws Exception {
        prepareResponse = PREPARE.replace("fx:src/fx/PgStore.java:fx.PgStore", "repo://fx/src/fx/Pg%20Store.java#fx.PgStore");

        envelope("prepare_implementation_context", "{\"repo\":\"fx\",\"query\":\"PgStore\"}");
        JsonNode sent = json.readTree(lastBody.get());
        assertThat(sent.path("targetSymbols").toString()).contains("fx:src/fx/Pg Store.java:fx.PgStore");
        assertThat(sent.path("targetPaths").toString()).contains("src/fx/Pg Store.java");

        envelope("explain_symbol", "{\"symbolId\":\"repo://fx/src/fx/PgStore.java#fx.PgStore\"}");
        assertThat(json.readTree(lastBody.get()).path("targetSymbols").toString())
                .contains("fx:src/fx/PgStore.java:fx.PgStore");
    }
}
