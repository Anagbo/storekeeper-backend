package com.storekeeper.api.access;

import java.util.Optional;

public enum Role {
    OWNER("owner"),
    SALESPERSON("salesperson"),
    /** "Owner (view only)" in the app: sees the shops of an account like its owner and changes nothing. */
    VIEWER("viewer");

    private final String claim;

    Role(String claim) {
        this.claim = claim;
    }

    public String claim() {
        return claim;
    }

    public static Optional<Role> fromClaim(String value) {
        for (Role r : values()) {
            if (r.claim.equals(value)) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }
}
