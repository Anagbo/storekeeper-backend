package com.storekeeper.api.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Caller;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Parses and checks one pushed record. Wire format: contract/README.md.
 * Times are epoch milliseconds in device time (JSON integers), for example {@code 1764489600000}.
 */
public final class PushRecords {

    /** A device clock may be ahead by at most this much. */
    public static final Duration MAX_CLOCK_AHEAD = Duration.ofDays(1);

    /**
     * A thing change's {@code at} is stored as at most this far ahead of the server clock: the
     * record is kept (up to {@link #MAX_CLOCK_AHEAD}) but a phone with a fast clock cannot
     * make its values beat every later real edit.
     */
    public static final Duration MERGE_CLOCK_AHEAD = Duration.ofMinutes(2);

    /**
     * Times before 2020-01-01 are invalid: they are almost always seconds sent as
     * milliseconds. It also keeps every time a JSON long, so stored and pushed values compare equal.
     */
    public static final long MIN_TIME_MS = 1_577_836_800_000L;

    /** Thing envelope keys that are never stored as fields (the server works them out). */
    private static final List<String> THING_ENVELOPE_KEYS = List.of("id", "shopId", "kind", "updatedAt");

    /** Thing fields holding a time: epoch ms or null, not ahead of the server. */
    static final List<String> THING_TIME_FIELDS = List.of("createdAt", ThingMerge.DELETED_AT, "planStartedAt");

    private static final Map<String, Set<String>> EVENT_TEXT_FIELDS = Map.of(
            "transaction", Set.of("customer_name", "customer_phone", "note"),
            "payment", Set.of("customer_name"));
    private static final Map<String, Set<String>> THING_TEXT_FIELDS = Map.of(
            "customer", Set.of("name", "phone"),
            "debt", Set.of("customerName", "phone"),
            "product", Set.of("name"),
            "supplier", Set.of("name"));
    private static final Set<String> LINE_TEXT_FIELDS = Set.of("name");

    /**
     * The shop's optional receipt details (rules_global.receipt_identity), with their longest
     * length in characters after trimming. Typed by the owner in Settings; the phone number is
     * kept as typed text, with no country rule.
     */
    public static final Map<String, Integer> SHOP_DETAIL_LIMITS = Map.of("address", 80, "phone", 20);

    /** The shop's optional looks: a short key each, such as {@code mint}. The server does not know the keys. */
    public static final List<String> SHOP_LOOK_FIELDS = List.of("appPalette", "exportLook");

    /** The longest look key, in characters. */
    public static final int MAX_LOOK_LENGTH = 32;

    public static final String INVALID = "invalid";
    public static final String SHOP_NOT_ALLOWED = "shop_not_allowed";
    public static final String SHOP_MISMATCH = "shop_mismatch";
    public static final String UNKNOWN_TYPE = "unknown_type";
    public static final String UNKNOWN_KIND = "unknown_kind";
    public static final String FUTURE_TIME = "future_time";
    public static final String NON_INTEGER_MONEY = "non_integer_money";
    public static final String CONFLICT = "conflict";
    public static final String INVALID_QUANTITY = "invalid_quantity";
    public static final String INVALID_ACTOR = "invalid_actor";

    /** {@code soldBy} is a stranger: not the actor and never on this phone's seller list in this shop. */
    public static final String INVALID_SOLD_BY = "invalid_soldBy";

    /** Transaction types that may carry {@code soldBy}; a {@code payment} event may too. */
    public static final Set<String> SOLD_BY_TRANSACTIONS = Set.of("sale", "installment_sale", "installment_addon",
            "income", "return", "return_undo");

    /** The transaction type of a return of sold lines; never a reversal. */
    public static final String RETURN = "return";

    /** The transaction type that undoes a return; never a reversal either. */
    public static final String RETURN_UNDO = "return_undo";

    /** True for a return and for the undo of one. */
    static boolean isReturnKind(String type, JsonNode payload) {
        String kind = payload.path("type").asText();
        return type.equals("transaction") && (kind.equals(RETURN) || kind.equals(RETURN_UNDO));
    }

