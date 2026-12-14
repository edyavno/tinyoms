# TinyOMS

TinyOMS is a small, single threaded, in-memory, deterministic order management system in Java. It models a textbook limit-order book and a client order state machine in about 1,400 lines. It is meant as a readable coding sample and as a clean base for tests, such as seeding defects for coding agents to find or comparing replay output across implementations. It is not a product.

Everything lives in memory. One writer appends each input line to a log, then applies it. Replaying that log rebuilds the same state, with no venue and no clock. Prices are integers at scale 10^4: `10.0500` is `100500`. There are no floats.

## Where the code lives

| File | What it holds |
|---|---|
| `Model.java` | `Price`, `Order`, `OrderState`, `OrderType`, `TimeInForce`, symbol and account config |
| `Commands.java` | Parses each driver message into a record |
| `Oms.java` | The state table, pre-trade risk, and `onEvent` |
| `Venue.java` | The price-time book. It posts events. It does not accept messages |
| `OrderDriver.java` | Logs messages, turns order requests into events, and forwards venue commands |
| `Gen.java` | The seeded command-file generator |
| `Main.java` | `run`, `replay`, and `gen` |

Wire tokens stay short (`NEW`, `B`, `LMT`, `DAY`). Java names are the long form: `cumQty`, `previousState`, `pendingQuantity`.

## Messages into the order driver

`submit` accepts only these. One space between tokens. A line starting with `#` is a comment and is dropped. A venue event such as `FILL` is rejected here: it is posted to the OMS, not submitted.

### Config

Sets up the run. The OMS stores it. It is not an order event.

```
SYM <symbol> <tick> <lot> <maxQuantity> <maxNotional> <collarBasisPoints>
```

```
SYM AAA 0.0100 1 1000 1000000 10000
```

`tick` is a 4-decimal price. `lot` and `maxQuantity` are share counts. `maxNotional` is whole currency units. `collarBasisPoints` is the band around the last trade.

```
ACCT <account> <maxPosition>
```

```
ACCT A 1000
```

`maxPosition` is the most absolute shares the account may be long or short in one symbol, counting working quantity.

### Order requests

From the client. The driver logs the message, then hands the OMS a matching event: `NewOrderEvent`, `CancelOrderEvent`, or `ReplaceOrderEvent`. The OMS runs risk and, if it accepts a cancel or replace, queues it at the venue.

```
NEW <account> <clientId> <symbol> <B|S> <LMT|MKT> <DAY|IOC|FOK> <quantity> <price>
```

```
NEW A a AAA B LMT DAY 10 10.0000
NEW B m AAA B MKT IOC 10 -
```

Side is `B` or `S`. Type is `LMT` or `MKT`. Time in force is `DAY`, `IOC`, or `FOK`. A market order has no limit, so the price token is `-` and is stored as 0.

```
CXL <account> <clientId> <originalClientId>
```

```
CXL A x a
```

`clientId` is the id of this cancel. `originalClientId` is the id of the order to cancel (`a` above).

```
RPL <account> <clientId> <originalClientId> <newQuantity> <newPrice>
```

```
RPL A r a 20 10.0500
```

`clientId` is the id of this replace. The new quantity and price wait in `pendingQuantity` and `pendingPrice` until the venue acks them.

### Venue commands

Instructions to the venue. The OMS does not see them. The venue answers with events.

```
STEP [N|R|D]
```

```
STEP
STEP N
STEP R
STEP D
```

No mode means `N`. The venue drains its queue. `N` keeps the generated order. `R` delivers fills before the ack that was generated ahead of them. `D` posts each event twice.

```
EOD
```

Expires every resting day order. Symbols go in byte order, bids before asks.

## Events into the OMS

`onEvent` is the only OMS door. Two producers call it.

From the order driver, after it accepts an order request: `NewOrderEvent`, `CancelOrderEvent`, `ReplaceOrderEvent`.

From the venue, after a `STEP` or `EOD`. The driver logs each event, then posts it. These lines are not written in the input file:

```
ACK <executionId> <account> <clientId>
FILL <executionId> <account> <clientId> <quantity> <price>
CXLACK <executionId> <account> <clientId> <requestClientId>
RPLACK <executionId> <account> <clientId> <requestClientId> <newQuantity> <newPrice>
REJ <executionId> <account> <clientId> <requestClientId> <TOO_LATE|UNKNOWN>
EXP <executionId> <account> <clientId> <quantity>
```

```
ACK E1 A a
FILL E3 B b 10 10.0000
CXLACK E5 A a x
RPLACK E6 A a r 20 10.0500
REJ E7 A a r TOO_LATE
EXP E8 B m 5
```

`ACK` moves a `New` order to `Acknowledged`. `FILL` adds to `cumQty` at the resting price. `CXLACK` cancels the remainder. `RPLACK` installs the pending quantity and price. `REJ` is the venue refusing a cancel or replace, and the order returns to `previousState`. `EXP` expires the remainder. A risk failure on `NEW` is not one of these. The OMS records that itself, and it shows up only in the dump, as `REJ <sequence> <account> <clientId> <reason>`.

