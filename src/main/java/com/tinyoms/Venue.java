package com.tinyoms;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.Consumer;

/** One price-time book per symbol. It does nothing until STEP or EOD, so timing is just line order. */
final class Venue {
    static final String MODE_NORMAL = "N";
    static final String MODE_FILLS_BEFORE_ACK = "R";
    static final String MODE_DUPLICATE = "D";

    enum RequestKind {
        NEW, CANCEL, REPLACE
    }

    final ArrayDeque<VenueOrder> requestQueue = new ArrayDeque<>();
    /** Symbol order is byte order, which is also the order EOD walks the books. */
    final TreeMap<String, Book> books = new TreeMap<>();
    /** Lookup only. EOD and the dump walk the books, never this map. */
    final HashMap<String, VenueOrder> restingByKey = new HashMap<>();
    int nextExecutionNumber = 1;

    static final class VenueOrder {
        RequestKind kind;
        String account;
        String clientId;
        String requestClientId;
        String symbol;
        Side side;
        OrderType orderType;
        TimeInForce timeInForce;
        long price;
        long quantity;
        long cumQty;
        long newQuantity;
        long newPrice;
    }

    static final class Book {
        final TreeMap<Long, ArrayDeque<VenueOrder>> bids = new TreeMap<>();
        final TreeMap<Long, ArrayDeque<VenueOrder>> asks = new TreeMap<>();
    }

    static String id(String account, String clientId) {
        return Order.key(account, clientId);
    }

    void enqueueNew(Order order) {
        VenueOrder request = new VenueOrder();
        request.kind = RequestKind.NEW;
        request.account = order.account;
        request.clientId = order.clientId;
        request.symbol = order.symbol;
        request.side = order.side;
        request.orderType = order.orderType;
        request.timeInForce = order.timeInForce;
        request.price = order.price;
        request.quantity = order.quantity;
        requestQueue.add(request);
    }

    void enqueueCancel(String account, String clientId, String requestClientId) {
        VenueOrder request = new VenueOrder();
        request.kind = RequestKind.CANCEL;
        request.account = account;
        request.clientId = clientId;
        request.requestClientId = requestClientId;
        requestQueue.add(request);
    }

    void enqueueReplace(Order order, String requestClientId, long newQuantity, long newPrice) {
        VenueOrder request = new VenueOrder();
        request.kind = RequestKind.REPLACE;
        request.account = order.account;
        request.clientId = order.clientId;
        request.requestClientId = requestClientId;
        request.newQuantity = newQuantity;
        request.newPrice = newPrice;
        requestQueue.add(request);
    }

    void step(String mode, Consumer<VenueEvent> emit) {
        List<VenueEvent> events = new ArrayList<>();
        while (!requestQueue.isEmpty()) {
            handle(requestQueue.removeFirst(), events);
        }
        if (mode.equals(MODE_FILLS_BEFORE_ACK)) {
            events = deliverFillsBeforeAck(events);
        } else if (mode.equals(MODE_DUPLICATE)) {
            events = duplicateEach(events);
        } else if (!mode.equals(MODE_NORMAL)) {
            throw new IllegalArgumentException("mode " + mode);
        }
        for (VenueEvent event : events) {
            emit.accept(event);
        }
    }

    /**
     * Fills move ahead of the ack that was generated before them. Replace-ack stays ahead of
     * the fills it causes, and expire stays after the ack. Reversing the whole list would
     * expire an order before its fill.
     */
    static List<VenueEvent> deliverFillsBeforeAck(List<VenueEvent> events) {
        List<VenueEvent> delivered = new ArrayList<>();
        VenueEvent heldAck = null;
        for (VenueEvent event : events) {
            if (event instanceof Ack) {
                if (heldAck != null) {
                    delivered.add(heldAck);
                }
                heldAck = event;
            } else if (event instanceof Fill) {
                delivered.add(event);
            } else {
                if (heldAck != null) {
                    delivered.add(heldAck);
                    heldAck = null;
                }
                delivered.add(event);
            }
        }
        if (heldAck != null) {
            delivered.add(heldAck);
        }
        return delivered;
    }

