package com.tinyoms;

/**
 * Prices are scaled integers so the dump is exact. A float cannot represent 1.15 or 0.07,
 * and two languages have to print the same bytes.
 */
final class Price {
    static final int DECIMAL_PLACES = 4;
    static final long SCALE = 10_000L;

    private Price() {}

    static long parse(String text) {
        boolean negative = text.charAt(0) == '-';
        String digits = negative ? text.substring(1) : text;
        int dot = digits.indexOf('.');
        if (dot <= 0 || digits.length() - dot != DECIMAL_PLACES + 1) {
            throw new IllegalArgumentException("px " + text);
        }
        long whole = Long.parseLong(digits.substring(0, dot));
        int fraction = Integer.parseInt(digits.substring(dot + 1));
        long raw = whole * SCALE + fraction;
        return negative ? -raw : raw;
    }

    static String format(long raw) {
        boolean negative = raw < 0;
        long absolute = negative ? -raw : raw;
        long whole = absolute / SCALE;
        long fraction = absolute % SCALE;
        return (negative ? "-" : "") + whole + "." + String.format("%04d", fraction);
    }
}

enum Side {
    B, S
}

enum OrderType {
    LMT, MKT
}

enum TimeInForce {
    DAY, IOC, FOK
}

enum OrderState {
    New, Acknowledged, PartiallyFilled, Filled, PendingCancel, Canceled,
    PendingReplace, Replaced, Rejected, Expired;

    boolean isTerminal() {
        return this == Filled || this == Canceled || this == Rejected || this == Expired;
    }

    boolean isPending() {
        return this == PendingCancel || this == PendingReplace;
    }
}

/** Wire tokens. {@code name()} is what the dump prints. */
enum RejectReason {
    DUP_CID, UNKNOWN, BAD_TIF, BAD_QTY, BAD_PX, NO_REF, NOTIONAL, COLLAR, POSITION, PENDING, ILLEGAL
}

enum AnomalyReason {
    DUP_EXEC, LATE, ILLEGAL, UNKNOWN
}

final class SymbolConfig {
    final String name;
    final long tick;
    final long lot;
    final long maxQuantity;
    final long maxNotional;
    final long collarBasisPoints;

    SymbolConfig(String name, long tick, long lot, long maxQuantity, long maxNotional, long collarBasisPoints) {
        this.name = name;
        this.tick = tick;
        this.lot = lot;
        this.maxQuantity = maxQuantity;
        this.maxNotional = maxNotional;
        this.collarBasisPoints = collarBasisPoints;
    }
}

final class AccountConfig {
    final String name;
    final long maxPosition;

    AccountConfig(String name, long maxPosition) {
        this.name = name;
        this.maxPosition = maxPosition;
    }
}

final class Order {
    final String account;
    final String clientId;
    final String symbol;
    final Side side;
    final OrderType orderType;
    final TimeInForce timeInForce;
    OrderState state;
    /** Where a venue reject of the in-flight cancel or replace returns. A partial fill updates it. */
    OrderState previousState;
    long quantity;
    long price;
    long cumQty;
    long leaves;
    long pendingQuantity;
    long pendingPrice;

    Order(String account, String clientId, String symbol, Side side, OrderType orderType, TimeInForce timeInForce,
            long quantity, long price) {
        this.account = account;
        this.clientId = clientId;
        this.symbol = symbol;
        this.side = side;
        this.orderType = orderType;
        this.timeInForce = timeInForce;
        this.quantity = quantity;
        this.price = price;
    }

    static String key(String account, String clientId) {
        return account + " " + clientId;
    }

    String key() {
        return key(account, clientId);
    }

    String toDumpLine() {
        return "ORDER " + account + " " + clientId + " " + symbol + " " + side + " " + orderType + " "
                + timeInForce + " " + state + " " + quantity + " " + Price.format(price) + " " + cumQty + " " + leaves;
    }
}

/** A fill the OMS actually applied. Duplicates and late reports never get here. */
final class AppliedFill {
    final String executionId;
    final String account;
    final String clientId;
    final String symbol;
    final long signedQuantity;

