package com.tinyoms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

class OmsTest {
    @Test
    void priceIsScaledInteger() {
        assertEquals(100500L, Price.parse("10.0500"));
        assertEquals(700L, Price.parse("0.0700"));
        assertEquals(11500L, Price.parse("1.1500"));
        assertEquals(1L, Price.parse("0.0001"));
        assertEquals("10.0500", Price.format(100500));
        assertEquals("0.0700", Price.format(700));
        assertEquals("0.0000", Price.format(0));
        assertEquals("-1.5000", Price.format(-15000));
        assertThrows(IllegalArgumentException.class, () -> Price.parse("1.15"));
        assertThrows(IllegalArgumentException.class, () -> Price.parse("10"));
    }

    @Test
    void restAckDumpAndLogAreCanonical() {
        var e = Fixture.run("""
                # ignored
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000

                NEW A a AAA B LMT DAY 10 10.0000
                STEP
                """);
        assertEquals("""
                1 SYM AAA 0.0100 1 1000 1000000 10000
                2 ACCT A 1000
                3 NEW A a AAA B LMT DAY 10 10.0000
                4 STEP
                5 ACK E1 A a
                """, e.logText());
        assertEquals("""
                ORDER A a AAA B LMT DAY Acknowledged 10 10.0000 0 10
                END 5
                """, e.dump());
        assertEquals(1, e.venue.restingByKey.size());
        Fixture.replayMatches(e);
    }

    @Test
    void crossSetsPositionAndLast() {
        var e = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW A a AAA B LMT DAY 10 10.0000
                STEP
                NEW B b AAA S LMT DAY 10 10.0000
                STEP
                """);
        assertEquals("""
                ORDER A a AAA B LMT DAY Filled 10 10.0000 10 0
                ORDER B b AAA S LMT DAY Filled 10 10.0000 10 0
                POS A AAA 10
                POS B AAA -10
                LAST AAA 10.0000
                END 11
                """, e.dump());
        Fixture.invariants(e, new HashMap<>());
        Fixture.replayMatches(e);
        assertTrue(e.venue.restingByKey.isEmpty());
    }

    @Test
    void selfTradeNetsAndPartialRestAgrees() {
        var self = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                NEW A s AAA S LMT DAY 10 10.0000
                STEP
                NEW A b AAA B LMT DAY 10 10.0000
                STEP
                """);
        assertFalse(self.dump().contains("POS "));
        assertEquals(0L, self.oms.positions.getOrDefault("A AAA", 0L));

