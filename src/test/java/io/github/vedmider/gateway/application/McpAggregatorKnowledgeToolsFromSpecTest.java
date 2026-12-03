package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S1.9-knowledge-tools-and-agent-surface.md (dylext repo), not from any implementation. */
class McpAggregatorKnowledgeToolsFromSpecTest {

    private HttpServer stub;
    private String base;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> lastApi = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastRoles = new AtomicReference<>();
    private final AtomicReference<String> lastTrace = new AtomicReference<>();
    private final AtomicReference<String> lastMcpTrace = new AtomicReference<>();
    private final AtomicInteger apiStatus = new AtomicInteger(200);
    private final AtomicReference<String> apiResponse = new AtomicReference<>();

    @BeforeEach
    void startStub() throws Exception {
        apiResponse.set("[{\"text\":\"zorblax overview\",\"source\":\"doc.md > chunk-0\",\"score\":1.234,"
                + "\"vectorScore\":0.5,\"lexicalScore\":0.7,\"sourceTokens\":99}]");
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/mcp", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastMcpTrace.set(ex.getRequestHeaders().getFirst("X-Trace-Id"));
            respond(ex, 200, body.contains("\"tools/list\"")
                    ? "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":["
                        + "{\"name\":\"search_symbols\",\"description\":\"find\",\"inputSchema\":{}},"
                        + "{\"name\":\"get_evidence\",\"description\":\"drill\",\"inputSchema\":{}},"
                        + "{\"name\":\"analyze_impact\",\"description\":\"wf\",\"inputSchema\":{}},"
                        + "{\"name\":\"impact_of\",\"description\":\"blast\",\"inputSchema\":{}}]}}"
                    : "{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"content\":[{\"type\":\"text\",\"json\":{\"forwarded\":true}}]}}");
        });
        stub.createContext("/api", ex -> {
            lastApi.set(ex.getRequestMethod() + " " + ex.getRequestURI());
            try (InputStream in = ex.getRequestBody()) {
                lastBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            List<String> roles = ex.getRequestHeaders().get("X-Roles");
            lastRoles.set(roles == null ? null : String.join(",", roles));
            lastTrace.set(ex.getRequestHeaders().getFirst("X-Trace-Id"));
            respond(ex, apiStatus.get(), apiResponse.get());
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

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private JsonNode call(String tool, String args) throws Exception {
        return json.readTree(aggregator().handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"));
    }

    private static JsonNode payload(JsonNode r) {
        return r.path("result").path("content").get(0).path("json");
    }

    @Test
    void searchKnowledgeFiltersBySourceSystemAndReturnsOnlySourceSectionScoreText() throws Exception {
        JsonNode r = call("search_knowledge", "{\"query\":\"zorblax\",\"topK\":3,\"sourceSystem\":\"jira\"}");

        assertThat(lastApi.get()).isEqualTo("POST /api/retrieve");
        assertThat(lastBody.get()).contains("\"query\":\"zorblax\"").contains("\"topK\":3").contains("\"sourceSystem\":\"jira\"");
        JsonNode hit = payload(r).path("hits").get(0);
        assertThat(hit.fieldNames()).toIterable().containsExactlyInAnyOrder("source", "section", "score", "text");
        assertThat(hit.path("score").asDouble()).isEqualTo(1.23);
        assertThat(payload(r).path("staleness").asText()).isEqualTo("staleness_unverified");
    }

    @Test
    void longHitTextIsTruncatedToTheSnippetCapAndMaxCharsOverridesIt() throws Exception {
        String longText = "word ".repeat(400);
        apiResponse.set("[{\"source\":\"a.md\",\"score\":1.5,\"text\":\"" + longText + "\"}]");

        String capped = payload(call("search_knowledge", "{\"query\":\"q\"}")).path("hits").get(0).path("text").asText();
        String wide = payload(call("search_knowledge", "{\"query\":\"q\",\"maxChars\":1000}")).path("hits").get(0)
                .path("text").asText();
        String full = payload(call("search_knowledge", "{\"query\":\"q\",\"maxChars\":0}")).path("hits").get(0)
                .path("text").asText();

        assertThat(capped).hasSizeLessThanOrEqualTo(241).endsWith("\u2026");
        assertThat(wide).hasSizeBetween(900, 1001).endsWith("\u2026");
        assertThat(full).isEqualTo(longText);
    }

    @Test
    void theSnippetIsCenteredOnAQueryTermNotTheChunkHead() throws Exception {
        String text = "filler ".repeat(200) + "the zorblax retry budget is three attempts " + "tail ".repeat(200);
        apiResponse.set("[{\"source\":\"a.md\",\"score\":1.5,\"text\":\"" + text + "\"}]");

        String hit = payload(call("search_knowledge", "{\"query\":\"zorblax retry\"}")).path("hits").get(0)
                .path("text").asText();

        assertThat(hit).contains("zorblax retry budget").hasSizeLessThanOrEqualTo(242)
                .startsWith("\u2026").endsWith("\u2026");
    }

    @Test
    void getProjectContextQueriesWithTheProjectNameAndDefaultsTopKToFive() throws Exception {
        JsonNode r = call("get_project_context", "{\"project\":\"dylext\"}");

        assertThat(lastApi.get()).isEqualTo("POST /api/retrieve");
        assertThat(lastBody.get()).contains("dylext").contains("architecture").contains("\"topK\":5");
        assertThat(payload(r).path("project").asText()).isEqualTo("dylext");
        assertThat(payload(r).path("hits")).hasSize(1);
    }

    @Test
    void rolesBecomeTheXRolesHeaderOnAllThreeTools() throws Exception {
        call("search_knowledge", "{\"query\":\"q\",\"roles\":[\"FINANCE\",\"LEGAL\"]}");
        assertThat(lastRoles.get()).isEqualTo("FINANCE,LEGAL");
        call("get_project_context", "{\"project\":\"p\",\"roles\":[\"ENG\"]}");
        assertThat(lastRoles.get()).isEqualTo("ENG");
        apiResponse.set("{\"documentId\":\"d\",\"chunks\":[]}");
        call("get_document", "{\"documentId\":\"d\",\"roles\":[\"ENG\"]}");
        assertThat(lastRoles.get()).isEqualTo("ENG");
    }

    @Test
    void getDocumentReturnsChunksAndANotFoundBecomesInvalidScope() throws Exception {
        apiResponse.set("{\"documentId\":\"spec.md\",\"chunks\":[{\"sectionPath\":\"s\",\"content\":\"body\"}]}");
        JsonNode ok = call("get_document", "{\"documentId\":\"spec.md\"}");
        assertThat(lastApi.get()).isEqualTo("GET /api/documents/spec.md");
        assertThat(payload(ok).path("chunks").get(0).path("content").asText()).isEqualTo("body");

        apiStatus.set(404);
        apiResponse.set("{\"status\":404}");
        JsonNode missing = call("get_document", "{\"documentId\":\"nope.md\"}");
        assertThat(missing.path("error").path("data").path("code").asText()).isEqualTo("INVALID_SCOPE");
        assertThat(missing.path("error").path("data").path("recovery").asText()).isNotBlank();
    }

    @Test
    void sestaconDownDegradesSearchToEmptyHitsWithALimitationNotAnError() throws Exception {
        stub.stop(0);
        JsonNode r = call("search_knowledge", "{\"query\":\"q\"}");
        assertThat(r.has("error")).isFalse();
        assertThat(payload(r).path("hits")).isEmpty();
        assertThat(payload(r).path("limitations").get(0).asText()).isEqualTo("sestacon_unavailable");
        JsonNode ctx = call("get_project_context", "{\"project\":\"p\"}");
        assertThat(payload(ctx).path("limitations").get(0).asText()).isEqualTo("sestacon_unavailable");
        assertThat(call("get_document", "{\"documentId\":\"d\"}").has("error")).isTrue();
    }

    @Test
    void toolsListPutsWorkflowThenKnowledgeThenEngineThenSestaconMirrors() throws Exception {
        JsonNode r = json.readTree(aggregator().handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
        List<String> names = new ArrayList<>();
        r.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));

        assertThat(names).contains("search_symbols", "impact_of", "sestacon_retrieve", "search_knowledge",
                "get_project_context", "get_document");
        int wf = Math.max(names.indexOf("analyze_impact"), names.indexOf("get_evidence"));
        int kn = names.indexOf("search_knowledge");
        int engine = Math.min(names.indexOf("search_symbols"), names.indexOf("impact_of"));
        int mirror = names.indexOf("sestacon_retrieve");
        assertThat(wf).isLessThan(kn);
        assertThat(kn).isLessThan(engine);
        assertThat(engine).isLessThan(mirror);
    }

    @Test
    void anEngineToolIsStillForwardedVerbatimToDylext() throws Exception {
        JsonNode r = call("search_symbols", "{\"repo\":\"x\",\"query\":\"y\"}");
        assertThat(payload(r).path("forwarded").asBoolean()).isTrue();
    }

    @Test
    void theCurrentTraceIdIsForwardedToSestaconAndToDylext() throws Exception {
        org.slf4j.MDC.put("traceId", "feedfacefeedfacefeedfacefeedface");
        try {
            call("search_knowledge", "{\"query\":\"q\"}");
            call("impact_of", "{\"symbolId\":\"r:a:A\"}");
        } finally {
            org.slf4j.MDC.clear();
        }

        assertThat(lastTrace.get()).isEqualTo("feedfacefeedfacefeedfacefeedface");
        assertThat(lastMcpTrace.get()).isEqualTo("feedfacefeedfacefeedfacefeedface");
    }
}
