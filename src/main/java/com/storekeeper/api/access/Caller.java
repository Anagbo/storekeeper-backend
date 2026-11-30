package com.storekeeper.api.access;

import java.util.Set;
import java.util.UUID;

/** Who is calling: the user, their role and the shops they may read and write. */
public record Caller(UUID userId, Role role, Set<UUID> shopIds) {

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
