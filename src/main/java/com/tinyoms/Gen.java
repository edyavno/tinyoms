package com.tinyoms;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * One shared command file for later Java and Rust runs. {@link Random} with a fixed seed
 * is the whole source of variety, and the seed is written in the header so the file can be reproduced.
 */
final class Gen {
    static final int SYMBOL_COUNT = 10;
    static final int ACCOUNT_COUNT = 100;
    static final String TICK_TEXT = "0.0100";
    static final long LOT = 10;
    static final long MAX_QUANTITY = 1_000_000L;
    static final long MAX_NOTIONAL = 100_000_000L;
    static final long COLLAR_BASIS_POINTS = 10_000L;
    static final long MAX_POSITION = 100_000_000L;
    /** 100.0000. Orders are scattered a few ticks around this and the center drifts. */
    static final long OPENING_MID_PRICE = 1_000_000L;
    static final long MID_MIN = 500_000L;
    static final long MID_MAX = 1_500_000L;
    /** Rolls 0–69 are day limits, 70–79 are market or IOC, 80–91 cancel, 92–99 replace. */
    static final int AGGRESSIVE_FROM = 70;
    static final int NEW_UNTIL = 80;
    static final int CANCEL_UNTIL = 92;

    private Gen() {}

    static void write(long seed, int commandCount, Path path) throws IOException {
        Files.writeString(path, text(seed, commandCount));
    }

    static String text(long seed, int commandCount) {
        Random random = new Random(seed);
        StringBuilder out = new StringBuilder();
        out.append("# seed=").append(seed).append('\n');
        String[] symbols = new String[SYMBOL_COUNT];
        String[] accounts = new String[ACCOUNT_COUNT];
        for (int i = 0; i < symbols.length; i++) {
            symbols[i] = "S" + i;
            out.append("SYM S").append(i).append(' ').append(TICK_TEXT).append(' ').append(LOT).append(' ')
                    .append(MAX_QUANTITY).append(' ').append(MAX_NOTIONAL).append(' ').append(COLLAR_BASIS_POINTS)
                    .append('\n');
        }
        for (int i = 0; i < accounts.length; i++) {
            accounts[i] = String.format("A%02d", i);
            out.append("ACCT ").append(accounts[i]).append(' ').append(MAX_POSITION).append('\n');
        }
        int nextClientId = 1;
        long midPrice = OPENING_MID_PRICE;
        // A cross on every symbol, so a market order has a reference price instead of NO_REF.
        for (String symbol : symbols) {
            out.append(dayLimit("A00", nextClientId++, symbol, 'B', LOT, OPENING_MID_PRICE));
            out.append(dayLimit("A01", nextClientId++, symbol, 'S', LOT, OPENING_MID_PRICE));
        }
        List<WorkingOrder> resting = new ArrayList<>();
        for (int i = 0; i < commandCount; i++) {
            String account = accounts[random.nextInt(accounts.length)];
            String clientId = "c" + nextClientId++;
            int roll = random.nextInt(100);
            if (roll < NEW_UNTIL || resting.isEmpty()) {
                appendNew(out, random, symbols, account, clientId, midPrice, roll, resting);
            } else if (roll < CANCEL_UNTIL) {
                WorkingOrder target = resting.remove(random.nextInt(resting.size()));
                out.append("CXL ").append(target.account).append(' ').append(clientId).append(' ')
                        .append(target.clientId).append('\n');
            } else {
                WorkingOrder target = resting.get(random.nextInt(resting.size()));
                long newQuantity = Math.max(LOT, target.quantity / 2);
                newQuantity -= newQuantity % LOT;
                out.append("RPL ").append(target.account).append(' ').append(clientId).append(' ')
                        .append(target.clientId).append(' ').append(newQuantity).append(' ')
                        .append(Price.format(midPrice)).append('\n');
                target.quantity = newQuantity;
            }
            out.append("STEP N\n");
            midPrice += (random.nextInt(5) - 2) * 100L;
            if (midPrice < MID_MIN) {
                midPrice = MID_MIN;
            } else if (midPrice > MID_MAX) {
                midPrice = MID_MAX;
            }
        }
        return out.toString();
    }

    /**
     * The random draws stay in the original order: symbol, side, price offset, quantity,
     * and a coin flip only for the aggressive slice. Moving one of them changes the file.
     */
    private static void appendNew(StringBuilder out, Random random, String[] symbols, String account, String clientId,
            long midPrice, int roll, List<WorkingOrder> resting) {
        String symbol = symbols[random.nextInt(symbols.length)];
        char side = random.nextBoolean() ? 'B' : 'S';
        long price = midPrice + (random.nextInt(21) - 10) * 100L;
        long quantity = (1 + random.nextInt(20)) * LOT;
        String orderType = "LMT";
        String timeInForce = "DAY";
        String priceText = Price.format(price);
        if (roll >= AGGRESSIVE_FROM && roll < NEW_UNTIL) {
            if (random.nextBoolean()) {
                orderType = "MKT";
                timeInForce = "IOC";
                priceText = Commands.MARKET_PRICE;
            } else {
                timeInForce = "IOC";
            }
        }
        out.append("NEW ").append(account).append(' ').append(clientId).append(' ').append(symbol).append(' ')
                .append(side).append(' ').append(orderType).append(' ').append(timeInForce).append(' ')
                .append(quantity).append(' ').append(priceText).append('\n');
        if (orderType.equals("LMT") && timeInForce.equals("DAY")) {
            resting.add(new WorkingOrder(account, clientId, quantity));
        }
    }

    private static String dayLimit(String account, int clientNumber, String symbol, char side, long quantity, long price) {
        return "NEW " + account + " c" + clientNumber + " " + symbol + " " + side + " LMT DAY " + quantity + " "
                + Price.format(price) + "\nSTEP N\n";
    }

    static final class WorkingOrder {
        final String account;
        final String clientId;
        long quantity;

        WorkingOrder(String account, String clientId, long quantity) {
            this.account = account;
            this.clientId = clientId;
            this.quantity = quantity;
        }
    }
}
