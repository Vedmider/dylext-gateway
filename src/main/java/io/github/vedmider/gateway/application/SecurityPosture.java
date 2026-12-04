package io.github.vedmider.gateway.application;

import io.github.vedmider.gateway.domain.model.ProviderModule;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Logs one WARN per gap in the configured protection at startup (dylext S5.32 UC-G32.1/32.2). */
@Component
public class SecurityPosture {

    private static final Logger log = LoggerFactory.getLogger(SecurityPosture.class);

    private final AuthProperties auth;
    private final RouteRegistry routes;

    public SecurityPosture(AuthProperties auth, RouteRegistry routes) {
        this.auth = auth;
        this.routes = routes;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        warnings(auth, routes).forEach(w -> log.warn("event=security_posture {}", w));
    }

    static List<String> warnings(AuthProperties auth, RouteRegistry routes) {
        List<String> out = new ArrayList<>();
        if (!auth.authenticates()) {
            out.add("auth.mode=loopback: callers are not authenticated and X-Roles is self-asserted "
                    + "(use gateway.auth.mode=api-key for anything but a single-user host)");
            return out;
        }
        if (auth.isLoopbackBypass()) {
            out.add("gateway.auth.loopback-bypass=true: any local process gets in without a key and asserts its roles");
        }
        for (ProviderModule m : routes.modules()) {
            if (m.upstreamHeaders().isEmpty()) {
                out.add("gateway.providers." + m.name() + "-token is unset: " + m.name()
                        + " can be called direct, bypassing API-key auth (set the token here and on " + m.name() + ")");
            }
        }
        return out;
    }
}
