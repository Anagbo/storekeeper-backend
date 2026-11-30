package com.storekeeper.api.access;

import java.util.Set;
import java.util.UUID;

/**
 * Who is calling: the user, their role, the shops they may read and write, and the
 * device the token was issued to. All from the access token, which is at most 15
 * minutes old; memberships are read again at every sign-in and refresh.
 */
public record Caller(UUID userId, Role role, Set<UUID> shopIds, UUID deviceId) {

    public Caller {
        shopIds = Set.copyOf(shopIds);
    }

    public boolean mayAccess(UUID shopId) {
        return shopId != null && shopIds.contains(shopId);
    }

    public boolean isOwner() {
        return role == Role.OWNER;
    }
}
