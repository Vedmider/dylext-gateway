package io.github.vedmider.gateway.application;

import java.net.URLDecoder;
import java.util.regex.Pattern;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.vedmider.gateway.domain.model.ProviderModule;
import org.slf4j.Logger;
import org.slf4j.MDC;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MCP aggregator: terminates MCP (JSON-RPC 2.0) at the gateway's {@code /mcp} and presents the whole
 * ecosystem as one toolset. Dylext tool calls are forwarded verbatim to Dylext's own {@code /mcp}
 * (keeping its epoch/cache/ledger envelope); Sestacon's REST API is exposed as MCP tools (prefix
 * {@code sestacon_}) and each call is translated to the matching {@code /api} request. An MCP client
 * connects once and sees Dylext + Sestacon together; the LLM orchestrates both (plus verify_claims).
 */
@Service
public class McpAggregator {

    private static final Logger log = LoggerFactory.getLogger(McpAggregator.class);
    private static final String PROTOCOL_VERSION = "2024-11-05";
    static final String SESTACON_PREFIX = "sestacon_";
    static final List<String> WORKFLOW_TOOLS = List.of("prepare_implementation_context", "analyze_impact",
            "explain_symbol", "get_evidence", "analysis_metrics");
    static final List<String> KNOWLEDGE_TOOLS = List.of("search_knowledge", "get_project_context", "get_document",
            "resolve_context", "save_working_document", "update_working_document", "promote_document");
    private static final int PROJECT_CONTEXT_TOP_K = 5;
    private static final int DEFAULT_SNIPPET_CHARS = 240;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http;
    private final String dylextMcpUrl;
    private final String sestaconBaseUrl;
    private final List<ProviderModule> modules;
    private final Duration timeout;
    private final CircuitBreakerRegistry breakers;
    private final RateLimiterRegistry rateLimiters;
    private final BulkheadRegistry bulkheads;

