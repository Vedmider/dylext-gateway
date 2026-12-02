package io.github.vedmider.gateway.application;

import java.util.List;
import java.util.Optional;

/** Identifies a caller from its presented credential; OIDC/JWT can be another implementation (S4.9). */
public interface Authenticator {

    record Principal(String id, List<String> roles) {
        public Principal {
            roles = List.copyOf(roles);
        }
    }

    Optional<Principal> authenticate(String credential);
}
