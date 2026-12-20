# Tiers and control: the contracts

How the desk's settings reach the price, and how the price gets back to the desk. Each boundary is fixed, so the pieces can
be built side by side.

```
 control panel ─ HTTP ─▶ control service ─ Aeron 4001 ─▶ config thread ─ ring ─▶ pricing thread ─┬─ Aeron 2101..2104 ─▶ clients
       ▲                  │  ▲   ▲                       └────── pricing instance ──────┘        │
       └── events, 4/s ───┘  │   └────────────────────── Aeron 2101..2104, as one more client ───┤
                             └────────────────────────── Aeron 2200, the house view ─────────────┘
```

## Words

- **Tier:** who a price is for, `ClientTier`. Ids 1 to 4 are Platinum, Gold, Silver and Bronze. Id 0 is **House**: the raw
  market, for the desk only.
- **Tick:** a pair's smallest price step, a tenth of a pip: `PairRegistry.tickUnits`. Spreads, markups and skew are whole ticks.
- **Cell:** one pair for one tier. Everything below is set, throttled and counted per cell.
- **Held:** a change that was not sent to a tier yet, because its interval is not over.

## 1. Configuration

`TierConfig`, with its limits in `check()`. Always complete, never a difference, and all of it can change while running.

| Field | Meaning |
|---|---|
| `enabled` | Off: the tier is told to stop |
| `markupTicks` | Added to each side, per standard band |
| `minSpreadTicks`, `maxSpreadTicks` | Bid to ask. A tighter price is widened; a wider one is not shown |
| `skewTicks` | Added to both sides. Positive moves the price up |
| `intervalMicros` | At most one price in this time. 0 sends every change |
| `breakoutMilliBps` | How far the mid must move since the last price sent to skip the wait. 0 is never |
| `breakoutFloorMicros` | A breakout never comes sooner than this after the last price |
| `maxVolume` | Larger bands are not shown |

- **No configuration, no price.** A cell nobody has configured is never sent anything.
- Two limits depend on another field: `maxSpreadTicks` is at least 1 and at least `minSpreadTicks`, and `breakoutFloorMicros` is at
  most `intervalMicros`.
- `revision` goes up with each change: the larger of the last one plus 1 and the time of day in milliseconds. So it keeps going
  up even if the saved state is lost. When the control service starts, every cell gets a new one by the same rule, so
  what is in a repaired or restored file reaches instances that are still running. Whoever receives one that is not higher
  than what it has ignores it.
- House is configured the same way, by the control service alone. Nobody can edit it.

What the control service starts with when it has nothing saved. Everything is on, up to 25 million. Pairs without the dollar get
twice the markup and minimum spread.

| | `markupTicks` | `min`, `maxSpreadTicks` | `intervalMicros` | `breakoutMilliBps` | `breakoutFloorMicros` |
|---|---|---|---|---|---|
| Platinum | 0, 1, 2, 4 | 2, 500 | 5,000 | 50 | 1,000 |
| Gold | 2, 3, 5, 8 | 5, 500 | 10,000 | 100 | 2,000 |
| Silver | 6, 8, 11, 16 | 10, 500 | 25,000 | 200 | 5,000 |
| Bronze | 15, 19, 25, 35 | 25, 500 | 100,000 | 500 | 20,000 |
| House | 0, 0, 0, 0 | 0, 5,000 | 250,000 | 0 | 0 |

## 2. Control service → pricing instances

`config-schema.xml`, stream 4001, a dynamic multi-destination cast like our other streams. One message is one cell. A change is
sent at once, and all cells are sent again every second. So a late or restarted instance, or a lost message, needs no request.

## 3. Config thread → pricing thread

`ProductConfigs`. The config thread decodes, drops what is malformed, out of limits or not newer, and puts the rest in a ring.
If the ring is full it drops the change: the next repeat brings it again. The pricing thread applies changes between prices, and
alone reads and writes the map.

## 4. What a price is

For each band of the book:

