package io.github.vedmider.gateway.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.vedmider.gateway.domain.model.ProviderModule;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Stateless outbox relay (S4.8): Dylext index_events after Sestacon's cursor -> Sestacon /api/events, in order,
 * stopping at the first failure. Dylext never calls Sestacon; the gateway composes.
 */
@Component
public class IndexEventRelay {

    private static final Logger log = LoggerFactory.getLogger(IndexEventRelay.class);
    private static final int PAGE = 100;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String dylextMcpUrl;
    private final String sestaconBaseUrl;
    private final String role;
    private final String source;
    private final Map<String, String> dylextAuth;
    private final Map<String, String> sestaconAuth;
    private ScheduledExecutorService timer;
    private boolean failing;

    public IndexEventRelay(RouteRegistry routes, @Value("${gateway.relay.role:indexer}") String role,
                           @Value("${gateway.relay.source:dylext}") String source) {
        this.dylextMcpUrl = upstream(routes, "dylext") + "/mcp";
        this.sestaconBaseUrl = upstream(routes, "sestacon");
        this.role = role;
        this.source = source;
        this.dylextAuth = auth(routes, "dylext");
        this.sestaconAuth = auth(routes, "sestacon");
    }

    // the relay's credential is the providers' internal token (dylext S5.32 UC-G32.5), not just X-Roles
    private static Map<String, String> auth(RouteRegistry routes, String name) {
        return routes.modules().stream().filter(m -> m.name().equals(name)).map(ProviderModule::upstreamHeaders)
                .findFirst().orElse(Map.of());
    }

    private HttpRequest.Builder toSestacon(URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri);
        sestaconAuth.forEach(b::header);
        return b;
    }

    private HttpRequest.Builder toDylext(URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri);
        dylextAuth.forEach(b::header);
        return b;
    }

    private static String upstream(RouteRegistry routes, String name) {
        return routes.modules().stream().filter(m -> m.name().equals(name)).map(ProviderModule::upstreamBaseUrl)
                .findFirst().orElseThrow(() -> new IllegalStateException("no upstream configured: " + name));
    }

    @jakarta.annotation.PostConstruct
    void start() {
        if (!enabled) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "gateway-event-relay");
            t.setDaemon(true);
            return t;
        });
        long ms = Math.max(200, interval.toMillis());
        timer.scheduleWithFixedDelay(this::relayOnce, ms, ms, TimeUnit.MILLISECONDS);
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Value("${gateway.relay.enabled:true}")
    private boolean enabled = false;

    @Value("${gateway.relay.interval:PT5S}")
    private Duration interval = Duration.ofSeconds(5);

    /** One relay pass; returns the number of events Sestacon accepted. Never throws. */
    public int relayOnce() {
        int forwarded = 0;
        try {
            HttpResponse<String> wm = http.send(toSestacon(URI.create(sestaconBaseUrl
                    + "/api/events/watermark?source=" + java.net.URLEncoder.encode(source,
                    java.nio.charset.StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (wm.statusCode() != 200) {
                return note(0, "sestacon watermark HTTP " + wm.statusCode());
            }
            JsonNode watermark = json.readTree(wm.body());
            long after = watermark.path("lastSeq").asLong(0);
            ObjectNode call = json.createObjectNode();
            call.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
            ObjectNode params = call.putObject("params");
            params.put("name", "index_events");
            params.putObject("arguments").put("after", after).put("limit", PAGE);
            HttpResponse<String> page = http.send(toDylext(URI.create(dylextMcpUrl))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(call.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode events = json.readTree(page.body()).path("result").path("content").path(0).path("json")
                    .path("events");
            for (JsonNode e : events) {
                if (e instanceof ObjectNode o) {
                    o.put("source", source);
                }
                HttpResponse<String> r = http.send(toSestacon(URI.create(sestaconBaseUrl + "/api/events"))
                        .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                        .header("X-Roles", role).POST(HttpRequest.BodyPublishers.ofString(e.toString())).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() / 100 != 2) {
                    return note(forwarded, "event seq " + e.path("seq").asLong() + " -> HTTP " + r.statusCode());
                }
                forwarded++;
            }
            watermark.path("repos").fields().forEachRemaining(r -> {
                if (r.getValue().path("gap").asBoolean(false)) {
                    reconcile(r.getKey());
                }
            });
            return note(forwarded, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return forwarded;
        } catch (Exception e) {
            return note(forwarded, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * S5.25: after a snapshot gap Sestacon cannot see the renames it missed; check every linked symbol of the repo
     * against the live index and report the missing ones. A failure leaves the gap for the next tick.
     */
    void reconcile(String repo) {
        try {
            HttpResponse<String> links = http.send(toSestacon(URI.create(sestaconBaseUrl
                    + "/api/events/links?repoId=" + java.net.URLEncoder.encode(repo, java.nio.charset.StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(30)).header("X-Roles", role).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (links.statusCode() != 200) {
                return;
            }
            java.util.List<String> ids = new java.util.ArrayList<>();
            json.readTree(links.body()).path("symbols").forEach(n -> {
                if (n.asText().startsWith(repo + ":")) {
                    ids.add(n.asText());   // repo:// links and bare names cannot be verified by id
                }
            });
            ArrayNode missing = json.createArrayNode();
            String revision = null;
            for (int i = 0; i < ids.size(); i += 100) {
                ObjectNode call = json.createObjectNode();
                call.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
                ObjectNode params = call.putObject("params");
                params.put("name", "verify_symbols");
                ArrayNode batch = params.putObject("arguments").putArray("ids");
                ids.subList(i, Math.min(ids.size(), i + 100)).forEach(batch::add);
                HttpResponse<String> r = http.send(toDylext(URI.create(dylextMcpUrl))
                        .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(call.toString())).build(),
                        HttpResponse.BodyHandlers.ofString());
                JsonNode result = json.readTree(r.body()).path("result").path("content").path(0).path("json");
                if (result.isMissingNode()) {
                    return;
                }
                revision = result.path("revision").asText(revision);
                result.path("symbols").forEach(v -> {
                    if (!v.path("exists").asBoolean(true)) {
                        missing.add(v.path("symbolId").asText());
                    }
                });
            }
            ObjectNode body = json.createObjectNode().put("repoId", repo).put("revision", revision);
            body.set("missing", missing);
            HttpResponse<String> done = http.send(toSestacon(URI.create(sestaconBaseUrl
                    + "/api/events/reconcile")).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                    .header("X-Roles", role).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (done.statusCode() / 100 == 2) {
                log.info("reconciled snapshot gap of repo {}: {} of {} linked symbol(s) missing", repo, missing.size(),
                        ids.size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("gap reconciliation of repo {} failed (retrying next tick): {}", repo, e.toString());
        }
    }

    /** Logs once when failures start and once on recovery (no log flood during an outage). */
    private synchronized int note(int forwarded, String failure) {
        if (failure != null && !failing) {
            log.warn("event relay stopped: {} (forwarded {} this pass; retrying every tick)", failure, forwarded);
        } else if (failure == null && failing) {
            log.info("event relay recovered");
        }
        failing = failure != null;
        if (forwarded > 0) {
            log.debug("event relay forwarded {} event(s)", forwarded);
        }
        return forwarded;
    }
}