    public McpAggregator(RouteRegistry routes, CircuitBreakerRegistry breakers,
                         RateLimiterRegistry rateLimiters, BulkheadRegistry bulkheads,
                         @Value("${gateway.upstream-timeout-seconds:60}") long timeoutSeconds) {
        this.dylextMcpUrl = upstream(routes, "dylext") + "/mcp";
        this.sestaconBaseUrl = upstream(routes, "sestacon");
        this.modules = routes.modules();
        this.breakers = breakers;
        this.rateLimiters = rateLimiters;
        this.bulkheads = bulkheads;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    private static String upstream(RouteRegistry routes, String name) {
        return routes.modules().stream().filter(m -> m.name().equals(name))
                .map(ProviderModule::upstreamBaseUrl).findFirst()
                .orElseThrow(() -> new IllegalStateException("no upstream configured: " + name));
    }

    private static final ThreadLocal<String> ENFORCED_ROLES = new ThreadLocal<>();

    /** As {@link #handle(String)} with the caller's authenticated roles overriding any {@code roles} argument (S4.9). */
    public String handle(String requestJson, String authenticatedRoles) {
        ENFORCED_ROLES.set(authenticatedRoles);
        try {
            return handle(requestJson);
        } finally {
            ENFORCED_ROLES.remove();
        }
    }

    /** Handle one JSON-RPC request; returns the JSON-RPC response text, or null for a notification. */
    public String handle(String requestJson) {
        JsonNode req;
        try {
            req = json.readTree(requestJson == null ? "" : requestJson);
        } catch (Exception parseError) {
            return error(null, -32700, "parse error");
        }
        JsonNode id = req.get("id");
        String method = req.path("method").asText("");
        try {
            return switch (method) {
                case "initialize" -> ok(id, initializeResult());
                case "tools/list" -> ok(id, toolsList());
                case "tools/call" -> callTool(id, req);
                case "" -> error(id, -32600, "invalid request: missing method");
                default -> {
                    if (method.startsWith("notifications/")) {
                        yield null;   // JSON-RPC notifications get no response
                    }
                    yield id == null ? null : error(id, -32601, "method not found: " + method);
                }
            };
        } catch (ToolFailure failure) {
            return toolError(id, failure);
        } catch (UpstreamUnavailable unavailable) {
            return error(id, -32603, unavailable.getMessage());
        } catch (java.net.http.HttpTimeoutException slow) {
            return error(id, -32603, "the provider did not answer within " + timeout.toSeconds() + " s; long calls "
                    + "(a first index) keep running there - retry later, or raise gateway.upstream-timeout-seconds");
        } catch (IllegalArgumentException bad) {
            return error(id, -32602, bad.getMessage());
        } catch (Exception e) {
            log.warn("event=tool_internal_error method={} error={}", method, e.toString());
            return error(id, -32603, "internal gateway error (requestId=" + MDC.get("requestId") + ")");
        }
    }

    private ObjectNode initializeResult() {
        ObjectNode r = json.createObjectNode();
        r.put("protocolVersion", PROTOCOL_VERSION);
        r.putObject("capabilities").putObject("tools");
        ObjectNode info = r.putObject("serverInfo");
        info.put("name", "dylext-gateway");
        info.put("version", "1.0.1");
        r.put("instructions", INSTRUCTIONS);
        return r;
    }

    private ObjectNode toolsList() {
        ObjectNode result = json.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        try {
            HttpResponse<String> r = send("POST", dylextMcpUrl,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", null, "dylext");
            JsonNode dylextTools = json.readTree(r.body()).path("result").path("tools");
            List<JsonNode> workflow = new ArrayList<>();
            List<JsonNode> engine = new ArrayList<>();
            if (dylextTools.isArray()) {
                dylextTools.forEach(t -> (WORKFLOW_TOOLS.contains(t.path("name").asText()) ? workflow : engine).add(t));
            }
            workflow.sort(java.util.Comparator.comparingInt(t -> WORKFLOW_TOOLS.indexOf(t.path("name").asText())));
            workflow.forEach(McpAggregator::declareKnowledgeArgs);
            workflow.forEach(tools::add);
            knowledgeTools().forEach(t -> tools.add(describe(t)));
            engine.forEach(tools::add);
            sestaconTools().forEach(t -> tools.add(describe(t)));
            return result;
        } catch (Exception e) {
            // Degrade gracefully: still advertise knowledge + Sestacon tools if Dylext is momentarily unreachable.
            log.warn("dylext tools/list unavailable, serving knowledge and sestacon tools only: {}", e.toString());
            tools.removeAll();
            knowledgeTools().forEach(t -> tools.add(describe(t)));
        }
        sestaconTools().forEach(t -> tools.add(describe(t)));
        return result;
    }

    private String callTool(JsonNode id, JsonNode req) throws Exception {
        JsonNode params = req.path("params");
        String name = params.path("name").asText("");
        if (name.equals("index_code_recall") || name.equals("recall_code")) {   // S5.11f: retired S4.11 tools
            throw new IllegalArgumentException(name + " was removed: use search_symbols {repo, query, mode: "
                    + "\"semantic\"} (or \"hybrid\"); Dylext embeds its own symbols in the background");
        }
        if (KNOWLEDGE_TOOLS.contains(name)) {
            return ok(id, knowledgeCall(name, params.path("arguments")));
        }
        if (name.startsWith(SESTACON_PREFIX)) {
            return ok(id, sestaconCall(name, params.path("arguments")));
        }
        // Dylext tool: forward the original JSON-RPC verbatim and return Dylext's response as-is
        // (its id/tokens/epoch/cached envelope is preserved).
        String body = send("POST", dylextMcpUrl, req.toString(), null, "dylext").body();
        if (KNOWLEDGE_WRAPPED.contains(name) && params.path("arguments").path("knowledge").asBoolean(true)) {
            return withLinkedKnowledge(name, params.path("arguments"), body);
        }
        return body;
    }

    // ---- S5.16: linked Sestacon knowledge attached to prepare / explain ----

    private static void declareKnowledgeArgs(JsonNode tool) {
        if (!KNOWLEDGE_WRAPPED.contains(tool.path("name").asText())
                || !(tool.path("inputSchema").path("properties") instanceof ObjectNode props)) {
            return;
        }
        props.putObject("knowledge").put("type", "boolean")
                .put("description", "attach linked Sestacon knowledge (default true)");
        props.putObject("knowledgeBudget").put("type", "integer")
                .put("description", "token budget of linkedKnowledge (default 400)");
        props.putObject("includeWorkingDrafts").put("type", "boolean");
        props.putObject("roles").put("type", "array").putObject("items").put("type", "string");
        describe(tool);
    }

    /** Argument descriptions for the gateway's own tools (dylext S5.38); Dylext describes its own. */
    private static final Map<String, String> ARG_DOCS = Map.ofEntries(
            Map.entry("query", "What to look for, in plain language."),
            Map.entry("question", "The question to answer from Sestacon's documents."),
            Map.entry("topK", "Maximum number of hits."),
            Map.entry("maxChars", "Characters of text per hit (default 400, 0 = whole hit)."),
            Map.entry("sourceSystem", "Only hits from this source system (as given at ingest)."),
            Map.entry("roles", "Reader roles for document ACLs; ignored behind api-key/oidc auth (the credential's roles apply)."),
            Map.entry("project", "Project or repo name whose architecture, conventions and decisions to load."),
            Map.entry("repoId", "Dylext repo name the target symbols/paths belong to (scopes symbol links to that repo)."),
            Map.entry("revision", "Commit the targets were read at (used for staleness of linked sections)."),
            Map.entry("targetSymbols", "Symbol ids (repo:// or legacy) or simple names you are about to touch."),
            Map.entry("targetPaths", "Repo-relative paths you are about to touch (path rules match by prefix)."),
            Map.entry("taskIntent", "The task in plain language; adds intent hits after the linked sections."),
            Map.entry("tokenBudget", "Token ceiling for returned sections; the rest is counted in omittedCount."),
            Map.entry("includeWorkingDrafts", "Also return working drafts (default false: approved documents only)."),
            Map.entry("documentId", "Knowledge document id (e.g. adr-012-retries.md)."),
            Map.entry("content", "Markdown content of the document."),
            Map.entry("docType", "Kind of document, e.g. adr, runbook, design-note, convention."),
            Map.entry("supersedes", "Id of the approved document this draft would replace once promoted."),
            Map.entry("symbols", "Symbol ids or names this document is about (links it to code)."),
            Map.entry("paths", "Repo paths this document is about (links it to code by prefix)."),
            Map.entry("aclTags", "Roles allowed to read the document (empty = everyone)."),
            Map.entry("to", "Target lifecycle state: approved (default) or historical."),
            Map.entry("chunks", "Pre-chunked documents in Sestacon's chunk contract: [{documentId, text, metadata}]."),
            Map.entry("knowledge", "Attach linked Sestacon knowledge (default true)."),
            Map.entry("knowledgeBudget", "Token budget of linkedKnowledge (default 400)."));

    private static <T extends JsonNode> T describe(T tool) {
        if (tool.path("inputSchema").path("properties") instanceof ObjectNode props) {
            props.fields().forEachRemaining(p -> {
                if (p.getValue() instanceof ObjectNode arg && !arg.hasNonNull("description")) {
                    arg.put("description", ARG_DOCS.getOrDefault(p.getKey(), p.getKey()));
                }
            });
        }
        return tool;
    }

    /** Sent on initialize so any MCP client knows what the gateway is and how to route (dylext S5.38). */
    static final String INSTRUCTIONS = """
            One endpoint for two context providers. Dylext: exact code structure, call graph, impact, review and live
            git state of indexed repos. Sestacon: project knowledge (ADRs, runbooks, conventions) linked to code.
            Start: list_repos; index {repo, root} once for a new repo. Project overview: get_project_context.
            Before an edit: prepare_implementation_context {repo, query} (includes linkedKnowledge and rules).
            What breaks: analyze_impact {repo, symbol}. What is X: explain_symbol. More rows: get_evidence.
            Find code: search_symbols (lexical|semantic|hybrid), outline, get_digest then expand.
            Any file: find_files, read_file, search_text. After editing: review_change {repo}; a PR:
            review_pull_request {repo, baseRef}. Why/conventions: search_knowledge {query}; docs for the code you
            touch: resolve_context {repoId, targetSymbols, targetPaths}; whole doc: get_document. Record decisions:
            save_working_document -> promote_document. Ground citations: verify_symbols, verify_claims.
            Act on status and limitations[]; ids are repo:// URIs, pass them back verbatim. Prefer these tools over
            grep and whole-file reads for anything about structure, callers, tests, history or docs.""";

    static final List<String> KNOWLEDGE_WRAPPED = List.of("prepare_implementation_context", "explain_symbol");
    private static final int DEFAULT_KNOWLEDGE_BUDGET = 400;
    private static final java.time.Duration KNOWLEDGE_TIMEOUT = java.time.Duration.ofMillis(1500);

    private String withLinkedKnowledge(String tool, JsonNode args, String dylextBody) {
        JsonNode resp;
        try {
            resp = json.readTree(dylextBody);
        } catch (Exception e) {
            return dylextBody;
        }
        JsonNode env = resp.path("result").path("content").path(0).path("json");
        if (!(env instanceof ObjectNode envelope) || resp.has("error")) {
            return dylextBody;
        }
        ObjectNode body = json.createObjectNode();
        String repo = envelope.path("repoId").asText(args.path("repo").asText(null));
        if (repo != null) {
            body.put("repoId", repo);
        }
        if (envelope.hasNonNull("repoRevision")) {
            body.put("revision", envelope.get("repoRevision").asText());
        }
        ArrayNode symbols = body.putArray("targetSymbols");
        ArrayNode paths = body.putArray("targetPaths");
        JsonNode payload = envelope.path("payload");
        if (tool.equals("prepare_implementation_context")) {
            payload.path("targets").forEach(t -> {
                String id = legacyId(t.path("id").asText(""));
                symbols.add(id);
                String[] parts = id.split(":", 3);
                if (parts.length == 3) {
                    paths.add(parts[1]);
                }
            });
        } else {
            String id = legacyId(args.path("symbolId").asText(args.path("symbol").asText("")));
            if (!id.isBlank()) {
                symbols.add(id);
            }
            String at = payload.path("symbol").path("at").asText("");
            if (!at.isBlank()) {
                paths.add(at.contains(":") ? at.substring(0, at.lastIndexOf(':')) : at);
            }
        }
        if (symbols.isEmpty() && paths.isEmpty()) {
            return dylextBody;
        }
        body.put("tokenBudget", args.path("knowledgeBudget").asInt(DEFAULT_KNOWLEDGE_BUDGET));
        if (args.path("includeWorkingDrafts").asBoolean(false)) {
            body.put("includeWorkingDrafts", true);
        }
        try {
            HttpResponse<String> r = send("POST", sestaconBaseUrl + "/api/context/resolve", body.toString(),
                    rolesHeader(args), "sestacon", KNOWLEDGE_TIMEOUT);
            if (r.statusCode() >= 400) {
                throw new UpstreamUnavailable("sestacon resolve HTTP " + r.statusCode());
            }
            envelope.set("linkedKnowledge", json.readTree(r.body()));
        } catch (Exception unavailable) {
            JsonNode limits = envelope.path("limitations");
            ArrayNode out = limits.isArray() ? (ArrayNode) limits : envelope.putArray("limitations");
            out.add("knowledge_unavailable");
        }
        return resp.toString();
    }

    private ObjectNode knowledgeCall(String name, JsonNode args) throws Exception {
        String roles = rolesHeader(args);
        if (name.equals("get_document")) {
            String documentId = requireText(args, "documentId").asText();
            HttpResponse<String> r = send("GET", sestaconBaseUrl + "/api/documents/" + enc(documentId), null, roles,
                    "sestacon");
            if (r.statusCode() == 404) {
                throw new ToolFailure("INVALID_SCOPE", "document not found or not readable: " + documentId,
                        "Check the document id; a restricted document is indistinguishable from an unknown one.");
            }
            if (r.statusCode() >= 400) {
                throw new IllegalStateException("get_document -> HTTP " + r.statusCode());
            }
            return mcpResult(json.readTree(r.body()));
        }
        if (name.equals("resolve_context")) {
            return resolveContext(args, roles);
        }
        if (name.endsWith("_working_document") || name.equals("promote_document")) {
            return lifecycle(name, args, roles);
        }
        boolean project = name.equals("get_project_context");
        String query = project ? projectQuery(requireText(args, "project").asText())
                : requireText(args, "query").asText();
        ObjectNode body = json.createObjectNode();
        body.put("query", query);
        if (args.has("topK")) {
            body.set("topK", args.get("topK"));
        } else if (project) {
            body.put("topK", PROJECT_CONTEXT_TOP_K);
        }
        if (!project && args.hasNonNull("sourceSystem")) {
            body.putObject("metadata").put("sourceSystem", args.get("sourceSystem").asText());
        }
        int maxChars = args.has("maxChars") ? args.get("maxChars").asInt(DEFAULT_SNIPPET_CHARS) : DEFAULT_SNIPPET_CHARS;
        ObjectNode out = json.createObjectNode();
        if (project) {
            out.put("project", args.get("project").asText());
        }
        ArrayNode hits = out.putArray("hits");
        try {
            HttpResponse<String> r = send("POST", sestaconBaseUrl + "/api/retrieve", body.toString(), roles, "sestacon");
            if (r.statusCode() >= 500) {
                throw new UpstreamUnavailable("sestacon HTTP " + r.statusCode());
            }
            if (r.statusCode() >= 400) {
                throw new IllegalArgumentException(name + " rejected: HTTP " + r.statusCode());
            }
            for (JsonNode h : json.readTree(r.body())) {
                ObjectNode hit = hits.addObject();
                String text = CHUNK_LABEL.matcher(h.path("text").asText()).replaceFirst("");
                String cut = snippet(text, maxChars, query);
                hit.put("source", h.path("source").asText());
                hit.put("section", sectionBefore(text, cut));
                hit.put("score", Math.round(h.path("score").asDouble() * 100.0) / 100.0);
                hit.put("text", cut);
            }
            out.put("staleness", "staleness_unverified");
        } catch (UpstreamUnavailable | java.io.IOException unavailable) {
            hits.removeAll();
            out.putArray("limitations").add("sestacon_unavailable");
            out.put("staleness", "staleness_unverified");
        }
        return mcpResult(out);
    }

    /** Calls one Dylext MCP tool and returns its JSON payload; a JSON-RPC error becomes an exception. */
    private JsonNode dylextTool(String tool, ObjectNode args) throws Exception {
        ObjectNode call = json.createObjectNode();
        call.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
        call.putObject("params").put("name", tool).set("arguments", args);
        JsonNode r = json.readTree(send("POST", dylextMcpUrl, call.toString(), null, "dylext").body());
        if (r.has("error")) {
            throw new IllegalArgumentException(tool + ": " + r.path("error").path("message").asText());
        }
        return r.path("result").path("content").path(0).path("json");
    }

    /** Draft lifecycle tools (S4.7): forward to /api/documents/{id}/working|promote; a 4xx is a tool error. */
    private ObjectNode lifecycle(String name, JsonNode args, String roles) throws Exception {
        String id = requireText(args, "documentId").asText();
        ObjectNode body = json.createObjectNode();
        List<String> fields = name.equals("promote_document") ? List.of("to")
                : List.of("content", "docType", "symbols", "paths", "supersedes", "aclTags");
        for (String f : fields) {
            if (args.hasNonNull(f)) {
                body.set(f, args.get(f));
            }
        }
        String method = name.equals("update_working_document") ? "PUT" : "POST";
        String path = "/api/documents/" + enc(id) + (name.equals("promote_document") ? "/promote" : "/working");
        HttpResponse<String> r = send(method, sestaconBaseUrl + path, body.toString(), roles, "sestacon");
        if (r.statusCode() >= 500) {
            throw new UpstreamUnavailable("sestacon HTTP " + r.statusCode());
        }
        if (r.statusCode() >= 400) {
            String detail = "";
            try {
                JsonNode e = json.readTree(r.body() == null ? "" : r.body());
                detail = e.path("detail").asText(e.path("message").asText(""));
            } catch (Exception ignored) {
                // not JSON: an upstream error page or stack trace is never echoed (UC-G32.10)
            }
            throw new ToolFailure(r.statusCode() == 404 ? "INVALID_SCOPE" : "INVALID_REQUEST",
                    name + " -> HTTP " + r.statusCode() + ": " + detail,
                    r.statusCode() == 409 ? "save a new draft id (supersedes=<old id>) or check the current status"
                            : "check documentId and roles");
        }
        return mcpResult(json.readTree(r.body()));
    }

    /** Forwards to Sestacon /api/context/resolve (S4.6); Sestacon down -> empty sections + sestacon_unavailable. */
    private ObjectNode resolveContext(JsonNode args, String roles) throws Exception {
        ObjectNode body = json.createObjectNode();
        for (String f : List.of("repoId", "revision", "targetSymbols", "targetPaths", "taskIntent", "tokenBudget",
                "includeWorkingDrafts")) {
            if (args.hasNonNull(f)) {
                body.set(f, args.get(f));
            }
        }
        try {
            HttpResponse<String> r = send("POST", sestaconBaseUrl + "/api/context/resolve", body.toString(), roles,
                    "sestacon");
            if (r.statusCode() >= 500) {
                throw new UpstreamUnavailable("sestacon HTTP " + r.statusCode());
            }
            if (r.statusCode() >= 400) {
                throw new IllegalArgumentException("resolve_context rejected: HTTP " + r.statusCode()
                        + " - give targetSymbols, targetPaths or taskIntent");
            }
            return mcpResult(json.readTree(r.body()));
        } catch (UpstreamUnavailable | java.io.IOException unavailable) {
            ObjectNode out = json.createObjectNode();
            out.putArray("sections");
            out.put("omittedCount", 0);
            out.put("stalenessStatus", "staleness_unverified");
            out.putArray("limitations").add("sestacon_unavailable");
            return mcpResult(out);
        }
    }

    private static final java.util.regex.Pattern CHUNK_LABEL = java.util.regex.Pattern.compile("^\\[[^\\]\\n]*> chunk-\\d+]\\s*");
    private static final java.util.regex.Pattern HEADING = java.util.regex.Pattern.compile("(?m)^#{1,6}\\s+(.+?)\\s*$");
    private static final java.util.Set<String> GENERIC_DIRS = java.util.Set.of(".", "src", "test", "tests", "docs", "doc",
            "scripts", "build", "target", "lib", "bin", "e2e", "specs", "config");

    /** Project name + its non-generic modules and top-level dirs (from Dylext, when reachable) + the knowledge types. */
    private String projectQuery(String project) {
        java.util.LinkedHashSet<String> terms = new java.util.LinkedHashSet<>(List.of(project));
        try {
            JsonNode o = dylextTool("repo_overview", json.createObjectNode().put("repo", project));
            o.path("modules").forEach(m -> terms.add(m.path("path").asText()));
            o.path("topLevel").forEach(d -> terms.add(d.path("dir").asText()));
        } catch (Exception unknownOrDown) {
            // the project may not be an indexed repo; the name alone still retrieves
        }
        terms.removeIf(t -> t.isBlank() || GENERIC_DIRS.contains(t.toLowerCase(java.util.Locale.ROOT)));
        return String.join(" ", terms) + " architecture overview conventions decisions";
    }

    /** Nearest markdown heading at or before the snippet; empty when the passage has none. */
    static String sectionBefore(String text, String snippet) {
        String core = snippet.replace("\u2026", "");
        int at = core.isBlank() ? -1 : text.indexOf(core);
        int limit = at < 0 ? text.length() : at + core.length();
        String section = "";
        java.util.regex.Matcher m = HEADING.matcher(text);
        while (m.find() && m.start() < limit) {
            section = m.group(1);
        }
        return section;
    }

    /** Window of maxChars holding the most distinct query terms (ties: earliest; word-aligned); <= 0 = whole text. */
    static String snippet(String text, int maxChars, String query) {
        if (maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        List<String> terms = java.util.Arrays.stream(query.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}_]+"))
                .filter(t -> t.length() >= 3).distinct().toList();
        int anchor = -1;
        int best = 0;
        for (String term : terms) {
            for (int i = lower.indexOf(term); i >= 0; i = lower.indexOf(term, i + 1)) {
                int from = Math.max(0, Math.min(i - maxChars / 4, text.length() - maxChars));
                String window = lower.substring(from, Math.min(text.length(), from + maxChars));
                int score = (int) terms.stream().filter(window::contains).count();
                if (score > best || (score == best && i < anchor)) {
                    best = score;
                    anchor = i;
                }
            }
        }
        int start = anchor < 0 ? 0 : Math.max(0, Math.min(anchor - maxChars / 4, text.length() - maxChars));
        int end = Math.min(text.length(), start + maxChars);
        if (start > 0) {
            int sp = text.indexOf(' ', start);
            start = sp > 0 && sp < anchor ? sp + 1 : start;
        }
        if (end < text.length()) {
            int sp = text.lastIndexOf(' ', end);
            end = sp > start + maxChars / 2 ? sp : end;
        }
        return (start > 0 ? "\u2026" : "") + text.substring(start, end).strip() + (end < text.length() ? "\u2026" : "");
    }

    private ObjectNode mcpResult(JsonNode payload) {
        ObjectNode result = json.createObjectNode();
        ObjectNode item = result.putArray("content").addObject();
        item.put("type", "text");
        item.set("json", payload);
        return result;
    }

    private List<ObjectNode> knowledgeTools() {
        String roles = "\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}";
        return List.of(
                tool("search_knowledge", "Search approved project knowledge (ADRs, runbooks, conventions) in "
                        + "Sestacon. Returns hits {source, score, text} with text cut to maxChars (default 400, 0 = whole; get_document reads in full); if Sestacon is down returns hits [] with "
                        + "limitations [sestacon_unavailable]. Prose only - use Dylext tools for code.",
                        "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"},"
                                + "\"topK\":{\"type\":\"integer\"},\"sourceSystem\":{\"type\":\"string\"},"
                                + "\"maxChars\":{\"type\":\"integer\"}," + roles
                                + "},\"required\":[\"query\"]}"),
                tool("get_project_context", "Level-1 project context: the top knowledge hits for a project's "
                        + "architecture, conventions and decisions. Call once at session start.",
                        "{\"type\":\"object\",\"properties\":{\"project\":{\"type\":\"string\"},"
                                + "\"topK\":{\"type\":\"integer\"}," + roles + "},\"required\":[\"project\"]}"),
                tool("resolve_context", "Knowledge for a code task: sections of APPROVED documents linked to "
                        + "targetSymbols (ids or simple names) or targetPaths (repo paths), then taskIntent hits, "
                        + "within tokenBudget (default 2000; omittedCount = what did not fit). Each section has docId, "
                        + "docVersion, approvalStatus, stalenessStatus, staleReason, matchedBy. includeWorkingDrafts "
                        + "adds drafts. Sestacon down -> sections [] + limitations [sestacon_unavailable].",
                        "{\"type\":\"object\",\"properties\":{\"repoId\":{\"type\":\"string\"},"
                                + "\"revision\":{\"type\":\"string\"},"
                                + "\"targetSymbols\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"targetPaths\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"taskIntent\":{\"type\":\"string\"},\"tokenBudget\":{\"type\":\"integer\"},"
                                + "\"includeWorkingDrafts\":{\"type\":\"boolean\"}," + roles + "}}"),
                tool("save_working_document", "Save a NEW working draft (design note, proposal) in Sestacon. "
                        + "Drafts are hidden from search/resolve_context until promoted. supersedes names the approved "
                        + "doc it would replace. 409 if the id exists.",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"},"
                                + "\"content\":{\"type\":\"string\"},\"docType\":{\"type\":\"string\"},"
                                + "\"supersedes\":{\"type\":\"string\"},"
                                + "\"symbols\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"paths\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"aclTags\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}," + roles
                                + "},\"required\":[\"documentId\",\"content\"]}"),
                tool("update_working_document", "Replace the content of an existing working draft (continue it in a "
                        + "later session). Omitted aclTags keep the draft's ACL. 409 if the doc is not a draft.",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"},"
                                + "\"content\":{\"type\":\"string\"},\"docType\":{\"type\":\"string\"},"
                                + "\"supersedes\":{\"type\":\"string\"},"
                                + "\"symbols\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"paths\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                                + "\"aclTags\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}," + roles
                                + "},\"required\":[\"documentId\",\"content\"]}"),
                tool("promote_document", "Change a document's lifecycle: working -> approved (default) or historical, "
                        + "approved -> historical. Promoting a draft with supersedes moves the superseded doc to "
                        + "historical. Only explicit promotion makes a draft authoritative.",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"},"
                                + "\"to\":{\"type\":\"string\",\"enum\":[\"approved\",\"historical\"]}," + roles
                                + "},\"required\":[\"documentId\"]}"),
                tool("get_document", "Read one whole knowledge document by id, in order. Unknown and "
                        + "not-readable documents both return INVALID_SCOPE.",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"}," + roles
                                + "},\"required\":[\"documentId\"]}"));
    }

    private ObjectNode sestaconCall(String name, JsonNode args) throws Exception {
        String roles = rolesHeader(args);
        HttpResponse<String> r = switch (name) {
            case "sestacon_retrieve" -> {
                ObjectNode body = json.createObjectNode();
                body.set("query", requireText(args, "query"));
                if (args.has("topK")) {
                    body.set("topK", args.get("topK"));
                }
                yield send("POST", sestaconBaseUrl + "/api/retrieve", body.toString(), roles, "sestacon");
            }
            case "sestacon_chat" -> {
                ObjectNode body = json.createObjectNode();
                body.set("question", requireText(args, "question"));
                yield send("POST", sestaconBaseUrl + "/api/chat", body.toString(), roles, "sestacon");
            }
            case "sestacon_ingest" -> {
                if (!args.path("chunks").isArray()) {
                    throw new IllegalArgumentException("sestacon_ingest requires a 'chunks' array");
                }
                String q = args.hasNonNull("sourceSystem")
                        ? "?sourceSystem=" + enc(args.get("sourceSystem").asText()) : "";
                yield send("POST", sestaconBaseUrl + "/api/documents" + q, args.get("chunks").toString(), roles,
                        "sestacon");
            }
            case "sestacon_delete" -> send("DELETE",
                    sestaconBaseUrl + "/api/documents/" + enc(requireText(args, "documentId").asText()), null, roles,
                    "sestacon");
            case "sestacon_version" -> send("GET",
                    sestaconBaseUrl + "/api/documents/" + enc(requireText(args, "documentId").asText()) + "/version",
                    null, roles, "sestacon");
            default -> throw new IllegalArgumentException("unknown sestacon tool: " + name);
        };
        if (r.statusCode() >= 400) {
            throw new IllegalStateException(name + " -> HTTP " + r.statusCode() + ": " + r.body());
        }
        ObjectNode result = json.createObjectNode();
        ObjectNode item = result.putArray("content").addObject();
        item.put("type", "text");
        try {
            item.set("json", json.readTree(r.body()));
        } catch (Exception notJson) {
            item.put("text", r.body());
        }
        return result;
    }

    private List<ObjectNode> sestaconTools() {
        return List.of(
                tool("sestacon_retrieve",
                        "Retrieve the most relevant Sestacon document chunks for a query (RAG, no LLM).",
                        "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"},"
                                + "\"topK\":{\"type\":\"integer\"},"
                                + "\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
                                + "\"required\":[\"query\"]}"),
                tool("sestacon_chat",
                        "Ask a question answered grounded in Sestacon's documents, with sources.",
                        "{\"type\":\"object\",\"properties\":{\"question\":{\"type\":\"string\"},"
                                + "\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
                                + "\"required\":[\"question\"]}"),
                tool("sestacon_ingest",
                        "Ingest pre-chunked documents into Sestacon (JSON chunk contract).",
                        "{\"type\":\"object\",\"properties\":{\"chunks\":{\"type\":\"array\","
                                + "\"items\":{\"type\":\"object\"}},\"sourceSystem\":{\"type\":\"string\"}},"
                                + "\"required\":[\"chunks\"]}"),
                tool("sestacon_delete",
                        "Delete a document and all its chunks by id (all-or-nothing ACL by roles).",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"},"
                                + "\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
                                + "\"required\":[\"documentId\"]}"),
                tool("sestacon_version",
                        "Get a document's stored version identity (hashes/size); ACL-gated by roles.",
                        "{\"type\":\"object\",\"properties\":{\"documentId\":{\"type\":\"string\"},"
                                + "\"roles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
                                + "\"required\":[\"documentId\"]}"));
    }

