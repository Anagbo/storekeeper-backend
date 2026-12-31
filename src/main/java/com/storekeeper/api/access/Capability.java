package com.storekeeper.api.access;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What a person may do. The server decides and enforces; the app only asks {@code can(name)}.
 * The wire name is the lower-case constant name ({@code SELL} is {@code sell}). The list and the
 * role table are in contract/README.md ("Capabilities"); which record kind needs which
 * capability is in {@code RolePermissions}.
 */
public enum Capability {
    SELL,
    TAKE_DEBT_PAYMENT,
    VIEW_TODAY,
    VIEW_TODAY_SPENT,
    VIEW_OWED,
    MANAGE_CUSTOMERS,
    DELETE_RECORDS,
    ADD_MANUAL_DEBT,
    CORRECT_DEBTS,
    VIEW_ITEMS,
    EDIT_ITEMS,
    SET_COSTS,
    RECEIVE_STOCK,
    COUNT_STOCK,
    RECORD_EXPENSES,
    VIEW_SUPPLIERS,
    VIEW_REPORTS,
    VIEW_PROFIT,
    MANAGE_STAFF,
    MANAGE_SHOPS,
    CHANGE_SHOP_SETTINGS,
    ACKNOWLEDGE_ATTENTION,
    /** Change the app's colour look. No pushed record needs it: the look is cosmetic and the app asks. */
    CHOOSE_PALETTE,
    /** Change the look of exported reports. As {@link #CHOOSE_PALETTE}, never a reason to refuse a record. */
    CHOOSE_EXPORT_LOOK,
    /** Issue an invoice for a credit sale. No pushed record needs it, an {@code invoice_no} included: the app asks. */
    INVOICES,
    /** Add, rename and archive price levels, and set an item's price at a level. */
    MANAGE_PRICE_LEVELS,
    /**
     * Switch a sale's price level by hand. No pushed record needs it: a sale's level may come from the
     * customer, so the server cannot tell a hand switch. The app asks.
     */
    CHANGE_SALE_PRICE_LEVEL,
    /** See the figures of every shop of the account together. The app asks. */
    VIEW_ALL_SHOPS,
    /** See what was changed or undone, and by whom. Read by {@code GET /v1/shops/{shopId}/changes}; else the app asks. */
    VIEW_CHANGES,
    /** Add and remove a {@link Role#VIEWER}. */
    MANAGE_VIEWERS,
    /**
     * Load many items or arrivals from a file. No pushed record needs it: an uploaded record is an
     * ordinary one, so the server cannot tell it. The app asks.
     */
    UPLOAD_STOCK,
    /**
     * Record a return: a transaction of type {@code return}. Whether salespersons are offered it is a shop
     * setting the app reads; a role set cannot depend on it, so the server takes their return.
     */
    RECORD_RETURNS,
    /** Undo a return: a transaction of type {@code return_undo}. */
    UNDO_RETURNS;

    /**
     * What a salesperson may do: what they could push before capabilities existed, {@link #INVOICES} and
     * {@link #RECORD_RETURNS}.
     */
    public static final Set<Capability> SALESPERSON = Set.copyOf(EnumSet.of(SELL, TAKE_DEBT_PAYMENT, VIEW_TODAY,
            VIEW_OWED, MANAGE_CUSTOMERS, VIEW_ITEMS, RECEIVE_STOCK, INVOICES, RECORD_RETURNS));

    /**
     * What a viewer may do: see. Not enough on its own to keep them from writing ({@link #VIEW_OWED}
     * covers a reminder), so every change of theirs is refused as a whole ({@link ViewOnly}).
     */
    public static final Set<Capability> VIEWER = Set.copyOf(EnumSet.of(VIEW_TODAY, VIEW_TODAY_SPENT, VIEW_OWED,
            VIEW_ITEMS, VIEW_SUPPLIERS, VIEW_REPORTS, VIEW_PROFIT, VIEW_ALL_SHOPS, VIEW_CHANGES));

    /** Never removed by a plan: a lapsed plan can limit many things, never selling, debt payments or managing staff. */
    public static final Set<Capability> NEVER_REMOVED = Set.copyOf(EnumSet.of(SELL, TAKE_DEBT_PAYMENT, MANAGE_STAFF));

    private static final Map<String, Capability> BY_NAME =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(Capability::wireName, Function.identity()));

    /** The name the app and the plan data use, such as {@code take_debt_payment}. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The capability with this wire name; empty for an unknown name (an unknown capability is a no). */
    public static Optional<Capability> fromWireName(String name) {
        return Optional.ofNullable(name == null ? null : BY_NAME.get(name));
    }

    /**
     * The role table: an owner has every capability, a salesperson {@link #SALESPERSON}, a viewer
     * {@link #VIEWER}. No default branch, on purpose: a new role does not compile until it is decided here.
     */
    public static Set<Capability> forRole(Role role) {
        return switch (role) {
            case OWNER -> Set.copyOf(EnumSet.allOf(Capability.class));
            case SALESPERSON -> SALESPERSON;
            case VIEWER -> VIEWER;
        };
    }
}