    /** The largest quantity of one item line, in thousandths of its unit. */
    public static final long MAX_QUANTITY_MILLI = 1_000_000_000L;

    /** {@code soldBy} is null when the record names no seller (the signed-in account sold). */
    public record Event(UUID id, UUID shopId, UUID deviceId, UUID actorId, UUID soldBy, String type, int v,
            long createdAt, UUID reversalOf, ObjectNode payload) {
    }

    public record Thing(UUID id, UUID shopId, String kind, String deviceId, long at, ObjectNode changes) {
    }

    /** Either a parsed record or the reason it was rejected; {@code id} is the raw id for the response. */
    public record Checked<T>(String id, T record, String reason) {
        boolean ok() {
            return reason == null;
        }
    }

    static final class Rejected extends RuntimeException {
        final String reason;

        Rejected(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }

    private PushRecords() {
    }

    public static Checked<Event> event(JsonNode n, UUID batchShop, Caller caller, Instant now) {
        return event(n, batchShop, caller, now, false);
    }

    /**
     * With {@code restore} (the owner's restore push, checked by the caller) the {@code actorId}
     * may be any well-formed id and is kept as sent; every other check is the same.
     */
    public static Checked<Event> event(JsonNode n, UUID batchShop, Caller caller, Instant now, boolean restore) {
        String rawId = n.path("id").asText(null);
        try {
            UUID id = uuid(n, "id");
            UUID shopId = shop(n, batchShop, caller);
            UUID deviceId = uuid(n, "deviceId");
            UUID actorId = actor(n, caller, restore);
            String type = text(n, "type");
            if (!SyncTypes.isEventType(type)) {
                throw new Rejected(UNKNOWN_TYPE);
            }
            JsonNode v = n.get("v");
            if (v == null || !v.canConvertToInt() || !v.isIntegralNumber() || v.asInt() < 1 || v.asInt() > Short.MAX_VALUE) {
                throw new Rejected(INVALID);
            }
            long createdAt = notAhead(epochMs(n.get("createdAt")), now);
            JsonNode rev = n.get("reversalOf");
            UUID reversalOf = rev == null || rev.isNull() ? null : uuid(n, "reversalOf");
            JsonNode payload = n.get("payload");
            if (payload == null || !payload.isObject()) {
                throw new Rejected(INVALID);
            }
            checkMoney(payload);
            checkText(payload, EVENT_TEXT_FIELDS.getOrDefault(type, Set.of()));
            if (type.equals("transaction")) {
                checkSaleLines(payload);
                checkSaleLevels(payload);
                checkDocumentNumber(payload, RECEIPT_NO);
                checkDocumentNumber(payload, INVOICE_NO);
            }
            if (type.equals("signature")) {
                checkSignature(payload);
            }
            if (isReturnKind(type, payload)) {
                checkReturnKind(reversalOf, (ObjectNode) payload);
            }
            if (!RolePermissions.mayPushEvent(caller.role(), type, reversalOf, (ObjectNode) payload)) {
                throw new Rejected(RolePermissions.OWNER_ONLY);
            }
            UUID soldBy = soldBy(n, type, payload);
            return new Checked<>(rawId, new Event(id, shopId, deviceId, actorId, soldBy, type, v.asInt(), createdAt,
                    reversalOf, (ObjectNode) payload), null);
        } catch (Rejected r) {
            return new Checked<>(rawId, null, r.reason);
        }
    }

    public static Checked<Thing> thing(JsonNode n, UUID batchShop, Caller caller, Instant now) {
        return thing(n, batchShop, caller, now, false);
    }