    private ObjectNode tool(String name, String description, String inputSchemaJson) {
        ObjectNode t = json.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        try {
            t.set("inputSchema", json.readTree(inputSchemaJson));
        } catch (Exception e) {
            throw new IllegalStateException("bad tool schema for " + name, e);
        }
        return t;
    }

    /** Apply the same per-provider rate-limit / circuit-breaker / bulkhead guards as the REST proxy. */
    private HttpResponse<String> send(String method, String url, String body, String roles, String provider)
            throws Exception {
        return send(method, url, body, roles, provider, timeout);
    }

    private HttpResponse<String> send(String method, String url, String body, String roles, String provider,
                                      java.time.Duration requestTimeout) throws Exception {
        if (!rateLimiters.forProvider(provider).tryConsume()) {
            throw new UpstreamUnavailable(provider + " rate limit exceeded");
        }
        CircuitBreaker breaker = breakers.forProvider(provider);
        if (!breaker.allow()) {
            throw new UpstreamUnavailable(provider + " circuit open");
        }
        Bulkhead bulkhead = bulkheads.forProvider(provider);
        if (!bulkhead.tryAcquire()) {
            throw new UpstreamUnavailable(provider + " at capacity");
        }
        try {
            HttpResponse<String> r = rawSend(method, url, body, roles, requestTimeout);
            int s = r.statusCode();
            if (s == 502 || s == 503 || s == 504) {
                breaker.recordFailure();
            } else {
                breaker.recordSuccess();
            }
            return r;
        } catch (Exception transportFailure) {
            breaker.recordFailure();
            throw transportFailure;
        } finally {
            bulkhead.release();
        }
    }

