package io.github.vedmider.gateway.domain.model;

import java.util.Map;
import java.util.Set;

/**
 * A backend module behind the gateway, described protocol-agnostically: it owns a URL path prefix
 * and an upstream base URL. The gateway forwards raw HTTP for matching paths — it does not know or
 * care whether the upstream speaks MCP/JSON-RPC, REST, or anything else. Capabilities are advertised
 * only for discovery.
 */
public record ProviderModule(String name, String pathPrefix, String upstreamBaseUrl,
                             Set<Capability> capabilities, Map<String, String> upstreamHeaders) {

    public ProviderModule {
        capabilities = Set.copyOf(capabilities);
        upstreamHeaders = Map.copyOf(upstreamHeaders);
    }

    public ProviderModule(String name, String pathPrefix, String upstreamBaseUrl, Set<Capability> capabilities) {
        this(name, pathPrefix, upstreamBaseUrl, capabilities, Map.of());
    }

    // upstreamHeaders carry internal tokens: never print their values
    @Override
    public String toString() {
        return "ProviderModule[name=" + name + ", pathPrefix=" + pathPrefix + ", upstreamBaseUrl=" + upstreamBaseUrl
                + ", capabilities=" + capabilities + ", upstreamHeaders=" + upstreamHeaders.keySet() + "]";
    }

    public boolean matches(String path) {
        return path.equals(pathPrefix) || path.startsWith(pathPrefix.endsWith("/") ? pathPrefix : pathPrefix + "/");
    }
}
