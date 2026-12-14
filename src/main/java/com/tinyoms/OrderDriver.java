package com.tinyoms;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Single writer in front of the OMS and the venue. Messages are logged and translated here.
 * Venue events are logged here too, then posted to the OMS. They do not come back through {@link #submit}.
 */
final class OrderDriver {
    final Oms oms = new Oms();
    final Venue venue = new Venue();
    private final StringBuilder log = new StringBuilder();
    int sequence;
    /**
     * Replay still applies order requests, which would enqueue if the venue were attached.
     * Detaching it makes a request a pure OMS event. The logged venue events do the rest.
     */
    private boolean venueEnabled = true;

    OrderDriver() {
        oms.venue = venue;
    }

    static OrderDriver run(List<String> lines) {
        OrderDriver driver = new OrderDriver();
        for (String raw : lines) {
            driver.submit(raw);
        }
        return driver;
    }

    /** Accepts config, an order request, or a venue command. A venue event is rejected. */
    void submit(String raw) {
        String text = raw.strip();
        if (text.isEmpty() || text.charAt(0) == '#') {
            return;
        }
        log.append(++sequence).append(' ').append(text).append('\n');
        applyMessage(sequence, text);
    }

    /** The venue's door. Logged, then delivered to the OMS. Not a message. */
    void post(VenueEvent event) {
        log.append(++sequence).append(' ').append(event.toText()).append('\n');
        oms.onEvent(sequence, event);
    }

    private void applyMessage(int sequenceNumber, String text) {
        DriverMessage message = Commands.parseMessage(text.split(" "));
        switch (message) {
            case Commands.SymbolLine symbol -> oms.onSymbol(symbol);
            case Commands.AccountLine account -> oms.onAccount(account);
            case Commands.NewOrder order -> oms.onEvent(sequenceNumber, order.toEvent());
            case Commands.CancelOrder order -> oms.onEvent(sequenceNumber, order.toEvent());
            case Commands.ReplaceOrder order -> oms.onEvent(sequenceNumber, order.toEvent());
            case Step step -> {
                if (venueEnabled) {
                    venue.step(step.mode(), this::post);
                }
            }
            case EndOfDay endOfDay -> {
                if (venueEnabled) {
                    venue.eod(this::post);
                }
            }
        }
    }

    String logText() {
        return log.toString();
    }

    String dump() {
        StringBuilder out = new StringBuilder();
        List<String> rows = new ArrayList<>();
        for (Order order : oms.orders.values()) {
            rows.add(order.toDumpLine());
        }
        emit(out, rows, true);
        rows.clear();
        for (var entry : oms.positions.entrySet()) {
            if (entry.getValue() != 0) {
                rows.add("POS " + entry.getKey() + " " + entry.getValue());
            }
        }
        emit(out, rows, true);
        rows.clear();
        for (var entry : oms.lastPrices.entrySet()) {
            rows.add("LAST " + entry.getKey() + " " + Price.format(entry.getValue()));
        }
        emit(out, rows, true);
        // Sequence order, not byte order. "REJ 10" sorts before "REJ 2" as text.
        for (Reject reject : oms.rejects) {
            out.append(reject.toDumpLine()).append('\n');
        }
        for (Anomaly anomaly : oms.anomalies) {
            out.append(anomaly.toDumpLine()).append('\n');
        }
        out.append("END ").append(sequence).append('\n');
        return out.toString();
    }

    private static void emit(StringBuilder out, List<String> rows, boolean sort) {
        if (sort) {
            Collections.sort(rows);
        }
        for (String row : rows) {
            out.append(row).append('\n');
        }
    }

    static OrderDriver replay(String text) {
        OrderDriver driver = new OrderDriver();
        driver.venueEnabled = false;
        driver.oms.venue = null;
        int expected = 1;
        for (String raw : text.split("\n", -1)) {
            if (raw.isEmpty()) {
                continue;
            }
            int separator = raw.indexOf(' ');
            int loggedSequence = Integer.parseInt(raw.substring(0, separator));
            if (loggedSequence != expected) {
                throw new IllegalStateException("seq " + loggedSequence + " expected " + expected);
            }
            expected++;
            driver.sequence = loggedSequence;
            String line = raw.substring(separator + 1);
            String kind = line.split(" ", 2)[0];
            // The venue already ran. Its events are in the log. Running STEP again would invent new ones.
            if (kind.equals("STEP") || kind.equals("EOD")) {
                continue;
            }
            driver.applyLogged(loggedSequence, line);
        }
        return driver;
    }

    private void applyLogged(int sequenceNumber, String text) {
        String[] fields = text.split(" ");
        switch (fields[0]) {
            case "ACK", "FILL", "CXLACK", "RPLACK", "REJ", "EXP" ->
                oms.onEvent(sequenceNumber, Commands.parseVenueEvent(fields));
            default -> applyMessage(sequenceNumber, text);
        }
    }
}