    private HttpResponse<String> rawSend(String method, String url, String body, String roles,
                                         java.time.Duration requestTimeout) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(requestTimeout);
        String traceId = MDC.get("traceId");
        if (traceId != null) {
            b.header("X-Trace-Id", traceId);
        }
        String requestId = MDC.get("requestId");
        if (requestId != null) {
            b.header("X-Request-Id", requestId);
        }
        String principal = MDC.get("principal");
        if (principal != null && !principal.isBlank() && url.contains("/mcp")) {
            b.header(GatewayProxy.PRINCIPAL, principal);
        }
        if (roles != null && !roles.isBlank()) {
            b.header("X-Roles", roles);
        }
        modules.stream().filter(m -> url.startsWith(m.upstreamBaseUrl())).findFirst()
                .ifPresent(m -> m.upstreamHeaders().forEach(b::header));
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** An upstream guard (rate limit, open circuit, or bulkhead) refused the call. */
    /** A tool-level failure with a canonical code and recovery hint (Dylext's JSON-RPC -32001 shape). */
    static final class ToolFailure extends RuntimeException {
        final String code;
        final String recovery;

        ToolFailure(String code, String message, String recovery) {
            super(message);
            this.code = code;
            this.recovery = recovery;
        }
    }

    static final class UpstreamUnavailable extends RuntimeException {
        UpstreamUnavailable(String message) {
            super(message);
        }
    }

