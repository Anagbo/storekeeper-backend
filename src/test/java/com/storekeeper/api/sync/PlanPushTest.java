package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestPlans;
import com.storekeeper.api.access.TestTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Push under a plan: a record whose capability the plan lacks is {@code not_in_plan}, after the
 * role check ({@code owner_only} first); selling is never removed; {@code pilot} changes nothing.
 */
@QuarkusTest
class PlanPushTest {

    /** One record per capability a pushed record can need; {@code thing} says which list it goes in. */
    record Sample(String name, Capability needs, boolean thing, BiFunction<PlanPushTest, UUID, ObjectNode> make) {
    }

    static final List<Sample> SAMPLES = List.of(
            new Sample("sale", Capability.SELL, false, (t, s) -> t.sale(s, p -> { })),
            new Sample("installment_addon", Capability.SELL, false,
                    (t, s) -> t.sale(s, p -> p.put("type", "installment_addon"))),
            new Sample("signature of a sale", Capability.SELL, false, (t, s) -> t.event(s, "signature", p -> { })),
            new Sample("payment", Capability.TAKE_DEBT_PAYMENT, false, (t, s) -> t.event(s, "payment", p -> { })),
            new Sample("income", Capability.TAKE_DEBT_PAYMENT, false,
                    (t, s) -> t.sale(s, p -> p.put("type", "income"))),
            new Sample("reminder", Capability.VIEW_OWED, false, (t, s) -> t.event(s, "reminder", p -> { })),
            new Sample("customer", Capability.MANAGE_CUSTOMERS, true, (t, s) -> t.thing(s, "customer", c -> { })),
            new Sample("debt", Capability.MANAGE_CUSTOMERS, true, (t, s) -> t.thing(s, "debt", c -> { })),
            new Sample("signature of a debt", Capability.MANAGE_CUSTOMERS, false,
                    (t, s) -> t.event(s, "signature", p -> p.put("targetType", "debt"))),
            new Sample("customer deleted", Capability.DELETE_RECORDS, true,
                    (t, s) -> t.changes(s, "customer", c -> c.put("deletedAt", 1796025600120L))),
            new Sample("product deleted", Capability.DELETE_RECORDS, true,
                    (t, s) -> t.changes(s, "product", c -> c.put("deletedAt", 1796025600120L))),
            new Sample("manual_debt", Capability.ADD_MANUAL_DEBT, false,
                    (t, s) -> t.sale(s, p -> p.put("type", "manual_debt"))),
            new Sample("debt_adjustment", Capability.CORRECT_DEBTS, false,
                    (t, s) -> t.sale(s, p -> p.put("type", "debt_adjustment"))),
            new Sample("reversed payment", Capability.CORRECT_DEBTS, false, (t, s) -> {
                ObjectNode e = t.event(s, "payment", p -> { });
                e.put("reversalOf", UUID.randomUUID().toString());
                return e;
            }),
            new Sample("product price", Capability.EDIT_ITEMS, true,
                    (t, s) -> t.changes(s, "product", c -> c.put("defaultPricePesewas", 500))),
            new Sample("product cost", Capability.SET_COSTS, true,
                    (t, s) -> t.changes(s, "product", c -> c.put("cost_price_pesewas", 900))),
            new Sample("stock arrived with a cost", Capability.SET_COSTS, false,
                    (t, s) -> t.event(s, "stockEvent", p -> p.put("unitCostPesewas", 900))),
            new Sample("stock arrived", Capability.RECEIVE_STOCK, false,
                    (t, s) -> t.event(s, "stockEvent", p -> p.remove("unitCostPesewas"))),
            new Sample("stock count", Capability.COUNT_STOCK, false, (t, s) -> t.event(s, "stockEvent", p -> {
                p.remove("unitCostPesewas");
                p.put("kind", "count").put("countedQuantityMilli", 5000);
            })),
            new Sample("expense", Capability.RECORD_EXPENSES, false, (t, s) -> t.sale(s, p -> p.put("type", "expense"))),
            new Sample("supplier", Capability.RECORD_EXPENSES, true, (t, s) -> t.thing(s, "supplier", c -> { })),
            new Sample("shop", Capability.CHANGE_SHOP_SETTINGS, true,
                    (t, s) -> t.changes(s, "shop", c -> c.put("momoReceivingNumber", "0209999999"))),
            new Sample("price level", Capability.MANAGE_PRICE_LEVELS, true,
                    (t, s) -> t.thing(s, "priceLevel", c -> { })),
            new Sample("attentionAck",Capability.ACKNOWLEDGE_ATTENTION, false,
                    (t, s) -> t.event(s, "attentionAck", p -> { })));

    final UUID device = UUID.randomUUID();

    @Test
    void eachSampleNeedsExactlyItsCapability() {
        UUID shop = UUID.randomUUID();
        for (Sample s : SAMPLES) {
            ObjectNode r = s.make().apply(this, shop);
            Set<Capability> needed = s.thing()
                    ? RolePermissions.neededForThing(r.get("kind").asText(), (ObjectNode) r.get("changes"))
                    : RolePermissions.neededForEvent(r.get("type").asText(),
                            r.hasNonNull("reversalOf") ? UUID.fromString(r.get("reversalOf").asText()) : null,
                            (ObjectNode) r.get("payload"));
            assertEquals(Set.of(s.needs()), needed, s.name());
        }
    }

    @Test
    void pilotChangesNothing() {
        Shop s = new Shop();
        for (Sample sample : SAMPLES) {
            assertEquals(List.of(), reasons(s.push(Role.OWNER, sample)), sample.name());
            String asStaff = Capability.SALESPERSON.contains(sample.needs()) ? null : "owner_only";
            assertEquals(asStaff == null ? List.of() : List.of(asStaff), reasons(s.push(Role.SALESPERSON, sample)),
                    "salesperson " + sample.name());
        }
    }

