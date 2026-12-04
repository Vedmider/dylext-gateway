package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** dylext S5.32 UC-G32.3: key expiry, revocation without restart (reloadable file), per-key rate limit. */
class ApiKeyLifecycleFromSpecTest {

    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);

    private static String sha(String key) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
    }

    private static AuthProperties.ApiKey key(String id, String secret, String expiresAt, int rate) throws Exception {
        AuthProperties.ApiKey k = new AuthProperties.ApiKey();
        k.setId(id);
        k.setSha256(sha(secret));
        k.setRoles(List.of("eng"));
        k.setExpiresAt(expiresAt);
        k.setRatePerMinute(rate);
        return k;
    }

    private static AuthProperties props(List<AuthProperties.ApiKey> keys, Path file) {
        AuthProperties p = new AuthProperties();
        p.setMode(AuthProperties.API_KEY);
        p.setApiKeys(keys);
        p.setApiKeysFile(file == null ? "" : file.toString());
        return p;
    }

    private static void writeKeys(Path file, String json, long mtime) throws Exception {
        Files.writeString(file, json);
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
    }

    @Test
    void anExpiredKeyIsRejectedAndAnUnexpiredOneAccepted() throws Exception {
        ApiKeyAuthenticator a = new ApiKeyAuthenticator(props(List.of(
                key("old", "k-old", "2020-01-01T00:00:00Z", 0), key("new", "k-new", "2099-01-01T00:00:00Z", 0)), null),
                now::get);
        assertThat(a.authenticate("k-old")).isEmpty();
        assertThat(a.authenticate("k-new")).map(Authenticator.Principal::id).contains("new");
    }

    @Test
    void anUnparsableExpiryRefusesToStart() {
        assertThatThrownBy(() -> new ApiKeyAuthenticator(props(List.of(key("x", "k", "tomorrow", 0)), null), now::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("expiresAt");
    }

    @Test
    void aKeyRemovedFromTheKeysFileIsRevokedWithoutARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keys.json");
        writeKeys(file, "[{\"id\":\"ci\",\"sha256\":\"" + sha("k-ci") + "\",\"roles\":[\"eng\"]},"
                + "{\"id\":\"bot\",\"sha256\":\"" + sha("k-bot") + "\",\"roles\":[\"indexer\"]}]", 1000);
        ApiKeyAuthenticator a = new ApiKeyAuthenticator(props(List.of(), file), now::get);
        assertThat(a.authenticate("k-bot")).map(Authenticator.Principal::roles).contains(List.of("indexer"));

        writeKeys(file, "[{\"id\":\"ci\",\"sha256\":\"" + sha("k-ci") + "\",\"roles\":[\"eng\"]}]", 2000);
        now.addAndGet(ApiKeyAuthenticator.RELOAD_CHECK_MS + 1);
        assertThat(a.authenticate("k-bot")).as("revoked").isEmpty();
        assertThat(a.authenticate("k-ci")).isPresent();
    }

    @Test
    void aBrokenKeysFileKeepsTheLastGoodKeys(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keys.json");
        writeKeys(file, "[{\"id\":\"ci\",\"sha256\":\"" + sha("k-ci") + "\",\"roles\":[\"eng\"]}]", 1000);
        ApiKeyAuthenticator a = new ApiKeyAuthenticator(props(List.of(), file), now::get);
        writeKeys(file, "[{\"id\":", 2000);
        now.addAndGet(ApiKeyAuthenticator.RELOAD_CHECK_MS + 1);
        assertThat(a.authenticate("k-ci")).isPresent();
    }

    @Test
    void theKeysRateLimitIsCarriedOnThePrincipal() throws Exception {
        ApiKeyAuthenticator a = new ApiKeyAuthenticator(props(List.of(key("ci", "k", null, 30)), null), now::get);
        assertThat(a.authenticate("k")).map(Authenticator.Principal::ratePerMinute).contains(30);
    }
}
