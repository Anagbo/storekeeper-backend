package com.storekeeper.api.sync;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Push and pull against the shared fixtures in contract/. Each test uses its own shop. */
@QuarkusTest
class SyncContractTest {

    @Inject
    MeterRegistry metrics;

    final UUID shop = UUID.randomUUID();
    final UUID deviceA = UUID.fromString("0193a8c0-0000-7000-8000-0000000000d1");
    final UUID deviceB = UUID.fromString("0193a8c0-0000-7000-8000-0000000000d2");
    final String owner = TestTokens.owner(shop);

    // ---- helpers -------------------------------------------------------------------

    JsonNode push(String token, ObjectNode batch) {
        return json(given().auth().oauth2(token).contentType(ContentType.JSON).body(batch.toString())
                .post("/v1/sync/push").then().statusCode(200).extract().asString());
    }

    JsonNode push(ObjectNode batch) {
        return push(owner, batch);
    }

    JsonNode pull(String token, long since, int limit) {
        return json(given().auth().oauth2(token)
                .queryParam("shopId", shop.toString()).queryParam("since", since).queryParam("limit", limit)
                .get("/v1/sync/pull").then().statusCode(200).extract().asString());
    }

    JsonNode pullAll(String token) {
        return pull(token, 0, 500);
    }

    static JsonNode json(String s) {
        try {
            return Fixtures.JSON.readTree(s);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> ids(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.has("id") ? n.get("id").asText() : n.asText()));
        return out;
    }

    List<ObjectNode> allEvents() {
        return Fixtures.EVENTS.stream().map(t -> Fixtures.record("events/" + t + ".json", shop)).toList();
    }

    List<ObjectNode> allThings() {
        return Fixtures.THINGS.stream().map(k -> {
            ObjectNode n = Fixtures.record("things/" + k + ".json", shop);
            if (k.equals("shop")) {
                n.put("id", shop.toString());
            }
            return n;
        }).toList();
    }

    JsonNode thing(JsonNode pull, String id) {
        for (JsonNode t : pull.get("things")) {
            if (t.get("id").asText().equals(id)) {
                return t;
            }
        }
        throw new AssertionError("thing " + id + " not pulled");
    }

    // ---- round trip and idempotency ---------------------------------------------

    @Test
    void pushThenPullRoundTripsEveryRecordType() {
        List<ObjectNode> events = allEvents();
        List<ObjectNode> things = allThings();
        JsonNode res = push(Fixtures.batch(shop, deviceA, events, things));
        assertEquals(11, res.get("acceptedIds").size(), res.toString());
        assertEquals(0, res.get("rejected").size(), res.toString());

        JsonNode pulled = pullAll(owner);
        assertFalse(pulled.get("hasMore").asBoolean());
        assertEquals(res.get("cursor").asLong(), pulled.get("cursor").asLong());

        assertEquals(ids(Fixtures.JSON.valueToTree(events)), ids(pulled.get("events")));
        for (int i = 0; i < events.size(); i++) {
            ObjectNode sent = events.get(i);
            JsonNode got = pulled.get("events").get(i);
            for (String f : List.of("id", "shopId", "deviceId", "actorId", "type", "v", "createdAt", "reversalOf", "payload")) {
                assertEquals(sent.get(f), got.get(f), sent.get("type") + "." + f);
            }
            assertTrue(got.hasNonNull("receivedAt"));
        }
        for (ObjectNode sent : things) {
            JsonNode got = thing(pulled, sent.get("id").asText());
            ObjectNode expected = ((ObjectNode) sent.get("changes")).deepCopy();
            expected.remove("deletedAt");
            assertEquals(expected, got.get("data"), sent.get("kind").asText());
            assertEquals(sent.get("kind"), got.get("kind"));
            assertEquals(sent.get("at").asText(), got.get("updatedAt").asText());
            assertTrue(got.get("deletedAt").isNull());
        }
        long last = 0;
        for (JsonNode n : pulled.get("events")) {
            assertTrue(n.get("seq").asLong() > last, "events in seq order");
            last = n.get("seq").asLong();
        }
    }

    @Test
    void debtCollectionPaymentAndIncomePairRoundTripsAndOnlyThePaymentCountsTowardTheBalance() {
        ObjectNode batch = Fixtures.load("batches/debt-collection.json");
        long expectedBalanceChange = batch.remove("expectedBalanceChangePesewas").asLong();
        batch.remove("description");
        batch.put("shopId", shop.toString());
        String income = UUID.randomUUID().toString();
        String payment = UUID.randomUUID().toString();
        ObjectNode incomeEvent = (ObjectNode) batch.get("events").get(0);
        ObjectNode paymentEvent = (ObjectNode) batch.get("events").get(1);
        incomeEvent.put("id", income).put("shopId", shop.toString());
        paymentEvent.put("id", payment).put("shopId", shop.toString());
        ((ObjectNode) paymentEvent.get("payload")).put("transactionId", income);

        JsonNode res = push(batch);
        assertEquals(List.of(income, payment), ids(res.get("acceptedIds")), res.toString());

        JsonNode events = pullAll(owner).get("events");
        assertEquals(List.of(income, payment), ids(events));
        assertEquals("income", events.get(0).get("payload").get("type").asText());
        assertEquals("[]", events.get(0).get("payload").get("items_json").asText(), "items_json stays a string");
        assertEquals(income, events.get(1).get("payload").get("transactionId").asText());
        long balanceChange = 0;
        for (JsonNode e : events) {
            if (e.get("payload").has("signedAmountPesewas")) {
                balanceChange += e.get("payload").get("signedAmountPesewas").asLong();
            }
        }
        assertEquals(expectedBalanceChange, balanceChange, "the income transaction never adds to the balance");
    }

