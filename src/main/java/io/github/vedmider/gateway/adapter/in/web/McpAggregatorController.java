package io.github.vedmider.gateway.adapter.in.web;

import io.github.vedmider.gateway.application.GatewayProxy;
import io.github.vedmider.gateway.application.McpAggregator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The gateway's unified MCP endpoint. Terminates MCP (JSON-RPC) and presents Dylext + Sestacon as a
 * single toolset via {@link McpAggregator}. A {@code POST /mcp} is handled here; everything else
 * ({@code /api/**}) is still forwarded raw by {@link ProxyController}.
 */
@RestController
public class McpAggregatorController {

    private static final Logger ACCESS = LoggerFactory.getLogger("gateway.access");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final McpAggregator aggregator;

    public McpAggregatorController(McpAggregator aggregator) {
        this.aggregator = aggregator;
    }

    @PostMapping(value = "/mcp", produces = "application/json")
    public ResponseEntity<String> mcp(@RequestBody(required = false) String body, HttpServletRequest request,
                                      HttpServletResponse servletResponse) {
        String traceId = GatewayProxy.traceId(request);
        String inboundRequestId = request.getHeader("X-Request-Id");
        String requestId = inboundRequestId == null || inboundRequestId.isBlank()
                ? UUID.randomUUID().toString() : inboundRequestId;
        MDC.put("traceId", traceId);
        MDC.put("requestId", requestId);
        servletResponse.setHeader("X-Trace-Id", traceId);
        servletResponse.setHeader("X-Request-Id", requestId);
        request.setAttribute(ApiKeyAuthFilter.TOOL, toolOf(body));
        long start = System.nanoTime();
        int status = 500;
        try {
            Object who = request.getAttribute(ApiKeyAuthFilter.PRINCIPAL);
            String response = who instanceof io.github.vedmider.gateway.application.Authenticator.Principal p
                    ? aggregator.handle(body, String.join(",", p.roles())) : aggregator.handle(body);
            status = response == null ? 204 : 200;
            return response == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(response);
        } finally {
            ACCESS.info("method=POST path=/mcp provider=aggregator status={} durationMs={} requestId={} traceId={} "
                    + "client={} principal={}", status, (System.nanoTime() - start) / 1_000_000, requestId, traceId,
                    request.getRemoteAddr(), MDC.get("principal") == null ? "-" : MDC.get("principal"));
            MDC.remove("traceId");
            MDC.remove("requestId");
        }
    }

    /** {@code tools/call} -> the tool name, any other request -> its JSON-RPC method, a batch -> "batch". */
    static String toolOf(String body) {
        if (body == null || body.isBlank()) {
            return "-";
        }
        try {
            JsonNode n = JSON.readTree(body);
            if (n.isArray()) {
                return "batch";
            }
            String method = n.path("method").asText("-");
            String tool = n.path("params").path("name").asText("");
            return "tools/call".equals(method) && !tool.isBlank() ? tool : method;
        } catch (Exception e) {
            return "unparsable";
        }
    }
}
