package com.tinyoms;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

/** Order state machine, pre-trade risk, and venue-report application. */
final class Oms {
    /**
     * Any pair that is not listed is illegal. A client command then rejects and a venue
     * report becomes an anomaly. The order does not change.
     */
    enum Event {
        ACK, FILL, CLIENT_CANCEL, CLIENT_REPLACE, CANCEL_ACK, REPLACE_ACK, VENUE_REJECT, EXPIRE
    }

    record Transition(OrderState from, Event event) {}

    static final List<Transition> TRANSITIONS = List.of(
            new Transition(OrderState.New, Event.ACK),
            new Transition(OrderState.New, Event.FILL),
            new Transition(OrderState.Acknowledged, Event.FILL),
            new Transition(OrderState.PartiallyFilled, Event.FILL),
            new Transition(OrderState.Replaced, Event.FILL),
            new Transition(OrderState.Acknowledged, Event.CLIENT_CANCEL),
            new Transition(OrderState.PartiallyFilled, Event.CLIENT_CANCEL),
            new Transition(OrderState.Replaced, Event.CLIENT_CANCEL),
            new Transition(OrderState.Acknowledged, Event.CLIENT_REPLACE),
            new Transition(OrderState.PartiallyFilled, Event.CLIENT_REPLACE),
            new Transition(OrderState.Replaced, Event.CLIENT_REPLACE),
            new Transition(OrderState.PendingCancel, Event.FILL),
            new Transition(OrderState.PendingReplace, Event.FILL),
            new Transition(OrderState.PendingCancel, Event.CANCEL_ACK),
            new Transition(OrderState.PendingReplace, Event.REPLACE_ACK),
            new Transition(OrderState.PendingCancel, Event.VENUE_REJECT),
            new Transition(OrderState.PendingReplace, Event.VENUE_REJECT),
            new Transition(OrderState.New, Event.EXPIRE),
            new Transition(OrderState.Acknowledged, Event.EXPIRE),
            new Transition(OrderState.PartiallyFilled, Event.EXPIRE),
            new Transition(OrderState.Replaced, Event.EXPIRE),
            new Transition(OrderState.PendingCancel, Event.EXPIRE),
            new Transition(OrderState.PendingReplace, Event.EXPIRE));

    final TreeMap<String, SymbolConfig> symbols = new TreeMap<>();
    final TreeMap<String, AccountConfig> accounts = new TreeMap<>();
    final TreeMap<String, Order> orders = new TreeMap<>();
    /** Key is "account symbol". TreeMap so the dump order does not depend on hash iteration. */
    final TreeMap<String, Long> positions = new TreeMap<>();
    final TreeMap<String, Long> lastPrices = new TreeMap<>();
    final HashSet<String> usedClientIds = new HashSet<>();
    final HashSet<String> seenExecutionIds = new HashSet<>();
    final ArrayList<Reject> rejects = new ArrayList<>();
    final ArrayList<Anomaly> anomalies = new ArrayList<>();
    final ArrayList<AppliedFill> appliedFills = new ArrayList<>();
    /** Null during replay, so a command cannot reach the book. */
    Venue venue;

    static boolean isLegal(OrderState state, Event event) {
        return TRANSITIONS.contains(new Transition(state, event));
    }

    void onSymbol(Commands.SymbolLine line) {
        symbols.put(line.name(), new SymbolConfig(line.name(), line.tick(), line.lot(), line.maxQuantity(),
                line.maxNotional(), line.collarBasisPoints()));
    }

    void onAccount(Commands.AccountLine line) {
        accounts.put(line.name(), new AccountConfig(line.name(), line.maxPosition()));
    }

    /**
     * The only OMS door. Order events come from the driver. Venue events come from the book.
     * A raw NEW or FILL line is not accepted here.
     */
    void onEvent(int sequence, OmsEvent event) {
        switch (event) {
            case NewOrderEvent newOrder -> onNew(sequence, newOrder);
            case CancelOrderEvent cancel -> onCancel(sequence, cancel);
            case ReplaceOrderEvent replace -> onReplace(sequence, replace);
            case VenueEvent venueEvent -> onVenueEvent(sequence, venueEvent);
        }
    }

    private void onNew(int sequence, NewOrderEvent event) {
        if (!reserveClientId(sequence, event.account(), event.clientId())) {
            return;
        }
        RejectReason reason = risk(event.account(), event.symbol(), event.side(), event.orderType(),
                event.timeInForce(), event.quantity(), event.price(), null);
        // A rejected order is still dumped. A negative quantity would make cum <= qty false.
        long storedQuantity = Math.max(event.quantity(), 0);
        long storedPrice = Math.max(event.price(), 0);
        Order order = new Order(event.account(), event.clientId(), event.symbol(), event.side(),
                event.orderType(), event.timeInForce(), storedQuantity, storedPrice);
        order.state = reason == null ? OrderState.New : OrderState.Rejected;
        order.leaves = reason == null ? order.quantity : 0;
        orders.put(order.key(), order);
        if (reason != null) {
            recordReject(sequence, event.account(), event.clientId(), reason);
            return;
        }
        if (venue != null) {
            venue.enqueueNew(order);
        }
    }

