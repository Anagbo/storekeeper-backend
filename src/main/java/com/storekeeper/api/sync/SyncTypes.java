package com.storekeeper.api.sync;

import java.util.Set;

/**
 * The only list of event types and thing kinds the server accepts
 * (target-data-model.md sections 3, 6 and 12). Anything else is rejected on push.
 */
public final class SyncTypes {

    public static final Set<String> EVENT_TYPES =
            Set.of("transaction", "payment", "reminder", "signature", "stockEvent", "attentionAck");

    public static final Set<String> THING_KINDS =
            Set.of("product", "customer", "supplier", "debt", "shop", PriceLevels.LEVEL, PriceLevels.ITEM_PRICE);

    private SyncTypes() {
    }

    public static boolean isEventType(String type) {
        return type != null && EVENT_TYPES.contains(type);
    }

    public static boolean isThingKind(String kind) {
        return kind != null && THING_KINDS.contains(kind);
    }
}