    AppliedFill(String executionId, String account, String clientId, String symbol, long signedQuantity) {
        this.executionId = executionId;
        this.account = account;
        this.clientId = clientId;
        this.symbol = symbol;
        this.signedQuantity = signedQuantity;
    }
}

final class Reject {
    final int sequence;
    final String account;
    final String clientId;
    final RejectReason reason;

    Reject(int sequence, String account, String clientId, RejectReason reason) {
        this.sequence = sequence;
        this.account = account;
        this.clientId = clientId;
        this.reason = reason;
    }

    String toDumpLine() {
        return "REJ " + sequence + " " + account + " " + clientId + " " + reason;
    }
}

/**
 * A message stops at the order driver. An event is the only thing the OMS accepts.
 * The driver turns an order request into an event. The venue posts its own events.
 * A FILL cannot be submitted, and a NEW cannot be delivered as a venue event.
 */
sealed interface DriverMessage permits OrderRequest, VenueCommand, ConfigMessage {}

sealed interface OrderRequest extends DriverMessage permits Commands.NewOrder, Commands.CancelOrder, Commands.ReplaceOrder {}

sealed interface VenueCommand extends DriverMessage permits Step, EndOfDay {}

sealed interface ConfigMessage extends DriverMessage permits Commands.SymbolLine, Commands.AccountLine {}

/** Tells the venue to drain its queue. The OMS never sees this. */
record Step(String mode) implements VenueCommand {}

/** Tells the venue to expire resting day orders. The OMS never sees this. */
record EndOfDay() implements VenueCommand {}

sealed interface OmsEvent permits NewOrderEvent, CancelOrderEvent, ReplaceOrderEvent, VenueEvent {}

record NewOrderEvent(String account, String clientId, String symbol, Side side, OrderType orderType,
        TimeInForce timeInForce, long quantity, long price) implements OmsEvent {}

record CancelOrderEvent(String account, String clientId, String originalClientId) implements OmsEvent {}

record ReplaceOrderEvent(String account, String clientId, String originalClientId, long newQuantity, long newPrice)
        implements OmsEvent {}

/**
 * What the venue did. These are posted to the OMS after the driver logs them.
 * They are not messages: {@code submit} will not accept one.
 */
sealed interface VenueEvent extends OmsEvent permits Ack, Fill, CancelAck, ReplaceAck, VenueReject, Expire {
    String executionId();

    String account();

    String clientId();

    String toText();
}

record Ack(String executionId, String account, String clientId) implements VenueEvent {
    @Override
    public String toText() {
        return "ACK " + executionId + " " + account + " " + clientId;
    }
}

record Fill(String executionId, String account, String clientId, long quantity, long price) implements VenueEvent {
    @Override
    public String toText() {
        return "FILL " + executionId + " " + account + " " + clientId + " " + quantity + " " + Price.format(price);
    }
}

record CancelAck(String executionId, String account, String clientId, String requestClientId) implements VenueEvent {
    @Override
    public String toText() {
        return "CXLACK " + executionId + " " + account + " " + clientId + " " + requestClientId;
    }
}

record ReplaceAck(String executionId, String account, String clientId, String requestClientId, long newQuantity,
        long newPrice) implements VenueEvent {
    @Override
    public String toText() {
        return "RPLACK " + executionId + " " + account + " " + clientId + " " + requestClientId + " " + newQuantity
                + " " + Price.format(newPrice);
    }
}

record VenueReject(String executionId, String account, String clientId, String requestClientId, String reason)
        implements VenueEvent {
    @Override
    public String toText() {
        return "REJ " + executionId + " " + account + " " + clientId + " " + requestClientId + " " + reason;
    }
}

record Expire(String executionId, String account, String clientId, long quantity) implements VenueEvent {
    @Override
    public String toText() {
        return "EXP " + executionId + " " + account + " " + clientId + " " + quantity;
    }
}

final class Anomaly {
    final int sequence;
    final String executionId;
    final AnomalyReason reason;

    Anomaly(int sequence, String executionId, AnomalyReason reason) {
        this.sequence = sequence;
        this.executionId = executionId;
        this.reason = reason;
    }

    String toDumpLine() {
        return "ANOM " + sequence + " " + executionId + " " + reason;
    }
}
