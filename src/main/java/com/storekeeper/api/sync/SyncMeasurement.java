package com.storekeeper.api.sync;

import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/** Counts HTTP entity bytes at Vert.x, including error responses, without copying sync payloads. */
@ApplicationScoped
public class SyncMeasurement {
    static final String CATEGORY = "storekeeper.sync.measurement";
    private static final Logger LOG = Logger.getLogger(CATEGORY);

    static final class Counts {
        UUID shopId;
        int recordsIn;
        int recordsOut;
        boolean restore;
    }

    void register(@Observes Filters filters) {
        filters.register(ctx -> {
            String path = ctx.normalizedPath();
            if (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            HttpMethod method = ctx.request().method();
            if ((method == HttpMethod.POST && path.equals("/v1/sync/push"))
                    || (method == HttpMethod.GET && path.equals("/v1/sync/pull"))) {
                forCall(ctx, path);
            }
            ctx.next();
        }, Integer.MAX_VALUE);
    }

    static Counts forCall(RoutingContext ctx, String endpoint) {
        Counts existing = ctx.get(CATEGORY);
        if (existing != null) {
            return existing;
        }
        long start = System.nanoTime();
        Counts counts = new Counts();
        ctx.put(CATEGORY, counts);
        Context eventLoop = Vertx.currentContext();
        // HTTP/2 enqueues worker-thread writes on the connection event loop. Read its counter
        // after that queued write, including when a blocking REST resource finished the response.
        ctx.addEndHandler(done -> eventLoop.runOnContext(ignored -> LOG.info(new JsonObject()
                .put("event", "sync_call")
                .put("endpoint", endpoint)
                .put("shopId", counts.shopId == null ? null : counts.shopId.toString())
                .put("recordsIn", counts.recordsIn)
                .put("recordsOut", counts.recordsOut)
                .put("requestBytes", ctx.request().bytesRead())
                .put("responseBytes", ctx.response().bytesWritten())
                .put("milliseconds", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                .put("restore", counts.restore)
                .put("status", ctx.response().getStatusCode()).encode())));
        return counts;
    }
}