    private static JsonNode requireText(JsonNode args, String field) {
        JsonNode v = args.get(field);
        if (v == null || v.isNull() || (v.isTextual() && v.asText().isBlank())) {
            throw new IllegalArgumentException("missing required argument: " + field);
        }
        return v;
    }

    private static String rolesHeader(JsonNode args) {
        String enforced = ENFORCED_ROLES.get();
        if (enforced != null) {
            return enforced;
        }
        JsonNode roles = args.path("roles");
        if (roles.isArray()) {
            List<String> list = new ArrayList<>();
            roles.forEach(n -> list.add(n.asText()));
            return String.join(",", list);
        }
        return roles.isTextual() ? roles.asText() : null;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String ok(JsonNode id, JsonNode result) {
        ObjectNode r = json.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id == null ? json.nullNode() : id);
        r.set("result", result);
        return r.toString();
    }

    private String toolError(JsonNode id, ToolFailure f) {
        ObjectNode r = json.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id == null ? json.nullNode() : id);
        ObjectNode err = r.putObject("error");
        err.put("code", -32001);
        err.put("message", clientSafe(f.getMessage()));
        ObjectNode data = err.putObject("data");
        data.put("code", f.code);
        data.put("recovery", f.recovery);
        return r.toString();
    }

    private String error(JsonNode id, int code, String message) {
        ObjectNode r = json.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id == null ? json.nullNode() : id);
        ObjectNode err = r.putObject("error");
        err.put("code", code);
        err.put("message", clientSafe(message));
        return r.toString();
    }

    private static final Pattern URL = Pattern.compile("\\b[a-zA-Z][a-zA-Z0-9+.-]*://\\S+");
    private static final Pattern HOST = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b");
    private static final Pattern ABS_PATH = Pattern.compile("(?<![\\w.:])/(?:[\\w.-]+/)+[\\w.-]*");
    private static final Pattern FQN = Pattern.compile("\\b(?:[a-z_][\\w$]*\\.){2,}[A-Za-z_][\\w$]*");
    private static final Pattern EXCEPTION = Pattern.compile("\\b[A-Z]\\w*(?:Exception|Error)\\b:?");

    /** Client-facing error text: first line only, no URLs, hosts, absolute paths, class names (UC-G32.10). */
    static String clientSafe(String message) {
        if (message == null || message.isBlank()) {
            return "error";
        }
        String s = message.split("\\R", 2)[0];
        s = URL.matcher(s).replaceAll("<upstream>");
        s = HOST.matcher(s).replaceAll("<host>");
        s = ABS_PATH.matcher(s).replaceAll("<path>");
        s = FQN.matcher(s).replaceAll("<internal>");
        s = EXCEPTION.matcher(s).replaceAll("").strip();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s.isEmpty() ? "error" : s;
    }

    /** Dylext contract v2 {@code repo://<repo>/<path>#<symbolPath>} (percent-encoded) -> {@code repo:path:symbolPath}. */
    static String legacyId(String id) {
        if (id == null || !id.startsWith("repo://")) {
            return id;
        }
        String rest = id.substring("repo://".length());
        int slash = rest.indexOf('/');
        int hash = slash < 0 ? -1 : rest.indexOf('#', slash);
        if (slash <= 0 || hash < 0) {
            return id;
        }
        return decode(rest.substring(0, slash)) + ":" + decode(rest.substring(slash + 1, hash)) + ":"
                + decode(rest.substring(hash + 1));
    }

    private static String decode(String s) {
        return s.indexOf('%') < 0 ? s : URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