    private void onCancel(int sequence, CancelOrderEvent event) {
        if (!reserveClientId(sequence, event.account(), event.clientId())) {
            return;
        }
        Order order = acceptCancelOrReplace(sequence, event.account(), event.clientId(),
                event.originalClientId(), Event.CLIENT_CANCEL);
        if (order == null) {
            return;
        }
        order.previousState = order.state;
        order.state = OrderState.PendingCancel;
        if (venue != null) {
            venue.enqueueCancel(order.account, order.clientId, event.clientId());
        }
    }

    private void onReplace(int sequence, ReplaceOrderEvent event) {
        if (!reserveClientId(sequence, event.account(), event.clientId())) {
            return;
        }
        Order order = acceptCancelOrReplace(sequence, event.account(), event.clientId(),
                event.originalClientId(), Event.CLIENT_REPLACE);
        if (order == null) {
            return;
        }
        RejectReason reason = risk(event.account(), order.symbol, order.side, order.orderType, order.timeInForce,
                event.newQuantity(), event.newPrice(), order);
        if (reason != null) {
            recordReject(sequence, event.account(), event.clientId(), reason);
            return;
        }
        order.previousState = order.state;
        order.pendingQuantity = event.newQuantity();
        order.pendingPrice = event.newPrice();
        order.state = OrderState.PendingReplace;
        if (venue != null) {
            venue.enqueueReplace(order, event.clientId(), event.newQuantity(), event.newPrice());
        }
    }

    /**
     * The id is consumed even when the command later fails, so a retry is DUP_CID.
     * The duplicate itself records only the reject and does not create another order.
     */
    private boolean reserveClientId(int sequence, String account, String clientId) {
        if (usedClientIds.add(Order.key(account, clientId))) {
            return true;
        }
        recordReject(sequence, account, clientId, RejectReason.DUP_CID);
        return false;
    }

    /**
     * State is checked before quantity and price. A cancel of an order that is still New
     * is PENDING, even when the rest of the command would also have failed a later check.
     */
    private Order acceptCancelOrReplace(int sequence, String account, String clientId, String originalClientId,
            Event event) {
        Order order = orders.get(Order.key(account, originalClientId));
        if (!accounts.containsKey(account) || order == null) {
            recordReject(sequence, account, clientId, RejectReason.UNKNOWN);
            return null;
        }
        if (order.state == OrderState.New || order.state.isPending()) {
            recordReject(sequence, account, clientId, RejectReason.PENDING);
            return null;
        }
        if (!isLegal(order.state, event)) {
            recordReject(sequence, account, clientId, RejectReason.ILLEGAL);
            return null;
        }
        return order;
    }

    /**
     * First failure wins. {@code amending} is the order being replaced, or null for a new order.
     * On a replace the position check uses the new leaves and leaves the old order out of the open sum.
     */
    RejectReason risk(String account, String symbol, Side side, OrderType orderType, TimeInForce timeInForce,
            long quantity, long price, Order amending) {
        AccountConfig accountConfig = accounts.get(account);
        SymbolConfig symbolConfig = symbols.get(symbol);
        if (accountConfig == null || symbolConfig == null) {
            return RejectReason.UNKNOWN;
        }
        if (orderType == OrderType.MKT && timeInForce == TimeInForce.DAY) {
            return RejectReason.BAD_TIF;
        }
        if (quantity <= 0 || symbolConfig.lot <= 0 || quantity % symbolConfig.lot != 0
                || quantity > symbolConfig.maxQuantity) {
            return RejectReason.BAD_QTY;
        }
        if (orderType == OrderType.LMT
                && (price <= 0 || symbolConfig.tick <= 0 || price % symbolConfig.tick != 0)) {
            return RejectReason.BAD_PX;
        }
        Long reference = lastPrices.get(symbol);
        if (orderType == OrderType.MKT && reference == null) {
            return RejectReason.NO_REF;
        }
        long effectivePrice = orderType == OrderType.LMT ? price : reference;
        if (effectivePrice * quantity > symbolConfig.maxNotional * Price.SCALE) {
            return RejectReason.NOTIONAL;
        }
        // Equality is allowed. One tick past the collar fails.
        if (orderType == OrderType.LMT && reference != null
                && Math.abs(price - reference) * Price.SCALE > reference * symbolConfig.collarBasisPoints) {
            return RejectReason.COLLAR;
        }
        long openBuys = 0;
        long openSells = 0;
        for (Order order : orders.values()) {
            if (order.account.equals(account) && order.symbol.equals(symbol)) {
                if (order.side == Side.B) {
                    openBuys += order.leaves;
                } else {
                    openSells += order.leaves;
                }
            }
        }
        long addedLeaves = quantity;
        if (amending != null) {
            if (amending.side == Side.B) {
                openBuys -= amending.leaves;
            } else {
                openSells -= amending.leaves;
            }
            addedLeaves = quantity - amending.cumQty;
        }
        long held = positions.getOrDefault(account + " " + symbol, 0L);
        if (side == Side.B) {
            if (held + openBuys + addedLeaves > accountConfig.maxPosition) {
                return RejectReason.POSITION;
            }
        } else if (held - openSells - addedLeaves < -accountConfig.maxPosition) {
            return RejectReason.POSITION;
        }
        return null;
    }

