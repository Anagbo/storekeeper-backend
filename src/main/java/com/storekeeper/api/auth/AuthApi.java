package com.storekeeper.api.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * Request and response bodies of the sign-in endpoints. Times are epoch ms.
 * Every record that carries a PIN, code or token hides it from {@code toString}.
 */
public final class AuthApi {

    private static final String HIDDEN = "[secrets hidden]";

    private AuthApi() {
    }

    /** {@code userId} is the id the phone already puts on its records as {@code actorId}. */
    public record RegisterShop(String phone, String pin, String name, String userId, String shopId, String shopName,
            String country, String deviceId, String deviceName) {
        @Override
        public String toString() {
            return "RegisterShop" + HIDDEN;
        }
    }

    public record Login(String phone, String pin, String deviceId, String deviceName) {
        @Override
        public String toString() {
            return "Login" + HIDDEN;
        }
    }

    public record ChangePin(String phone, String pin, String newPin, String deviceId, String deviceName) {
        @Override
        public String toString() {
            return "ChangePin" + HIDDEN;
        }
    }

    public record RecoverOwnerPin(String phone, String recoveryCode, String newPin, String deviceId,
            String deviceName) {
        @Override
        public String toString() {
            return "RecoverOwnerPin" + HIDDEN;
        }
    }

    /** {@code deviceId} is optional; without it a reused token never gets the grace window. */
    public record RefreshRequest(String refreshToken, String deviceId) {
        @Override
        public String toString() {
            return "RefreshRequest" + HIDDEN;
        }
    }

    public record NewShop(String shopId, String shopName, String country) {
    }

    public record NewStaff(String name, String phone, String tempPin) {
        @Override
        public String toString() {
            return "NewStaff" + HIDDEN;
        }
    }

    public record ResetPin(String tempPin) {
        @Override
        public String toString() {
            return "ResetPin" + HIDDEN;
        }
    }

    public record MoveStaff(String toShopId) {
    }

    /** A user of a shop, the owner included, and the devices they signed in on (latest first). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Staff(String userId, String name, String phone, String role, List<StaffDevice> devices) {
        @Override
        public String toString() {
            return "Staff[userId=" + userId + ", role=" + role + "]";
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record StaffDevice(String id, String name, Long lastSeenAt, Long revokedAt) {
    }

    public record NewRecoveryCode(String pin) {
        @Override
        public String toString() {
            return "NewRecoveryCode" + HIDDEN;
        }
    }

    /** The new owner recovery code: show it once. */
    public record RecoveryCode(String recoveryCode) {
        @Override
        public String toString() {
            return "RecoveryCode" + HIDDEN;
        }
    }

    /** A shop the user may use now. The name is the one synced from the phones, else the registered one. */
    public record Shop(String id, String name, String role) {
    }

    /** A shop was added: an access token that already covers it (the refresh token stays as it is). */
    public record ShopAdded(String shopId, String accessToken, long accessExpiresAt, List<String> shopIds,
            List<Shop> shops) {
        @Override
        public String toString() {
            return "ShopAdded[shopId=" + shopId + "]";
        }
    }

    /**
     * Tokens for one device. {@code name} is the account's display name.
     * {@code recoveryCode} only after registration and recovery: show it once.
     * {@code needsRecoveryCode} only for an owner: true when they have no usable code (after a
     * support reset), so the app prompts them to make one.
     * {@code capabilities} are what the person may do now (role AND plan), {@code limits} the
     * plan's limits that are set ({@code {}} for the pilot plan) and {@code planId} the plan of
     * the owner; {@code role} stays for older phones. All read again on every refresh.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Session(String accessToken, long accessExpiresAt, String refreshToken, long refreshExpiresAt,
            String userId, String name, String role, List<String> capabilities, Map<String, Long> limits,
            String planId, List<String> shopIds, List<Shop> shops, String deviceId,
            String recoveryCode,
            Boolean needsRecoveryCode) {
        @Override
        public String toString() {
            return "Session[userId=" + userId + ", role=" + role + ", deviceId=" + deviceId + "]";
        }
    }

    /** A device and the users of the caller's shops who signed in on it (latest first). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Device(String id, String name, long registeredAt, Long lastSeenAt, Long revokedAt,
            List<DeviceUser> users) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeviceUser(String userId, String userName, String role, long lastLoginAt) {
    }

    /**
     * Result of a device revoke: the caller's users whose sessions on it ended, and whether the
     * device itself is now blocked (only when no user of another shop is linked to it).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeviceRevoke(List<String> endedSessionsFor, boolean deviceBlocked) {
    }
}