## One run

`run` submits the input file to the order driver, one line at a time. The OMS does not read this file. The driver writes the log as it goes, and writes the dump from OMS state when the file ends.

Input. Each line is a message for the order driver:

```
# dropped, not logged
SYM AAA 0.0100 1 1000 1000000 10000
ACCT A 1000
ACCT B 1000
NEW A a AAA B LMT DAY 10 10.0000
STEP
NEW B b AAA S LMT DAY 10 10.0000
STEP N
```

The driver logs the line, then routes it.

- `SYM` and `ACCT` are stored on the OMS. They are not order events.
- `NEW` becomes `NewOrderEvent` and the OMS applies it.
- `STEP` goes to the venue only. The OMS never sees it. The venue posts `Ack` and `Fill`. The driver logs each of those and calls `onEvent`.

Log the driver writes. `replay` reads this file, not the input:

```
1 SYM AAA 0.0100 1 1000 1000000 10000
2 ACCT A 1000
3 ACCT B 1000
4 NEW A a AAA B LMT DAY 10 10.0000
5 STEP
6 ACK E1 A a
7 NEW B b AAA S LMT DAY 10 10.0000
8 STEP N
9 ACK E2 B b
10 FILL E3 B b 10 10.0000
11 FILL E4 A a 10 10.0000
```

Lines 1–4 and 7 are the messages above. Lines 5 and 8 are the `STEP` commands. Lines 6 and 9–11 are venue events posted during those steps. The second step crosses, so it posts an ack and two fills. On replay the driver skips `STEP` and applies the other lines. It does not run the book again.

Dump the driver writes from the OMS at the end. Replay of the log writes the same bytes:

```
ORDER A a AAA B LMT DAY Filled 10 10.0000 10 0
ORDER B b AAA S LMT DAY Filled 10 10.0000 10 0
POS A AAA 10
POS B AAA -10
LAST AAA 10.0000
END 11
```

## Main flows

The order driver logs a message, then translates it. An order request becomes an OMS event. A venue command goes to the venue. The venue posts events back. The driver logs each event, then the OMS applies it, before the next one.

A day limit that does not cross is acked and rests:

```mermaid
sequenceDiagram
    participant In as Input
    participant Driver as Order driver
    participant Oms as OMS
    participant Ven as Venue
    In->>Driver: NEW A a AAA B LMT DAY 10 10.0000
    Driver->>Driver: log the NEW
    Driver->>Oms: NewOrderEvent
    Note over Oms: OrderState New
    Oms->>Ven: enqueueNew
    In->>Driver: STEP
    Driver->>Driver: log the STEP
    Driver->>Ven: venue command, not an OMS event
    Note over Ven: no cross, so the bid rests
    Ven-->>Driver: Ack event
    Driver->>Driver: log ACK E1 A a
    Driver->>Oms: onEvent Ack
    Note over Oms: OrderState Acknowledged
```

A second order that crosses produces an ack and two fills. The aggressor fill is first, at the resting price:

```mermaid
sequenceDiagram
    participant In as Input
    participant Driver as Order driver
    participant Oms as OMS
    participant Ven as Venue
    In->>Driver: NEW B b AAA S LMT DAY 10 10.0000
    Driver->>Oms: NewOrderEvent
    Note over Oms: OrderState New
    Oms->>Ven: enqueueNew
    In->>Driver: STEP N
    Driver->>Ven: venue command
    Ven-->>Driver: Ack, then two Fill events
    Driver->>Oms: onEvent for each
    Note over Oms: both orders Filled, cumQty 10
```

`STEP R` delivers those fills before the ack. `STEP D` delivers each of the three lines twice. The OMS applies the first copy and records `DUP_EXEC` for the second.

A cancel is pending until the venue answers:

```mermaid
sequenceDiagram
    participant In as Input
    participant Driver as Order driver
    participant Oms as OMS
    participant Ven as Venue
    In->>Driver: CXL A x a
    Driver->>Oms: CancelOrderEvent
    Note over Oms: PendingCancel, previousState saved
    Oms->>Ven: enqueueCancel
    In->>Driver: STEP
    Driver->>Ven: venue command
    Ven-->>Driver: CancelAck event
    Driver->>Oms: onEvent
    Note over Oms: Canceled, leaves 0
```

If the order is no longer resting, the venue sends `REJ E5 A a x TOO_LATE` instead, and the OMS returns to `previousState`. A fill that arrives while the cancel is pending is applied first. If that fill finishes the order, the `REJ` is `LATE`.

A same-price replace that does not increase the quantity keeps its place in the book. The ack carries the new quantity:

