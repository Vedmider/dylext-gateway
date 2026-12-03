package io.github.vedmider.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.vedmider.gateway.application.ApiKeyAuthenticator;
import io.github.vedmider.gateway.application.AuthProperties;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Authored from specs/S4.9-remote-gateway-auth.md (dylext repo). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.relay.enabled=false",
        "gateway.auth.mode=api-key",
        "gateway.auth.api-keys[0].id=ci",
        "gateway.auth.api-keys[0].sha256=a6c1eaef9d5f23f4e13d9b574cbbe07ae877227d92be87d077005dc6776bcdcc",
        "gateway.auth.api-keys[0].roles=eng,indexer"
})
class ApiKeyAuthFromSpecTest {

    private static final String KEY = "secret-key-1";
    private static HttpServer upstream;
    private static final Map<String, String> seen = new ConcurrentHashMap<>();

    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate rest;

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        registry.add("gateway.providers.sestacon-url", () -> url);
        registry.add("gateway.providers.dylext-url", () -> url);
    }

    @BeforeAll
    static void startUpstream() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            seen.put(path + ":roles", String.valueOf(ex.getRequestHeaders().getFirst("X-Roles")));
            seen.put(path + ":auth", String.valueOf(ex.getRequestHeaders().getFirst("Authorization"))
                    + "|" + ex.getRequestHeaders().getFirst("X-Api-Key"));
            byte[] body = (path.equals("/api/retrieve") ? "[]" : "{}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        upstream.start();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    private ResponseEntity<String> call(HttpMethod m, String path, String body, Map<String, String> headers) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        headers.forEach(h::add);
        return rest.exchange("http://127.0.0.1:" + port + path, m, new HttpEntity<>(body, h), String.class);
    }

    private int rawPost(String path, String body, String authorization) throws Exception {
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").header("Authorization", authorization)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
        return java.net.http.HttpClient.newHttpClient()
                .send(req, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void requestsWithoutAValidKeyAreUnauthorizedEvenFromLoopbackAndHealthStaysOpen() throws Exception {
        ResponseEntity<String> api = call(HttpMethod.GET, "/api/thing", null, Map.of());
        assertThat(api.getStatusCode().value()).isEqualTo(401);
        assertThat(api.getHeaders().getFirst("WWW-Authenticate")).startsWith("Bearer");
        assertThat(rawPost("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", "Bearer wrong"))
                .isEqualTo(401);
        assertThat(call(HttpMethod.GET, "/actuator/health", null, Map.of()).getStatusCode().value()).isNotEqualTo(401);
    }

    @Test
    void dylextKeyGetsIndexerRoleOnTheEmbedEndpoint() {
        assertThat(call(HttpMethod.POST, "/api/embed", "{\"texts\":[\"a\"]}", Map.of("X-Api-Key", KEY,
                "X-Roles", "anon")).getStatusCode().value()).isEqualTo(200);
        assertThat(seen.get("/api/embed:roles")).as("S5.11b: Dylext's key carries the indexer role").contains("indexer");
        assertThat(seen.get("/api/embed:auth")).isEqualTo("null|null");
    }

    @Test
    void aValidKeySetsTheRolesFromTheKeyAndNeverForwardsTheKey() {
        assertThat(call(HttpMethod.GET, "/api/thing", null, Map.of("Authorization", "Bearer " + KEY,
                "X-Roles", "admin")).getStatusCode().value()).isEqualTo(200);
        assertThat(seen.get("/api/thing:roles")).isEqualTo("eng,indexer");
        assertThat(seen.get("/api/thing:auth")).isEqualTo("null|null");

        assertThat(call(HttpMethod.GET, "/api/other", null, Map.of("X-Api-Key", KEY)).getStatusCode().value())
                .isEqualTo(200);
        assertThat(seen.get("/api/other:roles")).isEqualTo("eng,indexer");
        assertThat(seen.get("/api/other:auth")).isEqualTo("null|null");
    }

    @Test
    void aKnowledgeToolIgnoresTheRolesArgumentAndUsesTheKeysRoles() {
        ResponseEntity<String> r = call(HttpMethod.POST, "/mcp", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"search_knowledge\",\"arguments\":{\"query\":\"q\",\"roles\":[\"admin\"]}}}",
                Map.of("Authorization", "Bearer " + KEY));

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(seen.get("/api/retrieve:roles")).isEqualTo("eng,indexer");
    }

    @Test
    void apiKeyModeWithoutUsableKeysRefusesToStart() {
        AuthProperties none = new AuthProperties();
        none.setMode("api-key");
        assertThatThrownBy(() -> new ApiKeyAuthenticator(none)).isInstanceOf(IllegalStateException.class);

        AuthProperties noHash = new AuthProperties();
        noHash.setMode("api-key");
        AuthProperties.ApiKey k = new AuthProperties.ApiKey();
        k.setId("x");
        k.setRoles(List.of("eng"));
        noHash.setApiKeys(List.of(k));
        assertThatThrownBy(() -> new ApiKeyAuthenticator(noHash)).isInstanceOf(IllegalStateException.class);
    }
}
