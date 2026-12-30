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

    /**
     * {@code knownRoles} (optional, here, in {@link ChangePin} and in {@link RecoverOwnerPin}): the role
     * names this app can show.
     * Read only for a viewer, whom an older app would take for someone else; names the server does
     * not know are ignored.
     */
    public record Login(String phone, String pin, String deviceId, String deviceName, List<String> knownRoles) {
        @Override
        public String toString() {
            return "Login" + HIDDEN;
        }
    }

    public record ChangePin(String phone, String pin, String newPin, String deviceId, String deviceName,
            List<String> knownRoles) {
        @Override
        public String toString() {
            return "ChangePin" + HIDDEN;
        }
    }

    /** For an owner and a viewer; the name is from before there were viewers. */
    public record RecoverOwnerPin(String phone, String recoveryCode, String newPin, String deviceId,
            String deviceName, List<String> knownRoles) {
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

    /**
     * {@code deviceId} is accepted and ignored. {@code unlinkDevice} (default false) also takes the
     * person off this phone's list of sign-ins, for a sign-in the app refused.
     */
    public record LogoutRequest(String refreshToken, String deviceId, Boolean unlinkDevice) {
        @Override
        public String toString() {
            return "LogoutRequest" + HIDDEN;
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

    /** {@code seesProfit}: whether the viewer sees costs and profit; true when left out. */
    public record NewViewer(String name, String phone, String tempPin, Boolean seesProfit) {
        @Override
        public String toString() {
            return "NewViewer" + HIDDEN;
        }
    }

    /** Owner: whether a viewer sees costs and profit. */
    public record SeesProfit(Boolean seesProfit) {
    }

    /**
     * An active viewer as the owner's list has it. {@code lastSeenAt}: his latest sign-in or refresh since
     * he was added, to about the 15 minutes an access token lives; null when he never signed in.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Viewer(String id, String name, String phone, boolean seesProfit, long addedAt, Long lastSeenAt) {
        @Override
        public String toString() {
            return "Viewer[id=" + id + "]";
        }
    }

    /**
     * Something the owner did with a viewer. {@code kind}: {@code added}, {@code added_again},
     * {@code profit_on}, {@code profit_off}, {@code pin_reset}, {@code phone_blocked},
     * {@code phone_removed} or {@code removed}. The names are as they were then.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ViewerEvent(String id, String viewerId, String viewerName, String kind, String byName, long at) {
        @Override
        public String toString() {
            return "ViewerEvent[id=" + id + ", viewerId=" + viewerId + ", kind=" + kind + "]";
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

    /**
     * Someone a record of the shop can name ({@code actorId}, {@code soldBy}). {@code removed}: not in
     * this shop now (taken off it, or moved to another shop). Never a phone number, a date or a PIN state.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Person(String id, String name, String role, boolean removed) {
        @Override
        public String toString() {
            return "Person[id=" + id + ", role=" + role + "]";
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

    /**
     * A shop the user may use now. The name is the one synced from the phones, else the registered
     * one. {@code phoneLetter} is this phone's letter in the shop, for receipt numbers: one or two
     * uppercase letters, A to Z then AA to ZZ; null for a viewer, who makes none.
     * {@code shopCode} is the shop's code for receipt numbers: 4 symbols of A to Z without I and O
     * and 2 to 9, given by the server, unique across shops and never changed.
     */
    public record Shop(String id, String name, String role, String phoneLetter, String shopCode) {
        Shop withPhoneLetter(String letter) {
            return new Shop(id, name, role, letter, shopCode);
        }

        Shop withShopCode(String code) {
            return new Shop(id, name, role, phoneLetter, code);
        }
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
     * {@code profitSwitchAt} only for a viewer: when the owner's switch for costs and profit last
     * changed (epoch ms), else when the viewer was added. Another time than before means that records
     * pulled in between may lack their costs, so the app loads its shops anew.
     * {@code capabilities} are what the person may do now (role AND plan), {@code limits} the
     * plan's limits that are set ({@code {}} for the pilot plan) and {@code planId} the plan of
     * the owner; {@code role} stays for older phones. {@code planCapabilities} are what the shop
     * owner's plan allows before the role is applied, the same list for the owner and every
     * salesperson: the app asks it what the shop may show, never what this person may do.
     * All read again on every refresh.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Session(String accessToken, long accessExpiresAt, String refreshToken, long refreshExpiresAt,
            String userId, String name, String role, List<String> capabilities, Map<String, Long> limits,
            List<String> planCapabilities, String planId, List<String> shopIds, List<Shop> shops, String deviceId,
            String recoveryCode, Boolean needsRecoveryCode, Long profitSwitchAt) {
        @Override
        public String toString() {
            return "Session[userId=" + userId + ", role=" + role + ", deviceId=" + deviceId + "]";
        }
    }

    /**
     * A device and the users of the caller's shops who signed in on it (latest first). {@code shared}:
     * switched to "several people sell on this phone" in one of the caller's shops; {@code sellerCount}:
     * people on its seller lists in the caller's shops (kept when shared is off). {@code signedInUserId}:
     * of those users, the one with the latest sign-in on the device; null when none. Sign-out does
     * not clear it.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Device(String id, String name, long registeredAt, Long lastSeenAt, Long revokedAt, boolean shared,
            int sellerCount, String signedInUserId, List<DeviceUser> users) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeviceUser(String userId, String userName, String role, long lastLoginAt) {
    }

    // ---------------------------------------------------------------- shared phone

    /** Owner: switch "several people sell on this phone" on or off for one phone in one shop. */
    public record SharedSetting(Boolean shared) {
    }

    /** Owner: put a salesperson of the shop on the phone's seller list. */
    public record NewSeller(String userId) {
    }

    /** Owner: set or reset a seller's PIN (4 digits). The server hashes it and keeps only the hash. */
    public record SellerPin(String pin) {
        @Override
        public String toString() {
            return "SellerPin" + HIDDEN;
        }
    }

    /** Owner's view of one phone in one shop: the setting and the seller list, never a hash. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SharedPhone(String deviceId, String shopId, boolean shared, List<OwnerSeller> sellers) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OwnerSeller(String userId, String name, boolean pinSet) {
    }

    /** Seller PIN hashing parameters ({@link SellerPins}), so the phone can check a PIN offline. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PinHashing(String algorithm, int iterations, int saltBytes, int hashBytes, String encoding) {
        static final PinHashing CURRENT = new PinHashing(SellerPins.ALGORITHM, SellerPins.ITERATIONS,
                SellerPins.SALT_BYTES, SellerPins.HASH_BYTES, "base64");
    }

    /** What the phone itself reads: its setting, the hashing parameters and, when shared, its sellers. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PhoneSellers(String deviceId, String shopId, boolean shared, PinHashing pinHashing,
            List<PhoneSeller> sellers) {
        @Override
        public String toString() {
            return "PhoneSellers[deviceId=" + deviceId + ", shopId=" + shopId + ", shared=" + shared + "]";
        }
    }

    /** One seller as the phone gets it; {@code salt} and {@code hash} are null while no PIN is set. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PhoneSeller(String userId, String name, boolean pinSet, String salt, String hash, int pinVersion,
            int iterations) {
        @Override
        public String toString() {
            return "PhoneSeller[userId=" + userId + "]";
        }
    }

    /**
     * From the phone: a seller chose a new PIN; the new salt and hash it computed, and the
     * {@code pinVersion} it started from. No time: the server never trusts a phone clock.
     */
    public record ChangedSellerPin(String shopId, Integer baseVersion, String salt, String hash) {
        @Override
        public String toString() {
            return "ChangedSellerPin" + HIDDEN;
        }
    }

    /** After an accepted change from the phone: the seller's new PIN version. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SellerPinState(String userId, int pinVersion) {
    }

    /**
     * Result of a device revoke: the caller's users whose sessions on it ended, and whether the
     * device itself is now blocked (only when no user of another shop is linked to it).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DeviceRevoke(List<String> endedSessionsFor, boolean deviceBlocked) {
    }
}
