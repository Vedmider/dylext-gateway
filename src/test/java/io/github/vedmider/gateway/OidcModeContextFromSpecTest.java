package io.github.vedmider.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.vedmider.gateway.application.Authenticator;
import io.github.vedmider.gateway.application.OidcAuthenticator;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** dylext S5.32 UC-G32.4: oidc mode wires the JWT authenticator and guards /mcp and /api. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.auth.mode=oidc",
        "gateway.auth.oidc.issuer=https://idp.example",
        "gateway.auth.oidc.audience=dylext-gateway",
        "gateway.auth.oidc.jwks-uri=http://127.0.0.1:1/jwks"})
class OidcModeContextFromSpecTest {

    @Autowired
    private Authenticator authenticator;
    @LocalServerPort
    private int port;

    @Test
    void oidcModeUsesTheJwtAuthenticatorAndRejectsAnUnsignedCaller() throws Exception {
        assertThat(authenticator).isInstanceOf(OidcAuthenticator.class);
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/mcp")).header("Authorization", "Bearer not-a-jwt")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(401);
    }
}
