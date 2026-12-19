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
    F -->|"yes"| C{"QuoteCleanser<br/>believable?"}
    C -->|"no: badSize, badPrice,<br/>crossed, spike"| W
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
- **Why before conflation.** Conflation keeps only the newest quote. A bad tick would overwrite a good one, and a spike
  rule that does not see every tick cannot count them.
- **What a spike is.** Every bid and ask must be within a limit of the source's last good mid, 50 bps by default. At
  1.08500 that is 0.00542 either way, about 54 pips. Looking at every level catches one wrong price in a large size.
- **Why a spike can become the truth.** Markets jump. If everything far from the last good price were rejected, one real
  jump would shut the source out for good. So when three quotes in a row agree on the new price, the third is accepted.
  Until then the source has no price, which is the safe way to be wrong.
- **The first quote has no past.** It only has to agree with itself. If it is wrong in every level, this phase cannot know.
  Comparing sources with each other can, and that belongs after aggregation.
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
| Three quotes to believe a jump | A single bad tick never gets through | A real jump is priced two quotes late for each source |
| One limit for every pair | Simple | 50 bps is loose for EURUSD and may be tight for an exotic pair |
| Count quotes, not time | No clock, so a replay gives the same answer | Three quotes are milliseconds for EURUSD and minutes for a quiet pair |
| Keep one unsent quote per source | Bounded memory, never sends an old price | Quotes reach the engine out of quote id order after a retry |

On an unpinned M4 Max the check took about 8 ns for 4 levels and 14 ns for 10. Indicative only.

## Known gaps

- The limits in `CleanseRules.DEFAULT` are a guess, not calibrated from data.
- A feed that stops sending still leaves its last prices live. So does a gap in the vendor's sequence: we know something
  was lost, but not for which source. Both are PR7.
- A whole ladder that is slightly wrong, or wrong from the first quote, passes.

## Check your understanding

1. A tick has an unknown symbol. Why is no withdrawal published, and does it matter?
2. EURUSD really jumps 80 pips. What does each LP's next tick do, and what does the composite show in the meantime?
3. An LP alternates between a good price and a wild one. What does the engine see? Would waiting for three quotes to
   agree ever let the wild one in?
4. A withdrawal cannot be sent, and then a good quote from the same source can. What happens to the withdrawal, and why
   is that right?
