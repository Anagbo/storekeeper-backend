package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Role;
import com.storekeeper.api.access.TestTokens;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Audit S-15: money beyond 10^12 pesewas is invalid, and sale lines are never negative. Pure checks, no server. */
class MoneyBoundsTest {

    static final UUID SHOP = UUID.randomUUID();
    static final Caller OWNER = new Caller(TestTokens.OWNER, Role.OWNER, Set.of(SHOP), UUID.randomUUID());
    static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    static String reason(ObjectNode record) {
        return PushRecords.event(record, SHOP, OWNER, NOW).reason();
    }

    static ObjectNode payment(long amount) {
        ObjectNode e = Fixtures.record("events/payment.json", SHOP);
        e.put("actorId", TestTokens.OWNER.toString());
        ((ObjectNode) e.get("payload")).put("amountPesewas", amount);
        return e;
    }

    static ObjectNode sale(String items) {
        ObjectNode e = Fixtures.record("events/transaction.json", SHOP);
        e.put("actorId", TestTokens.OWNER.toString());
        ((ObjectNode) e.get("payload")).put("items_json", items);
        return e;
    }

    static String line(long unit, long total) {
        return "[{\"productId\":null,\"name\":\"Other amount\",\"quantityMilli\":1000,\"unit\":\"piece\","
                + "\"unitPricePesewas\":" + unit + ",\"total_amount\":" + total + ",\"cost_at_sale_pesewas\":null}]";
    }

    @Test
    void anAmountUpToATrillionPesewasIsAccepted() {
        assertNull(reason(payment(1_000_000_000_000L)));
        assertNull(reason(payment(0)));
    }

    @Test
    void anAmountBeyondItIsInvalidWhateverTheSign() {
        for (long amount : new long[] {1_000_000_000_001L, -1_000_000_000_001L, Long.MAX_VALUE, Long.MIN_VALUE}) {
            assertEquals("invalid", reason(payment(amount)), "amount " + amount);
        }
    }

    @Test
    void aMoneyFieldInsideTheLinesIsCheckedToo() {
        assertEquals("invalid", reason(sale(line(1200, 5_000_000_000_000L))));
        assertNull(reason(sale(line(1200, 1200))));
    }

    @Test
    void aMoneyFieldOfAThingIsChecked() {
        ObjectNode product = Fixtures.record("things/product.json", SHOP);
        ((ObjectNode) product.get("changes")).put("defaultPricePesewas", 2_000_000_000_000L);
        assertEquals("invalid", PushRecords.thing(product, SHOP, OWNER, NOW).reason());
        ((ObjectNode) product.get("changes")).put("defaultPricePesewas", 1200);
        assertNull(PushRecords.thing(product, SHOP, OWNER, NOW).reason());
    }

    @Test
    void aSaleLineWithANegativeTotalOrUnitPriceIsInvalidAsASaleOnly() {
        for (String type : new String[] {"sale", "installment_sale", "installment_addon"}) {
            ObjectNode negativeTotal = sale(line(1200, -1200));
            ((ObjectNode) negativeTotal.get("payload")).put("type", type);
            assertEquals("invalid", reason(negativeTotal), type + " total");
            ObjectNode negativeUnit = sale(line(-1200, 1200));
            ((ObjectNode) negativeUnit.get("payload")).put("type", type);
            assertEquals("invalid", reason(negativeUnit), type + " unit");
            ObjectNode fine = sale(line(1200, 1200));
            ((ObjectNode) fine.get("payload")).put("type", type);
            assertNull(reason(fine), type);
        }
    }

    @Test
    void otherTransactionKindsAndNegativeSignedAmountsAreNotAffected() {
        ObjectNode expense = sale(line(-1200, -1200));
        ((ObjectNode) expense.get("payload")).put("type", "expense");
        assertNull(reason(expense));
        assertNull(reason(payment(500)));
        ObjectNode correction = payment(500);
        ((ObjectNode) correction.get("payload")).put("signedAmountPesewas", -500);
        assertNull(reason(correction));
    }
}
