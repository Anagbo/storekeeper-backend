package com.storekeeper.api;

import io.quarkus.vertx.http.runtime.filters.Filters;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/**
 * Two response headers on the server's answers (audit S-21):
 *
 * <ul>
 *   <li>{@code X-Content-Type-Options: nosniff} on every answer.</li>
 *   <li>{@code Cache-Control: no-store} on {@code /v1/auth/*} and {@code /v1/sync/*}, whose answers hold
 *       tokens, recovery codes and the shop's records and must not be kept by a browser or a proxy.</li>
 * </ul>
 *
 * Set when the headers are sent, so it holds for every answer, errors and refusals included. HSTS is
 * left to the hosting (Cloud Run's front end). {@code /v1/version} and the health probes stay cacheable.
 */
@ApplicationScoped
public class SecurityHeaders {

    static final String NO_STORE_PREFIX_AUTH = "/v1/auth/";
    static final String NO_STORE_PREFIX_SYNC = "/v1/sync/";

    void register(@Observes Filters filters) {
        filters.register(rc -> {
            String path = rc.request().path();
            rc.addHeadersEndHandler(v -> {
                rc.response().headers().set("X-Content-Type-Options", "nosniff");
                if (noStore(path)) {
                    rc.response().headers().set("Cache-Control", "no-store");
                }
            });
            rc.next();
        }, 1000);
    }

    static boolean noStore(String path) {
        return path != null && (path.startsWith(NO_STORE_PREFIX_AUTH) || path.startsWith(NO_STORE_PREFIX_SYNC));
    }
}
