# 10: Tiered pricing

## What changed

One book now becomes up to five prices: one for each client tier, and House for the desk. Each has its own settings, its own
pace and its own stream. The rules are in [CONTROL.md](../CONTROL.md), sections 4 to 6. `PassThroughPricer` is gone: House shows
the market as it is.

```mermaid
flowchart LR
    F["feeds"] --> L["LatestQuotes"]
    C["ProductConfigs<br/>applyChanges"] --> R
    L -->|"quote changed"| D["DirtyPairs"]
    D --> T{"take turns"}
    R["ReleaseTimes<br/>a held price is due"] --> T
    T -->|"one pair"| A["Aggregator<br/>once"]
    A --> P["TierPricer"]
    subgraph E["for each tier: Platinum, Gold, Silver, Bronze, House"]
        P --> H["TierThrottle"]
        H -->|"reason"| Q["QuotePublisher<br/>its own stream"]
    end
    H -.->|"hold: next visit"| R
    Q -.->|"refused: 1 ms"| R
```

| Class | Knows |
|---|---|
| `TierPricer` | What a price is. No state, no clock, so an RFQ service can use it |
| `TierThrottle` | When a cell is sent one. State per cell, no prices but the last mid |
| `ReleaseTimes` | When each pair must be looked at again, even without a quote |
| `UnpricedTimes` | For the observer only: how long each cell has been waiting |

`PricingMain` takes the arguments in CONTROL.md, and opens all five publications. **It sends nothing yet.** Without configuration
there is no price, and the configuration arrives in Features 20 and 22. The place to plug it in is marked in `PricingMain`.

## Worth understanding

- **Half units.** The mid of 100 and 101 is 100.5. So the pricer counts everything twice: `bid + ask` is twice the mid, and the
  spread is twice the half spread. Both are whole. One division at the end rounds to the tick.
- **Rounding is always away from the mid.** `floorDiv` for the bid, `ceilDiv` for the ask. Java's `/` rounds towards zero, which
  for a negative number is up.
- **Price first, then decide.** Rule 2 asks whether a band would disappear, and only pricing can tell. A price costs about as much
  as reading the clock twice, so a held price is cheap to throw away.
- **A breakout without division.** `move / mid >= limit` becomes `move * 10,000,000 >= mid * limit`. For a yen pair the left side
  can pass 1e17. A wild tick would overflow it, so both sides are compared in 128 bits, with `Math.multiplyHigh`.
- **The beat stays where it is.** After an `INTERVAL` price, `due` moves by exactly one interval. If it became `now + interval`,
  every small delay would be added, and a 5 ms tier would get fewer prices than asked for. A missed beat is skipped, not made up for.
- **Two kinds of work, taking turns.** A pair is priced because it changed, or because a held price is due. If changed pairs always
  went first, a busy market would never let a held price go. The other way round, many refused or very short intervals would starve
  new quotes. So when both wait, they alternate, and each gets at least half of the turns.
- **Within each kind, oldest first.** `DirtyPairs` is a queue, and `ReleaseTimes` picks the pair that is most overdue. A pair that had
  its turn gets a later time, so it goes behind the others.
- **Read everything, then price.** Before each turn the feeds are read until nothing is left. Otherwise, after a quiet spell, the
  oldest quotes of a backlog would go out at once, and the newest would wait a whole interval behind them.
- **How do you know nothing is left?** Not from a short read: a poll stops at the end of an Aeron term. Not even from an empty one:
  if the term ends in padding, the poll steps over it and returns 0. Two empty rounds in a row do mean it.
- **The bound is 8 rounds of 32 quotes per feed.** Too small, and a price can leave with newer quotes still unread. Too large, and
  a burst delays every pair, also one whose quote was read first. 256 quotes take roughly 35 µs to read. With no bound, feeds faster than
  us would never let anything be priced. Each feed has its own share, so a busy one cannot use up another's.
- **A pair priced by a release gives up its place in the queue.** Otherwise the same book would be built twice.
- **One `now` for all tiers of a book.** What is sent depends on the book and the time, not on how long the tier before took. That is
  one thing less to record for a replay.
- **Refused is not held.** Nothing about the cell changes but the time of the next attempt. The others never notice, as each has its
  own state and its own stream.
- **If pricing throws,** the pair has already been given a new time, a second later. A bug in one pair costs that pair a second, and
  the others nothing.

## What we saw

The whole `doWork` for one quote: read, store, build the book, price and decide for five tiers, send. Over IPC, 28 pairs, 3 LPs, 4 bands,
on an M4 Max that was not otherwise idle, with Aeron's bounds checks off. Two runs of 3.4 million quotes each.

| Per quote | Not observed | With times taken for an observer |
|---|---|---|
| No tier configured | 161 to 164 ns | 177 to 181 ns |
| Five configured, none due | 264 to 265 ns | 275 to 280 ns |
| One due | 295 to 357 ns | 332 to 334 ns |
| All five due | 423 to 429 ns | 528 to 553 ns |

So five tiers cost about 100 ns, or 20 ns each, even if nothing is sent. About 25 ns of each row is the second empty round of polls and
the loop around it: the same test on the version that stopped after one short round gave 140 ns with no tier, and 241 with none due.
Nothing is allocated once warm, with all five tiers.

With a tick every 37 µs for 20 seconds, each tier got its own rate to within 1%. That is a test, with a fake clock.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Every tier is priced, then decided | A withdrawal is never missed. One simple order | 100 ns per book, even if all hold |
| `ReleaseTimes` is an array that is scanned | Very simple | It grows with the number of pairs. A shard has a few dozen |
| Read all there is before each price | Never an old price while a newer quote is waiting | In a burst, the first pair waits until the burst has been read, at most 256 quotes per feed |
| House goes last | Clients never wait for the desk's view | None: nobody trades on it |
| The clock is read again only after an attempt to send | Holding costs no clock read | A tier's `PRICE` stage includes the tiers held just before it, some 20 ns each |
| Times kept per cell, updated for each quote | Each tier's age and hold time are true | Five cells touched per quote stored |
| Retry every millisecond, per tier | A client that joins gets a price at once | With nobody there, the engine keeps building books for nothing |

## Known gaps

- `run.sh` and the compose files still start the engine with the old arguments, so it stops at once. Feature 22 fixes that.
- `interval` is only as exact as the thread's idle strategy. Outside low latency mode it may sleep for up to a millisecond. The beat
  does not move, but a single price can be that late.
- A breakout that comes before the floor waits for the next quote or the end of the interval. The contract says so.
- A crossed band is not shown, but its mid counts for a breakout: the book does have a price there.
- With more than 256 quotes waiting on one feed, a price can still go out before the newest has been read.
- Nothing limits how high a vendor's price may be. One near 4.6e10 would overflow the ask. A limit belongs in the feed handler's
  cleanse phase.
- A source that went silent still counts, and a spike still reaches the client. That is Feature 7.

## Check your understanding

1. The market is 4 ticks wide, the markup 3 and the minimum spread 5. What does the client see, and what if the markup is 0?
2. Why is the maximum spread checked before rounding?
3. Gold's interval is 10 ms. A price goes out 2 ms late. When is the next one due? And if it goes out 12 ms late?
4. The 25M band disappears, comes back 1 ms later, and disappears again. What is sent, and when?
5. Silver has no subscriber. What does Platinum notice?
6. Why is `held` not counted again when Platinum's release makes the engine look at Bronze once more?
