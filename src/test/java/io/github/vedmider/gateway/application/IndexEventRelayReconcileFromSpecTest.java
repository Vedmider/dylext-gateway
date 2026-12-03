package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authored from specs/S5.25-knowledge-lifecycle-drift.md (dylext repo, UC-G25.3): gap reconciliation in the relay. */
class IndexEventRelayReconcileFromSpecTest {

    private final ObjectMapper json = new ObjectMapper();
    private HttpServer stub;
    private String base;
    private final AtomicReference<String> reconcile = new AtomicReference<>();
    private final AtomicReference<String> verifyIds = new AtomicReference<>();
    private volatile boolean gap = true;

    @BeforeEach
    void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api/events/watermark", ex -> respond(ex, "{\"lastSeq\":4,\"repos\":{\"r\":{\"repo\":\"r\","
                + "\"lastSeq\":4,\"gap\":" + gap + "},\"q\":{\"repo\":\"q\",\"lastSeq\":2,\"gap\":false}}}"));
        stub.createContext("/api/events/links", ex -> respond(ex, "{\"repoId\":\"r\",\"symbols\":"
                + "[\"r:K.java:K#keep()\",\"r:L.java:L#lost()\"]}"));
        stub.createContext("/api/events/reconcile", ex -> {
            reconcile.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            gap = false;
            respond(ex, "{\"repoId\":\"r\",\"documentsMarked\":1}");
        });
        stub.createContext("/mcp", ex -> {
            JsonNode req = json.readTree(ex.getRequestBody().readAllBytes());
            String tool = req.path("params").path("name").asText();
            String payload = "{\"events\":[]}";
            if (tool.equals("verify_symbols")) {
                verifyIds.set(req.path("params").path("arguments").path("ids").toString());
                payload = "{\"revision\":\"rev9\",\"symbols\":[{\"symbolId\":\"r:K.java:K#keep()\",\"exists\":true},"
                        + "{\"symbolId\":\"r:L.java:L#lost()\",\"exists\":false}]}";
            }
            respond(ex, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"json\":"
                    + payload + "}]}}");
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

    @Test
    void aRepoWithAGapIsReconciledAgainstTheLiveIndex() throws Exception {
        new IndexEventRelay(new RouteRegistry(base, base), "indexer", "dylext").relayOnce();

        assertThat(verifyIds.get()).contains("r:K.java:K#keep()", "r:L.java:L#lost()");
        JsonNode body = json.readTree(reconcile.get());
        assertThat(body.path("repoId").asText()).isEqualTo("r");
        assertThat(body.path("revision").asText()).isEqualTo("rev9");
        assertThat(body.path("missing")).extracting(JsonNode::asText).containsExactly("r:L.java:L#lost()");

        reconcile.set(null);
        new IndexEventRelay(new RouteRegistry(base, base), "indexer", "dylext").relayOnce();
        assertThat(reconcile.get()).as("no gap left, nothing to reconcile").isNull();
    }
}
