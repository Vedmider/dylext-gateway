package io.github.vedmider.gateway.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.vedmider.gateway.application.McpAggregator;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class McpAggregatorControllerTraceTest {

    private final McpAggregator aggregator = mock(McpAggregator.class);
    private final McpAggregatorController controller = new McpAggregatorController(aggregator);
    private final AtomicReference<String> seen = new AtomicReference<>();

    private ResponseEntity<String> post(MockHttpServletRequest req, MockHttpServletResponse resp) {
        when(aggregator.handle(anyString())).thenAnswer(i -> {
            seen.set(MDC.get("traceId"));
            return "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}";
        });
        return controller.mcp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"x\"}}",
                req, resp);
    }

    @Test
    void anInboundTraceIdIsUsedDuringTheCallEchoedAndClearedAfterwards() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
        req.addHeader("X-Trace-Id", "abc123abc123abc123abc123abc123ab");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        post(req, resp);

        assertThat(seen.get()).isEqualTo("abc123abc123abc123abc123abc123ab");
        assertThat(resp.getHeader("X-Trace-Id")).isEqualTo("abc123abc123abc123abc123abc123ab");
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void aW3cTraceparentWinsAndAMissingTraceIsGenerated() {
        MockHttpServletRequest w3c = new MockHttpServletRequest("POST", "/mcp");
        w3c.addHeader("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
        post(w3c, new MockHttpServletResponse());
        assertThat(seen.get()).isEqualTo("0af7651916cd43dd8448eb211c80319c");

        MockHttpServletResponse resp = new MockHttpServletResponse();
        post(new MockHttpServletRequest("POST", "/mcp"), resp);
        assertThat(seen.get()).matches("[0-9a-f]{32}");
        assertThat(resp.getHeader("X-Trace-Id")).isEqualTo(seen.get());
    }
}
