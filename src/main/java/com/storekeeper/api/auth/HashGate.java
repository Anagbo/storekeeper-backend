package com.storekeeper.api.auth;

import com.storekeeper.api.Busy;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * At most {@code AUTH_HASH_CONCURRENCY} sign-in flows that hash a PIN or recovery code run at once on
 * this instance (audit S-3). Each 600,000-iteration hash takes the CPU for a while, and sign-in checks
 * it while holding a database connection, so without a cap a few sign-ins at once would take every
 * connection of the small pool. A flow takes its permit before its first database call; a flow that
 * gets none within {@code AUTH_HASH_WAIT} is answered 503 {@code busy} and touches nothing.
 */
@ApplicationScoped
public class HashGate {

    private static final Logger LOG = Logger.getLogger(HashGate.class);
    private static final long LOG_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);

    @ConfigProperty(name = "auth.hash.concurrency", defaultValue = "2")
    int concurrency;

    @ConfigProperty(name = "auth.hash.wait", defaultValue = "PT2S")
    Duration wait;

    @Inject
    MeterRegistry metrics;

    private Semaphore permits;
    private final AtomicLong refusedSinceLog = new AtomicLong();
    private final AtomicLong lastLogged = new AtomicLong(System.nanoTime() - LOG_EVERY_NANOS);

    /** A permit, given back by {@link #close()}. */
    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    @PostConstruct
    void init() {
        permits = new Semaphore(Math.max(1, concurrency), true);
    }

    /** Waits up to {@link #wait} for a permit; 503 {@code busy} when none came free. */
    public Permit enter() {
        boolean got;
        try {
            got = permits.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            got = false;
        }
        if (!got) {
            refused();
            throw new Busy();
        }
        return permits::release;
    }

    private void refused() {
        metrics.counter("auth.hash.busy").increment();
        long count = refusedSinceLog.incrementAndGet();
        long now = System.nanoTime();
        long last = lastLogged.get();
        if (now - last >= LOG_EVERY_NANOS && lastLogged.compareAndSet(last, now)) {
            refusedSinceLog.addAndGet(-count);
            LOG.warnf("sign-in answered busy %d times in the last minute or so: %d PIN hashes at once is the limit",
                    count, Math.max(1, concurrency));
        }
    }
}
