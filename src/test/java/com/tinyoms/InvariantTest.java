package com.tinyoms;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Arbitraries;

/** Public invariants on STEP N only. Streams do not rest an IOC or duplicate a report. */
class InvariantTest {
    @Property(tries = 50, seed = "42")
    void invariantsHoldAndReplayMatches(@ForAll("scripts") List<String> script) {
        var e = new OrderDriver();
        var frozen = new HashMap<String, String>();
        for (String line : script) {
            e.submit(line);
            Fixture.invariants(e, frozen);
        }
        var again = OrderDriver.run(script);
        org.junit.jupiter.api.Assertions.assertEquals(e.dump(), again.dump());
        org.junit.jupiter.api.Assertions.assertEquals(e.logText(), again.logText());
        Fixture.replayMatches(e);
        int seq = 1;
        for (String row : e.logText().split("\n")) {
            if (row.isEmpty()) {
                continue;
            }
            org.junit.jupiter.api.Assertions.assertTrue(row.startsWith(seq + " "), row);
            seq++;
        }
    }

    @Provide
    Arbitrary<List<String>> scripts() {
        return Arbitraries.randomValue(InvariantTest::script);
    }

    static List<String> script(Random r) {
        var lines = new ArrayList<String>();
        lines.add("SYM AAA 0.0100 10 100000 100000000 10000");
        lines.add("SYM BBB 0.0100 10 100000 100000000 10000");
        lines.add("ACCT A1 1000000");
        lines.add("ACCT A2 1000000");
        var live = new ArrayList<String[]>();
        int cid = 1;
        int n = 12 + r.nextInt(20);
        for (int i = 0; i < n; i++) {
            String acct = r.nextBoolean() ? "A1" : "A2";
            String id = "c" + cid++;
            String sym = r.nextBoolean() ? "AAA" : "BBB";
            int roll = r.nextInt(10);
            if (roll < 7 || live.isEmpty()) {
                char side = r.nextBoolean() ? 'B' : 'S';
                long px = 1_000_000L + (r.nextInt(9) - 4) * 100L;
                long qty = (1 + r.nextInt(4)) * 10L;
                lines.add("NEW " + acct + " " + id + " " + sym + " " + side + " LMT DAY " + qty + " "
                        + Price.format(px));
                live.add(new String[] {acct, id});
            } else if (roll < 9) {
                String[] o = live.remove(r.nextInt(live.size()));
                lines.add("CXL " + o[0] + " " + id + " " + o[1]);
            } else {
                String[] o = live.get(r.nextInt(live.size()));
                long qty = (1 + r.nextInt(4)) * 10L;
                long px = 1_000_000L + (r.nextInt(9) - 4) * 100L;
                lines.add("RPL " + o[0] + " " + id + " " + o[1] + " " + qty + " " + Price.format(px));
            }
            lines.add("STEP N");
        }
        return lines;
    }
}