    private static List<VenueEvent> duplicateEach(List<VenueEvent> events) {
        List<VenueEvent> delivered = new ArrayList<>(events.size() * 2);
        for (VenueEvent event : events) {
            delivered.add(event);
            delivered.add(event);
        }
        return delivered;
    }

    void eod(Consumer<VenueEvent> emit) {
        List<VenueEvent> events = new ArrayList<>();
        for (Book book : books.values()) {
            expireSide(book.bids.descendingMap(), events);
            book.bids.clear();
            expireSide(book.asks, events);
            book.asks.clear();
        }
        for (VenueEvent event : events) {
            emit.accept(event);
        }
    }

    private void expireSide(NavigableMap<Long, ArrayDeque<VenueOrder>> levels, List<VenueEvent> events) {
        for (ArrayDeque<VenueOrder> level : levels.values()) {
            for (VenueOrder order : level) {
                events.add(expireReport(order, order.quantity - order.cumQty));
                restingByKey.remove(id(order.account, order.clientId));
            }
        }
    }

    private void handle(VenueOrder request, List<VenueEvent> events) {
        switch (request.kind) {
            case NEW -> onNew(request, events);
            case CANCEL -> onCancel(request, events);
            case REPLACE -> onReplace(request, events);
        }
    }

    private void onNew(VenueOrder order, List<VenueEvent> events) {
        events.add(ackReport(order));
        Book book = books.computeIfAbsent(order.symbol, key -> new Book());
        if (order.timeInForce == TimeInForce.FOK && available(book, order) < order.quantity) {
            // A FOK that cannot finish does not take any liquidity.
            events.add(expireReport(order, order.quantity));
            return;
        }
        match(book, order, events);
        long leavesQuantity = order.quantity - order.cumQty;
        if (leavesQuantity > 0) {
            if (order.orderType == OrderType.LMT && order.timeInForce == TimeInForce.DAY) {
                restOnBook(book, order);
            } else {
                events.add(expireReport(order, leavesQuantity));
            }
        }
    }

    private void onCancel(VenueOrder request, List<VenueEvent> events) {
        VenueOrder resting = restingByKey.remove(id(request.account, request.clientId));
        if (resting == null) {
            events.add(rejectReport(request, "TOO_LATE"));
            return;
        }
        removeFromBook(resting);
        events.add(cancelAckReport(resting, request.requestClientId));
    }

    private void onReplace(VenueOrder request, List<VenueEvent> events) {
        VenueOrder resting = restingByKey.get(id(request.account, request.clientId));
        if (resting == null || request.newQuantity <= resting.cumQty) {
            events.add(rejectReport(request, "TOO_LATE"));
            return;
        }
        // Equal size is not an increase, so it keeps its place. A new price or a larger size goes to the back.
        boolean keepsPriority = request.newPrice == resting.price && request.newQuantity <= resting.quantity;
        if (keepsPriority) {
            resting.quantity = request.newQuantity;
            events.add(replaceAckReport(resting, request));
            return;
        }
        removeFromBook(resting);
        restingByKey.remove(id(resting.account, resting.clientId));
        resting.price = request.newPrice;
        resting.quantity = request.newQuantity;
        events.add(replaceAckReport(resting, request));
        Book book = books.get(resting.symbol);
        match(book, resting, events);
        if (resting.quantity > resting.cumQty) {
            restOnBook(book, resting);
        }
    }

    private static boolean crosses(VenueOrder aggressor, long restingPrice) {
        if (aggressor.orderType == OrderType.MKT) {
            return true;
        }
        if (aggressor.side == Side.B) {
            return restingPrice <= aggressor.price;
        }
        return restingPrice >= aggressor.price;
    }

