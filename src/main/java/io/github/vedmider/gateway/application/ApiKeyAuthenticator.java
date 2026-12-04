package io.github.vedmider.gateway.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * API keys mapped to roles; only SHA-256 hashes are configured, compared in constant time (S4.9). Keys may expire and
 * may come from {@code gateway.auth.api-keys-file} (JSON array of the same entries), re-read when it changes, so a key
 * is revoked by removing it from the file (dylext S5.32 UC-G32.3).
 */
@Component
@ConditionalOnExpression("'${gateway.auth.mode:loopback}' != 'oidc'")
public class ApiKeyAuthenticator implements Authenticator {

    static final long RELOAD_CHECK_MS = 1000;
    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticator.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private record Entry(String id, byte[] hash, List<String> roles, long expiresAtMs, int ratePerMinute) {
    }

    private final List<Entry> configured;
    private final Path file;
    private final LongSupplier clock;
    private volatile List<Entry> fromFile = List.of();
    private volatile long fileMtime = Long.MIN_VALUE;
    private volatile long lastCheck = Long.MIN_VALUE;

    @Autowired
    public ApiKeyAuthenticator(AuthProperties props) {
        this(props, System::currentTimeMillis);
    }

    public ApiKeyAuthenticator(AuthProperties props, LongSupplier clock) {
        this.clock = clock;
        this.configured = entries(props.getApiKeys(), "gateway.auth.api-keys");
        this.file = props.getApiKeysFile().isBlank() ? null : Path.of(props.getApiKeysFile());
        if (file != null) {
            fromFile = readFile();
            lastCheck = clock.getAsLong();
        }
        if (props.apiKeyMode() && configured.isEmpty() && fromFile.isEmpty()) {
            throw new IllegalStateException("gateway.auth.mode=api-key requires at least one gateway.auth.api-keys "
                    + "entry or a non-empty gateway.auth.api-keys-file");
        }
    }

    @Override
    public Optional<Principal> authenticate(String credential) {
        if (credential == null || credential.isBlank()) {
            return Optional.empty();
        }
        reloadIfChanged();
        long now = clock.getAsLong();
        byte[] presented = sha256(credential.strip());
        Principal match = null;
        List<Entry> all = new ArrayList<>(configured);
        all.addAll(fromFile);
        for (Entry e : all) {
            if (MessageDigest.isEqual(e.hash(), presented) && match == null && now < e.expiresAtMs()) {   // constant work
                match = new Principal(e.id(), e.roles(), e.ratePerMinute());
            }
        }
        return Optional.ofNullable(match);
    }

    private void reloadIfChanged() {
        long now = clock.getAsLong();
        if (file == null || now - lastCheck < RELOAD_CHECK_MS) {
            return;
        }
        synchronized (this) {
            if (now - lastCheck < RELOAD_CHECK_MS) {
                return;
            }
            lastCheck = now;
            try {
                long mtime = Files.getLastModifiedTime(file).toMillis();
                if (mtime != fileMtime) {
                    fileMtime = mtime;   // a broken file is reported once, not on every check
                    fromFile = readFile();
                    log.info("event=api_keys_reloaded file={} keys={}", file, fromFile.size());
                }
            } catch (Exception e) {
                log.warn("event=api_keys_reload_failed file={} keeping {} keys: {}", file, fromFile.size(),
                        e.getClass().getSimpleName());
            }
        }
    }

    private List<Entry> readFile() {
        try {
            if (fileMtime == Long.MIN_VALUE) {
                fileMtime = Files.getLastModifiedTime(file).toMillis();
            }
            List<AuthProperties.ApiKey> keys = JSON.readValue(file.toFile(), new TypeReference<>() { });
            return entries(keys, file.toString());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("gateway.auth.api-keys-file unreadable: " + file + " ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    private static List<Entry> entries(List<AuthProperties.ApiKey> keys, String source) {
        return keys.stream().map(k -> {
            if (k.getSha256() == null || !k.getSha256().matches("(?i)[0-9a-f]{64}")) {
                throw new IllegalStateException(source + " entry '" + k.getId() + "' needs a 64-hex sha256 of the key");
            }
            return new Entry(k.getId(), HexFormat.of().parseHex(k.getSha256().toLowerCase(Locale.ROOT)),
                    List.copyOf(k.getRoles()), expiry(k, source), Math.max(0, k.getRatePerMinute()));
        }).toList();
    }

    private static long expiry(AuthProperties.ApiKey k, String source) {
        if (k.getExpiresAt() == null || k.getExpiresAt().isBlank()) {
            return Long.MAX_VALUE;
        }
        try {
            return Instant.parse(k.getExpiresAt().strip()).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new IllegalStateException(source + " entry '" + k.getId()
                    + "' has an expiresAt that is not an ISO-8601 instant (e.g. 2026-12-31T00:00:00Z)");
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
