package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** dylext S5.32 UC-G32.10: no internal exception text, path, URL or stack reaches the client. */
class ToolFailureMappingFromSpecTest {

    private static final String LEAKY = "java.lang.IllegalStateException: boom at /srv/sestacon/data/x.db\n"
            + "\tat io.github.vedmider.sestacon.Foo.bar(Foo.java:42)\n see http://sestacon-internal:18080/api";

    private HttpServer stub;
    private String base;
    private int status;

    @BeforeEach
    void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api", ex -> respond(ex, status, LEAKY));
        stub.start();
        base = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        stub.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "text/plain");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private String call(McpAggregator a, String tool, String args) {
        return a.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + args + "}}");
    }

    private static void assertNoInternals(String response) {
        assertThat(response).doesNotContain("/srv/", "Foo.java", "\tat ", "sestacon-internal", "IllegalStateException",
                "127.0.0.1", "io.github.vedmider");
    }

    private McpAggregator aggregator(String dylext, String sestacon) {
        return new McpAggregator(new RouteRegistry(dylext, sestacon), new CircuitBreakerRegistry(50, 10_000),
                new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 5);
    }

    @Test
    void aNonJsonUpstreamErrorBodyIsNotEchoed() {
        status = 400;
        String r = call(aggregator(base, base), "save_working_document",
                "{\"documentId\":\"d1\",\"content\":\"x\",\"title\":\"t\"}");
        assertThat(r).contains("\"error\"");
        assertNoInternals(r);
    }

    @Test
    void anUnreachableUpstreamDoesNotRevealItsAddress() {
        String r = call(aggregator("http://127.0.0.1:9", "http://127.0.0.1:9"), "search_symbols",
                "{\"repo\":\"r\",\"query\":\"q\"}");
        assertThat(r).contains("\"error\"");
        assertNoInternals(r);
    }

    @Test
    void aSlowUpstreamIsReportedAsATimeoutNotAnInternalError() throws Exception {
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/mcp", ex -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "{}");
        });
        slow.start();
        try {
            String url = "http://127.0.0.1:" + slow.getAddress().getPort();
            McpAggregator oneSecond = new McpAggregator(new RouteRegistry(url, base), new CircuitBreakerRegistry(50, 10_000),
                    new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 1);
            String r = call(oneSecond, "index", "{\"repo\":\"r\",\"root\":\"/x\"}");
            assertThat(r).contains("did not answer within 1 s").contains("gateway.upstream-timeout-seconds")
                    .doesNotContain("internal gateway error");
            assertNoInternals(r);
        } finally {
            slow.stop(0);
        }
    }

    @Test
    void anUnexpectedExceptionIsReportedWithoutItsMessage() {
        String r = McpAggregator.clientSafe("NullPointerException: Cannot invoke \"String.length()\" because "
                + "\"io.github.vedmider.gateway.X.y\" is null at /home/u/app.jar");
        assertNoInternals(r);
    }
}