```mermaid
sequenceDiagram
    participant In as Input
    participant Driver as Order driver
    participant Oms as OMS
    participant Ven as Venue
    In->>Driver: RPL A r a 20 10.0000
    Driver->>Oms: ReplaceOrderEvent
    Note over Oms: PendingReplace, pendingQuantity 20
    Oms->>Ven: enqueueReplace
    In->>Driver: STEP
    Driver->>Ven: venue command
    Note over Ven: same price, smaller quantity, stays in place
    Ven-->>Driver: ReplaceAck event
    Driver->>Oms: onEvent
    Note over Oms: Replaced, quantity 20, leaves = quantity - cumQty
```

A new price or a larger quantity goes to the back of the level. If it now crosses, the `FILL` lines follow the `RPLACK`, so the OMS applies the new terms before the fills.

Replay never calls the venue. The venue events already in the log are applied in order:

```mermaid
sequenceDiagram
    participant Log as Log
    participant Driver as Order driver
    participant Oms as OMS
    Log->>Driver: 4 NEW A a AAA B LMT DAY 10 10.0000
    Driver->>Oms: NewOrderEvent, venue is null
    Note over Oms: OrderState New
    Log->>Driver: 5 STEP
    Note over Driver: venue command, skipped
    Log->>Driver: 6 ACK E1 A a
    Driver->>Oms: Ack event
    Note over Oms: OrderState Acknowledged
```

## Build and test

JDK 21 and Maven.

```bash
mvn test
mvn -q -DskipTests package
```

`mvn test` is the public suite: happy paths, risk rejects, and property checks. After every event the checks are: filled quantity never exceeds the order, `cumQty` matches applied fills, a terminal order never leaves that state, positions match fills, each execution id is applied once, and replay matches the live dump.

## Run

```bash
java -jar target/tinyoms-0.1.0.jar run input.txt run.log state.txt
java -jar target/tinyoms-0.1.0.jar replay run.log state2.txt
java -jar target/tinyoms-0.1.0.jar gen 42 1000 bench.txt
```

`gen` writes a deterministic command file. The seed is the first comment line. Each command is followed by `STEP N`. The same seed always yields the same bytes.

`run` writes the log and a canonical state dump. `replay` reads a log and writes the dump. Compare them by SHA-256. A second implementation has to match those bytes.

```bash
sha256sum state.txt state2.txt
```

## What it does

- Limit and market orders. Time in force is day, IOC, or FOK. Sides are buy and sell.
- A price-time book. Fills print at the resting price. Only a day limit rests. A market, IOC, or FOK order expires whatever is left.
- Client commands `NEW`, `CXL`, and `RPL`. A client id is unique per account. Risk checks run in a fixed order and stop at the first failure: duplicate id, unknown account or symbol, quantity, price, notional, collar, position.
- An explicit state table in `Oms`. An order event or venue event that is not in the table is rejected or recorded as an anomaly, and the order does not change.
- `STEP` is a venue command, not an OMS event. `N` keeps arrival order, `R` delivers fills before the ack that preceded them, and `D` delivers every venue event from that step twice. `EOD` expires resting day orders.
- Positions are signed quantities. There is no P&L. Two orders from the same account may trade, and the position nets out.

## Rules that fix the bytes

These are the choices a second implementation has to copy.

- A `SYM` tick uses the same 4-decimal price text as an order price. A market order's price token is `-`, stored as zero.
- `STEP` with no mode means `N`. `STEP R` moves fills ahead of the ack generated before them. Expire, cancel-ack, replace-ack, and venue rejects keep their relative order, and a replace-ack stays ahead of the fills it causes. Reversing the whole list would expire an order before its fill.
- `STEP D` repeats each venue event immediately: `r1`, `r1`, `r2`, `r2`.
- An ack is applied only from `New`. A later ack is ignored. Any other venue event on a terminal order is `LATE`. A duplicate execution id is `DUP_EXEC` and is not applied. An unknown order is `UNKNOWN`.
- Cancel or replace of an order that is `New` or already pending is `PENDING`. Any other illegal client command is `ILLEGAL`. That state check runs after the duplicate-id and unknown-order checks, and before the other risk checks.
- Notional and collar use a strict greater-than. A price exactly at the collar, or a notional exactly at the limit, is accepted.
- A same-price replace whose new quantity is not larger keeps its place in the queue. A price change or a larger quantity goes to the back and may take liquidity. A new quantity that is not above `cumQty` is too late.
- A rejected `NEW` is stored as `Rejected` with leaves 0. A negative requested quantity is stored as 0. Cancel and expire set leaves to 0. The command id is consumed, except `DUP_CID`, which records only the reject line.
- `ORDER`, `POS`, and `LAST` are sorted byte-wise. `REJ` and `ANOM` stay in sequence order, because a byte sort would put seq 10 before seq 2. The dump ends with `END <lastSeq>` and a newline. Comments and blank lines are not logged.
- Replay checks that sequence numbers run 1, 2, 3, … with no gaps. It skips `STEP` and `EOD` and does not run the book.

## License

Apache-2.0. See [LICENSE](LICENSE).
