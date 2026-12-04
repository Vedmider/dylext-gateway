package io.github.vedmider.gateway.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** dylext S5.32 UC-G32.1/32.2: the gateway states at startup what it does not protect. */
class SecurityPostureFromSpecTest {

    private static AuthProperties auth(String mode, boolean loopbackBypass) {
        AuthProperties p = new AuthProperties();
        p.setMode(mode);
        p.setLoopbackBypass(loopbackBypass);
        return p;
    }

    @Test
    void loopbackModeWarnsThatRolesAreSelfAsserted() {
        List<String> w = SecurityPosture.warnings(auth("loopback", false), new RouteRegistry("a", "b", "", ""));
        assertThat(w).anyMatch(s -> s.contains("X-Roles") && s.contains("self-asserted"));
    }

    @Test
    void apiKeyModeWithoutProviderTokensWarnsThatProvidersCanBeCalledDirectly() {
        List<String> w = SecurityPosture.warnings(auth("api-key", false), new RouteRegistry("a", "b", "", "s"));
        assertThat(w).anyMatch(s -> s.contains("dylext") && s.contains("direct"));
        assertThat(w).noneMatch(s -> s.contains("sestacon") && s.contains("direct"));
    }

    @Test
    void apiKeyModeWithLoopbackBypassWarns() {
        List<String> w = SecurityPosture.warnings(auth("api-key", true), new RouteRegistry("a", "b", "d", "s"));
        assertThat(w).singleElement().asString().contains("loopback-bypass");
    }

    @Test
    void aHardenedSetupHasNoWarnings() {
        assertThat(SecurityPosture.warnings(auth("api-key", false), new RouteRegistry("a", "b", "d", "s"))).isEmpty();
    }
}
