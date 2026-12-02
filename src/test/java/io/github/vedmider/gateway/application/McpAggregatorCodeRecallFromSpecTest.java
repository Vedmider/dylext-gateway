package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S4.11-grounded-code-recall.md (dylext repo): embed -> resolve -> verify in the gateway. */
class McpAggregatorCodeRecallFromSpecTest {

    private final ObjectMapper json = new ObjectMapper();
    private HttpServer stub;
    private String base;
    private final List<String> documentPosts = new CopyOnWriteArrayList<>();
    private final List<String> documentQueries = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> retrieveBody = new AtomicReference<>();
    private final AtomicReference<String> verifyArgs = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/mcp", ex -> {
            JsonNode req = json.readTree(ex.getRequestBody().readAllBytes());
            String tool = req.path("params").path("name").asText();
            JsonNode args = req.path("params").path("arguments");
            String payload;
            if (tool.equals("code_corpus")) {
                payload = args.path("offset").asInt() == 0
                        ? "{\"repo\":\"r\",\"revision\":\"abc\",\"total\":3,\"offset\":0,\"items\":["
                            + "{\"symbolId\":\"r:A.java:A#a()\",\"text\":\"method A#a()\"},"
                            + "{\"symbolId\":\"r:B.java:B#b()\",\"text\":\"method B#b()\"},"
                            + "{\"symbolId\":\"r:C.java:C\",\"text\":\"class C\"}]}"
                        : "{\"repo\":\"r\",\"revision\":\"abc\",\"total\":3,\"offset\":3,\"items\":[]}";
            } else if (tool.equals("verify_symbols")) {
                verifyArgs.set(args.toString());
                StringBuilder sb = new StringBuilder("{\"revision\":\"abc\",\"symbols\":[");
                int i = 0;
                for (JsonNode id : args.path("ids")) {
                    boolean gone = id.asText().contains("Gone");
                    sb.append(i++ == 0 ? "" : ",").append("{\"symbolId\":\"").append(id.asText()).append("\",\"exists\":")
                            .append(!gone).append(gone ? "" : ",\"kind\":\"METHOD\",\"signature\":\"void x()\","
                                    + "\"path\":\"A.java\",\"startLine\":1,\"endLine\":2").append("}");
                }
                payload = sb.append("]}").toString();
            } else {
                payload = "{}";
            }
            respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"json\":"
                    + payload + "}]}}");
        });
        stub.createContext("/api/documents", ex -> {
            documentQueries.add(String.valueOf(ex.getRequestURI().getQuery()));
            documentPosts.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, "{\"stored\":3}");
        });
        stub.createContext("/api/retrieve", ex -> {
            retrieveBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, "[{\"source\":\"code:r:A.java:A#a()\",\"score\":0.9,\"text\":\"t\"},"
                    + "{\"source\":\"code:r:Gone.java:Gone#x()\",\"score\":0.8,\"text\":\"t\"},"
                    + "{\"source\":\"notes.md\",\"score\":0.7,\"text\":\"t\"},"
                    + "{\"source\":\"code:r:B.java:B#b()\",\"score\":0.6,\"text\":\"t\"}]");
        });
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private McpAggregator aggregator(String dylext, String sestacon) {
        return new McpAggregator(new RouteRegistry(dylext, sestacon), new CircuitBreakerRegistry(5, 10_000),
                new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 5);
    }

    private JsonNode call(McpAggregator a, String tool, String args) throws Exception {
        JsonNode r = json.readTree(a.handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"));
        return r.path("result").path("content").get(0).path("json");
    }

    @Test
    void indexingPostsTheCorpusAsCodeChunksAndReportsProgress() throws Exception {
        McpAggregator a = aggregator(base, base);
        assertThat(a.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .contains("\"index_code_recall\"").contains("\"recall_code\"");

        JsonNode status = call(a, "index_code_recall", "{\"repo\":\"r\"}");
        for (int i = 0; i < 200 && !status.path("status").asText().equals("done"); i++) {
            Thread.sleep(50);   // the job runs in the background by design
            status = call(a, "index_code_recall", "{\"repo\":\"r\"}");
        }

        assertThat(status.path("status").asText()).as(status.toString()).isEqualTo("done");
        assertThat(status.path("embedded").asInt()).isEqualTo(3);
        assertThat(status.path("total").asInt()).isEqualTo(3);
        assertThat(documentQueries).containsOnly("sourceSystem=dylext-code");
        JsonNode chunk = json.readTree(documentPosts.get(0)).get(0);
        assertThat(chunk.path("documentId").asText()).isEqualTo("code:r:A.java:A#a()");
        assertThat(chunk.path("metadata").path("corpus").asText()).isEqualTo("code");
        assertThat(chunk.path("metadata").path("symbolId").asText()).isEqualTo("r:A.java:A#a()");
        assertThat(chunk.path("metadata").path("revision").asText()).isEqualTo("abc");
        int posts = documentPosts.size();
        assertThat(call(a, "index_code_recall", "{\"repo\":\"r\"}").path("status").asText()).isEqualTo("done");
        assertThat(documentPosts).hasSize(posts);
        assertThat(call(a, "index_code_recall", "{\"repo\":\"r\",\"refresh\":true}").path("status").asText())
                .isEqualTo("running");
    }

    @Test
    void recallReturnsOnlyVerifiedSymbolsWithEmbeddingProvenance() throws Exception {
        JsonNode r = call(aggregator(base, base), "recall_code", "{\"repo\":\"r\",\"query\":\"rotate certs\",\"topK\":2}");

        JsonNode sent = json.readTree(retrieveBody.get());
        assertThat(sent.path("topK").asInt()).isEqualTo(6);
        assertThat(sent.path("metadata").path("corpus").asText()).isEqualTo("code");
        assertThat(sent.path("metadata").path("repoId").asText()).isEqualTo("r");
        assertThat(r.path("results")).extracting(n -> n.path("symbolId").asText())
                .containsExactly("r:A.java:A#a()", "r:B.java:B#b()");
        assertThat(r.path("results").get(0).path("provenance").asText()).isEqualTo("embedding");
        assertThat(r.path("results").get(0).path("verified").asBoolean()).isTrue();
        assertThat(r.path("results").get(0).path("score").asDouble()).isEqualTo(0.9);
        assertThat(r.path("unverified").asInt()).isEqualTo(1);
        assertThat(r.path("revision").asText()).isEqualTo("abc");
        assertThat(verifyArgs.get()).doesNotContain("notes.md");
    }

    @Test
    void sestaconDownIsAnHonestLimitation() throws Exception {
        JsonNode r = call(aggregator(base, "http://127.0.0.1:9"), "recall_code", "{\"repo\":\"r\",\"query\":\"q\"}");

        assertThat(r.path("results").size()).isZero();
        assertThat(r.path("limitations").toString()).contains("sestacon_unavailable");
    }
}
