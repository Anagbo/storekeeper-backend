package com.storekeeper.api.access;

import jakarta.ws.rs.ForbiddenException;
import java.util.UUID;

/**
 * Where the current {@link Caller} comes from. Today a bearer JWT
 * ({@link JwtCallerSource}); real login and refresh tokens replace the implementation
 * later without touching the sync code.
 */
public interface CallerSource {

    /** The caller of the current request; throws 401 if it cannot be established. */
    Caller current();

    /** The caller, if they may access {@code shopId}; otherwise 403. */
    default Caller requireShop(UUID shopId) {
        Caller caller = current();
        if (!caller.mayAccess(shopId)) {
            throw new ForbiddenException("shop not allowed");
        }
        return caller;
    }

    /** The caller, if they signed in as owner; otherwise 403. */
    default Caller requireOwner() {
        Caller caller = current();
        if (!caller.isOwner()) {
            throw new ForbiddenException("owner only");
        }
        return caller;
    }

    /** The caller, if they are the owner of {@code shopId}; otherwise 403. */
    default Caller requireOwnerOf(UUID shopId) {
        Caller caller = requireOwner();
        if (!caller.mayAccess(shopId)) {
            throw new ForbiddenException("shop not allowed");
        }
        return caller;
    }
}