1. No price if the book has none there, if it is crossed, or if the band is above `maxVolume`.
2. `mid` is half way between best bid and best ask, plus the skew.
3. `half` is the larger of market half spread plus markup, and half the minimum spread.
4. No price if twice `half` is above the maximum spread. This is before rounding, or a price on the limit would flicker.
5. The bid is rounded down to a tick and the ask up. No price if the bid is not positive.

The pricer depends on nothing but the book and the configuration. The RFQ service does not use it: it answers from the last price each tier was sent, see [RFQ.md](RFQ.md).

## 5. When a price is sent

Only to a cell that has been configured. The first rule that applies wins.

| | Send when | `sendReason` |
|---|---|---|
| 1 | its configuration changed | `CONFIG` |
| 2 | a band in the last quote sent would not be in one built now | `WITHDRAWAL` |
| 3 | something changed, and `now` has reached `due` | `INTERVAL` |
| 4 | something changed, the mid is at least the breakout away from that of the last quote sent, and the floor has passed since then | `BREAKOUT` |
| 5 | nothing was sent for 1 s, and `now` has reached `due` | `REFRESH` |
| | otherwise: hold. Rules 3 and 5 also fire by themselves, with no further quote | |

- **Something changed** means that a quote for the pair was stored or withdrawn since the last send to this cell, even if the
  price comes out the same.
- **`due`** starts in the past. After an `INTERVAL` send it moves on by exactly one interval, so small delays do not add up. If that
  is already past, beats were missed or it was quiet, and it becomes `now + interval`. After a send for any other reason it is
  `now + interval`.
- **The mid** is that of the smallest band with a price in the book, before skew, and is kept at every send, whatever its reason.
  If either side of the comparison has no mid, there is no breakout.
- A band that comes back is an ordinary change and waits for its turn. So a flickering band costs at most two sends an interval.
- A quote with no bands tells the client to stop: the cell is off, or has nothing to show. Rules 3 and 4 do not apply when neither
  the last quote sent nor one built now has a band, so a cell that is off is only refreshed. With rule 5 everyone who joins late,
  the desk included, knows within a second where each cell stands, and at which revision.
- What is sent is built from the newest quotes at that moment, never from those that started the interval.
- A refused send changes nothing but the time of the next attempt, 1 ms later. One tier's refusal delays no other tier.
- To the observer, a breakout sent in the turn that first sees the move was not held, whatever smaller changes were held before
  it. One that had to wait for the floor was held, and so is every change that waits for its interval. One that was refused counts as
  held since the first attempt.
- The observer is not told about `CONFIG` and `REFRESH` prices: no quote caused them. Sending one still ends the wait of any
  quote it contains.

## 6. Pricing instance → clients and desk

`ClientQuote`. Schema version 3 added `tierId`, `configRevision` and `sendReason`, and version 4 the vendor's time of the newest tick and how long the throttle kept it back, see [RFQ.md](RFQ.md). A stream per tier, `ClientTier.streamId`. Its
`sequence` counts per stream. Tier streams go out on the client channel. House goes only to the control service, on a channel of
its own, so that no client can see our mid.

Counters, by label, per tier: `sentPlatinum`, `heldPlatinum`, `breakoutsPlatinum`, and the same for Gold, Silver, Bronze and
House. `held` counts each time a changed book was not sent to that tier. `booksTaken` and `booksRefused` count every tier's
quotes together.

## 7. Control service → control panel

HTTP on port 8081. The service serves `dashboard/public`, so the panel is at `/control/` and shares the dashboard's stylesheet;
`/` redirects to it. `SnapshotServer` with `Access.OWN_PAGES` answers only requests for this machine, from our own page or from
no page.

- `GET /events`: server-sent events, one `data:` message four times a second. `GET /snapshot`: the latest one.
- The message is [`dashboard/sample-desk.json`](../dashboard/sample-desk.json). Prices are in units of 1e-8, so divide by
  `tickUnits` for ticks. `quote` is `null` when there is no price at all; else it has one entry per band, `[bid, ask]` or `null`.
  Everything about a price is `null` until one has been heard. `market` is the house view.
