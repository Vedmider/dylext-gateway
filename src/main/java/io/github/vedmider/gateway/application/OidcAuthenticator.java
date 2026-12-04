package io.github.vedmider.gateway.application;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Bearer JWTs from an OIDC provider (dylext S5.32 UC-G32.4): RS256/ES256 signature against the JWKS (cached and
 * rotated by nimbus), exact issuer, audience, expiry with skew; principal and roles come from configured claims.
 */
@Component
@ConditionalOnProperty(name = "gateway.auth.mode", havingValue = AuthProperties.OIDC)
public class OidcAuthenticator implements Authenticator {

    private static final Logger log = LoggerFactory.getLogger(OidcAuthenticator.class);

    private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
    private final String rolesClaim;
    private final String principalClaim;

    @Autowired
    public OidcAuthenticator(AuthProperties props) {
        this(props.getOidc());
    }

    public OidcAuthenticator(AuthProperties.Oidc cfg) {
        if (cfg.getIssuer().isBlank() || cfg.getAudience().isBlank() || cfg.getJwksUri().isBlank()) {
            throw new IllegalStateException("gateway.auth.mode=oidc requires gateway.auth.oidc.issuer, audience and "
                    + "jwks-uri");
        }
        try {
            JWKSource<SecurityContext> keys = JWKSourceBuilder.create(URI.create(cfg.getJwksUri()).toURL()).build();
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(Set.of(JWSAlgorithm.RS256, JWSAlgorithm.ES256),
                    keys));
        } catch (Exception e) {
            throw new IllegalStateException("gateway.auth.oidc.jwks-uri is not a URL: " + cfg.getJwksUri());
        }
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(JOSEObjectType.JWT,
                new JOSEObjectType("at+jwt"), null));
        DefaultJWTClaimsVerifier<SecurityContext> claims = new DefaultJWTClaimsVerifier<>(cfg.getAudience(),
                new JWTClaimsSet.Builder().issuer(cfg.getIssuer()).build(), Set.of("exp", cfg.getPrincipalClaim()));
        claims.setMaxClockSkew((int) Math.max(0, cfg.getClockSkewSeconds()));
        processor.setJWTClaimsSetVerifier(claims);
        this.rolesClaim = cfg.getRolesClaim();
        this.principalClaim = cfg.getPrincipalClaim();
    }

    @Override
    public Optional<Principal> authenticate(String credential) {
        if (credential == null || credential.isBlank()) {
            return Optional.empty();
        }
        try {
            JWTClaimsSet c = processor.process(credential.strip(), null);
            Object id = c.getClaim(principalClaim);
            return Optional.of(new Principal(String.valueOf(id), roles(c.getClaim(rolesClaim))));
        } catch (Exception e) {
            log.debug("event=jwt_rejected reason={}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static List<String> roles(Object claim) {
        if (claim instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        if (claim instanceof String s && !s.isBlank()) {
            return List.of(s.split("[ ,]+"));
        }
        return List.of();
    }
}
