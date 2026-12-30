package com.storekeeper.api.auth;

import com.storekeeper.api.access.Role;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * A refused sign-in action, sent as {@code {"error": code}}. Sign-in services are
 * {@code @Transactional(dontRollbackOn = AuthFailure.class)}, so counters and
 * revocations written before the failure are kept.
 */
public class AuthFailure extends WebApplicationException {

    /** Unknown phone, wrong PIN, locked or disabled user: always the same answer. */
    public static final String INVALID_CREDENTIALS = "invalid_credentials";

    /** The owner removed or blocked the phone (403). */
    public static final String DEVICE_REVOKED = "device_revoked";

    /** The person was removed from the shop and belongs to none now (403). */
    public static final String REMOVED_FROM_SHOP = "removed_from_shop";

    /** The person now belongs to another shop of the same owner (403, with {@code toShopId}, {@code toShopName}). */
    public static final String MOVED_SHOP = "moved_shop";

    /** The PIN is right but temporary: the person must choose their own (403, at sign-in with {@code role}). */
    public static final String PIN_CHANGE_REQUIRED = "pin_change_required";

    /** A viewer signs in with an app that does not know the role (403): the app must be updated. */
    public static final String APP_UPDATE_REQUIRED = "app_update_required";

    public AuthFailure(int status, String code) {
        this(status, code, Map.of("error", code));
    }

    private AuthFailure(int status, String code, Map<String, Object> body) {
        super(code, Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build());
    }

    /** 403 {@code device_revoked}, with a message the phone may show. */
    public static AuthFailure deviceRevoked() {
        return new AuthFailure(403, DEVICE_REVOKED, Map.of("error", DEVICE_REVOKED,
                "message", "This phone was removed or blocked by the shop owner."));
    }

    /** 403 {@code removed_from_shop}, with a message the phone may show. */
    public static AuthFailure removedFromShop() {
        return new AuthFailure(403, REMOVED_FROM_SHOP, Map.of("error", REMOVED_FROM_SHOP,
                "message", "You were removed from this shop by the owner."));
    }

    /** {@link #deviceRevoked()} for a viewer: also who did it and when (epoch ms). */
    static AuthFailure deviceRevoked(String byName, long at) {
        return new AuthFailure(403, DEVICE_REVOKED, Map.of("error", DEVICE_REVOKED,
                "message", "This phone was removed or blocked by the shop owner.", "byName", byName, "at", at));
    }

    /** {@link #removedFromShop()} for a viewer: also who did it and when (epoch ms). */
    static AuthFailure removedFromShop(String removedByName, long removedAt) {
        return new AuthFailure(403, REMOVED_FROM_SHOP, Map.of("error", REMOVED_FROM_SHOP,
                "message", "You were removed from this shop by the owner.",
                "removedByName", removedByName, "removedAt", removedAt));
    }

    /** 403 {@code moved_shop}: the shop the person belongs to now, with a message the phone may show. */
    public static AuthFailure movedShop(String toShopId, String toShopName) {
        return new AuthFailure(403, MOVED_SHOP, Map.of("error", MOVED_SHOP,
                "message", "The owner moved you to another shop.",
                "toShopId", toShopId, "toShopName", toShopName));
    }

    /**
     * 403 {@code pin_change_required} at sign-in, with the account's role as the session reply writes
     * it. Only after a correct PIN: before that it would tell a stranger who has an account.
     */
    public static AuthFailure pinChangeRequired(Role role) {
        return new AuthFailure(403, PIN_CHANGE_REQUIRED, Map.of("error", PIN_CHANGE_REQUIRED, "role", role.claim()));
    }

    /**
     * 403 {@code app_update_required}: the PIN is right, but the app did not say it knows the person's
     * role. Only after a correct PIN, for the same reason as {@link #pinChangeRequired}.
     */
    public static AuthFailure appUpdateRequired() {
        return new AuthFailure(403, APP_UPDATE_REQUIRED);
    }

    public static AuthFailure invalidCredentials() {
        return new AuthFailure(401, INVALID_CREDENTIALS);
    }

    public static AuthFailure invalidRefresh() {
        return new AuthFailure(401, "invalid_refresh");
    }

    public static AuthFailure invalid(String what) {
        return new AuthFailure(400, "invalid_" + what);
    }
}
