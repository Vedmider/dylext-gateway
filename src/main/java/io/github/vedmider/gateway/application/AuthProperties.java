package io.github.vedmider.gateway.application;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** {@code gateway.auth.*}: mode loopback (default) | api-key; keys store only the SHA-256 hex of the key (S4.9). */
@Component
@ConfigurationProperties(prefix = "gateway.auth")
public class AuthProperties {

    public static final String API_KEY = "api-key";
    public static final String OIDC = "oidc";

    private String mode = "loopback";
    private boolean loopbackBypass;
    private List<ApiKey> apiKeys = new ArrayList<>();
    private String apiKeysFile = "";
    private Oidc oidc = new Oidc();

    public String getApiKeysFile() {
        return apiKeysFile;
    }

    public void setApiKeysFile(String apiKeysFile) {
        this.apiKeysFile = apiKeysFile == null ? "" : apiKeysFile;
    }

    public static class ApiKey {
        private String id;
        private String sha256;
        private List<String> roles = new ArrayList<>();
        private String expiresAt;
        private int ratePerMinute;

        public String getExpiresAt() {
            return expiresAt;
        }

        public void setExpiresAt(String expiresAt) {
            this.expiresAt = expiresAt;
        }

        public int getRatePerMinute() {
            return ratePerMinute;
        }

        public void setRatePerMinute(int ratePerMinute) {
            this.ratePerMinute = ratePerMinute;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getSha256() {
            return sha256;
        }

        public void setSha256(String sha256) {
            this.sha256 = sha256;
        }

        public List<String> getRoles() {
            return roles;
        }

        public void setRoles(List<String> roles) {
            this.roles = roles;
        }
    }

    public boolean apiKeyMode() {
        return API_KEY.equals(mode);
    }

    /** api-key or oidc: guarded paths need a credential. */
    public boolean authenticates() {
        return apiKeyMode() || OIDC.equals(mode);
    }

    public Oidc getOidc() {
        return oidc;
    }

    public void setOidc(Oidc oidc) {
        this.oidc = oidc;
    }

    /** {@code gateway.auth.oidc.*} (dylext S5.32 UC-G32.4). */
    public static class Oidc {
        private String issuer = "";
        private String audience = "";
        private String jwksUri = "";
        private String rolesClaim = "roles";
        private String principalClaim = "sub";
        private long clockSkewSeconds = 60;

        public String getIssuer() {
            return issuer;
        }

        public void setIssuer(String issuer) {
            this.issuer = issuer;
        }

        public String getAudience() {
            return audience;
        }

        public void setAudience(String audience) {
            this.audience = audience;
        }

        public String getJwksUri() {
            return jwksUri;
        }

        public void setJwksUri(String jwksUri) {
            this.jwksUri = jwksUri;
        }

        public String getRolesClaim() {
            return rolesClaim;
        }

        public void setRolesClaim(String rolesClaim) {
            this.rolesClaim = rolesClaim;
        }

        public String getPrincipalClaim() {
            return principalClaim;
        }

        public void setPrincipalClaim(String principalClaim) {
            this.principalClaim = principalClaim;
        }

        public long getClockSkewSeconds() {
            return clockSkewSeconds;
        }

        public void setClockSkewSeconds(long clockSkewSeconds) {
            this.clockSkewSeconds = clockSkewSeconds;
        }
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public boolean isLoopbackBypass() {
        return loopbackBypass;
    }

    public void setLoopbackBypass(boolean loopbackBypass) {
        this.loopbackBypass = loopbackBypass;
    }

    public List<ApiKey> getApiKeys() {
        return apiKeys;
    }

    public void setApiKeys(List<ApiKey> apiKeys) {
        this.apiKeys = apiKeys;
    }
}
