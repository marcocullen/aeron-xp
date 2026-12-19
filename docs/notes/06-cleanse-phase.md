# 06: The cleanse phase

## What changed

`QuoteCleanser` is a phase of its own in the feed handler, between translating a tick and publishing it. A tick we cannot
use no longer just disappears: the feed handler publishes a **withdrawal**, a quote with no levels, and the engine removes
that source's price. A quote that cannot be sent is kept and sent later, instead of dropped.

The engine's `Cleanser` stub is gone. A source is one LP for one pair here, as each feed handler serves one vendor.

```bash
./gradlew test --tests 'org.starquake.feed.*'
```

## The flow

```mermaid
flowchart TD
    T["Vendor tick"] --> D{"Complete message?"}
    D -->|"no"| X["Count and drop<br/>we cannot tell whose price it was"]
    D -->|"yes"| M{"VendorMapper<br/>symbol and LP known?"}
    M -->|"no"| X
    M -->|"yes"| F{"Fits our format?"}
    F -->|"no"| W["Withdrawal<br/>same pair, LP and quote id, no levels"]
    F -->|"yes"| C{"QuoteCleanser<br/>can it be a price?"}
    C -->|"no: badSize, badPrice,<br/>crossed"| W
    C -->|"yes"| Q["Quote"]
    Q --> P{"Publication<br/>takes it?"}
    W --> P
    P -->|"yes"| E["Pricing instance"]
    P -->|"no"| U["UnsentQuotes<br/>latest per source"]
    U -->|"every duty cycle"| P

    classDef bad fill:#fde2e0,stroke:#b42318,color:#4a0d08
    classDef good fill:#d3f2d8,stroke:#1a7f37,color:#0b2e13
    class X,W bad
    class Q,E good
```

## Worth understanding

- **Why a bad tick must be heard.** The LP has replaced its price. We cannot read the new one, but the old one is dead all
  the same. Before this slice a zero bid was dropped here, and the engine went on pricing from the old bid.
- **Why in the feed handler.** Each tick is checked once, however many pricing instances there are, and off the pricing
  thread. The check has no memory, so unlike a spike rule it would also work after conflation.
- **What is rejected.** Only what can never be a price: a size or price that is not positive, or a bid above its own ask.
  The check needs nothing but the quote, so it keeps no state and has nothing to configure.
- **Why a spike is let through.** A bad tick and a real jump look the same from one source. Other sources tell them apart:
  if one LP moves it is probably wrong, and if they all move it is the market. That check is Feature 7, just before aggregation.
- **What we tried first.** A quote had to be within 50 bps of its source's last good mid, or be the third in a row to agree
  on a new price. On a real jump the first LPs to move were withdrawn, leaving only the old price of the slow ones, and
  then no price at all. It also shut out any LP with a wide price in a large size.
- **"A newer one is on its way" was false.** That was the reason to drop a quote when the publication was full. For a
  quiet pair the next quote may be an hour away. Keeping the latest per source costs one copy, only when a send fails.
- **The withdrawal is an ordinary quote.** No new message type: the engine already read a quote with no levels as "this
  source has nothing". `VendorMapper` fills in who the source is first and the levels last, so on a reject what it leaves
  behind is the withdrawal.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Cleanse in the feed handler, not the engine | Once per tick however many instances, off the pricing thread | It sees one vendor only, so it cannot compare LPs across vendors |
| Reject withdraws the source | Never prices from a dead quote | One garbled tick removes a good source until its next quote |
| No spike rule per source | No state, nothing to tune, a real jump is priced at once | Until Feature 7 a wild but possible price reaches the composite |
| Keep one unsent quote per source | Bounded memory, never sends an old price | Quotes reach the engine out of quote id order after a retry |

## Known gaps

- A spike reaches the composite until Feature 7. Even then, two sources that disagree do not say which one is wrong, and a pair
  with a single source has nothing to be compared with.
- A feed that stops sending still leaves its last prices live. So does a gap in the vendor's sequence: we know something
  was lost, but not for which source. Both are Feature 7.

## Check your understanding

1. A tick has an unknown symbol. Why is no withdrawal published, and does it matter?
2. EURUSD really jumps 80 pips, and LPs quote one after another. What does the composite show now, and what would it have
   shown with the spike rule we removed?
3. One LP sends a bid that is far too high. What does `BestPriceAggregator` do with it until Feature 7? Which would suffer less,
   a best price or a median?
4. A withdrawal cannot be sent, and then a good quote from the same source can. What happens to the withdrawal, and why
   is that right?
