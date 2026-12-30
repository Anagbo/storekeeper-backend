package com.storekeeper.api.access;

import jakarta.ws.rs.ForbiddenException;
import java.util.Optional;
import java.util.UUID;

/**
 * Where the current {@link Caller} comes from: the bearer access token
 * ({@link JwtCallerSource}) issued by sign-in and refresh.
 */
public interface CallerSource {

    /** The caller of the current request; throws 401 if it cannot be established. */
    Caller current();

    /**
     * The role in the request's token, for {@link ViewOnly}, which also runs before the endpoints that
     * need no token. Empty without a token or with a role this server does not know: never a refusal.
     */
    Optional<Role> tokenRole();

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

    /** The caller, if they see {@code shopId} whole, as its owner or a viewer; otherwise 403. */
    default Caller requireOwnerOrViewerOf(UUID shopId) {
        Caller caller = requireShop(shopId);
        boolean seesAll = switch (caller.role()) {
            case OWNER, VIEWER -> true;
            case SALESPERSON -> false;
        };
        if (!seesAll) {
            throw new ForbiddenException("owner or viewer only");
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
