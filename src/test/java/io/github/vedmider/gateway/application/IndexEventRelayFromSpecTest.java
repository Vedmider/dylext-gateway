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

/** Authored from specs/S4.8-index-events-outbox.md (dylext repo): the stateless outbox relay. */
class IndexEventRelayFromSpecTest {

    private final ObjectMapper json = new ObjectMapper();
    private HttpServer stub;
    private String base;
    private final AtomicReference<String> mcpBody = new AtomicReference<>();
    private final List<Long> posted = new CopyOnWriteArrayList<>();
    private final List<String> postedRoles = new CopyOnWriteArrayList<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api/events/watermark", ex -> {
            tokens.add("watermark:" + ex.getRequestHeaders().getFirst("X-Sestacon-Token"));
            respond(ex, 200, "{\"lastSeq\":5,\"repos\":{}}");
        });
        stub.createContext("/api/events", ex -> {
            JsonNode e = json.readTree(ex.getRequestBody().readAllBytes());
            posted.add(e.path("seq").asLong());
            postedRoles.add(ex.getRequestHeaders().getFirst("X-Roles"));
            tokens.add("event:" + ex.getRequestHeaders().getFirst("X-Sestacon-Token"));
            respond(ex, e.path("seq").asLong() == 7 ? 500 : 200, "{\"status\":\"processed\"}");
        });
        stub.createContext("/mcp", ex -> {
            mcpBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            tokens.add("mcp:" + ex.getRequestHeaders().getFirst("X-Dylext-Token"));
            respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"json\":"
                    + "{\"events\":[{\"seq\":6,\"eventId\":\"a\"},{\"seq\":7,\"eventId\":\"b\"},{\"seq\":8,\"eventId\":\"c\"}],"
                    + "\"next\":8}}]}}");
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

    @Test
    void theRelayAuthenticatesEveryCallWithTheProvidersInternalTokens() {
        new IndexEventRelay(new RouteRegistry(base, base, "dtok", "stok"), "indexer", "dylext").relayOnce();
        assertThat(tokens).containsExactly("watermark:stok", "mcp:dtok", "event:stok", "event:stok");
    }

    @Test
    void eventsAfterSestaconsCursorAreForwardedInOrderUntilTheFirstFailure() throws Exception {
        int forwarded = new IndexEventRelay(new RouteRegistry(base, base), "indexer", "dylext").relayOnce();

        JsonNode call = json.readTree(mcpBody.get());
        assertThat(call.path("params").path("name").asText()).isEqualTo("index_events");
        assertThat(call.path("params").path("arguments").path("after").asLong()).isEqualTo(5);
        assertThat(posted).containsExactly(6L, 7L);
        assertThat(postedRoles).containsOnly("indexer");
        assertThat(forwarded).isEqualTo(1);
    }

    @Test
    void passesItsSource() throws Exception {
        List<String> sources = new CopyOnWriteArrayList<>();
        AtomicReference<String> wmQuery = new AtomicReference<>();
        stub.removeContext("/api/events/watermark");
        stub.createContext("/api/events/watermark", ex -> {
            wmQuery.set(ex.getRequestURI().getQuery());
            respond(ex, 200, "{\"lastSeq\":5,\"repos\":{}}");
        });
        stub.removeContext("/api/events");
        stub.createContext("/api/events", ex -> {
            sources.add(json.readTree(ex.getRequestBody().readAllBytes()).path("source").asText());
            respond(ex, 200, "{\"status\":\"processed\"}");
        });

        new IndexEventRelay(new RouteRegistry(base, base), "indexer", "dylext-b").relayOnce();

        assertThat(wmQuery.get()).isEqualTo("source=dylext-b");
        assertThat(sources).containsExactly("dylext-b", "dylext-b", "dylext-b");
    }

    @Test
    void anUnreachableUpstreamForwardsNothingAndDoesNotThrow() {
        assertThat(new IndexEventRelay(new RouteRegistry("http://127.0.0.1:9", "http://127.0.0.1:9"), "indexer",
                "dylext").relayOnce()).isZero();
    }
}