        var e = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW A s AAA S LMT DAY 100 10.0000
                STEP
                NEW B b AAA B LMT DAY 40 10.0000
                STEP
                """);
        Order sell = e.oms.orders.get("A s");
        Order buy = e.oms.orders.get("B b");
        assertEquals(OrderState.PartiallyFilled, sell.state);
        assertEquals(40, sell.cumQty);
        assertEquals(60, sell.leaves);
        assertEquals(OrderState.Filled, buy.state);
        assertEquals(40, buy.cumQty);
        assertEquals(0, buy.leaves);
        assertEquals(sell.cumQty, e.venue.restingByKey.get("A s").cumQty);
        assertFalse(e.venue.restingByKey.containsKey("B b"));
        assertEquals(OrderType.LMT, e.venue.restingByKey.get("A s").orderType);
        assertEquals(TimeInForce.DAY, e.venue.restingByKey.get("A s").timeInForce);
        assertEquals(40L, e.oms.positions.get("B AAA"));
        assertEquals(-40L, e.oms.positions.get("A AAA"));
    }

    @Test
    void marketIocFokAndDayRemainder() {
        var mkt = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 100000
                ACCT A 100000
                ACCT B 100000
                NEW A s AAA S LMT DAY 10 10.0000
                STEP
                NEW B b AAA B LMT DAY 10 10.0000
                STEP
                NEW A s2 AAA S LMT DAY 10 10.0000
                STEP
                NEW B m AAA B MKT IOC 25 -
                STEP
                """);
        Order mo = mkt.oms.orders.get("B m");
        assertEquals(OrderState.Expired, mo.state);
        assertEquals(10, mo.cumQty);
        assertEquals(0, mo.leaves);
        assertFalse(mkt.venue.restingByKey.containsKey("B m"));
        assertEquals(OrderState.Filled, mkt.oms.orders.get("A s2").state);

        var ioc = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 100000
                ACCT A 1000
                ACCT B 1000
                NEW A s AAA S LMT DAY 20 10.0000
                STEP
                NEW B b AAA B LMT IOC 20 10.0000
                STEP
                """);
        assertEquals(OrderState.Filled, ioc.oms.orders.get("B b").state);
        assertEquals(20, ioc.oms.orders.get("B b").cumQty);
        assertFalse(ioc.venue.restingByKey.containsKey("B b"));

        var fokMiss = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 100000
                ACCT A 1000
                ACCT B 1000
                NEW A s AAA S LMT DAY 10 10.0000
                STEP
                NEW B b AAA B LMT FOK 20 10.0000
                STEP
                """);
        assertEquals(OrderState.Expired, fokMiss.oms.orders.get("B b").state);
        assertEquals(0, fokMiss.oms.orders.get("B b").cumQty);
        assertEquals(0, fokMiss.oms.orders.get("A s").cumQty);
        assertTrue(fokMiss.venue.restingByKey.containsKey("A s"));

        var fokHit = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 100000
                ACCT A 1000
                ACCT B 1000
                NEW A s AAA S LMT DAY 20 10.0000
                STEP
                NEW B b AAA B LMT FOK 20 10.0000
                STEP
                """);
        assertEquals(OrderState.Filled, fokHit.oms.orders.get("B b").state);
        assertEquals(20, fokHit.oms.orders.get("A s").cumQty);
    }

    @Test
    void riskRejectsFirstFailure() {
        var e = Fixture.run("""
                SYM AAA 0.0100 10 100 1000 100
                SYM BBB 0.0100 10 1000 1000000 10000
                ACCT A 100000
                ACCT P 50
                NEW A n1 AAA B LMT DAY 10 10.0000
                NEW A n1 AAA B LMT DAY 10 10.0000
                NEW Z n2 AAA B LMT DAY 10 10.0000
                NEW A n3 ZZZ B LMT DAY 10 10.0000
                NEW A n4 AAA B MKT DAY 10 -
                NEW A n5 AAA B LMT DAY 15 10.0000
                NEW A n6 AAA B LMT DAY 0 10.0000
                NEW A n7 AAA B LMT DAY 200 10.0000
                NEW A n8 AAA B LMT DAY 10 10.0050
                NEW A n9 AAA B MKT IOC 10 -
                NEW A s1 AAA S LMT DAY 10 10.0000
                STEP
                NEW A n10 AAA B LMT DAY 10 10.1000
                NEW A n11 AAA B LMT DAY 10 10.1100
                NEW A n12 AAA B LMT DAY 100 10.1000
                NEW A n13 AAA B LMT DAY 100 10.0000
                NEW P p1 BBB B LMT DAY 40 10.0000
                STEP
                NEW P p2 BBB B LMT DAY 20 10.0000
                NEW P p3 BBB B LMT DAY 10 10.0000
                NEW P s1 BBB S LMT DAY 40 11.0000
                STEP
                NEW P s2 BBB S LMT DAY 20 11.0000
                NEW P s3 BBB S LMT DAY 10 11.0000
                CXL A x1 missing
                """);
        String d = e.dump();
        assertTrue(d.contains(" n1 DUP_CID"));
        assertTrue(d.contains(" Z n2 UNKNOWN"));
        assertTrue(d.contains(" n3 UNKNOWN"));
        assertTrue(d.contains(" n4 BAD_TIF"));
        assertTrue(d.contains(" n5 BAD_QTY"));
        assertTrue(d.contains(" n6 BAD_QTY"));
        assertTrue(d.contains(" n7 BAD_QTY"));
        assertTrue(d.contains(" n8 BAD_PX"));
        assertTrue(d.contains(" n9 NO_REF"));
        assertTrue(d.contains(" n11 COLLAR"));
        assertTrue(d.contains(" n12 NOTIONAL"));
        assertTrue(d.contains(" p2 POSITION"));
        assertTrue(d.contains(" s2 POSITION"));
        assertTrue(d.contains(" x1 UNKNOWN"));
        assertFalse(d.contains("n10 COLLAR"));
        assertFalse(d.contains("n13 NOTIONAL"));
        assertFalse(d.contains("p3 POSITION"));
        assertFalse(d.contains("s3 POSITION"));
        assertEquals(OrderState.Acknowledged, e.oms.orders.get("A n10").state);
        assertEquals(OrderState.Acknowledged, e.oms.orders.get("A n13").state);
        assertEquals(OrderState.Acknowledged, e.oms.orders.get("P p3").state);
        assertEquals(OrderState.New, e.oms.orders.get("P s3").state);
        assertEquals(OrderState.Rejected, e.oms.orders.get("A n4").state);
        assertEquals(0, e.oms.orders.get("A n4").leaves);
        assertEquals(OrderState.Rejected, e.oms.orders.get("A n6").state);
        assertEquals(0, e.oms.orders.get("A n6").quantity);
        assertEquals(1, e.oms.orders.keySet().stream().filter(k -> k.equals("A n1")).count());
        Fixture.invariants(e, new HashMap<>());
        Fixture.replayMatches(e);
    }

    @Test
    void cancelReplacePriorityAndCrossingReplace() {
        var pending = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                NEW A a AAA S LMT DAY 10 10.0000
                CXL A x a
                """);
        assertEquals(OrderState.New, pending.oms.orders.get("A a").state);
        assertTrue(pending.dump().contains(" x PENDING"));

        var cxl = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW A a AAA S LMT DAY 10 10.0000
                STEP
                CXL A x a
                STEP
                NEW B b AAA B LMT DAY 10 10.0000
                STEP
                """);
        assertEquals(OrderState.Canceled, cxl.oms.orders.get("A a").state);
        assertEquals(0, cxl.oms.orders.get("A a").leaves);
        assertEquals(0, cxl.oms.orders.get("B b").cumQty);
        assertEquals(OrderState.Acknowledged, cxl.oms.orders.get("B b").state);

        var pri = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW A s1 AAA S LMT DAY 100 10.0000
                STEP
                NEW A s2 AAA S LMT DAY 100 10.0000
                STEP
                RPL A r1 s1 50 10.0000
                STEP
                NEW B b AAA B LMT DAY 50 10.0000
                STEP
                """);
        assertEquals(OrderState.Filled, pri.oms.orders.get("A s1").state);
        assertEquals(50, pri.oms.orders.get("A s1").quantity);
        assertEquals(50, pri.oms.orders.get("A s1").cumQty);
        assertEquals(0, pri.oms.orders.get("A s2").cumQty);
        assertEquals(OrderState.Acknowledged, pri.oms.orders.get("A s2").state);

        var cross = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW B bid AAA B LMT DAY 10 9.0000
                STEP
                NEW A ask AAA S LMT DAY 10 10.0000
                STEP
                RPL B r bid 10 10.0000
                STEP
                """);
        assertEquals(OrderState.Filled, cross.oms.orders.get("B bid").state);
        assertEquals(OrderState.Filled, cross.oms.orders.get("A ask").state);
        assertEquals(100000L, cross.oms.lastPrices.get("AAA").longValue());
        assertEquals(10, cross.oms.orders.get("B bid").cumQty);
        Fixture.replayMatches(pri);
        Fixture.replayMatches(cross);
    }

    @Test
    void duplicateFillOnFilledOrderIsAnomaly() {
        var e = Fixture.run("""
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                ACCT B 1000
                NEW A a AAA B LMT DAY 10 10.0000
                STEP
                NEW B b AAA S LMT DAY 10 10.0000
                STEP
                """);
        String fill = null;
        for (String row : e.logText().split("\n")) {
            String body = row.substring(row.indexOf(' ') + 1);
            if (body.startsWith("FILL ")) {
                fill = body;
            }
        }
        long cum = e.oms.orders.get("A a").cumQty;
        long pos = e.oms.positions.get("A AAA");
        e.post(Commands.parseVenueEvent(fill.split(" ")));
        assertEquals(cum, e.oms.orders.get("A a").cumQty);
        assertEquals(pos, e.oms.positions.get("A AAA"));
        assertEquals(OrderState.Filled, e.oms.orders.get("A a").state);
        assertTrue(e.dump().contains("DUP_EXEC"));
        assertFalse(e.dump().contains("LATE"));
    }

    @Test
    void endOfDayWalksBooksInOrder() {
        var e = Fixture.run("""
                SYM BBB 0.0100 1 1000 1000000 10000
                SYM AAA 0.0100 1 1000 1000000 10000
                ACCT A 1000
                NEW A b BBB B LMT DAY 2 9.0000
                STEP
                NEW A a AAA S LMT DAY 3 8.0000
                NEW A c AAA B LMT DAY 4 7.0000
                STEP
                EOD
                """);
        var exps = new java.util.ArrayList<String>();
        for (String row : e.logText().split("\n")) {
            String body = row.substring(row.indexOf(' ') + 1);
            if (body.startsWith("EXP ")) {
                exps.add(body.split(" ")[2] + " " + body.split(" ")[3]);
            }
        }
        assertEquals(java.util.List.of("A c", "A a", "A b"), exps);
        assertEquals(OrderState.Expired, e.oms.orders.get("A a").state);
        assertEquals(0, e.oms.orders.get("A c").leaves);
        assertTrue(e.venue.restingByKey.isEmpty());
        Fixture.replayMatches(e);
    }

    @Test
    void cliAndGeneratedReplay() throws Exception {
        var dir = Files.createTempDirectory("tinyoms");
        var in = dir.resolve("in.txt");
        var log = dir.resolve("run.log");
        var dump = dir.resolve("live.txt");
        var again = dir.resolve("replay.txt");
        Files.writeString(in, Gen.text(7, 40));
        assertEquals(0, Main.run(new String[] {"run", in.toString(), log.toString(), dump.toString()}));
        assertEquals(0, Main.run(new String[] {"replay", log.toString(), again.toString()}));
        String live = Files.readString(dump);
        assertEquals(live, Files.readString(again));
        assertEquals(Fixture.sha(live), Fixture.sha(Files.readString(again)));
        assertEquals(2, Main.run(new String[] {"nope"}));

        String a = Gen.text(99, 300);
        String b = Gen.text(99, 300);
        assertEquals(a, b);
        var e = OrderDriver.run(Fixture.lines(a));
        var e2 = OrderDriver.run(Fixture.lines(a));
        assertEquals(e.logText(), e2.logText());
        assertEquals(e.dump(), e2.dump());
        Fixture.replayMatches(e);
        Fixture.invariants(e, new HashMap<>());
    }
}
