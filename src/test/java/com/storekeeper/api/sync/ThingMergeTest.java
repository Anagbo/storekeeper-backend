package com.storekeeper.api.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.storekeeper.api.sync.ThingMerge.State;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Merge rules, including property-style checks over many random change sets. */
class ThingMergeTest {

    static final String DEV_A = "0190a000-0000-7000-8000-00000000000a";
    static final String DEV_B = "0190a000-0000-7000-8000-00000000000b";
    /** 2026-11-30T08:00:00Z in epoch ms. */
    static final long T0 = 1796025600000L;

    record Change(ObjectNode fields, long at, String device) {
    }

    static long plusSeconds(long t, long s) {
        return t + s * 1000;
    }

    static ObjectNode obj() {
        return JsonNodeFactory.instance.objectNode();
    }

    static State apply(State s, Change c) {
        return ThingMerge.merge(s, c.fields(), c.at(), c.device());
    }

    @Test
    void laterWritePerFieldWinsAndDifferentFieldsBothSurvive() {
        Change a = new Change(obj().put("name", "Rice 5kg").put("defaultPricePesewas", 9000), T0, DEV_A);
        Change b = new Change(obj().put("defaultPricePesewas", 9500), plusSeconds(T0, 60), DEV_B);
        Change c = new Change(obj().put("name", "Rice (5 kg)"), plusSeconds(T0, 30), DEV_A);
        State s = apply(apply(apply(State.empty(), a), b), c);
        assertEquals("Rice (5 kg)", s.fields().get("name").asText());
        assertEquals(9500, s.fields().get("defaultPricePesewas").asInt());
        assertEquals(plusSeconds(T0, 60), s.updatedAt());
        assertEquals(plusSeconds(T0, 30), s.clock().get("name").get("t").asLong());
        assertTrue(s.clock().get("name").get("t").isIntegralNumber(), "clock t is epoch ms, a number");
    }

    @Test
    void sameTimeTieBrokenByDeviceId() {
        Change a = new Change(obj().put("name", "from A"), T0, DEV_A);
        Change b = new Change(obj().put("name", "from B"), T0, DEV_B);
        assertEquals("from B", apply(apply(State.empty(), a), b).fields().get("name").asText());
        assertEquals("from B", apply(apply(State.empty(), b), a).fields().get("name").asText());
    }

    @Test
    void tombstoneBeatsAnOlderUpdateAndAnUpdateNeverResurrects() {
        Change delete = new Change(obj().put("deletedAt", plusSeconds(T0, 100)), plusSeconds(T0, 100), DEV_A);
        Change olderUndelete = new Change(obj().putNull("deletedAt").put("name", "old"), T0, DEV_B);
        Change newerRename = new Change(obj().put("name", "new"), plusSeconds(T0, 200), DEV_B);
        State s1 = apply(apply(State.empty(), delete), olderUndelete);
        State s2 = apply(apply(State.empty(), olderUndelete), delete);
        assertEquals(s1, s2);
        assertNotNull(s1.deletedAt());
        assertNotNull(apply(s1, newerRename).deletedAt());

        Change newerUndelete = new Change(obj().putNull("deletedAt"), plusSeconds(T0, 300), DEV_B);
        assertNull(apply(s1, newerUndelete).deletedAt());
    }

    @Test
    void mergeIsIdempotentAndCommutativeOverRandomChanges() {
        Random rnd = new Random(20261130L);
        String[] fields = {"name", "phone", "defaultPricePesewas", "active", "deletedAt"};
        String[] devices = {DEV_A, DEV_B, "0190a000-0000-7000-8000-00000000000c"};
        for (int round = 0; round < 500; round++) {
            List<Change> changes = new ArrayList<>();
            int n = 1 + rnd.nextInt(6);
            for (int i = 0; i < n; i++) {
                ObjectNode f = obj();
                for (String field : fields) {
                    if (rnd.nextInt(3) == 0) {
                        switch (field) {
                            case "defaultPricePesewas" -> f.put(field, rnd.nextInt(5) * 100);
                            case "active" -> f.put(field, rnd.nextBoolean());
                            case "deletedAt" -> {
                                if (rnd.nextBoolean()) {
                                    f.putNull(field);
                                } else {
                                    f.put(field, plusSeconds(T0, rnd.nextInt(5)));
                                }
                            }
                            default -> f.put(field, "v" + rnd.nextInt(4));
                        }
                    }
                }
                // few distinct times so ties (same t, same or other device) happen often
                changes.add(new Change(f, plusSeconds(T0, rnd.nextInt(3)), devices[rnd.nextInt(devices.length)]));
            }
            State inOrder = State.empty();
            for (Change c : changes) {
                inOrder = apply(inOrder, c);
            }
            List<Change> shuffled = new ArrayList<>(changes);
            Collections.shuffle(shuffled, rnd);
            State otherOrder = State.empty();
            for (Change c : shuffled) {
                otherOrder = apply(otherOrder, c);
            }
            assertEquals(inOrder, otherOrder, "order changed the result in round " + round);

            State twice = inOrder;
            for (Change c : changes) {
                twice = apply(twice, c);
            }
            assertEquals(inOrder, twice, "applying again changed the result in round " + round);
        }
    }
}