    private void onVenueEvent(int sequence, VenueEvent event) {
        String executionId = event.executionId();
        if (seenExecutionIds.contains(executionId)) {
            recordAnomaly(sequence, executionId, AnomalyReason.DUP_EXEC);
            return;
        }
        seenExecutionIds.add(executionId);
        Order order = orders.get(Order.key(event.account(), event.clientId()));
        if (order == null) {
            recordAnomaly(sequence, executionId, AnomalyReason.UNKNOWN);
            return;
        }
        switch (event) {
            case Ack ack -> onAck(order);
            case Fill fill -> onFill(sequence, executionId, order, fill.quantity(), fill.price());
            case CancelAck ack -> complete(sequence, executionId, order, Event.CANCEL_ACK, OrderState.Canceled);
            case ReplaceAck ack -> onReplaceAck(sequence, executionId, order, ack.newQuantity(), ack.newPrice());
            case VenueReject reject -> onVenueReject(sequence, executionId, order);
            case Expire expire -> complete(sequence, executionId, order, Event.EXPIRE, OrderState.Expired);
        }
    }

    /**
     * Only New has an ack row. A fill can move the order first (STEP R), and the ack that
     * follows carries nothing new, so it is ignored instead of becoming LATE.
     */
    private void onAck(Order order) {
        if (isLegal(order.state, Event.ACK)) {
            order.state = OrderState.Acknowledged;
        }
    }

    /**
     * A fill during a pending replace still counts. The venue has already printed the trade,
     * and the new terms are not in force until the replace is acked.
     */
    private void onFill(int sequence, String executionId, Order order, long fillQuantity, long fillPrice) {
        if (order.state.isTerminal()) {
            recordAnomaly(sequence, executionId, AnomalyReason.LATE);
            return;
        }
        if (!isLegal(order.state, Event.FILL)) {
            recordAnomaly(sequence, executionId, AnomalyReason.ILLEGAL);
            return;
        }
        long quantityLimit = order.quantity;
        order.cumQty += fillQuantity;
        order.leaves = quantityLimit - order.cumQty;
        long signedQuantity = order.side == Side.B ? fillQuantity : -fillQuantity;
        positions.merge(order.account + " " + order.symbol, signedQuantity, Long::sum);
        lastPrices.put(order.symbol, fillPrice);
        appliedFills.add(new AppliedFill(executionId, order.account, order.clientId, order.symbol, signedQuantity));
        if (order.leaves > 0) {
            if (order.state.isPending()) {
                // A later venue reject must return to the post-fill state, not the state from before the fill.
                order.previousState = OrderState.PartiallyFilled;
            } else {
                order.state = OrderState.PartiallyFilled;
            }
        } else {
            order.state = OrderState.Filled;
        }
    }

    private void onReplaceAck(int sequence, String executionId, Order order, long newQuantity, long newPrice) {
        if (order.state.isTerminal()) {
            recordAnomaly(sequence, executionId, AnomalyReason.LATE);
            return;
        }
        if (!isLegal(order.state, Event.REPLACE_ACK)) {
            recordAnomaly(sequence, executionId, AnomalyReason.ILLEGAL);
            return;
        }
        order.quantity = newQuantity;
        order.price = newPrice;
        order.leaves = order.quantity - order.cumQty;
        order.state = OrderState.Replaced;
    }

    private void onVenueReject(int sequence, String executionId, Order order) {
        if (order.state.isTerminal()) {
            recordAnomaly(sequence, executionId, AnomalyReason.LATE);
            return;
        }
        if (!isLegal(order.state, Event.VENUE_REJECT)) {
            recordAnomaly(sequence, executionId, AnomalyReason.ILLEGAL);
            return;
        }
        order.state = order.previousState;
    }

    /** Cancel and expire drop the remainder. cum stays, because the fills already happened. */
    private void complete(int sequence, String executionId, Order order, Event event, OrderState destination) {
        if (order.state.isTerminal()) {
            recordAnomaly(sequence, executionId, AnomalyReason.LATE);
            return;
        }
        if (!isLegal(order.state, event)) {
            recordAnomaly(sequence, executionId, AnomalyReason.ILLEGAL);
            return;
        }
        order.state = destination;
        order.leaves = 0;
    }

    private void recordReject(int sequence, String account, String clientId, RejectReason reason) {
        rejects.add(new Reject(sequence, account, clientId, reason));
    }

    private void recordAnomaly(int sequence, String executionId, AnomalyReason reason) {
        anomalies.add(new Anomaly(sequence, executionId, reason));
    }
}
