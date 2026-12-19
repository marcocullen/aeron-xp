# 19: A busy market

## What changed

The simulated vendor streams 28 pairs from 5 LPs, 200,000 ticks a second by default, with prices that move like a market.

```bash
./gradlew vendorSim                  # 200,000 ticks a second on average; Ctrl-C to stop
./gradlew vendorSim --args=20000     # fewer ticks, the same market
```

| Class | Answers |
|---|---|
| `SimMarket`, `SimPair`, `SimCurrency` | What is streamed, how wide, how often, and where it opens |
| `PriceModel` | Where is the market now, and where does each LP think it is? |
| `TickPacer` | Is a tick due? |
| `TickSchedule` | Whose turn is it? |
| `LadderBuilder` | What does the LP show? |

`VendorSimAgent` asks them in that order and sends. `VendorSimMain` prints sent and dropped once a second.

## Worth understanding

- **Busy is not wild.** The old model moved the mid on every tick, so ten times the ticks meant about three times the movement.
  Now the market steps every 2 ms of its own clock, and a tick only reports where it is. A throttle that lets big moves
  through can be tested against this: it opens when the market moves, not when it talks.
- **One value per currency.** A pair's mid is the ratio of two values, so EURJPY is always EURUSD times USDJPY. With a walk
  per pair they would drift apart, and the crosses would offer free money. A jump in one currency moves its seven pairs at once.
- **The yen counts per hundred.** Then all eight values are of the same size, and a tick is the fifth decimal of every ratio.
  Only the exponent on the wire differs. Mids are kept in thousandths of a tick, and the products still fit a `long`.
- **Random steps add up with the square root of time.** 0.3 basis points a second is 500 steps of 0.013: not 0.3 / 500, which
  would hardly move at all. That is the steps alone: with the jumps it is about 0.62 a root second per currency, and 0.87 for
  EURUSD, which has two.
- **Why two LPs rarely cross.** An LP is never further from the mid than half the tightest half spread, so two that are up to
  date cannot cross. They cross when one has followed a jump and another has not ticked yet. In three simulated minutes the
  worst pair was crossed 0.05% of the time, and EURUSD never.
- **A burst only moves ticks in time.** In each 20 ms there is a burst of 1 to 4 ms at four times the average. The rest of
  the cycle is slower by exactly what the burst ran ahead, so each cycle ends on the average.
- **One tick per duty cycle is enough.** The idle strategy is only used when `doWork()` returns 0. After a sleep of 1 ms in a burst
  800 ticks are due, and the runner calls again at once until they are sent. A batch would add a loop and save nothing we need, and
  each tick now carries its own time.
- **A long stall stops the market.** At most 100 ms count as passed, however long the thread was away. The missed ticks are
  never made, so they leave no gap in the sequence numbers: the vendor was silent, and nothing was lost.

## What we measured

An unpinned M4 Max, the agent on an `AgentRunner`, into an IPC publication with one subscriber that keeps up.

| | Ticks a second | In the median and 99th percentile millisecond |
|---|---|---|
| As fast as it can | 17 million | |
| 200,000 asked, idle strategy backs off | 200,000, none dropped | 129 and 802 |
| 200,000 asked, busy spin | 200,000, none dropped | 129 and 800 |

So there is about 20 times as much room as a burst needs. From `VendorSimMain` to `FeedHandlerMain` over UDP on one machine, for
12 seconds, the feed handler missed no tick, with `LOW_LATENCY=1` and without. The only drops were about 400 ticks in one run, sent
before the feed handler was connected.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A shuffled round of 5,000 ticks, played over and over | Exact shares, no source forgotten, one array read | The order repeats every 25 ms |
| Uniform steps, not normal ones | Integers only, and the sum looks normal within a few dozen steps | None that shows |
| All pairs compiled in, weights and spreads included | Small, and a test compares the lists with ours | A change needs a build |
| Never crossed while up to date | A clean book most of the time | An LP that is simply wrong does not occur |
| A stall is forgotten after 100 ms | Never much to catch up on | After a longer one, fewer ticks than the rate promises |

## Known gaps

- A burst is about traffic alone. In a real market a jump brings the burst with it.
- Values wander freely between half and double where they opened. Over weeks, pairs end up far from today's prices.
- Spreads do not widen when the market jumps, and no LP ever goes quiet, withdraws or sends a bad price.

## Check your understanding

1. At 20,000 ticks a second, is EURUSD less volatile than at 200,000? What does differ?
2. Why would a throttle's breakout always be open with the old model at 200,000 ticks a second?
3. The dollar jumps 5 basis points. Which pairs move, and which of them cross for longest?
4. Why does the pacer count in nanoseconds times ticks per second, rather than work out the time between two ticks?