    /** As {@link #event(JsonNode, UUID, Caller, Instant, boolean)}: a restore takes any well-formed {@code actorId}. */
    public static Checked<Thing> thing(JsonNode n, UUID batchShop, Caller caller, Instant now, boolean restore) {
        String rawId = n.path("id").asText(null);
        try {
            UUID id = uuid(n, "id");
            UUID shopId = shop(n, batchShop, caller);
            String deviceId = uuid(n, "deviceId").toString();
            if (n.hasNonNull("actorId")) { // a thing change need not name who made it
                actor(n, caller, restore);
            }
            String kind = text(n, "kind");
            if (!SyncTypes.isThingKind(kind)) {
                throw new Rejected(UNKNOWN_KIND);
            }
            // A shop thing is the shop's own record, keyed by the shop id; one with another id would
            // collide with another shop's record, because thing ids are unique across shops (audit S-9).
            if (kind.equals("shop") && !id.equals(batchShop)) {
                throw new Rejected(INVALID);
            }
            // Orders the field-by-field merge, so a wrong clock must not win for good (audit S-8).
            long at = Math.min(notAhead(epochMs(n.get("at")), now), now.plus(MERGE_CLOCK_AHEAD).toEpochMilli());
            JsonNode changes = n.get("changes");
            if (changes == null || !changes.isObject()) {
                throw new Rejected(INVALID);
            }
            ObjectNode c = ((ObjectNode) changes).deepCopy();
            c.remove(THING_ENVELOPE_KEYS);
            for (String timeField : THING_TIME_FIELDS) {
                JsonNode t = c.get(timeField);
                if (t != null && !t.isNull()) {
                    notAhead(epochMs(t), now);
                }
            }
            checkMoney(c);
            checkText(c, THING_TEXT_FIELDS.getOrDefault(kind, Set.of()));
            if (kind.equals("shop")) {
                tidyShopDetails(c);
                checkShopLooks(c);
            }
            switch (kind) {
                case PriceLevels.LEVEL -> tidyPriceLevel(c, now);
                case PriceLevels.ITEM_PRICE -> tidyItemPrice(c);
                case "customer" -> tidyCustomerLevels(c);
                default -> { }
            }
            if (!RolePermissions.mayPushThing(caller.role(), kind, c)) {
                throw new Rejected(RolePermissions.OWNER_ONLY);
            }
            return new Checked<>(rawId, new Thing(id, shopId, kind, deviceId, at, c), null);
        } catch (Rejected r) {
            return new Checked<>(rawId, null, r.reason);
        }
    }

