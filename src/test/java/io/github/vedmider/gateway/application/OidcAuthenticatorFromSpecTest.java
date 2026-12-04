package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** dylext S5.32 UC-G32.4: JWTs are validated (signature via JWKS, issuer, audience, expiry) and claims map to roles. */
class OidcAuthenticatorFromSpecTest {

    private static final String ISSUER = "https://idp.example";
    private static final String AUDIENCE = "dylext-gateway";

    private HttpServer jwks;
    private RSAKey key;
    private RSAKey otherKey;
    private OidcAuthenticator oidc;

    @BeforeEach
    void start() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        otherKey = new RSAKeyGenerator(2048).keyID("k1").generate();
        byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/jwks", ex -> {
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        jwks.start();
        AuthProperties.Oidc cfg = new AuthProperties.Oidc();
        cfg.setIssuer(ISSUER);
        cfg.setAudience(AUDIENCE);
        cfg.setJwksUri("http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks");
        cfg.setRolesClaim("groups");
        oidc = new OidcAuthenticator(cfg);
    }

    @AfterEach
    void stop() {
        jwks.stop(0);
    }

    private String token(RSAKey signer, String iss, String aud, long expInSeconds) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(iss).audience(aud).subject("alice")
                .claim("groups", List.of("eng", "finance"))
                .expirationTime(new Date(System.currentTimeMillis() + expInSeconds * 1000)).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT)
                .build(), claims);
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }

    @Test
    void aValidTokenMapsSubjectAndRolesClaim() throws Exception {
        assertThat(oidc.authenticate(token(key, ISSUER, AUDIENCE, 300)))
                .hasValueSatisfying(p -> {
                    assertThat(p.id()).isEqualTo("alice");
                    assertThat(p.roles()).containsExactly("eng", "finance");
                });
    }

    @Test
    void aWrongIssuerIsRejected() throws Exception {
        assertThat(oidc.authenticate(token(key, "https://evil.example", AUDIENCE, 300))).isEmpty();
    }

    @Test
    void aWrongAudienceIsRejected() throws Exception {
        assertThat(oidc.authenticate(token(key, ISSUER, "someone-else", 300))).isEmpty();
    }

    @Test
    void anExpiredTokenIsRejected() throws Exception {
        assertThat(oidc.authenticate(token(key, ISSUER, AUDIENCE, -600))).isEmpty();
    }

    @Test
    void aTokenSignedByAnotherKeyIsRejected() throws Exception {
        assertThat(oidc.authenticate(token(otherKey, ISSUER, AUDIENCE, 300))).isEmpty();
    }

    @Test
    void anUnsignedTokenIsRejected() {
        String none = new PlainJWT(new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject("alice")
                .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build()).serialize();
        assertThat(oidc.authenticate(none)).isEmpty();
    }

    @Test
    void garbageIsRejected() {
        assertThat(oidc.authenticate("not-a-jwt")).isEmpty();
        assertThat(oidc.authenticate("")).isEmpty();
        assertThat(oidc.authenticate(null)).isEmpty();
    }
}