- A change is **live** once `liveRevision` is at least `config.revision`, and **pending** until then.
- Rates are what the service counted on the wire itself, over the last second.

`POST /changes`, `Content-Type: application/json`:

```json
{"changes": [{"pair": "EURUSD", "tier": 1, "basedOnRevision": 1797678000000, "config": {"enabled": true, "markupTicks": [0, 1, 2, 4],
  "minSpreadTicks": 2, "maxSpreadTicks": 500, "skewTicks": 3, "intervalMicros": 5000, "breakoutMilliBps": 50,
  "breakoutFloorMicros": 1000, "maxVolume": 25000000}}]}
```

All of it is accepted, or none.

| Status | Body | When |
|---|---|---|
| 200 | `{"revision": 1797678000005}` | Accepted, saved and sent. Every changed cell now has this revision |
| 400 | `{"problems": [{"pair": "EURUSD", "tier": 1, "field": "skewTicks", "text": "..."}]}` | A value is missing, unknown or outside its limits. `pair`, `tier` and `field` are `null` if not about one |
| 403 | `{"problems": [...]}` | `Origin` is not this service's own, or `Host` is not one we serve |
| 409 | `{"conflicts": [{"pair": "EURUSD", "tier": 1, "revision": 1797678000003}]}` | Someone changed the cell after `basedOnRevision` |
| 413, 415 | `{"problems": [...]}` | Too large, or not JSON |

The clients and their overlays have their own page, requests and files in the same service, see [RFQ.md](RFQ.md).

There is no login: whoever can reach the port can change prices. So natively it listens on `127.0.0.1`. In a container it listens
on one address only, that of the network that publishes ports, and the port is published on the host's `127.0.0.1`. Never on `0.0.0.0`:
it is on the clients' network too, and there anybody could read our mid and change prices.

## Addresses

| | Native | Docker |
|---|---|---|
| Control service sends config, stream 4001 | `aeron:udp?control=localhost:40020\|control-mode=dynamic` | `aeron:udp?control=10.77.2.40:40020\|control-mode=dynamic` |
| Engine reads config | `aeron:udp?endpoint=localhost:0\|control=localhost:40020\|control-mode=dynamic` | `aeron:udp?endpoint=10.77.2.20:40022\|control=10.77.2.40:40020\|control-mode=dynamic` |
| Engine sends House, control service reads it, stream 2200 | `aeron:udp?endpoint=localhost:40021` | `aeron:udp?endpoint=10.77.2.40:40021` |
| Engine sends tiers, streams 2101 to 2104 | `aeron:udp?control=localhost:40004\|control-mode=dynamic` | `aeron:udp?control=10.77.3.20:40004\|control-mode=dynamic` |
| Control service reads tiers | `aeron:udp?endpoint=localhost:0\|control=localhost:40004\|control-mode=dynamic` | `aeron:udp?endpoint=10.77.3.40:40005\|control=10.77.3.20:40004\|control-mode=dynamic` |
| RFQ instances say which clients they have, control service reads it, stream 4003 | `aeron:udp?endpoint=localhost:40023` | `aeron:udp?endpoint=10.77.2.40:40023` |
| Control panel HTTP | `127.0.0.1:8081` | `10.77.4.40:8081`, published on `127.0.0.1:8081` |

In Docker the control service is `10.77.2.40` on the internal network and `10.77.3.40` on the client network. On the network
that publishes ports it is `10.77.4.40`. Only the observation service is there too.

```
ControlMain <configChannel> <houseChannel> <clientChannel> <instancesChannel> <listenAddress> <httpPort> <staticDir> <stateDir>
PricingMain <instanceId> <clientChannel> <pairIds> <internalChannel> <observationChannel> <configChannel> <houseChannel>
```

`pairIds` is a list that may hold ranges, such as `1-28` or `1,2,5-9`.
