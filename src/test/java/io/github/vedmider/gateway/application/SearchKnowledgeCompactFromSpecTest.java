package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S5.29-identity-and-api-details.md (UC-G29.3, G29.5, G29.7; dylext repo). */
class SearchKnowledgeCompactFromSpecTest {

    private static final String FILLER = "lorem ipsum dolor sit amet consectetur adipiscing elit sed do. ";
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> lastRetrieve = new AtomicReference<>();
    private final AtomicReference<String> apiResponse = new AtomicReference<>();
    private HttpServer stub;
    private String base;

    @BeforeEach
    void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/mcp", ex -> respond(ex, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":"
                + "\"text\",\"json\":{\"repo\":\"shop\",\"modules\":[{\"path\":\".\",\"kind\":\"maven\"},"
                + "{\"path\":\"billing-core\",\"kind\":\"maven\"}],\"topLevel\":[{\"dir\":\"src\",\"files\":3},"
                + "{\"dir\":\"invoicing\",\"files\":2}]}}]}}"));
        stub.createContext("/api", ex -> {
            lastRetrieve.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, apiResponse.get());
        });
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private JsonNode payload(String tool, String args) throws Exception {
        McpAggregator a = new McpAggregator(new RouteRegistry(base, base), new CircuitBreakerRegistry(5, 10_000),
                new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 5);
        return json.readTree(a.handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + args + "}}")).path("result").path("content").get(0).path("json");
    }

    private void hits(String... texts) throws Exception {
        ArrayNode arr = json.createArrayNode();
        for (int i = 0; i < texts.length; i++) {
            arr.addObject().put("text", texts[i]).put("source", "doc" + i + ".md").put("score", 0.9)
                    .put("vectorScore", 0.4).put("lexicalScore", 0.8).put("sourceTokens", 900);
        }
        apiResponse.set(arr.toString());
    }

    @Test
    void snippetCentersOnTheBestPassage() throws Exception {
        String text = "[doc0.md > chunk-3]\n# Retries\n" + "the retry word alone. " + FILLER.repeat(12)
                + "\n## Budget\nthe retry budget of the payment gateway is three attempts. " + FILLER.repeat(12);
        hits(text);
        JsonNode hit = payload("search_knowledge", "{\"query\":\"payment gateway retry budget\"}").path("hits").get(0);
        assertThat(hit.path("text").asText()).contains("retry budget of the payment gateway");
        assertThat(hit.path("section").asText()).isEqualTo("Budget");
    }

    @Test
    void twoHitsFitIn250Tokens() throws Exception {
        String t = "[doc.md > chunk-0]\n# Ops\n" + FILLER.repeat(10) + "zorblax rotation happens nightly. "
                + FILLER.repeat(10);
        hits(t, t);
        JsonNode p = payload("search_knowledge", "{\"query\":\"zorblax rotation\"}");
        assertThat(p.path("hits")).hasSize(2);
        assertThat(p.path("hits").toString().length() / 4).as("approx tokens").isLessThanOrEqualTo(250);
        JsonNode hit = p.path("hits").get(0);
        assertThat(hit.fieldNames()).toIterable().containsExactlyInAnyOrder("source", "section", "score", "text");
        assertThat(hit.path("text").asText()).doesNotContain("chunk-0").contains("zorblax rotation");
    }

    @Test
    void queryDerivedFromRepo() throws Exception {
        hits("[d.md > chunk-0]\nshop overview");
        payload("get_project_context", "{\"project\":\"shop\"}");
        assertThat(lastRetrieve.get()).contains("shop").contains("billing-core").contains("invoicing")
                .contains("architecture").doesNotContain(" src ");
    }
}
