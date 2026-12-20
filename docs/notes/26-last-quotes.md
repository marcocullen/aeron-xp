# 26: Last quotes and matching

## What changed

The core of the RFQ service, without Aeron: it keeps the last quote of each pair and tier, and finds the best matches for a request. The rules
are in [RFQ.md](../RFQ.md), "Overlays" and "How matches are found".

```mermaid
flowchart LR
    Q["quote"] -->|"onQuote: check, copy"| L["LastQuotes<br/>4 tiers, 28 pairs, up to 10 bands"]
    G["engine gone"] -->|"onPublisherLost"| L
    R["request and<br/>client record"] --> M["QuoteMatcher.answer"]
    L --> M
    C["ClientPrice<br/>the overlay"] --> M
    M --> A["RfqAnswer<br/>best 10, sorted in place"]
```

| Class | Knows |
|---|---|
| `QuoteMatcher` | The filters, the ranking and the reason. It is the `PriceBoard`, and the only public one: `new QuoteMatcher(pairs)` |
| `LastQuotes` | What is kept, from whom, and since when. Plain arrays |
| `ClientPrice` | Markup, skew and minimum spread. No state |
| `SlowMatcher`, a test | The same rules with lists, `BigDecimal` and sorting. Both agree on 20,000 random requests |

Where the contract left something open, this was decided and written into it:

| Case | What happens |
|---|---|
| A band with size or bid not above 0, ask not above bid, or ask above 2^60 | Left out when the quote is stored |
| A quote of which no band is left | Removes the price, as a withdrawal does |
| Unknown pair, House, a quote for another tier than its stream's | Refused: `onQuote` returns false, and the last price stays |
| A discount that crosses the price | The minimum spread around the same middle |
| Exactly the age or the spread asked for | Passes |
| Exactly 2.5 s not heard | Not used |
| `NO_MATCH` with `PAIR` | Cannot happen: without a price for the pairs asked for it is `NO_PRICE` |
| The same size twice in one quote, at the same cost | The first one in the quote comes first |

## Worth understanding

- **The first filter that left nothing, in one pass.** The contract filters the whole set, again and again. But a filter leaves nothing exactly when
  no candidate gets past it. So it is enough to know how far the one that came furthest got.
- **Fractions compare without dividing.** The cost is `(ask - bid) / (ask + bid)`. `a/b < c/d` is `a*d < c*b` when all are positive. The
  products need 128 bits: `multiplyHigh` gives the upper half, and the lower halves compare as unsigned.
- **A crossed price is not a tight price.** The minimum spread would widen it into something that looks right, around a middle that nobody quoted.
  A discount that crosses a good price is different: the middle is still the market's.
- **The answer is the sorted list.** A better match is put in its place among at most ten, and the last one drops out. Pairs are looked at in the order of their ids, so
  on a tie the one that is there already stays in front, and the third rule needs no code.
- **Each price knows who sent it.** An engine that was replaced may be reported gone long after the new one has sent. By then the new one's
  quotes carry its own number, so only what the old one sent last is removed.

## What it takes

A throwaway program on one thread, with 28 pairs of 4 bands and 5,000 clients with different overlays. **An indication, from a shared desktop that was
not idle (load about 4), in a tight loop with everything in the cache. Not a measurement of the service.**

| | Mean |
|---|---|
| Any pair: all 112 candidates, best 10 | 1.07 µs |
| One pair, 4 candidates | 60 ns |
| Store one quote | 12 ns |

So matching alone is far from the limit at 10,000 requests a second, and there is no reason for an index.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| The price is worked out for every band, before the filters | `NO_PRICE` and `NO_MATCH` are told apart as the contract says | A few ns for each band that is too small anyway |
| Scan all pairs, also for one base currency | No index to keep | A microsecond for "any pair" |
| `request` and `client` are taken as checked | Nothing is checked twice | The caller must do it: a pair id out of range would throw |
| A broken quote removes the price | Never an old price that the engine has replaced | One bad message leaves a gap until the next quote |

## Known gaps

- Quotes are taken in the order they come. If two engines send the same tier at once, the last one to speak wins.
- The engine's sequence is passed on, not checked. Counting lost quotes is for Feature 27.

## Check your understanding

1. EURUSD is large enough but too old, GBPUSD is new but too small. What is the reason in the answer?
2. A price is 10 ticks wide, the markup is -6 and the minimum spread 3. What does the client see?
3. Why does the cost use `ask + bid`, not the mid?
4. Engine B replaces A. B has sent EURUSD but not yet USDJPY when A is reported gone. What is left?
