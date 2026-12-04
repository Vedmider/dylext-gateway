package io.github.vedmider.gateway.application;

import java.util.List;
import java.util.Optional;

/** Identifies a caller from its presented credential; OIDC/JWT can be another implementation (S4.9). */
public interface Authenticator {

    /** {@code ratePerMinute} 0 = no per-key limit. */
    record Principal(String id, List<String> roles, int ratePerMinute) {
        public Principal {
            roles = List.copyOf(roles);
        }

        public Principal(String id, List<String> roles) {
            this(id, roles, 0);
        }
    }

    Optional<Principal> authenticate(String credential);
}
