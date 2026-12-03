package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Authored from specs/S5.11f-retire-code-recall.md (dylext repo): S4.11 recall is replaced by search_symbols mode. */
class RecallToolsRetiredFromSpecTest {

    private final ObjectMapper json = new ObjectMapper();

    private McpAggregator aggregator() {
        String dead = "http://127.0.0.1:9";
        return new McpAggregator(new RouteRegistry(dead, dead), new CircuitBreakerRegistry(5, 10_000),
                new RateLimiterRegistry(0, 0), new BulkheadRegistry(0, 0), 5);
    }

    @Test
    void recallToolsAreGone() throws Exception {
        String list = aggregator().handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        assertThat(list).doesNotContain("\"index_code_recall\"").doesNotContain("\"recall_code\"");
    }

    @Test
    void callingARetiredToolPointsToSemanticSearch() throws Exception {
        for (String tool : new String[]{"index_code_recall", "recall_code"}) {
            JsonNode r = json.readTree(aggregator().handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{\"repo\":\"r\",\"query\":\"q\"}}}"));

            assertThat(r.path("error").path("code").asInt()).as(tool).isEqualTo(-32602);
            assertThat(r.path("error").path("message").asText()).contains("search_symbols").contains("semantic");
        }
    }
}
