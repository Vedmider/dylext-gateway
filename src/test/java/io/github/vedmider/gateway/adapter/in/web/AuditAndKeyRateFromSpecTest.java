package io.github.vedmider.gateway.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.vedmider.gateway.application.AuthProperties;
import io.github.vedmider.gateway.application.Authenticator;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** dylext S5.32 UC-G32.3: per-key rate limits and one audit line per guarded request (MCP and /api). */
class AuditAndKeyRateFromSpecTest {

    private final ListAppender<ILoggingEvent> audit = new ListAppender<>();
    private final Logger auditLogger = (Logger) LoggerFactory.getLogger("gateway.audit");

    private final Authenticator keys = c -> switch (c == null ? "" : c) {
        case "k-ci" -> Optional.of(new Authenticator.Principal("ci", List.of("eng"), 2));
        case "k-free" -> Optional.of(new Authenticator.Principal("free", List.of("eng")));
        default -> Optional.empty();
    };

    @BeforeEach
    void attach() {
        audit.start();
        auditLogger.addAppender(audit);
    }

    @AfterEach
    void detach() {
        auditLogger.detachAppender(audit);
    }

    private ApiKeyAuthFilter filter(String mode) {
        AuthProperties p = new AuthProperties();
        p.setMode(mode);
        return new ApiKeyAuthFilter(p, keys);
    }

    private MockHttpServletResponse call(ApiKeyAuthFilter f, String path, String key, String tool) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setRemoteAddr("10.0.0.7");
        if (key != null) {
            req.addHeader("X-Api-Key", key);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain() {
            @Override
            public void doFilter(ServletRequest r, ServletResponse s) {
                if (tool != null) {
                    r.setAttribute(ApiKeyAuthFilter.TOOL, tool);
                }
                ((MockHttpServletResponse) s).setStatus(200);
            }
        });
        return res;
    }

    @Test
    void aKeyOverItsRateGets429WithRetryAfterAndOtherKeysAreUnaffected() throws Exception {
        ApiKeyAuthFilter f = filter(AuthProperties.API_KEY);
        assertThat(call(f, "/mcp", "k-ci", null).getStatus()).isEqualTo(200);
        assertThat(call(f, "/mcp", "k-ci", null).getStatus()).isEqualTo(200);
        MockHttpServletResponse limited = call(f, "/mcp", "k-ci", null);
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        for (int i = 0; i < 5; i++) {
            assertThat(call(f, "/mcp", "k-free", null).getStatus()).as("no limit configured").isEqualTo(200);
        }
    }

    @Test
    void everyGuardedRequestIsAuditedWithPrincipalToolAndStatus() throws Exception {
        ApiKeyAuthFilter f = filter(AuthProperties.API_KEY);
        call(f, "/mcp", "k-free", "analyze_impact");
        call(f, "/api/retrieve", "k-free", null);
        call(f, "/mcp", "wrong", null);
        List<String> lines = audit.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).hasSize(3);
        assertThat(lines.get(0)).contains("principal=free", "path=/mcp", "tool=analyze_impact", "status=200");
        assertThat(lines.get(1)).contains("principal=free", "path=/api/retrieve", "tool=-", "status=200");
        assertThat(lines.get(2)).contains("principal=-", "status=401");
        assertThat(String.join("\n", lines)).doesNotContain("k-free", "wrong");
    }

    @Test
    void loopbackModeAuditsToo() throws Exception {
        call(filter("loopback"), "/mcp", null, "outline");
        assertThat(audit.list).singleElement().extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("principal=-", "tool=outline", "status=200");
    }

    @Test
    void unguardedPathsAreNotAudited() throws Exception {
        call(filter(AuthProperties.API_KEY), "/actuator/health", null, null);
        assertThat(audit.list).isEmpty();
    }
}
