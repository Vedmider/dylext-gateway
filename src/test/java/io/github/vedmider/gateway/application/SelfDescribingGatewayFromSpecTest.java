package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** dylext S5.38: an MCP client of the gateway learns purpose, routing and every argument from the protocol alone. */
class SelfDescribingGatewayFromSpecTest {

    private final ObjectMapper json = new ObjectMapper();
    private final McpAggregator gateway = new McpAggregator(new RouteRegistry("http://127.0.0.1:9", "http://127.0.0.1:9"),
            new CircuitBreakerRegistry(5, 10_000), new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 1);

    @Test
    void initializeExplainsWhatTheGatewayIsAndHowToRouteQuestions() throws Exception {
        String text = json.readTree(gateway.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"))
                .path("result").path("instructions").asText();
        assertThat(text).contains("Dylext", "Sestacon", "prepare_implementation_context", "analyze_impact",
                "search_knowledge", "resolve_context", "review_change", "find_files");
        assertThat(text.length()).isLessThan(2400);
    }

    @Test
    void everyArgumentOfTheGatewaysOwnToolsHasADescription() throws Exception {
        JsonNode tools = json.readTree(gateway.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .path("result").path("tools");
        assertThat(tools.size()).as("knowledge + sestacon tools while Dylext is down").isGreaterThan(5);
        List<String> missing = new ArrayList<>();
        for (JsonNode t : tools) {
            t.path("inputSchema").path("properties").fields().forEachRemaining(p -> {
                if (p.getValue().path("description").asText("").length() < 10) {
                    missing.add(t.path("name").asText() + "." + p.getKey());
                }
            });
        }
        assertThat(missing).isEmpty();
    }
}
