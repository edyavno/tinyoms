package com.tinyoms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class Fixture {
    private Fixture() {}

    static OrderDriver run(String block) {
        return OrderDriver.run(lines(block));
    }

    static List<String> lines(String block) {
        var out = new ArrayList<String>();
        for (String line : block.strip().split("\n")) {
            String t = line.strip();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    static String sha(String text) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : dig) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** I1, I2, I3, I5, and I6 against fills the OMS actually applied. */
    static void invariants(OrderDriver e, Map<String, String> frozen) {
        var byOrder = new HashMap<String, Long>();
        var byPos = new HashMap<String, Long>();
        var execs = new HashSet<String>();
        for (AppliedFill fill : e.oms.appliedFills) {
            assertTrue(execs.add(fill.executionId), "duplicate exec " + fill.executionId);
            byOrder.merge(fill.account + " " + fill.clientId, Math.abs(fill.signedQuantity), Long::sum);
            byPos.merge(fill.account + " " + fill.symbol, fill.signedQuantity, Long::sum);
        }
        for (Order o : e.oms.orders.values()) {
            assertTrue(o.cumQty >= 0 && o.cumQty <= o.quantity, o.toDumpLine());
            long wantLeaves = o.state.isTerminal() ? 0 : o.quantity - o.cumQty;
            assertEquals(wantLeaves, o.leaves, o.toDumpLine());
            assertEquals(byOrder.getOrDefault(o.key(), 0L).longValue(), o.cumQty, o.toDumpLine());
            if (o.state.isTerminal()) {
                String snap = o.state + " " + o.cumQty;
                String prev = frozen.putIfAbsent(o.key(), snap);
                if (prev != null) {
                    assertEquals(prev, snap, o.key());
                }
            }
        }
        for (var en : byPos.entrySet()) {
            assertEquals(en.getValue().longValue(), e.oms.positions.getOrDefault(en.getKey(), 0L).longValue(), en.getKey());
        }
        for (var en : e.oms.positions.entrySet()) {
            assertEquals(byPos.getOrDefault(en.getKey(), 0L).longValue(), en.getValue().longValue(), en.getKey());
        }
    }

    static void replayMatches(OrderDriver e) {
        String live = e.dump();
        String replay = OrderDriver.replay(e.logText()).dump();
        assertEquals(live, replay);
        assertEquals(sha(live), sha(replay));
    }
}
