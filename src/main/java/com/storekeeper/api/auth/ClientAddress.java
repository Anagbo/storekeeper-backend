package com.storekeeper.api.auth;

import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The client address the sign-in limits count per ({@link RateLimiter}, audit S-2). The one place
 * that works it out, for every caller of the limiter.
 *
 * <p>Cloud Run's front end appends the address it saw to {@code X-Forwarded-For}, after whatever the
 * caller sent. So the address is the entry {@code CLIENT_IP_FROM_RIGHT} places from the right (1, the
 * default, is the last one), never the left-most, which the caller writes. With no header, or fewer
 * entries than that, it is the socket's address. Quarkus's own forwarding
 * ({@code HTTP_PROXY_FORWARDING}) stays off and is not used here either way.
 *
 * <p>{@code LOG_CLIENT_IP_SOURCE=true} logs, at most once a minute, the key used (masked) and how
 * many header entries there were, so it can be compared with Cloud Run's request log.
 */
@ApplicationScoped
public class ClientAddress {

    private static final Logger LOG = Logger.getLogger(ClientAddress.class);
    static final String HEADER = "X-Forwarded-For";
    private static final long LOG_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);

    /** {@code CLIENT_IP_FROM_RIGHT}: which entry, counted from the right, 1 being the last. */
    @ConfigProperty(name = "client-ip.from-right", defaultValue = "1")
    int fromRight;

    /** {@code LOG_CLIENT_IP_SOURCE}. */
    @ConfigProperty(name = "log.client-ip-source", defaultValue = "false")
    boolean logSource;

    private final AtomicLong lastLogged = new AtomicLong(System.nanoTime() - LOG_EVERY_NANOS);

    /** The address to count this request under; null only without a request. */
    public String of(HttpServerRequest request) {
        if (request == null) {
            return null;
        }
        return key(request.headers().getAll(HEADER), socket(request));
    }

    String key(List<String> headerValues, String socket) {
        List<String> entries = entries(headerValues);
        String key = pick(entries, Math.max(1, fromRight), socket);
        if (logSource) {
            long now = System.nanoTime();
            long last = lastLogged.get();
            if (now - last >= LOG_EVERY_NANOS && lastLogged.compareAndSet(last, now)) {
                LOG.infof("rate limit client address %s from %d %s entries (from right: %d)", Phones.mask(key),
                        entries.size(), HEADER, Math.max(1, fromRight));
            }
        }
        return key;
    }

    /** The comma-separated entries of every header line, in order, blanks left out. */
    static List<String> entries(List<String> headerValues) {
        List<String> out = new ArrayList<>();
        if (headerValues != null) {
            for (String line : headerValues) {
                for (String entry : line.split(",")) {
                    if (!entry.isBlank()) {
                        out.add(entry.strip());
                    }
                }
            }
        }
        return out;
    }

    static String pick(List<String> entries, int fromRight, String socket) {
        return entries.size() >= fromRight ? entries.get(entries.size() - fromRight) : socket;
    }

    /** The peer of the connection itself, also if forwarding were turned on. */
    private static String socket(HttpServerRequest request) {
        HttpConnection connection = request.connection();
        SocketAddress a = connection != null ? connection.remoteAddress() : request.remoteAddress();
        return a == null ? null : a.hostAddress();
    }
}