    /**
     * Rejects U+0000 in any key or string (PostgreSQL cannot store it) and objects or arrays in
     * known text fields. The text field list applies to the immediate object only. The NUL check
     * also covers nested values and decoded {@code items_json} lines.
     */
    private static void checkText(JsonNode node, Set<String> textFields) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String field = e.getKey();
                JsonNode value = e.getValue();
                if (field.indexOf('\0') >= 0 || textFields.contains(field) && value.isContainerNode()) {
                    throw new Rejected(INVALID);
                }
                if (field.equals(ITEMS_JSON) && value.isTextual()) {
                    for (JsonNode line : lines(value)) {
                        checkText(line, LINE_TEXT_FIELDS);
                    }
                }
                checkText(value, Set.of());
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                checkText(v, Set.of());
            }
        } else if (node.isTextual() && node.asText().indexOf('\0') >= 0) {
            throw new Rejected(INVALID);
        }
    }

    /** A transaction's receipt number, given by the phone when the sale is saved; older sales have none. */
    public static final String RECEIPT_NO = "receipt_no";

    /** A credit sale's invoice number, given by the phone when the sale is saved; every other sale has none. */
    public static final String INVOICE_NO = "invoice_no";

    private static final java.util.regex.Pattern DOCUMENT_NO_TEXT = java.util.regex.Pattern.compile("[A-Za-z0-9-]{1,24}");

    /**
     * {@code receipt_no} or {@code invoice_no} is absent, null, or 1 to 24 letters, digits and dashes;
     * else {@code invalid}. Stored and returned as sent, to every role; it is not unique and plays no
     * part in the cost stamp. That an invoice number belongs to a credit sale is the app's rule.
     */
    static void checkDocumentNumber(JsonNode payload, String field) {
        JsonNode v = payload.get(field);
        if (v != null && !v.isNull() && !(v.isTextual() && DOCUMENT_NO_TEXT.matcher(v.asText()).matches())) {
            throw new Rejected(INVALID);
        }
    }

    /**
     * The shop's {@code address} and {@code phone}, in place: null stays null, text is trimmed and
     * an empty one becomes null. Anything but text or null, or text longer than its limit
     * ({@link #SHOP_DETAIL_LIMITS}), is {@code invalid}. Called after {@link #checkText}.
     */
    static void tidyShopDetails(ObjectNode changes) {
        for (Map.Entry<String, Integer> limit : SHOP_DETAIL_LIMITS.entrySet()) {
            JsonNode v = changes.get(limit.getKey());
            if (v == null || v.isNull()) {
                continue;
            }
            if (!v.isTextual()) {
                throw new Rejected(INVALID);
            }
            String text = v.asText().strip();
            if (text.codePointCount(0, text.length()) > limit.getValue()) {
                throw new Rejected(INVALID);
            }
            if (text.isEmpty()) {
                changes.putNull(limit.getKey());
            } else {
                changes.put(limit.getKey(), text);
            }
        }
    }

    /**
     * The shop's {@code appPalette} and {@code exportLook}: absent, null (clears it) or text of 1 to
     * {@link #MAX_LOOK_LENGTH} characters with no control character; else {@code invalid}. Stored as
     * sent. The plan is deliberately not checked: a look is cosmetic, the app hides one the plan does
     * not allow, and a refusal would refuse the whole shop change, a new shop name in it too.
     */
    static void checkShopLooks(JsonNode changes) {
        for (String field : SHOP_LOOK_FIELDS) {
            JsonNode v = changes.get(field);
            if (v == null || v.isNull()) {
                continue;
            }
            String text = v.isTextual() ? v.asText() : "";
            if (text.isEmpty() || text.codePointCount(0, text.length()) > MAX_LOOK_LENGTH
                    || text.codePoints().anyMatch(Character::isISOControl)) {
                throw new Rejected(INVALID);
            }
        }
    }

    /** The longest price level name, in characters after trimming. */
    public static final int MAX_LEVEL_NAME = 40;

    /**
     * A price level's own fields, in place: {@code name} is null (the base level's) or text, trimmed,
     * of 1 to {@link #MAX_LEVEL_NAME} characters with no control character; {@code isBase} is a
     * boolean; {@code sort} a whole number; {@code archivedAt} null or a time. Else {@code invalid}.
     * The rules between a shop's levels are checked against the database ({@link PriceLevels}).
     */
    static void tidyPriceLevel(ObjectNode changes, Instant now) {
        JsonNode name = changes.get(PriceLevels.NAME);
        if (name != null && !name.isNull()) {
            String text = name.isTextual() ? name.asText().strip() : "";
            if (text.isEmpty() || text.codePointCount(0, text.length()) > MAX_LEVEL_NAME
                    || name.asText().codePoints().anyMatch(Character::isISOControl)) {
                throw new Rejected(INVALID);
            }
            changes.put(PriceLevels.NAME, text);
        }
        JsonNode sort = changes.get("sort");
        if (changes.has(PriceLevels.IS_BASE) && !changes.get(PriceLevels.IS_BASE).isBoolean()
                || sort != null && !(sort.isIntegralNumber() && sort.canConvertToInt())) {
            throw new Rejected(INVALID);
        }
        if (changes.hasNonNull(PriceLevels.ARCHIVED_AT)) {
            notAhead(epochMs(changes.get(PriceLevels.ARCHIVED_AT)), now);
        }
    }

    /** An item price's own fields: two ids, never null, and a price of 0 or more. */
    static void tidyItemPrice(ObjectNode changes) {
        if (changes.has(PriceLevels.PRODUCT_ID)) {
            changes.put(PriceLevels.PRODUCT_ID, uuid(changes, PriceLevels.PRODUCT_ID).toString());
        }
        tidyLevelId(changes, false);
        JsonNode price = changes.get(PriceLevels.PRICE); // a whole number or null, by checkMoney
        if (price != null && (price.isNull() || price.asLong() < 0)) {
            throw new Rejected(INVALID);
        }
    }

    /**
     * A customer's {@code priceLevelId} (an id or null) and {@code allowedPriceLevelIds}: null, or an
     * array of at most {@link PriceLevels#MAX_ALLOWED_LEVELS} different ids, kept in their usual
     * lower case form; else {@code invalid}.
     */
    private static void tidyCustomerLevels(ObjectNode changes) {
        tidyLevelId(changes, true);
        JsonNode list = changes.get(PriceLevels.ALLOWED_LEVEL_IDS);
        if (list == null || list.isNull()) {
            return;
        }
        if (!list.isArray() || list.size() > PriceLevels.MAX_ALLOWED_LEVELS) {
            throw new Rejected(INVALID);
        }
        Set<UUID> ids = new LinkedHashSet<>();
        for (JsonNode v : list) {
            if (!v.isTextual() || !ids.add(uuidOf(v.asText()))) {
                throw new Rejected(INVALID);
            }
        }
        ArrayNode tidy = changes.putArray(PriceLevels.ALLOWED_LEVEL_IDS);
        ids.forEach(id -> tidy.add(id.toString()));
    }

    /** {@code priceLevelId}, when present, is an id (kept in its usual lower case form), or null where allowed. */
    private static void tidyLevelId(ObjectNode changes, boolean nullable) {
        JsonNode id = changes.get(PriceLevels.LEVEL_ID);
        if (id != null && !(nullable && id.isNull())) {
            changes.put(PriceLevels.LEVEL_ID, uuid(changes, PriceLevels.LEVEL_ID).toString());
        }
    }

    /**
     * A sale-type transaction's optional {@code priceLevelId}, and on each line {@code priceLevelId} and
     * {@code priceSource}: absent, null, or an id and one of {@link PriceLevels#SOURCES}. An older app
     * sends none of them. Whose levels they are is checked later. Called after {@link #checkMoney}.
     */
    static void checkSaleLevels(JsonNode payload) {
        if (!SALE_TRANSACTIONS.contains(payload.path("type").asText())) {
            return;
        }
        saleLevelIds(payload);
        if (payload.hasNonNull(ITEMS_JSON)) {
            for (JsonNode line : lines(payload.get(ITEMS_JSON))) {
                JsonNode source = line.get(PriceLevels.PRICE_SOURCE);
                if (source != null && !source.isNull()
                        && !(source.isTextual() && PriceLevels.SOURCES.contains(source.asText()))) {
                    throw new Rejected(INVALID);
                }
            }
        }
    }

    /** The price levels a sale-type transaction names, on itself and on its lines; empty for any other record. */
    static Set<UUID> saleLevelIds(JsonNode payload) {
        Set<UUID> ids = new HashSet<>();
        if (SALE_TRANSACTIONS.contains(payload.path("type").asText())) {
            if (payload.hasNonNull(PriceLevels.LEVEL_ID)) {
                ids.add(uuid(payload, PriceLevels.LEVEL_ID));
            }
            if (payload.hasNonNull(ITEMS_JSON)) {
                for (JsonNode line : lines(payload.get(ITEMS_JSON))) {
                    if (line.hasNonNull(PriceLevels.LEVEL_ID)) {
                        ids.add(uuid(line, PriceLevels.LEVEL_ID));
                    }
                }
            }
        }
        return ids;
    }

    /** The largest amount a money field may hold, either sign: 10^12 pesewas (10 billion cedis). */
    public static final long MAX_MONEY_PESEWAS = 1_000_000_000_000L;

    /** Transaction kinds that sell something: their lines never carry a negative price or total. */
    static final Set<String> SALE_TRANSACTIONS = Set.of("sale", "installment_sale", "installment_addon");

    /**
     * A sale-type transaction's lines (in {@code items_json}) may not have a negative
     * {@code total_amount} or {@code unitPricePesewas}: a refund is a reversal record, not a sale
     * line (audit S-15). Called after {@link #checkMoney}, so the lines are known to be readable.
     */
    static void checkSaleLines(JsonNode payload) {
        if (!SALE_TRANSACTIONS.contains(payload.path("type").asText())) {
            return;
        }
        JsonNode items = payload.get(ITEMS_JSON);
        if (items == null || items.isNull()) {
            return;
        }
        for (JsonNode line : lines(items)) {
            for (String field : List.of("total_amount", "unitPricePesewas")) {
                if (line.path(field).asLong() < 0) {
                    throw new Rejected(INVALID);
                }
            }
        }
    }

    /** A return's lines, a JSON string holding an array of line objects. */
    public static final String LINES_JSON = "lines_json";

    /** The most lines one return may name. */
    public static final int MAX_RETURN_LINES = 200;

    /** Where a returned item goes. */
    private static final Set<String> DESTINATIONS = Set.of("shelf", "damaged");

    /** How money is paid back. */
    private static final Set<String> PAID_BACK_METHODS = Set.of("cash", "momo");

    /** All the payload of a {@code return_undo} may hold. */
    private static final Set<String> RETURN_UNDO_FIELDS = Set.of("type", "returnId", "saleId");

    /**
     * The shape of a return or a return_undo. It looks at this record only, never at the sale or at
     * anything stored, and never at the clock or a setting: a return is money already paid out, so
     * the same record must get the same answer on a retry and in a restore. Business rules (too many
     * pieces, too old, the shop's switch) are the app's. Called after {@link #checkMoney}.
     */
    static void checkReturnKind(UUID reversalOf, ObjectNode payload) {
        if (RolePermissions.reverses(reversalOf, payload)) {
            throw new Rejected(INVALID);
        }
        rejectCosts(payload);
        uuid(payload, "saleId");
        if (payload.path("type").asText().equals(RETURN_UNDO)) {
            uuid(payload, "returnId");
            payload.fieldNames().forEachRemaining(field -> {
                if (!RETURN_UNDO_FIELDS.contains(field)) {
                    throw new Rejected(INVALID);
                }
            });
            return;
        }
        long refunds = 0;
        JsonNode lines = returnLines(payload.get(LINES_JSON));
        for (JsonNode line : lines) {
            refunds += checkReturnLine(line);
        }
        long offDebt = notNegative(payload, "offDebtPesewas");
        long paidBack = notNegative(payload, "paidBackPesewas");
        if (payload.has("amountPesewas")) {
            notNegative(payload, "amountPesewas"); // optional, and not compared with the two above
        }
        JsonNode method = payload.get("paidBackMethod");
        boolean noMethod = method == null || method.isNull();
        if (noMethod ? paidBack > 0 : !(method.isTextual() && PAID_BACK_METHODS.contains(method.asText()))) {
            throw new Rejected(INVALID);
        }
        if (offDebt > 0) {
            uuid(payload, "customerId");
            uuid(payload, "debtId");
        }
        JsonNode signed = payload.path("signedAmountPesewas");
        if (!signed.isIntegralNumber() || signed.asLong() != -offDebt || refunds != offDebt + paidBack) {
            throw new Rejected(INVALID);
        }
    }

    /** The lines of a return: 1 to {@link #MAX_RETURN_LINES} objects, their money and text checked as a sale's. */
    private static JsonNode returnLines(JsonNode linesJson) {
        if (linesJson == null || !linesJson.isTextual()) {
            throw new Rejected(INVALID);
        }
        JsonNode lines;
        try {
            lines = LINES.readTree(linesJson.asText());
        } catch (JsonProcessingException e) {
            throw new Rejected(INVALID);
        }
        if (lines == null || !lines.isArray() || lines.isEmpty() || lines.size() > MAX_RETURN_LINES) {
            throw new Rejected(INVALID);
        }
        for (JsonNode line : lines) {
            if (!line.isObject()) {
                throw new Rejected(INVALID);
            }
        }
        checkMoney(lines);
        checkText(lines, Set.of());
        rejectCosts(lines);
        return lines;
    }

    /** One line's shape; the money it refunds. An item line (with a {@code productId}) says where the item goes. */
    private static long checkReturnLine(JsonNode line) {
        JsonNode index = line.path("lineIndex");
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.asInt() < 0) {
            throw new Rejected(INVALID);
        }
        boolean item = line.hasNonNull("productId");
        if (item) {
            uuid(line, "productId");
        }
        JsonNode q = line.path("quantityMilli");
        if (!q.isIntegralNumber() || !q.canConvertToLong() || q.asLong() < 1 || q.asLong() > MAX_QUANTITY_MILLI) {
            throw new Rejected(INVALID_QUANTITY);
        }
        if (line.hasNonNull("destination") ? !DESTINATIONS.contains(line.get("destination").asText()) : item) {
            throw new Rejected(INVALID);
        }
        return notNegative(line, "refundPesewas");
    }

    /** A money field that must be there and be 0 or more; {@link #checkMoney} has bounded it. */
    private static long notNegative(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (!v.isIntegralNumber() || v.asLong() < 0) {
            throw new Rejected(INVALID);
        }
        return v.asLong();
    }

    /** A return carries no costs: no key with {@code cost} in its name, at any depth. */
    private static void rejectCosts(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (normalised(e.getKey()).contains("cost")) {
                    throw new Rejected(INVALID);
                }
                rejectCosts(e.getValue());
                if (e.getKey().equals(ITEMS_JSON) && !e.getValue().isNull()) {
                    rejectCosts(lines(e.getValue()));
                }
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                rejectCosts(v);
            }
        }
    }

    /** Money fields that do not end in Pesewas (contract exceptions, as the app stores them). */
    public static final Set<String> OTHER_MONEY_FIELDS = Set.of("total_amount", "installmentAmount");

    /** The sale lines, a JSON string holding an array of line objects. */
    public static final String ITEMS_JSON = "items_json";

    /** Covers {@code ...Pesewas} and {@code ..._pesewas}; any case, so no odd spelling slips through. */
    static boolean isMoneyField(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).endsWith("pesewas") || OTHER_MONEY_FIELDS.contains(name);
    }

    /**
     * Every money field (name ends in {@code Pesewas} or {@code _pesewas}, or is
     * {@code total_amount} or {@code installmentAmount}) must be a whole number of pesewas
     * or null, at any depth, including inside the lines of {@code items_json}. An
     * {@code items_json} that is not a string holding a JSON array is invalid.
     */
    static void checkMoney(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode v = e.getValue();
                if (isMoneyField(e.getKey()) && !(v.isNull() || (v.isIntegralNumber() && v.canConvertToLong()))) {
                    throw new Rejected(NON_INTEGER_MONEY);
                }
                if (isMoneyField(e.getKey()) && !v.isNull()
                        && (v.asLong() > MAX_MONEY_PESEWAS || v.asLong() < -MAX_MONEY_PESEWAS)) {
                    throw new Rejected(INVALID); // a number no shop can have: it would overflow every sum
                }
                if (e.getKey().equals(ITEMS_JSON) && !v.isNull()) {
                    checkMoney(lines(v));
                }
                checkMoney(v);
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                checkMoney(v);
            }
        }
    }

    private static JsonNode lines(JsonNode itemsJson) {
        if (!itemsJson.isTextual()) {
            throw new Rejected(INVALID);
        }
        JsonNode parsed;
        try {
            parsed = LINES.readTree(itemsJson.asText());
        } catch (JsonProcessingException e) {
            throw new Rejected(INVALID);
        }
        if (parsed == null || !parsed.isArray()) {
            throw new Rejected(INVALID);
        }
        for (JsonNode line : parsed) {
            if (!line.isObject()) {
                throw new Rejected(INVALID);
            }
            if (line.hasNonNull("productId")) {
                checkQuantity(line);
            }
        }
        return parsed;
    }

    /**
     * An item line (one with a {@code productId}) needs {@code quantityMilli}, a JSON integer
     * from 1 to {@link #MAX_QUANTITY_MILLI}, and a non-empty {@code unit}. Totals are not checked.
     */
    private static void checkQuantity(JsonNode line) {
        JsonNode q = line.path("quantityMilli");
        if (!q.isIntegralNumber() || !q.canConvertToLong() || q.asLong() < 1 || q.asLong() > MAX_QUANTITY_MILLI) {
            throw new Rejected(INVALID_QUANTITY);
        }
        JsonNode unit = line.path("unit");
        if (!unit.isTextual() || unit.asText().isEmpty()) {
            throw new Rejected(INVALID_QUANTITY);
        }
    }

    private static final ObjectMapper LINES = new ObjectMapper();

    /** What a signature can be about. */
    public static final Set<String> SIGNATURE_TARGETS = Set.of("transaction", "debt");

    /** Name parts (lower case, letters and digits only) that mark a drawn signature or an image. */
    private static final List<String> SIGNATURE_DRAWING_NAMES = List.of("stroke", "image", "dataurl", "png", "svg");

    /**
     * A signature records who confirmed what: {@code targetType} ({@code transaction} or
     * {@code debt}), {@code targetId}, {@code method} and {@code source}. The drawn strokes and
     * any image stay on the device, so a payload carrying them (a field named like them at any
     * depth, or a {@code data:} URL) is invalid.
     */
    static void checkSignature(JsonNode payload) {
        JsonNode targetType = payload.get("targetType");
        if (targetType == null || !targetType.isTextual() || !SIGNATURE_TARGETS.contains(targetType.asText())) {
            throw new Rejected(INVALID);
        }
        uuid(payload, "targetId");
        text(payload, "method");
        text(payload, "source");
        rejectDrawing(payload);
    }

    private static void rejectDrawing(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String name = normalised(e.getKey());
                if (SIGNATURE_DRAWING_NAMES.stream().anyMatch(name::contains)) {
                    throw new Rejected(INVALID);
                }
                rejectDrawing(e.getValue());
            }
        } else if (node.isArray()) {
            for (JsonNode v : node) {
                rejectDrawing(v);
            }
        } else if (node.isTextual() && node.asText().regionMatches(true, 0, "data:", 0, 5)) {
            throw new Rejected(INVALID);
        }
    }

    /** Lower case with everything but letters and digits removed: {@code Ghana_Card-No} becomes {@code ghanacardno}. */
    static String normalised(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static UUID shop(JsonNode n, UUID batchShop, Caller caller) {
        UUID shopId = uuid(n, "shopId");
        if (!caller.mayAccess(shopId)) {
            throw new Rejected(SHOP_NOT_ALLOWED);
        }
        if (!shopId.equals(batchShop)) {
            throw new Rejected(SHOP_MISMATCH);
        }
        return shopId;
    }

    /** The record's {@code actorId}, which must be the signed-in user (in a restore, any well-formed id). */
    private static UUID actor(JsonNode n, Caller caller, boolean restore) {
        UUID actorId = uuid(n, "actorId");
        if (!restore && !actorId.equals(caller.userId())) {
            throw new Rejected(INVALID_ACTOR);
        }
        return actorId;
    }

    /**
     * The record's {@code soldBy}, or null when absent or null. Only a sale-type record may carry
     * one ({@link #SOLD_BY_TRANSACTIONS}, {@code payment}); elsewhere, or not a UUID, it is
     * {@code invalid}. Whether the seller fits this phone is checked against the database later.
     */
    private static UUID soldBy(JsonNode n, String type, JsonNode payload) {
        JsonNode v = n.get("soldBy");
        if (v == null || v.isNull()) {
            return null;
        }
        boolean allowed = type.equals("payment")
                || type.equals("transaction") && SOLD_BY_TRANSACTIONS.contains(payload.path("type").asText());
        if (!allowed) {
            throw new Rejected(INVALID);
        }
        return uuid(n, "soldBy");
    }

    private static long notAhead(long t, Instant now) {
        if (t > now.toEpochMilli() + MAX_CLOCK_AHEAD.toMillis()) {
            throw new Rejected(FUTURE_TIME);
        }
        return t;
    }

    /** A time is a JSON integer of epoch milliseconds; an ISO string or a decimal is invalid. */
    private static long epochMs(JsonNode v) {
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong() || v.asLong() < MIN_TIME_MS) {
            throw new Rejected(INVALID);
        }
        return v.asLong();
    }

    private static UUID uuid(JsonNode n, String field) {
        return uuidOf(text(n, field));
    }

    private static UUID uuidOf(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new Rejected(INVALID);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isTextual()) {
            throw new Rejected(INVALID);
        }
        return v.asText();
    }
}