    @Test
    void repeatedBatchChangesNothing() {
        ObjectNode batch = Fixtures.batch(shop, deviceA, allEvents(), allThings());
        JsonNode first = push(batch);
        JsonNode before = pullAll(owner);
        JsonNode second = push(batch);
        assertEquals(first.get("acceptedIds"), second.get("acceptedIds"));
        assertEquals(0, second.get("rejected").size());
        assertEquals(first.get("cursor"), second.get("cursor"));
        JsonNode after = pullAll(owner);
        assertEquals(before.get("cursor"), after.get("cursor"));
        assertEquals(before.get("things"), after.get("things"));
        assertEquals(ids(before.get("events")), ids(after.get("events")));
    }

    @Test
    void sameEventIdWithDifferentContentIsRejected() {
        ObjectNode payment = Fixtures.record("events/payment.json", shop);
        push(Fixtures.batch(shop, deviceA, List.of(payment), List.of()));
        ObjectNode tampered = payment.deepCopy();
        ((ObjectNode) tampered.get("payload")).put("amountPesewas", 99999);
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(tampered), List.of()));
        assertEquals(0, res.get("acceptedIds").size());
        assertEquals("conflict", res.get("rejected").get(0).get("reason").asText());
        assertEquals(payment.get("id"), res.get("rejected").get(0).get("id"));
        assertEquals(1000, pullAll(owner).get("events").get(0).get("payload").get("amountPesewas").asInt());
    }

    // ---- merge ---------------------------------------------------------------------

    void assertScenario(ObjectNode scenario, JsonNode got) {
        JsonNode expected = scenario.get("expected");
        assertEquals(expected.get("data"), got.get("data"));
        assertEquals(expected.get("updatedAt"), got.get("updatedAt"));
        assertEquals(expected.get("deletedAt"), got.get("deletedAt"));
    }

    @Test
    void twoDevicesEditingOneProductOfflineMergeTheSameInBothOrders() {
        ObjectNode scenario = Fixtures.load("batches/merge-two-devices-product.json");
        UUID ab = UUID.randomUUID();
        UUID ba = UUID.randomUUID();
        List<ObjectNode> forAb = Fixtures.scenarioChanges(scenario, shop, ab);
        List<ObjectNode> forBa = Fixtures.scenarioChanges(scenario, shop, ba);
        String a = deviceA.toString();
        List<ObjectNode> aOnlyAb = forAb.stream().filter(c -> c.get("deviceId").asText().equals(a)).toList();
        List<ObjectNode> bOnlyAb = forAb.stream().filter(c -> !c.get("deviceId").asText().equals(a)).toList();
        List<ObjectNode> aOnlyBa = forBa.stream().filter(c -> c.get("deviceId").asText().equals(a)).toList();
        List<ObjectNode> bOnlyBa = forBa.stream().filter(c -> !c.get("deviceId").asText().equals(a)).toList();

        push(Fixtures.batch(shop, deviceA, List.of(), aOnlyAb));
        push(Fixtures.batch(shop, deviceB, List.of(), bOnlyAb));
        push(Fixtures.batch(shop, deviceB, List.of(), bOnlyBa));
        push(Fixtures.batch(shop, deviceA, List.of(), aOnlyBa));

        JsonNode pulled = pullAll(owner);
        JsonNode one = thing(pulled, ab.toString());
        JsonNode two = thing(pulled, ba.toString());
        assertScenario(scenario, one);
        assertScenario(scenario, two);
        assertEquals(one.get("fieldClock"), two.get("fieldClock"));
    }

    @Test
    void mergeOverHttpIsIdempotentAndCommutative() {
        ObjectNode scenario = Fixtures.load("batches/merge-two-devices-product.json");
        Random rnd = new Random(42);
        JsonNode firstClock = null;
        List<UUID> things = new ArrayList<>();
        for (int round = 0; round < 12; round++) {
            UUID id = UUID.randomUUID();
            things.add(id);
            List<ObjectNode> changes = new ArrayList<>(Fixtures.scenarioChanges(scenario, shop, id));
            Collections.shuffle(changes, rnd);
            for (ObjectNode c : changes) {
                UUID dev = UUID.fromString(c.get("deviceId").asText());
                push(Fixtures.batch(shop, dev, List.of(), List.of(c)));
            }
            long cursor = pullAll(owner).get("cursor").asLong();
            push(Fixtures.batch(shop, deviceA, List.of(), changes)); // everything again, one batch
            assertEquals(cursor, pullAll(owner).get("cursor").asLong(), "a repeat must not renew seq");
        }
        JsonNode pulled = pullAll(owner);
        for (UUID id : things) {
            JsonNode got = thing(pulled, id.toString());
            assertScenario(scenario, got);
            if (firstClock == null) {
                firstClock = got.get("fieldClock");
            }
            assertEquals(firstClock, got.get("fieldClock"));
        }
    }

    @Test
    void tombstoneBeatsAnOlderUpdate() {
        ObjectNode scenario = Fixtures.load("batches/tombstone-vs-older-update.json");
        UUID id = UUID.randomUUID();
        for (ObjectNode c : Fixtures.scenarioChanges(scenario, shop, id)) {
            push(Fixtures.batch(shop, UUID.fromString(c.get("deviceId").asText()), List.of(), List.of(c)));
        }
        assertScenario(scenario, thing(pullAll(owner), id.toString()));
    }

    @Test
    void requireItemsSyncsToBothRolesAndFollowsItsOwnFieldClock() {
        String shopId = shop.toString();
        ObjectNode enabled = Fixtures.record("things/shop.json", shop).put("id", shopId);
        long enabledAt = enabled.get("at").asLong();
        JsonNode first = push(Fixtures.batch(shop, deviceA, List.of(), List.of(enabled)));
        assertEquals(List.of(shopId), ids(first.get("acceptedIds")), first.toString());

        String salesperson = TestTokens.salesperson(shop);
        for (String token : List.of(owner, salesperson)) {
            JsonNode pulled = thing(pullAll(token), shopId);
            assertEquals(BooleanNode.TRUE, pulled.at("/data/requireItems"));
            assertEquals(enabledAt, pulled.at("/fieldClock/requireItems/t").longValue());
            assertEquals(deviceA.toString(), pulled.at("/fieldClock/requireItems/d").textValue());
        }

        long disabledAt = enabledAt + 2;
        ObjectNode disabled = enabled.deepCopy().put("at", disabledAt).put("deviceId", deviceB.toString());
        disabled.putObject("changes").put("requireItems", false);
        JsonNode second = push(Fixtures.batch(shop, deviceB, List.of(), List.of(disabled)));
        assertEquals(List.of(shopId), ids(second.get("acceptedIds")), second.toString());

        ObjectNode delayed = enabled.deepCopy().put("at", enabledAt + 1);
        delayed.putObject("changes").put("requireItems", true).put("name", "Ama's Market");
        JsonNode third = push(Fixtures.batch(shop, deviceA, List.of(), List.of(delayed)));
        assertEquals(List.of(shopId), ids(third.get("acceptedIds")), third.toString());

        for (String token : List.of(owner, salesperson)) {
            JsonNode pulled = thing(pull(token, first.get("cursor").asLong(), 500), shopId);
            assertEquals(BooleanNode.FALSE, pulled.at("/data/requireItems"));
            assertEquals(disabledAt, pulled.at("/fieldClock/requireItems/t").longValue());
            assertEquals(deviceB.toString(), pulled.at("/fieldClock/requireItems/d").textValue());
            assertEquals("Ama's Market", pulled.at("/data/name").textValue());
        }
    }

    // ---- concurrency -------------------------------------------------------------

    @Test
    void twoDevicesPushingAtOnceWhileAThirdPullsNeverSkipASeq() throws Exception {
        int batchesPerDevice = 25;
        int eventsPerBatch = 4;
        Set<String> pushed = ConcurrentHashSetOf();
        ConcurrentLinkedQueue<JsonNode> seen = new ConcurrentLinkedQueue<>();
        AtomicBoolean done = new AtomicBoolean(false);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<?>> pushers = new ArrayList<>();
            for (UUID device : List.of(deviceA, deviceB)) {
                pushers.add(pool.submit(() -> {
                    start.await();
                    for (int b = 0; b < batchesPerDevice; b++) {
                        List<ObjectNode> events = new ArrayList<>();
                        for (int i = 0; i < eventsPerBatch; i++) {
                            ObjectNode e = Fixtures.record("events/payment.json", shop);
                            e.put("deviceId", device.toString());
                            events.add(e);
                            pushed.add(e.get("id").asText());
                        }
                        pushUntilNotBusy(Fixtures.batch(shop, device, events, List.of()));
                    }
                    return null;
                }));
            }
            Future<Long> puller = pool.submit(() -> {
                start.await();
                long cursor = 0;
                while (true) {
                    boolean finished = done.get();
                    JsonNode page = pull(owner, cursor, 7);
                    page.get("events").forEach(seen::add);
                    cursor = page.get("cursor").asLong();
                    if (finished && !page.get("hasMore").asBoolean()) {
                        return cursor;
                    }
                }
            });
            start.countDown();
            for (Future<?> f : pushers) {
                f.get(120, TimeUnit.SECONDS);
            }
            done.set(true);
            puller.get(120, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        List<String> seenIds = new ArrayList<>();
        long last = 0;
        for (JsonNode e : seen) {
            long seq = e.get("seq").asLong();
            assertTrue(seq > last, "seq went backwards or repeated: " + seq + " after " + last);
            last = seq;
            seenIds.add(e.get("id").asText());
        }
        assertEquals(batchesPerDevice * eventsPerBatch * 2, pushed.size());
        assertEquals(seenIds.size(), new HashSet<>(seenIds).size(), "an event was pulled twice");
        assertEquals(pushed, new HashSet<>(seenIds), "the puller skipped records");
    }

    /**
     * A push that meets another push of the shop is answered 503 busy and changes nothing; like the
     * app, the device sends the same batch again (here without the 2 s Retry-After, to keep it short).
     */
    void pushUntilNotBusy(ObjectNode batch) throws InterruptedException {
        for (int attempt = 0; attempt < 200; attempt++) {
            io.restassured.response.Response r = given().auth().oauth2(owner).contentType(ContentType.JSON)
                    .body(batch.toString()).post("/v1/sync/push");
            if (r.statusCode() == 200) {
                return;
            }
            assertEquals(503, r.statusCode(), r.asString());
            assertEquals("busy", json(r.asString()).get("error").asText());
            Thread.sleep(10);
        }
        throw new AssertionError("still busy after 200 attempts");
    }

    static Set<String> ConcurrentHashSetOf() {
        return java.util.concurrent.ConcurrentHashMap.newKeySet();
    }

    // ---- access and role filter ----------------------------------------------------

    @Test
    void recordsMadeBySomeoneElseAreRejected() {
        String stranger = UUID.randomUUID().toString();
        ObjectNode mine = Fixtures.record("events/payment.json", shop);
        ObjectNode theirs = Fixtures.record("events/payment.json", shop);
        theirs.put("actorId", stranger);
        ObjectNode noThingActor = Fixtures.record("things/customer.json", shop);
        ObjectNode myThing = Fixtures.record("things/customer.json", shop);
        myThing.put("actorId", TestTokens.OWNER.toString());
        ObjectNode theirThing = Fixtures.record("things/customer.json", shop);
        theirThing.put("actorId", stranger);
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(mine, theirs),
                List.of(noThingActor, myThing, theirThing)));
        assertEquals(List.of(mine.get("id").asText(), noThingActor.get("id").asText(), myThing.get("id").asText()),
                ids(res.get("acceptedIds")));
        assertEquals(List.of(theirs.get("id").asText(), theirThing.get("id").asText()), ids(res.get("rejected")));
        assertEquals(List.of("invalid_actor", "invalid_actor"), res.get("rejected").findValuesAsText("reason"));
    }

    @Test
    void recordsForAShopNotInTheTokenAreRejected() {
        UUID other = UUID.randomUUID();
        ObjectNode foreign = Fixtures.record("events/payment.json", other);
        ObjectNode mine = Fixtures.record("events/payment.json", shop);
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(foreign, mine), List.of()));
        assertEquals(List.of(mine.get("id").asText()), ids(res.get("acceptedIds")));
        assertEquals("shop_not_allowed", res.get("rejected").get(0).get("reason").asText());

        UUID second = UUID.randomUUID();
        ObjectNode elsewhere = Fixtures.record("events/payment.json", second);
        JsonNode res2 = push(TestTokens.owner(shop, second), Fixtures.batch(shop, deviceA, List.of(elsewhere), List.of()));
        assertEquals("shop_mismatch", res2.get("rejected").get(0).get("reason").asText());

        given().auth().oauth2(owner).contentType(ContentType.JSON)
                .body(Fixtures.batch(other, deviceA, List.of(), List.of()).toString())
                .post("/v1/sync/push").then().statusCode(403);
        given().auth().oauth2(owner).queryParam("shopId", other.toString())
                .get("/v1/sync/pull").then().statusCode(403);
    }

    @Test
    void salespersonPullHidesOwnerOnlyData() {
        ObjectNode product = Fixtures.record("things/product.json", shop);
        ((ObjectNode) product.get("changes")).put("cost_price_pesewas", 900).put("costPricePesewas", 900);
        ObjectNode shopThing = Fixtures.record("things/shop.json", shop);
        shopThing.put("id", shop.toString());
        ((ObjectNode) shopThing.get("changes")).put("momoReceivingNumber", "0241234567")
                .put("momoReceivingNetwork", "MTN").put("paystackPayoutNumber", "0201234567")
                .put("paystackPayoutNetwork", "VOD");
        ObjectNode sale = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) sale.get("payload")).put("items_json",
                "[{\"productId\":\"p1\",\"quantityMilli\":2500,\"unit\":\"kg\",\"unitPricePesewas\":1200,\"total_amount\":3000,\"cost_at_sale_pesewas\":900}]");
        ObjectNode stockIn = Fixtures.record("events/stockEvent.json", shop);
        ((ObjectNode) stockIn.get("payload")).put("unitCostPesewas", 850);
        ObjectNode ack = Fixtures.record("events/attentionAck.json", shop);
        push(Fixtures.batch(shop, deviceA, List.of(sale, stockIn, ack), List.of(product, shopThing)));
        String id = product.get("id").asText();

        JsonNode ownerPull = pullAll(owner);
        JsonNode asOwner = thing(ownerPull, id);
        assertEquals(900, asOwner.get("data").get("cost_price_pesewas").asInt());
        assertTrue(asOwner.get("fieldClock").has("cost_price_pesewas"));
        assertEquals(3, ownerPull.get("events").size());
        assertEquals(sale.get("payload"), ownerPull.get("events").get(0).get("payload"), "owner gets the sale as sent");
        assertEquals("0201234567", thing(ownerPull, shop.toString()).get("data").get("paystackPayoutNumber").asText());

        JsonNode salesPull = pullAll(TestTokens.salesperson(shop));
        assertEquals(ownerPull.get("cursor"), salesPull.get("cursor"), "hidden records still move the cursor");
        JsonNode asSales = thing(salesPull, id);
        for (String f : List.of("cost_price_pesewas", "costPricePesewas")) {
            assertFalse(asSales.get("data").has(f), f);
            assertFalse(asSales.get("fieldClock").has(f), f);
        }
        assertEquals(1200, asSales.get("data").get("defaultPricePesewas").asInt());

        JsonNode shopData = thing(salesPull, shop.toString()).get("data");
        assertFalse(shopData.has("paystackPayoutNumber"));
        assertFalse(shopData.has("paystackPayoutNetwork"));
        assertEquals("0241234567", shopData.get("momoReceivingNumber").asText());
        assertEquals("MTN", shopData.get("momoReceivingNetwork").asText());

        assertEquals(List.of(sale.get("id").asText(), stockIn.get("id").asText()), ids(salesPull.get("events")),
                "attentionAck is not delivered to a salesperson");
        JsonNode salePayload = salesPull.get("events").get(0).get("payload");
        assertEquals("[{\"productId\":\"p1\",\"quantityMilli\":2500,\"unit\":\"kg\",\"unitPricePesewas\":1200,\"total_amount\":3000}]",
                salePayload.get("items_json").asText());
        assertFalse(salesPull.get("events").get(1).get("payload").has("unitCostPesewas"));
    }

    @Test
    void salespersonCannotPushRequireItems() {
        String shopId = shop.toString();
        ObjectNode shopThing = Fixtures.record("things/shop.json", shop).put("id", shopId);
        JsonNode res = push(TestTokens.salesperson(shop),
                Fixtures.batch(shop, deviceA, List.of(), List.of(shopThing)));
        assertEquals(List.of(), ids(res.get("acceptedIds")));
        assertEquals(List.of(shopId), ids(res.get("rejected")));
        assertEquals(List.of("owner_only"), res.get("rejected").findValuesAsText("reason"));
        assertTrue(pullAll(owner).get("things").isEmpty());
    }

    @Test
    void salespersonCanSyncAnOfflineSaleWithoutItemsAfterRequireItemsIsEnabled() {
        String shopId = shop.toString();
        ObjectNode shopThing = Fixtures.record("things/shop.json", shop).put("id", shopId);
        JsonNode setting = push(Fixtures.batch(shop, deviceA, List.of(), List.of(shopThing)));
        assertEquals(List.of(shopId), ids(setting.get("acceptedIds")), setting.toString());
        assertEquals(BooleanNode.TRUE, thing(pullAll(owner), shopId).at("/data/requireItems"));

        UUID salesperson = UUID.randomUUID();
        String token = TestTokens.token(salesperson, Role.SALESPERSON, shop);
        ObjectNode sale = Fixtures.record("events/transaction.json", shop)
                .put("actorId", salesperson.toString())
                .put("deviceId", deviceB.toString())
                .put("createdAt", shopThing.get("at").asLong() - 1);
        ((ObjectNode) sale.get("payload")).put("items_json", "[]");
        JsonNode res = push(token, Fixtures.batch(shop, deviceB, List.of(sale), List.of()));
        List<String> saleIds = List.of(sale.get("id").asText());
        assertEquals(saleIds, ids(res.get("acceptedIds")), res.toString());
        assertTrue(res.get("rejected").isEmpty());
        JsonNode events = pullAll(owner).get("events");
        assertEquals(saleIds, ids(events));
        assertEquals("[]", events.get(0).at("/payload/items_json").textValue());
    }

    // ---- validation ----------------------------------------------------------------

    /** The app has no registry backend yet, so meters are no-ops; give the composite an in-memory one. */
    void ensureInMemoryRegistry() {
        if (metrics instanceof CompositeMeterRegistry composite
                && composite.getRegistries().stream().noneMatch(SimpleMeterRegistry.class::isInstance)) {
            composite.add(new SimpleMeterRegistry());
        }
    }

    double stripped(String kind, String field) {
        Counter c = metrics.find("sync.push.cache.stripped").tags("kind", kind, "field", field).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void cacheFieldsAreStrippedAndCounted() {
        ObjectNode batch = Fixtures.load("batches/cache-fields.json");
        ObjectNode expectedData = (ObjectNode) batch.remove("expectedData");
        batch.remove("description");
        batch.put("shopId", shop.toString());
        batch.put("batchId", UUID.randomUUID().toString());
        List<String[]> renames = new ArrayList<>();
        for (JsonNode t : batch.get("things")) {
            String fresh = UUID.randomUUID().toString();
            renames.add(new String[] {t.get("id").asText(), fresh});
            ((ObjectNode) t).put("id", fresh);
            ((ObjectNode) t).put("shopId", shop.toString());
        }
        ensureInMemoryRegistry();
        java.util.Map<String, Double> before = new java.util.HashMap<>();
        CacheFields.BY_KIND.forEach((kind, fields) -> fields.forEach(f -> before.put(kind + "." + f, stripped(kind, f))));
        JsonNode res = push(batch);
        assertEquals(3, res.get("acceptedIds").size(), res.toString());
        CacheFields.BY_KIND.forEach((kind, fields) -> fields.forEach(f ->
                assertEquals(before.get(kind + "." + f) + 1, stripped(kind, f), "stripped and counted: " + kind + "." + f)));

        JsonNode pulled = pullAll(owner);
        for (String[] r : renames) {
            JsonNode got = thing(pulled, r[1]);
            assertEquals(expectedData.get(r[0]), got.get("data"));
            expectedData.get(r[0]).fieldNames().forEachRemaining(f -> assertTrue(got.get("fieldClock").has(f)));
            assertEquals(expectedData.get(r[0]).size(), got.get("fieldClock").size(), "no clock for cache fields");
        }
    }

    @Test
    void cacheFieldListMatchesTheContract() {
        assertEquals(Set.of("totalDebtPesewas"), CacheFields.forKind("customer"));
        assertEquals(Set.of("amountPesewas", "status", "installmentsRemaining", "totalInstallments",
                "installmentPaymentCarryPesewas", "nextDueDate", "isInstallmentPlan", "total_owed"),
                CacheFields.forKind("debt"));
        assertEquals(Set.of("onHandMilli"), CacheFields.forKind("product"));
        assertTrue(CacheFields.forKind("supplier").isEmpty());
    }

    @Test
    void deviceOnlyFieldsAreStrippedAndCounted() {
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        ObjectNode changes = (ObjectNode) customer.get("changes");
        changes.put("ghanaCardNumber", "GHA-123456789-0");
        changes.putObject("idCard").put("Ghana_Card_No", "GHA-123456789-0").put("kind", "national");
        ObjectNode reminder = Fixtures.record("events/reminder.json", shop);
        ObjectNode payload = (ObjectNode) reminder.get("payload");
        payload.put("ghanacard", "GHA-123456789-0");
        payload.putArray("signatureStrokes").addObject().put("x", 1);

        ensureInMemoryRegistry();
        double cardBefore = stripped("customer", DeviceOnly.GHANA_CARD);
        double eventCardBefore = stripped("reminder", DeviceOnly.GHANA_CARD);
        double strokesBefore = stripped("reminder", DeviceOnly.STROKES);
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(reminder), List.of(customer)));
        assertEquals(List.of(reminder.get("id").asText(), customer.get("id").asText()), ids(res.get("acceptedIds")));
        assertEquals(cardBefore + 2, stripped("customer", DeviceOnly.GHANA_CARD));
        assertEquals(eventCardBefore + 1, stripped("reminder", DeviceOnly.GHANA_CARD));
        assertEquals(strokesBefore + 1, stripped("reminder", DeviceOnly.STROKES));

        JsonNode pulled = pullAll(owner);
        assertEquals(Fixtures.load("events/reminder.json").get("payload"), pulled.get("events").get(0).get("payload"));
        JsonNode got = thing(pulled, customer.get("id").asText());
        assertFalse(got.get("data").has("ghanaCardNumber"));
        assertFalse(got.get("fieldClock").has("ghanaCardNumber"));
        assertEquals(Fixtures.JSON.createObjectNode().put("kind", "national"), got.get("data").get("idCard"));
    }

    @Test
    void aClockAWeekAheadIsRejected() {
        long weekAhead = Instant.now().plus(7, ChronoUnit.DAYS).toEpochMilli();
        ObjectNode event = Fixtures.record("events/payment.json", shop);
        event.put("createdAt", weekAhead);
        ObjectNode thing = Fixtures.record("things/customer.json", shop);
        thing.put("at", weekAhead);
        ObjectNode deletedAhead = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) deletedAhead.get("changes")).put("deletedAt", weekAhead);
        ObjectNode ok = Fixtures.record("events/payment.json", shop);
        ok.put("createdAt", Instant.now().plus(1, ChronoUnit.HOURS).toEpochMilli());
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(event, ok), List.of(thing, deletedAhead)));
        assertEquals(List.of(ok.get("id").asText()), ids(res.get("acceptedIds")));
        assertEquals(List.of("future_time", "future_time", "future_time"), res.get("rejected").findValuesAsText("reason"));
    }

    @Test
    void timesMustBeEpochMillisecondIntegers() {
        ObjectNode iso = Fixtures.record("events/payment.json", shop);
        iso.put("createdAt", "2026-11-30T09:15:00Z");
        ObjectNode decimal = Fixtures.record("events/payment.json", shop);
        decimal.put("createdAt", 1796030100000.5);
        ObjectNode seconds = Fixtures.record("events/payment.json", shop);
        seconds.put("createdAt", 1796030100L);
        ObjectNode isoAt = Fixtures.record("things/customer.json", shop);
        isoAt.put("at", "2026-11-30T07:05:00Z");
        ObjectNode isoDeleted = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) isoDeleted.get("changes")).put("deletedAt", "2026-11-30T07:05:00Z");
        ObjectNode isoCreated = Fixtures.record("things/customer.json", shop);
        ((ObjectNode) isoCreated.get("changes")).put("createdAt", "2026-11-30T07:05:00Z");
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(iso, decimal, seconds),
                List.of(isoAt, isoDeleted, isoCreated)));
        assertEquals(0, res.get("acceptedIds").size(), res.toString());
        assertEquals(Collections.nCopies(6, "invalid"), res.get("rejected").findValuesAsText("reason"));
    }

    @Test
    void timesComeBackAsTheSameEpochMilliseconds() {
        ObjectNode customer = Fixtures.record("things/customer.json", shop);
        ObjectNode deleted = Fixtures.record("things/customer.json", shop);
        deleted.put("at", 1796022300123L);
        ((ObjectNode) deleted.get("changes")).put("deletedAt", 1796022300123L);
        ObjectNode sale = Fixtures.record("events/transaction.json", shop);
        push(Fixtures.batch(shop, deviceA, List.of(sale), List.of(customer, deleted)));
        JsonNode pulled = pullAll(owner);

        JsonNode event = pulled.get("events").get(0);
        assertEquals(1796025600120L, event.get("createdAt").asLong());
        assertTrue(event.get("createdAt").isIntegralNumber());
        assertTrue(event.get("receivedAt").isIntegralNumber());
        JsonNode got = thing(pulled, deleted.get("id").asText());
        assertEquals(1796022300123L, got.get("deletedAt").asLong());
        assertEquals(1796022300123L, got.get("updatedAt").asLong());
        assertEquals(1796022300123L, got.get("fieldClock").get("deletedAt").get("t").asLong());
        assertEquals(1796022300000L, got.get("data").get("createdAt").asLong());
        assertTrue(thing(pulled, customer.get("id").asText()).get("updatedAt").isIntegralNumber());
    }

    @Test
    void nonIntegerMoneyAndUnknownTypeOrKindAreRejected() {
        ObjectNode decimal = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) decimal.get("payload")).put("items_json", "[{\"unitPricePesewas\":12.5}]");
        ObjectNode stringMoney = Fixtures.record("things/product.json", shop);
        ((ObjectNode) stringMoney.get("changes")).put("defaultPricePesewas", "1200");
        ObjectNode unknownType = Fixtures.record("events/payment.json", shop);
        unknownType.put("type", "reviewFlag");
        ObjectNode unknownKind = Fixtures.record("things/customer.json", shop);
        unknownKind.put("kind", "settings");
        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(decimal, unknownType), List.of(stringMoney, unknownKind)));
        assertEquals(0, res.get("acceptedIds").size());
        assertEquals(List.of("non_integer_money", "unknown_type", "non_integer_money", "unknown_kind"),
                res.get("rejected").findValuesAsText("reason"));
    }

    ObjectNode saleWithLines(String itemsJson) {
        ObjectNode sale = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) sale.get("payload")).put("items_json", itemsJson);
        return sale;
    }

    @Test
    void moneyMustBeWholePesewasEverywhereIncludingInsideItemsJson() {
        ObjectNode goodSale = saleWithLines(
                "[{\"productId\":\"p1\",\"quantityMilli\":2000,\"unit\":\"piece\",\"unitPricePesewas\":1200,\"total_amount\":2400,\"cost_at_sale_pesewas\":null}]");
        ObjectNode decimalTotal = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) decimalTotal.get("payload")).put("total_amount", 24.5);
        ObjectNode decimalLinePrice = saleWithLines("[{\"unitPricePesewas\":12.5,\"total_amount\":2400}]");
        ObjectNode stringLineTotal = saleWithLines("[{\"unitPricePesewas\":1200,\"total_amount\":\"2400\"}]");
        ObjectNode decimalLineCost = saleWithLines("[{\"unitPricePesewas\":1200,\"cost_at_sale_pesewas\":899.99}]");
        ObjectNode notAString = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) notAString.get("payload")).putArray("items_json").addObject().put("total_amount", 1);
        ObjectNode notJson = saleWithLines("[{\"total_amount\":1");
        ObjectNode notAList = saleWithLines("{\"total_amount\":1}");
        ObjectNode decimalStockCost = Fixtures.record("events/stockEvent.json", shop);
        ((ObjectNode) decimalStockCost.get("payload")).put("unitCostPesewas", 8.5);

        ObjectNode goodDebt = Fixtures.record("things/debt.json", shop);
        ((ObjectNode) goodDebt.get("changes")).put("installmentAmount", 1000);
        ObjectNode decimalInstallment = Fixtures.record("things/debt.json", shop);
        ((ObjectNode) decimalInstallment.get("changes")).put("installmentAmount", 333.33);
        ObjectNode stringCost = Fixtures.record("things/product.json", shop);
        ((ObjectNode) stringCost.get("changes")).put("cost_price_pesewas", "900");

        JsonNode res = push(Fixtures.batch(shop, deviceA,
                List.of(goodSale, decimalTotal, decimalLinePrice, stringLineTotal, decimalLineCost, notAString, notJson,
                        notAList, decimalStockCost),
                List.of(goodDebt, decimalInstallment, stringCost)));
        assertEquals(List.of(goodSale.get("id").asText(), goodDebt.get("id").asText()), ids(res.get("acceptedIds")));
        assertEquals(List.of("non_integer_money", "non_integer_money", "non_integer_money", "non_integer_money",
                "invalid", "invalid", "invalid", "non_integer_money", "non_integer_money", "non_integer_money"),
                res.get("rejected").findValuesAsText("reason"));
        assertEquals(goodSale.get("payload").get("items_json"),
                pullAll(owner).get("events").get(0).get("payload").get("items_json"), "items_json comes back as the same string");
    }

    static String itemLine(String quantityAndUnit) {
        return "{\"productId\":\"p1\"," + quantityAndUnit + ",\"unitPricePesewas\":1200,\"total_amount\":1200}";
    }

    @Test
    void itemLinesWithAWholeQuantityMilliAndAUnitAreAccepted() {
        List<ObjectNode> good = new ArrayList<>();
        for (String q : List.of("\"quantityMilli\":2500,\"unit\":\"kg\"", "\"quantityMilli\":333,\"unit\":\"litre\"",
                "\"quantityMilli\":1000,\"unit\":\"piece\"", "\"quantityMilli\":1,\"unit\":\"kg\"",
                "\"quantityMilli\":1000000000,\"unit\":\"piece\"")) {
            good.add(saleWithLines("[" + itemLine(q) + "]"));
        }
        good.add(saleWithLines("[{\"name\":\"Other amount\",\"unitPricePesewas\":900,\"total_amount\":900}]"));
        good.add(saleWithLines("[{\"productId\":null,\"name\":\"Other amount\",\"total_amount\":900}]"));
        ObjectNode amountOnly = Fixtures.record("events/transaction.json", shop);
        ((ObjectNode) amountOnly.get("payload")).remove("items_json");
        good.add(amountOnly);

        JsonNode res = push(Fixtures.batch(shop, deviceA, good, List.of()));
        assertEquals(0, res.get("rejected").size(), res.toString());
        assertEquals(good.size(), res.get("acceptedIds").size());
    }

    @Test
    void itemLinesWithABadQuantityOrUnitAreRejected() {
        List<ObjectNode> bad = new ArrayList<>();
        for (String q : List.of("0", "-1", "2500.5", "2500.0", "\"2500\"", "null", "1000000001", "18446744073709551617")) {
            bad.add(saleWithLines("[" + itemLine("\"quantityMilli\":" + q + ",\"unit\":\"kg\"") + "]"));
        }
        bad.add(saleWithLines("[" + itemLine("\"unit\":\"kg\"") + "]"));
        bad.add(saleWithLines("[" + itemLine("\"quantity\":1,\"unit\":\"kg\"") + "]"));
        bad.add(saleWithLines("[" + itemLine("\"quantityMilli\":1000") + "]"));
        for (String unit : List.of("null", "\"\"", "5")) {
            bad.add(saleWithLines("[" + itemLine("\"quantityMilli\":1000,\"unit\":" + unit) + "]"));
        }
        bad.add(saleWithLines("[" + itemLine("\"quantityMilli\":1000,\"unit\":\"kg\"") + ","
                + itemLine("\"quantityMilli\":0,\"unit\":\"kg\"") + "]"));

        JsonNode res = push(Fixtures.batch(shop, deviceA, bad, List.of()));
        assertEquals(0, res.get("acceptedIds").size(), res.toString());
        assertEquals(ids(Fixtures.JSON.valueToTree(bad)), ids(res.get("rejected")));
        assertEquals(Collections.nCopies(bad.size(), "invalid_quantity"), res.get("rejected").findValuesAsText("reason"));
        assertEquals(0, pullAll(owner).get("events").size(), "nothing of a rejected sale is stored");
    }

    @Test
    void planStartFieldsAreOrdinaryDebtFieldsMergedPerField() {
        ObjectNode debt = Fixtures.record("things/debt.json", shop);
        String id = debt.get("id").asText();
        long at = debt.get("at").asLong();
        ObjectNode laterCarry = Fixtures.record("things/debt.json", shop);
        laterCarry.put("id", id).put("deviceId", deviceB.toString()).put("at", at + 1000);
        laterCarry.set("changes", Fixtures.JSON.createObjectNode().put("planStartCarryPesewas", 250));
        ObjectNode olderDueDate = Fixtures.record("things/debt.json", shop);
        olderDueDate.put("id", id).put("at", at - 1000);
        olderDueDate.set("changes", Fixtures.JSON.createObjectNode().put("planStartDueDate", "2026-12-01")
                .put("planStartAfterId", "0193a8c0-0000-7000-8000-000000000102"));
        ObjectNode decimalCarry = Fixtures.record("things/debt.json", shop);
        ((ObjectNode) decimalCarry.get("changes")).put("planStartCarryPesewas", 2.5);
        ObjectNode isoStartedAt = Fixtures.record("things/debt.json", shop);
        ((ObjectNode) isoStartedAt.get("changes")).put("planStartedAt", "2026-11-30T09:15:00Z");

        JsonNode res = push(Fixtures.batch(shop, deviceA, List.of(),
                List.of(debt, laterCarry, olderDueDate, decimalCarry, isoStartedAt)));
        assertEquals(List.of(id, id, id), ids(res.get("acceptedIds")), res.toString());
        assertEquals(List.of("non_integer_money", "invalid"), res.get("rejected").findValuesAsText("reason"));

        JsonNode got = thing(pullAll(owner), id);
        JsonNode sent = debt.get("changes");
        assertEquals(250, got.get("data").get("planStartCarryPesewas").asLong(), "the later carry wins");
        assertEquals(deviceB.toString(), got.get("fieldClock").get("planStartCarryPesewas").get("d").asText());
        for (String f : List.of("planStartDueDate", "planStartedAt", "planStartAfterId")) {
            assertEquals(sent.get(f), got.get("data").get(f), "older change loses: " + f);
            assertEquals(at, got.get("fieldClock").get(f).get("t").asLong());
        }
    }

    ObjectNode signature(java.util.function.Consumer<ObjectNode> change) {
        ObjectNode s = Fixtures.record("events/signature.json", shop);
        change.accept((ObjectNode) s.get("payload"));
        return s;
    }

    @Test
    void signatureNamesItsTargetAndNeverCarriesTheDrawing() {
        ObjectNode onSale = signature(p -> { });
        ObjectNode onDebt = signature(p -> p.put("targetType", "debt").put("targetId", UUID.randomUUID().toString()));
        List<ObjectNode> bad = List.of(
                signature(p -> p.remove("targetType")),
                signature(p -> p.put("targetType", "customer")),
                signature(p -> p.put("targetId", "not-a-uuid")),
                signature(p -> p.remove("targetId")),
                signature(p -> p.remove("method")),
                signature(p -> p.remove("source")),
                signature(p -> p.putArray("strokes").addArray().addObject().put("x", 1).put("y", 2)),
                signature(p -> p.put("imageDataUrl", "x")),
                signature(p -> p.putObject("extra").put("signature_png", "x")),
                signature(p -> p.put("note", "data:image/png;base64,iVBORw0KGgo=")));
        List<ObjectNode> all = new ArrayList<>(List.of(onSale, onDebt));
        all.addAll(bad);
        JsonNode res = push(Fixtures.batch(shop, deviceA, all, List.of()));
        assertEquals(List.of(onSale.get("id").asText(), onDebt.get("id").asText()), ids(res.get("acceptedIds")));
        assertEquals(Collections.nCopies(bad.size(), "invalid"), res.get("rejected").findValuesAsText("reason"));
        assertEquals(onSale.get("payload"), pullAll(owner).get("events").get(0).get("payload"));
    }

    @Test
    void batchLimitsAre200RecordsAnd256Kilobytes() {
        List<ObjectNode> many = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            many.add(Fixtures.record("events/reminder.json", shop));
        }
        given().auth().oauth2(owner).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, deviceA, many, List.of()).toString())
                .post("/v1/sync/push").then().statusCode(413);
        assertEquals(0, pullAll(owner).get("events").size(), "nothing from a refused batch is stored");

        JsonNode res = push(Fixtures.batch(shop, deviceA, many.subList(0, 200), List.of()));
        assertEquals(200, res.get("acceptedIds").size());

        ObjectNode big = Fixtures.record("events/reminder.json", shop);
        ((ObjectNode) big.get("payload")).put("note", "x".repeat(SyncResource.MAX_BYTES));
        given().auth().oauth2(owner).contentType(ContentType.JSON)
                .body(Fixtures.batch(shop, deviceA, List.of(big), List.of()).toString())
                .post("/v1/sync/push").then().statusCode(413);
    }
}
