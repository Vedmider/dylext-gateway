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

    private String mode = "loopback";
    private boolean loopbackBypass;
    private List<ApiKey> apiKeys = new ArrayList<>();

    public static class ApiKey {
        private String id;
        private String sha256;
        private List<String> roles = new ArrayList<>();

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