    /** A plan without one capability refuses its records with not_in_plan; owner_only stays first. */
    @Test
    void aPlanWithoutACapabilityRefusesItsRecords() {
        for (Sample sample : SAMPLES) {
            Shop s = new Shop();
            TestPlans.give(s.owner, TestPlans.allBut(sample.needs()), "{}");
            boolean never = Capability.NEVER_REMOVED.contains(sample.needs());
            assertEquals(never ? List.of() : List.of("not_in_plan"), reasons(s.push(Role.OWNER, sample)),
                    "owner " + sample.name());
            String asStaff = !Capability.SALESPERSON.contains(sample.needs()) ? "owner_only"
                    : never ? null : "not_in_plan";
            assertEquals(asStaff == null ? List.of() : List.of(asStaff), reasons(s.push(Role.SALESPERSON, sample)),
                    "salesperson " + sample.name());
            // Everything else still goes through.
            Sample other = SAMPLES.stream().filter(o -> o.needs() != sample.needs()).findFirst().orElseThrow();
            assertEquals(List.of(), reasons(s.push(Role.OWNER, other)), "owner " + other.name());
        }
    }

    @Test
    void sellingIsNeverRemoved() {
        Shop s = new Shop();
        TestPlans.give(s.owner, "[]", "{\"max_shops\": 0, \"max_salespersons\": 0}");
        for (Sample sample : SAMPLES) {
            boolean never = Capability.NEVER_REMOVED.contains(sample.needs());
            assertEquals(never ? List.of() : List.of("not_in_plan"), reasons(s.push(Role.OWNER, sample)),
                    sample.name());
            if (never) {
                assertEquals(List.of(), reasons(s.push(Role.SALESPERSON, sample)), "salesperson " + sample.name());
            }
        }
    }

    @Test
    void anUnknownTransactionTypeIsOwnerOnlyAndNotGatedByAPlan() {
        Shop s = new Shop();
        TestPlans.give(s.owner, "[]", "{}");
        Sample refund = new Sample("refund", null, false, (t, shop) -> t.sale(shop, p -> p.put("type", "refund")));
        assertEquals(List.of(), reasons(s.push(Role.OWNER, refund)));
        assertEquals(List.of("owner_only"), reasons(s.push(Role.SALESPERSON, refund)));
    }

    /** A batch as phones send it today, with no new field, is accepted as before. */
    @Test
    void anOldStylePushStillWorks() {
        Shop s = new Shop();
        JsonNode res = s.pushAll(Role.SALESPERSON, List.of(sale(s.id, p -> { }), event(s.id, "payment", p -> { })),
                List.of(thing(s.id, "customer", c -> { })));
        assertEquals(3, res.get("acceptedIds").size(), res.toString());
    }

    // ---- helpers

    /** A shop with an owner and a salesperson, each new; the owner has pilot until a test gives another plan. */
    final class Shop {
        final UUID id = UUID.randomUUID();
        final UUID owner = UUID.randomUUID();
        final UUID staff = UUID.randomUUID();

        Shop() {
            TestTokens.token(owner, Role.OWNER, id);
            TestTokens.token(staff, Role.SALESPERSON, id);
        }

        JsonNode push(Role role, Sample sample) {
            ObjectNode r = sample.make().apply(PlanPushTest.this, id);
            return sample.thing() ? pushAll(role, List.of(), List.of(r)) : pushAll(role, List.of(r), List.of());
        }

        JsonNode pushAll(Role role, List<ObjectNode> events, List<ObjectNode> things) {
            UUID user = role == Role.OWNER ? owner : staff;
            List<ObjectNode> mine = new ArrayList<>();
            for (ObjectNode e : events) {
                mine.add(e.deepCopy().put("actorId", user.toString()));
            }
            String body = given().auth().oauth2(TestTokens.token(user, role, id)).contentType(ContentType.JSON)
                    .body(Fixtures.batch(id, device, mine, things).toString())
                    .post("/v1/sync/push").then().statusCode(200).extract().asString();
            try {
                return Fixtures.JSON.readTree(body);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static List<String> reasons(JsonNode res) {
        return res.get("rejected").findValuesAsText("reason");
    }

    ObjectNode event(UUID shop, String type, Consumer<ObjectNode> change) {
        ObjectNode e = Fixtures.record("events/" + type + ".json", shop);
        change.accept((ObjectNode) e.get("payload"));
        return e;
    }

    /** The transaction fixture with no cost on its lines. */
    ObjectNode sale(UUID shop, Consumer<ObjectNode> change) {
        return event(shop, "transaction", p -> {
            p.put("items_json", "[{\"productId\":\"p1\",\"quantityMilli\":1000,\"unit\":\"piece\","
                    + "\"unitPricePesewas\":3300,\"total_amount\":3300,\"cost_at_sale_pesewas\":null}]");
            change.accept(p);
        });
    }

    ObjectNode thing(UUID shop, String kind, Consumer<ObjectNode> change) {
        ObjectNode t = Fixtures.record("things/" + kind + ".json", shop);
        if (kind.equals("shop")) {
            t.put("id", shop.toString()); // a shop thing is keyed by the shop id
        }
        change.accept((ObjectNode) t.get("changes"));
        return t;
    }

    /** A change of only the given fields. */
    ObjectNode changes(UUID shop, String kind, Consumer<ObjectNode> change) {
        return thing(shop, kind, c -> {
            c.removeAll();
            change.accept(c);
        });
    }
}
