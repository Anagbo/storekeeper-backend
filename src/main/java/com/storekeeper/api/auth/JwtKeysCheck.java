package com.storekeeper.api.auth;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Production refuses to start without its signing keys. Dev and test use the in-memory
 * key pair the smallrye-jwt extension makes, so no key is ever committed.
 */
@ApplicationScoped
public class JwtKeysCheck {

    static final List<String> REQUIRED = List.of("JWT_PRIVATE_KEY_LOCATION", "JWT_PUBLIC_KEY_LOCATION");

    void onStart(@Observes StartupEvent e) {
        if (LaunchMode.current() != LaunchMode.NORMAL) {
            return;
        }
        List<String> missing = missing(name -> ConfigProvider.getConfig().getOptionalValue(name, String.class));
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Refusing to start: set " + String.join(" and ", missing)
                    + " (PEM files of the key pair that signs and verifies access tokens)");
        }
    }

    static List<String> missing(Function<String, Optional<String>> config) {
        List<String> out = new ArrayList<>();
        for (String name : REQUIRED) {
            if (config.apply(name).filter(v -> !v.isBlank()).isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }
}
