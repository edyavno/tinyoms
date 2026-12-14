package com.tinyoms;

/**
 * Positional text, not key=value. The indexes are the file format, so they live here
 * and the OMS sees named fields.
 */
final class Commands {
    /** A market order has no limit. The file writes this token, and the book stores zero. */
    static final String MARKET_PRICE = "-";

    private Commands() {}

    record NewOrder(String account, String clientId, String symbol, Side side, OrderType orderType,
            TimeInForce timeInForce, long quantity, long price) implements OrderRequest {
        NewOrderEvent toEvent() {
            return new NewOrderEvent(account, clientId, symbol, side, orderType, timeInForce, quantity, price);
        }
    }

    record CancelOrder(String account, String clientId, String originalClientId) implements OrderRequest {
        CancelOrderEvent toEvent() {
            return new CancelOrderEvent(account, clientId, originalClientId);
        }
    }

    record ReplaceOrder(String account, String clientId, String originalClientId, long newQuantity, long newPrice)
            implements OrderRequest {
        ReplaceOrderEvent toEvent() {
            return new ReplaceOrderEvent(account, clientId, originalClientId, newQuantity, newPrice);
        }
    }

    record SymbolLine(String name, long tick, long lot, long maxQuantity, long maxNotional, long collarBasisPoints)
            implements ConfigMessage {}

    record AccountLine(String name, long maxPosition) implements ConfigMessage {}

    static SymbolLine symbol(String[] fields) {
        return new SymbolLine(fields[1], Price.parse(fields[2]), Long.parseLong(fields[3]), Long.parseLong(fields[4]),
                Long.parseLong(fields[5]), Long.parseLong(fields[6]));
    }

    static AccountLine account(String[] fields) {
        return new AccountLine(fields[1], Long.parseLong(fields[2]));
    }

    static NewOrder newOrder(String[] fields) {
        OrderType orderType = OrderType.valueOf(fields[5]);
        String priceToken = fields[8];
        // A numeric price on a market order would still be ignored: notional uses the last trade.
        long price = priceToken.equals(MARKET_PRICE) || orderType == OrderType.MKT ? 0 : Price.parse(priceToken);
        return new NewOrder(fields[1], fields[2], fields[3], Side.valueOf(fields[4]), orderType,
                TimeInForce.valueOf(fields[6]), Long.parseLong(fields[7]), price);
    }

    static CancelOrder cancel(String[] fields) {
        return new CancelOrder(fields[1], fields[2], fields[3]);
    }

    static ReplaceOrder replace(String[] fields) {
        return new ReplaceOrder(fields[1], fields[2], fields[3], Long.parseLong(fields[4]), Price.parse(fields[5]));
    }

    /** File text that the order driver accepts. A venue event token is rejected here. */
    static DriverMessage parseMessage(String[] fields) {
        return switch (fields[0]) {
            case "SYM" -> symbol(fields);
            case "ACCT" -> account(fields);
            case "NEW" -> newOrder(fields);
            case "CXL" -> cancel(fields);
            case "RPL" -> replace(fields);
            case "STEP" -> new Step(fields.length > 1 ? fields[1] : Venue.MODE_NORMAL);
            case "EOD" -> new EndOfDay();
            case "ACK", "FILL", "CXLACK", "RPLACK", "REJ", "EXP" ->
                throw new IllegalArgumentException("venue event is not a driver message: " + fields[0]);
            default -> throw new IllegalArgumentException(fields[0]);
        };
    }

    static VenueEvent parseVenueEvent(String[] fields) {
        String executionId = fields[1];
        String account = fields[2];
        String clientId = fields[3];
        return switch (fields[0]) {
            case "ACK" -> new Ack(executionId, account, clientId);
            case "FILL" -> new Fill(executionId, account, clientId, Long.parseLong(fields[4]), Price.parse(fields[5]));
            case "CXLACK" -> new CancelAck(executionId, account, clientId, fields[4]);
            case "RPLACK" -> new ReplaceAck(executionId, account, clientId, fields[4], Long.parseLong(fields[5]),
                    Price.parse(fields[6]));
            case "REJ" -> new VenueReject(executionId, account, clientId, fields[4], fields[5]);
            case "EXP" -> new Expire(executionId, account, clientId, Long.parseLong(fields[4]));
            default -> throw new IllegalArgumentException(fields[0]);
        };
    }
}
