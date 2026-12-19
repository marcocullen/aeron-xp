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
- `revision` goes up with each change. Whoever receives one that is not higher than what it has ignores it.
- House is configured the same way, by the control service alone: nothing added, 250 ms, no breakout. Nobody can edit it.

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
4. The bid is rounded down to a tick and the ask up. No price if the spread is now above the maximum, or the bid is not positive.

The pricer depends on nothing but the book and the configuration. An RFQ service will want to price one request with it.

## 5. When a price is sent

Per cell, the first that applies. Times are from the last price sent, on an injected clock.

| | Send when | `sendReason` |
|---|---|---|
| 1 | its configuration changed. **Always sends one**, with no bands if it is off or cannot be priced, so that the desk sees the revision arrive | `CONFIG` |
| 2 | a band the client was shown is gone | `WITHDRAWAL` |
| 3 | the interval is over, and something changed | `INTERVAL` |
| 4 | the mid moved at least the breakout, and the breakout floor is over | `BREAKOUT` |
| 5 | otherwise: hold, and send by itself when the interval is over, also if no further quote comes | |

- What is sent is built from the newest quotes at that moment, never from those that started the interval.
- After a quiet spell the first change goes out at once. While a cell stays busy its sends keep to a fixed beat, and beats missed
  in a stall are skipped.
- The reference mid is that of the smallest band with a price, before skew.
- A refused send is tried again after 1 ms. One tier's refusal delays no other tier.
- A cell with no bands that still has none is not sent again, except for rule 1.

## 6. Pricing instance → clients and desk

`ClientQuote`, schema version 3: adds `tierId`, `configRevision` and `sendReason`. A stream per tier, `ClientTier.streamId`. Its
`sequence` counts per stream. Tier streams go out on the client channel. House goes only to the control service, on a channel of
its own, so that no client can see our mid.

Counters, by label, per tier: `sentPlatinum`, `heldPlatinum`, `breakoutsPlatinum`, and the same for Gold, Silver, Bronze and
House. `held` counts each time a changed book was not sent to that tier. `booksTaken` and `booksRefused` count every tier's
quotes together.

## 7. Control service → control panel

HTTP on port 8081. The service serves `dashboard/public`, so the panel is at `/control/` and shares the dashboard's stylesheet;
`/` redirects to it. Nothing sends `Access-Control-Allow-Origin`: only our own page may read or change this.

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

There is no login: whoever can reach the port can change prices, so it listens on loopback only, unless told otherwise.

## Addresses

| | Native | Docker |
|---|---|---|
| Control service → engines, stream 4001 | `aeron:udp?control=localhost:40020\|control-mode=dynamic` | control `10.77.2.40:40020` |
| Engines → control service, House, stream 2200 | `aeron:udp?endpoint=localhost:40021` | `10.77.2.40:40021` |
| Engine → clients, streams 2101 to 2104 | `aeron:udp?control=localhost:40004\|control-mode=dynamic` | control `10.77.3.20:40004` |
| Control panel HTTP | `localhost:8081` | published from the service's container |
