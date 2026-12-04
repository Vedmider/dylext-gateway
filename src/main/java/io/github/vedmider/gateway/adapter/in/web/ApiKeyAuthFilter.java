package io.github.vedmider.gateway.adapter.in.web;

import io.github.vedmider.gateway.application.AuthProperties;
import io.github.vedmider.gateway.application.Authenticator;
import io.github.vedmider.gateway.application.TokenBucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** api-key mode: authenticates /mcp and /api/**, sets X-Roles from the key and strips the key (S4.9). */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String PRINCIPAL = "gateway.principal";
    /** Request attribute: the MCP tool (or JSON-RPC method) of a /mcp call, set by the controller for the audit. */
    public static final String TOOL = "gateway.tool";
    private static final Set<String> SECRET = Set.of("authorization", "x-api-key");
    private static final Logger audit = LoggerFactory.getLogger("gateway.audit");

    private final AuthProperties props;
    private final Authenticator authenticator;
    private final Map<String, TokenBucket> keyBuckets = new ConcurrentHashMap<>();

    public ApiKeyAuthFilter(AuthProperties props, Authenticator authenticator) {
        this.props = props;
        this.authenticator = authenticator;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean guarded = path.equals("/mcp") || path.startsWith("/mcp/") || path.startsWith("/api/");
        if (!guarded) {
            chain.doFilter(request, response);
            return;
        }
        String principal = "-";
        try {
            if (!props.authenticates() || props.isLoopbackBypass() && isLoopback(request.getRemoteAddr())) {
                chain.doFilter(request, response);
                return;
            }
            Optional<Authenticator.Principal> who = authenticator.authenticate(credential(request));
            if (who.isEmpty()) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setHeader("WWW-Authenticate", "Bearer realm=\"dylext-gateway\"");
                response.setContentType("application/json");
                response.getWriter().write("{\"error\":\"unauthorized\"}");
                return;
            }
            principal = who.get().id();
            if (!withinKeyRate(who.get(), response)) {
                return;
            }
            request.setAttribute(PRINCIPAL, who.get());
            MDC.put("principal", principal);
            try {
                chain.doFilter(new Authenticated(request, String.join(",", who.get().roles())), response);
            } finally {
                MDC.remove("principal");
            }
        } finally {
            Object tool = request.getAttribute(TOOL);
            audit.info("principal={} method={} path={} tool={} status={} client={}", principal, request.getMethod(),
                    path, tool == null ? "-" : tool, response.getStatus(), request.getRemoteAddr());
        }
    }

    private boolean withinKeyRate(Authenticator.Principal who, HttpServletResponse response) throws IOException {
        if (who.ratePerMinute() <= 0) {
            return true;
        }
        TokenBucket bucket = keyBuckets.computeIfAbsent(who.id(),
                id -> new TokenBucket(who.ratePerMinute(), who.ratePerMinute() / 60.0, System::currentTimeMillis));
        if (bucket.tryConsume()) {
            return true;
        }
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(Math.max(1, (bucket.millisUntilNextToken() + 999) / 1000)));
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"rate limit of this API key exceeded\"}");
        return false;
    }

    private static String credential(HttpServletRequest r) {
        String auth = r.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7);
        }
        return r.getHeader("X-Api-Key");
    }

    private static boolean isLoopback(String addr) {
        try {
            return addr != null && InetAddress.getByName(addr).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /** X-Roles replaced by the key's roles; credential headers hidden from everything downstream. */
    private static final class Authenticated extends HttpServletRequestWrapper {
        private final String roles;

        Authenticated(HttpServletRequest request, String roles) {
            super(request);
            this.roles = roles;
        }

        @Override
        public String getHeader(String name) {
            String n = name.toLowerCase();
            if (n.equals("x-roles")) {
                return roles;
            }
            return SECRET.contains(n) ? null : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String n = name.toLowerCase();
            if (n.equals("x-roles")) {
                return Collections.enumeration(List.of(roles));
            }
            return SECRET.contains(n) ? Collections.emptyEnumeration() : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = new ArrayList<>();
            for (Enumeration<String> e = super.getHeaderNames(); e.hasMoreElements(); ) {
                String n = e.nextElement();
                if (!SECRET.contains(n.toLowerCase()) && !n.equalsIgnoreCase("x-roles")) {
                    names.add(n);
                }
            }
            names.add("X-Roles");
            return Collections.enumeration(names);
        }
    }
}