    /** A buy lifts the cheapest ask. A sell hits the highest bid. The first level that does not cross ends the walk. */
    private static NavigableMap<Long, ArrayDeque<VenueOrder>> oppositeSide(Book book, Side side) {
        if (side == Side.B) {
            return book.asks;
        }
        return book.bids.descendingMap();
    }

    private long available(Book book, VenueOrder aggressor) {
        long total = 0;
        for (var level : oppositeSide(book, aggressor.side).entrySet()) {
            if (!crosses(aggressor, level.getKey())) {
                break;
            }
            for (VenueOrder resting : level.getValue()) {
                total += resting.quantity - resting.cumQty;
            }
        }
        return total;
    }

    private void match(Book book, VenueOrder aggressor, List<VenueEvent> events) {
        NavigableMap<Long, ArrayDeque<VenueOrder>> opposite = oppositeSide(book, aggressor.side);
        while (aggressor.cumQty < aggressor.quantity && !opposite.isEmpty()) {
            var level = opposite.firstEntry();
            if (!crosses(aggressor, level.getKey())) {
                break;
            }
            ArrayDeque<VenueOrder> queue = level.getValue();
            VenueOrder resting = queue.peekFirst();
            long availableQuantity = resting.quantity - resting.cumQty;
            if (availableQuantity <= 0) {
                queue.removeFirst();
                restingByKey.remove(id(resting.account, resting.clientId));
                if (queue.isEmpty()) {
                    opposite.remove(level.getKey());
                }
                continue;
            }
            long fillQuantity = Math.min(aggressor.quantity - aggressor.cumQty, availableQuantity);
            aggressor.cumQty += fillQuantity;
            resting.cumQty += fillQuantity;
            // The aggressor hears the fill first. Both prints use the resting price.
            events.add(fillReport(aggressor, fillQuantity, resting.price));
            events.add(fillReport(resting, fillQuantity, resting.price));
            if (resting.cumQty >= resting.quantity) {
                queue.removeFirst();
                restingByKey.remove(id(resting.account, resting.clientId));
                if (queue.isEmpty()) {
                    opposite.remove(level.getKey());
                }
            }
        }
    }

    private void restOnBook(Book book, VenueOrder order) {
        NavigableMap<Long, ArrayDeque<VenueOrder>> levels = order.side == Side.B ? book.bids : book.asks;
        levels.computeIfAbsent(order.price, price -> new ArrayDeque<>()).addLast(order);
        restingByKey.put(id(order.account, order.clientId), order);
    }

    private void removeFromBook(VenueOrder order) {
        Book book = books.get(order.symbol);
        if (book == null) {
            return;
        }
        NavigableMap<Long, ArrayDeque<VenueOrder>> levels = order.side == Side.B ? book.bids : book.asks;
        ArrayDeque<VenueOrder> queue = levels.get(order.price);
        if (queue == null) {
            return;
        }
        queue.remove(order);
        if (queue.isEmpty()) {
            levels.remove(order.price);
        }
    }

    private String nextExecutionId() {
        return "E" + (nextExecutionNumber++);
    }

    private Ack ackReport(VenueOrder order) {
        return new Ack(nextExecutionId(), order.account, order.clientId);
    }

    private Fill fillReport(VenueOrder order, long quantity, long price) {
        return new Fill(nextExecutionId(), order.account, order.clientId, quantity, price);
    }

    private Expire expireReport(VenueOrder order, long quantity) {
        return new Expire(nextExecutionId(), order.account, order.clientId, quantity);
    }

    private CancelAck cancelAckReport(VenueOrder order, String requestClientId) {
        return new CancelAck(nextExecutionId(), order.account, order.clientId, requestClientId);
    }

    private ReplaceAck replaceAckReport(VenueOrder resting, VenueOrder request) {
        return new ReplaceAck(nextExecutionId(), resting.account, resting.clientId, request.requestClientId,
                request.newQuantity, request.newPrice);
    }

    private VenueReject rejectReport(VenueOrder request, String reason) {
        return new VenueReject(nextExecutionId(), request.account, request.clientId, request.requestClientId, reason);
    }
}
