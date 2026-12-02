package io.github.vedmider.gateway.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Static API keys mapped to roles; only SHA-256 hashes are configured, compared in constant time (S4.9). */
@Component
public class ApiKeyAuthenticator implements Authenticator {

    private record Entry(String id, byte[] hash, List<String> roles) {
    }

    private final List<Entry> keys;

    public ApiKeyAuthenticator(AuthProperties props) {
        this.keys = props.getApiKeys().stream().map(k -> {
            if (k.getSha256() == null || !k.getSha256().matches("(?i)[0-9a-f]{64}")) {
                throw new IllegalStateException("gateway.auth.api-keys entry '" + k.getId()
                        + "' needs a 64-hex sha256 of the key");
            }
            return new Entry(k.getId(), HexFormat.of().parseHex(k.getSha256().toLowerCase(Locale.ROOT)),
                    List.copyOf(k.getRoles()));
        }).toList();
        if (props.apiKeyMode() && keys.isEmpty()) {
            throw new IllegalStateException("gateway.auth.mode=api-key requires at least one gateway.auth.api-keys entry");
        }
    }

    @Override
    public Optional<Principal> authenticate(String credential) {
        if (credential == null || credential.isBlank()) {
            return Optional.empty();
        }
        byte[] presented = sha256(credential.strip());
        Principal match = null;
        for (Entry e : keys) {
            if (MessageDigest.isEqual(e.hash(), presented) && match == null) {   // no early exit: constant work
                match = new Principal(e.id(), e.roles());
            }
        }
        return Optional.ofNullable(match);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
