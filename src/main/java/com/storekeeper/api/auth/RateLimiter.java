package com.storekeeper.api.auth;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Per-IP and per-phone limits on login, registration, PIN change and recovery, kept in
 * {@code auth_rate_limit}. Every attempt counts, right or wrong; over the limit the
 * answer is 429 {@code too_many_attempts} for known and unknown phones alike. Adding a salesperson
 * is limited per shop the same way ({@link #staffAdd}).
 *
 * <p>The client address comes from {@link ClientAddress}: the right-most {@code X-Forwarded-For}
 * entry by default (the one Cloud Run's front end appends), never the left-most.
 */
@ApplicationScoped
public class RateLimiter {

    private static final Logger LOG = Logger.getLogger(RateLimiter.class);

    @Inject
    AgroalDataSource dataSource;

    @Inject
    AuthClock clock;

    @ConfigProperty(name = "auth.rate-limit.window", defaultValue = "PT15M")
    Duration window;

    /** Mobile networks put many phones behind one address, so this is generous. */
    @ConfigProperty(name = "auth.rate-limit.per-ip", defaultValue = "60")
    int perIp;

    @ConfigProperty(name = "auth.rate-limit.per-phone", defaultValue = "10")
    int perPhone;

    /** Salespersons an owner may add to one shop per {@link #staffWindow}; each add costs a PIN hash. */
    @ConfigProperty(name = "auth.rate-limit.staff-per-shop", defaultValue = "30")
    int staffPerShop;

    @ConfigProperty(name = "auth.rate-limit.staff-window", defaultValue = "PT1H")
    Duration staffWindow;

    /** Counts one attempt; throws 429 when the IP or the phone is over its limit. */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public void attempt(String ip, String rawPhone) {
        Instant now = clock.now();
        String phone = Phones.normalise(rawPhone);
        try (Connection c = dataSource.getConnection()) {
            boolean over = hit(c, "ip:" + (ip == null ? "unknown" : ip), now, window) > perIp;
            if (phone != null && hit(c, "phone:" + SecretHash.tokenHash(phone), now, window) > perPhone) {
                over = true;
            }
            if (ThreadLocalRandom.current().nextInt(100) == 0) {
                Sql.update(c, "DELETE FROM auth_rate_limit WHERE window_start < ?", now.minus(Duration.ofDays(1)));
            }
            if (over) {
                LOG.infof("sign-in rate limit hit (phone %s)", Phones.mask(phone));
                throw new AuthFailure(429, "too_many_attempts");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("rate limit failed", e);
        }
    }

    /**
     * Counts one add-salesperson call for {@code shopId}, before its PIN is hashed; 429
     * {@code too_many_attempts} once the shop is over {@link #staffPerShop} in {@link #staffWindow}.
     */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public void staffAdd(java.util.UUID shopId) {
        personAdd("staff:" + shopId);
    }

    /** The same for adding a viewer, counted per owner: a viewer belongs to all of the owner's shops. */
    @Transactional(dontRollbackOn = AuthFailure.class)
    public void viewerAdd(java.util.UUID ownerId) {
        personAdd("viewer:" + ownerId);
    }

    private void personAdd(String bucket) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            if (hit(c, bucket, now, staffWindow) > staffPerShop) {
                LOG.infof("add-person rate limit hit for %s", bucket);
                throw new AuthFailure(429, "too_many_attempts");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("rate limit failed", e);
        }
    }

    private int hit(Connection c, String bucket, Instant now, Duration window) throws SQLException {
        Instant expired = now.minus(window);
        return Sql.one(c, """
                INSERT INTO auth_rate_limit (bucket, window_start, hits) VALUES (?, ?, 1)
                ON CONFLICT (bucket) DO UPDATE SET
                  hits = CASE WHEN auth_rate_limit.window_start <= ? THEN 1 ELSE auth_rate_limit.hits + 1 END,
                  window_start = CASE WHEN auth_rate_limit.window_start <= ? THEN EXCLUDED.window_start
                                      ELSE auth_rate_limit.window_start END
                RETURNING hits""", rs -> rs.getInt(1), bucket, now, expired, expired);
    }
}
