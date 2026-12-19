# 05: The single-threaded engine

## What changed

The pricing instance now runs on one thread instead of two. `PricingAgent` reads every feed, keeps the latest prices of
each source, and builds one pair's book per cycle. Keeping the latest prices (`LatestQuotes`) and combining them
(`Aggregator`) are separate steps. The conflating ring, the seqlock store and the Disruptor dependency
from [note 04](04-ingress-and-conflating-ring.md) are gone. `DirtyPairs`, a small queue of changed pairs, replaces them.

There is still nothing to run: no `main` starts a `PricingAgent` yet, and nothing beyond `BookHandler` exists. The tests
drive it.

```bash
./gradlew test --tests 'org.starquake.engine.*'
```

Words used throughout:

- **Source:** one LP on one feed. The same LP reached through two vendors is two sources.
- **Band:** a size we price, such as 1M. **Level:** a size the LP sent. They need not be the same sizes.
- **Slot:** the array index of a pair inside one instance, so per-pair state lives in plain arrays.
- **Composite:** the best bid and best ask per band across all sources of a pair.
- **Dirty:** the pair's prices changed since its book was last built.
- **Conflation:** several updates for one pair end up as one price.

## Architecture

Green and solid exists today. Grey and dashed is planned. Yellow boxes are threads; the blue boxes around them are
processes. `VendorSimMain` and `FeedHandlerMain` each run
their own Media Driver, the part of Aeron that moves the bytes. The pricing process is outlined with dashes because its
code exists but nothing starts it.

```mermaid
flowchart TB
    subgraph VP["Process: vendor"]
        subgraph VT["Thread: vendor-sim"]
            VS["VendorSimAgent<br/>text symbols, mantissa and exponent"]
        end
    end

    A1[/"Aeron stream 1001<br/>UDP localhost:40001, VendorTick"/]

    subgraph FP["Process: feed handler"]
        subgraph FT["Thread: feed-handler"]
            FH["FeedHandlerAgent<br/>checks length, tracks sequence"]
            VM["VendorMapper<br/>codes to ids, prices to 1e-8 units"]
            FH --> VM
        end
    end

    MORE["More vendors,<br/>one feed handler each"]
    A2[/"Aeron stream 2001<br/>UDP multi-destination cast, VendorQuote"/]

    subgraph PP["Process: pricing"]
        subgraph PT["Thread: pricing"]
            OQ["PricingAgent.onQuote<br/>decode and check, once per quote"]
            SC["ShardConfig<br/>pair id to slot"]
            CL["Cleanser<br/>fit to price from?"]
            LQ["LatestQuotes<br/>latest prices per source and band"]
            AG["Aggregator<br/>today BestPriceAggregator"]
            DP["DirtyPairs<br/>changed pairs, oldest first"]
            PN["PricingAgent.priceNext<br/>one pair per cycle"]
            BH["BookHandler.onBook<br/>an interface, no real implementation yet"]
            PR["Pricing rules<br/>skew, markup per tier, rounding"]
            CP["Client quote publication"]
            OQ -->|"1 owned?"| SC
            OQ -->|"2 accept"| CL
            OQ -->|"3 update or withdraw"| LQ
            OQ -->|"4 mark"| DP
            DP -->|"5 take"| PN
            PN -->|"6 aggregate"| AG
            LQ -->|"all sources of the pair"| AG
            PN -->|"7 CompositeBook"| BH
            BH -.-> PR
            PR -.-> CP
        end
        CR["Counter reporter<br/>on a background thread"]
        PT -.->|"PricingCounters"| CR
    end

    CLIENTS["Clients"]

    VP --> A1
    A1 --> FP
    FP --> A2
    MORE -.-> A2
    A2 -->|"one Subscription per feed,<br/>up to 32 quotes each per cycle"| PP
    CP -.-> CLIENTS

    classDef now fill:#d3f2d8,stroke:#1a7f37,stroke-width:2px,color:#0b2e13
    classDef planned fill:#eeeeee,stroke:#777777,stroke-width:2px,stroke-dasharray:6 4,color:#444444
    class VS,A1,FH,VM,A2,OQ,SC,CL,LQ,AG,DP,PN,BH now
    class MORE,PR,CP,CR,CLIENTS planned
    style VP fill:#eaf2fd,stroke:#1f5fbf,stroke-width:2px,color:#0b2545
    style FP fill:#eaf2fd,stroke:#1f5fbf,stroke-width:2px,color:#0b2545
    style PP fill:#eaf2fd,stroke:#1f5fbf,stroke-width:2px,stroke-dasharray:8 4,color:#0b2545
    style VT fill:#fff8dc,stroke:#b08800,color:#3d2f00
    style FT fill:#fff8dc,stroke:#b08800,color:#3d2f00
    style PT fill:#fff8dc,stroke:#b08800,color:#3d2f00
```

Every arrow there is a call, except the one from `LatestQuotes` to `Aggregator`, which shows what it reads.

Two things the picture cannot show:

- The last hop, from the feed handler into the engine, is tested over Aeron IPC (shared memory) inside one process. The
  UDP route into a separate pricing process has not been run.
- A second feed handler needs its own channel or stream. The engine can already take several feeds: it knows each by its
  position in the list of subscriptions it was given.

## Price flow

One tick, then a burst, then a refused book.

```mermaid
sequenceDiagram
    autonumber
    participant V as VendorSimAgent
    participant F as FeedHandlerAgent
    participant A as Aeron log
    participant P as PricingAgent
    participant B as LatestQuotes
    participant D as DirtyPairs
    participant G as Aggregator
    participant H as BookHandler

    rect rgba(80, 160, 90, 0.15)
        Note over V,H: One tick
        V->>F: VendorTick, EURUSD from LPBB
        F->>F: VendorMapper.map, then encode
        F->>A: VendorQuote
        Note over P: doWork, cycle 1
        P->>A: poll, at most 32 per feed
        A-->>P: 1 quote
        P->>P: onQuote decodes and checks
        P->>B: update(slot 0, feed 0, quote)
        P->>D: mark(0), added
        P->>D: take()
        D-->>P: slot 0
        P->>G: aggregate(quotes, slot 0, book)
        G->>B: read every source
        P->>H: onBook(book)
        H-->>P: true, booksTaken + 1
    end

    rect rgba(70, 120, 200, 0.15)
        Note over V,H: A burst of 40 quotes for the same pair
        F->>A: 40 VendorQuotes
        Note over P: doWork, cycle 2
        P->>A: poll
        A-->>P: 32 quotes
        loop each of the 32
            P->>B: update, overwrites the last
            P->>D: mark(0), only the first is added
        end
        Note over P,D: conflated + 31
        P->>G: aggregate once, LPBB at quote 32
        P->>H: onBook(book)
        H-->>P: true
        Note over P: cycle 3 reads the last 8, conflated + 7, one more book
    end

    rect rgba(210, 130, 40, 0.15)
        Note over V,H: The handler refuses
        P->>H: onBook(book)
        H-->>P: false, booksRefused + 1
        P->>D: mark(0), back of the queue
        F->>A: a newer quote
        Note over P: next cycle
        P->>A: poll
        A-->>P: 1 quote
        P->>B: update
        P->>D: mark(0), already waiting, conflated + 1
        P->>D: take()
        D-->>P: slot 0
        P->>G: aggregate again, with the newer quote
        P->>H: onBook(book)
        H-->>P: true, the refused book is never sent
    end
```

What `onQuote` does with a quote it cannot use. The line that matters is whether we know **whose** price it was meant to
replace.

```mermaid
flowchart TD
    Q["Quote read from feed f"] --> K{"Decodes, pair owned,<br/>LP id known, spot?"}
    K -->|"no"| DROP["Count it and drop it<br/>malformed, notOwned, unknownLp, notSpot<br/>Stored prices are not touched"]
    K -->|"yes, so the source is known"| L{"Sizes and prices positive,<br/>and the Cleanser accepts?"}
    L -->|"yes"| U["accepted<br/>LatestQuotes.update<br/>No levels clears the source"]
    L -->|"no"| W["badLevel or notClean<br/>LatestQuotes.withdraw"]
    U --> M["DirtyPairs.mark"]
    W --> HAD{"Did the source<br/>have a price?"}
    HAD -->|"yes, withdrawn + 1"| M
    HAD -->|"no"| N["Nothing changed,<br/>nothing to price"]
    M --> R["Book rebuilt without the bad price.<br/>With no source left it has no prices"]

    classDef bad fill:#fde2e0,stroke:#b42318,color:#4a0d08
    classDef good fill:#d3f2d8,stroke:#1a7f37,color:#0b2e13
    class DROP,W bad
    class U,M,R good
```

## Walkthrough: one tick

The setup is an example, not configuration in the repo. One feed, so feed 0. `LpRegistry.DEFAULT` has three LPs: LPAA is
1, LPBB is 2, LPCC is 3. The instance owns EURUSD (pair id 1, slot 0) and GBPUSD (pair id 2, slot 1). It prices three
bands: **1M, 3M and 10M**. LPAA has already quoted, one point lower than the tick we follow. LPCC has not quoted yet.

**1. The vendor sends.** `VendorSimAgent` encodes a `VendorTick` (134 bytes) and offers it to Aeron: sequence 13, symbol
`EURUSD`, LP code `LPBB`, exponent -5, and four levels.

| Size | Bid mantissa | Ask mantissa |
|---|---|---|
| 1M | 108498 | 108502 |
| 5M | 108496 | 108504 |
| 10M | 108494 | 108506 |
| 25M | 108492 | 108508 |

A price is `mantissa x 10^exponent`, so 108498 with exponent -5 is 1.08498.

**2. The feed handler checks it.** `FeedHandlerAgent.onFragment` reads the tick where it lies, in Aeron's log buffer. A
message of the wrong type or too short is `malformed`. Then `trackSequence` compares 13 with what it expected. A jump
forward adds to `ticksMissed`. The tick itself still goes on.

**3. It is translated.** `VendorMapper.map` packs the six letters of `EURUSD` into a `long` and looks up pair id 1.
`LPBB` becomes LP id 2. The price scale is `10^(8 - 5) = 1000`, so **108498 becomes 108498000**, in units of 1e-8. From
here on every price is a whole number in that unit. The levels are copied to scratch arrays first, then to a reused
`LadderQuote`, so a bad fourth level cannot leave half a quote behind. The vendor's sequence number becomes the quote
id, 13.

It can be rejected here as `unknownSymbol`, `unknownLp`, `badPrice` or `tooManyBands` (more than 10). Then it is counted
and dropped, and the engine never hears of it.

**4. It is published.** `FeedHandlerAgent.publish` claims 130 bytes of the log with `tryClaim`, and
`VendorQuoteCodec.encode` writes straight into them. If Aeron will not take it, the quote is counted as `backPressured`
or `notConnected` and dropped. The feed handler never waits.

**5. The engine picks it up.** `PricingAgent.doWork` polls feed 0. Aeron calls `onQuote(0, ...)` with the position of
the message in the log. `VendorQuoteCodec.decode` copies the fields into the engine's one reused `LadderQuote`.

**6. The engine checks it.** In this order:

| Check | Counter if it fails | The source's old price |
|---|---|---|
| It decodes | `malformed` | stays |
| `ShardConfig.slotOf(1)` gives a slot, here 0 | `notOwned` | we keep none for this pair |
| LP id is between 1 and 3 | `unknownLp` | we keep none for this id |
| It is spot | `notSpot` | stays, a forward does not replace a spot price |
| Every size, bid and ask is above zero | `badLevel` | **withdrawn** |
| `Cleanser.accept`. The only one in the code accepts everything | `notClean` | **withdrawn** |

Our quote passes, so `accepted` goes up.

**7. Its prices are stored.** `LatestQuotes.update(0, 0, quote)` works out the source number:
`feed x (maxLpId + 1) + lpId`, which is `0 x 4 + 2 = 2`. With three bands, source 2 owns cells 6, 7 and 8 of EURUSD's
bid array, and the same cells of its ask array. For each of our bands, it finds the smallest level that is at least as
big:

| Our band | LP level used | Bid stored | Ask stored |
|---|---|---|---|
| 1M | 1M | 108498000 | 108502000 |
| 3M | **5M** | 108496000 | 108504000 |
| 10M | 10M | 108494000 | 108506000 |

The LP never quoted 3M. Its 5M price holds for anything up to 5M, so that is what 3M gets. Its 1M price does not hold
for 3M, and its 25M level is not needed by any band. Quote id 13 is stored once for the source. No other source is
touched.

**8. The pair is marked.** `DirtyPairs.mark(0)` adds slot 0 to the queue and returns true. Had it been waiting already,
it would return false and the quote would count as `conflated`.

**9. The pair is taken.** With the feeds polled, `doWork` calls `priceNext`. `DirtyPairs.take` returns slot 0 and clears
its waiting flag.

**10. The sources are combined.** `BestPriceAggregator.aggregate(quotes, 0, book)` walks all four sources in memory
order and keeps the best of each side per band. Source 0 does not exist, because LP ids start at 1, and source 3 (LPCC)
has not quoted. Neither needs a special case: an empty cell holds bid 0 and ask `Long.MAX_VALUE`, which lose every
comparison.

| Band | LPAA | LPBB | Composite | Bid from | Ask from |
|---|---|---|---|---|---|
| 1M | 108497000 / 108501000 | 108498000 / 108502000 | **108498000 / 108501000** | LPBB, quote 13 | LPAA, quote 12 |
| 3M | 108495000 / 108503000 | 108496000 / 108504000 | **108496000 / 108503000** | LPBB, quote 13 | LPAA, quote 12 |
| 10M | 108493000 / 108505000 | 108494000 / 108506000 | **108494000 / 108505000** | LPBB, quote 13 | LPAA, quote 12 |

The LPs are 4 points wide at 1M, and the composite is 3. Combining sources is what tightens the price.

**11. The book is handed over.** `BookHandler.onBook(book)` gets the one `CompositeBook`, which is reused for every
pair. So the handler must read it before it returns. It returns true, and `booksTaken` goes up.

So the engine copies the prices three times, always into memory allocated at start-up: log to `LadderQuote`,
`LadderQuote` to the arrays of `LatestQuotes`, and the winners to the book.

## Walkthrough: a burst

Pricing another pair took a while, and 40 EURUSD quotes from LPBB piled up in Aeron's buffer.

**First cycle.** The poll stops at 32. Each quote is decoded, checked and stored over the previous one. The first marks
EURUSD dirty. The other 31 find it waiting and count as `conflated`. Say quote 32 is 108499 / 108503 at 1M. One book is
built: 108499000 / 108501000, the ask still from LPAA.

**Second cycle.** The poll finds the last 8. One of them marks the pair, 7 are conflated, and one book is built from
quote 40, say 108500 / 108504. The composite is 108500000 / 108501000.

Total: 40 accepted, 38 conflated, 2 books. Nobody decided to conflate. It happens because storing a price overwrites the
old one, and a waiting pair is not queued twice. The slower pricing gets, the more quotes pile up per cycle, and the
fewer books are built per quote.

**If GBPUSD changed too**, right after the first EURUSD quote, it is second in the queue. It is priced in the second
cycle. EURUSD's remaining quotes are read in that cycle too, but go behind it and are priced in the third. However busy
EURUSD is, it has one place in the queue.

**If the handler refuses** the second book, because the output is full for example, `onBook` returns false. EURUSD goes
to the back of the queue. The refused book is thrown away. When EURUSD's turn comes, `aggregate` runs again, so any quote
read in the meantime is in it. If a cycle reads nothing and the handler refuses, `doWork` returns 0, so an idle strategy
may pause instead of retrying at full speed.

## Walkthrough: a price is pulled

LPBB no longer wants to trade EURUSD. Three ways that can arrive:

- **A quote with no levels.** This is the clean way. `VendorMapper` lets it through and the engine handles it, though no
  test yet sends one the whole way. The quote is `accepted`. `update` finds no level for any band, so it writes "no
  price" into cells 6, 7 and 8 on both sides, and the pair is marked. The next book is LPAA alone: 108497000 / 108501000
  at 1M.
- **A quote the engine rejects**, say with a size of 0, which `VendorMapper` does not check. It counts as `badLevel`.
  `LatestQuotes.withdraw` clears the same cells and returns true because there was a price. `withdrawn` goes up and
  the pair is marked. The book is the same.
- **A vendor tick with a bid of 0.** Today this does **not** pull the price. `VendorMapper` rejects it as `badPrice`,
  the engine never sees it, and the old price stays. See the gaps below.

If LPAA pulls its price too, no source is left. The book is still built and handed over, with `hasPrice` false for every
band. That is a message, not an error: stop quoting this pair. Without it, the handler would believe the last price is
still good.

## Design decisions

The timings come from throwaway microbenchmarks on an unpinned M4 Max with JDK 25. They show orders of magnitude, not
production latency.

### One thread, not two

- **Alternative:** the design of note 04. One thread reads and combines, another prices, with a seqlock and a ring
  between.
- **Why:** every price paid for the hop. The handoff took 375 ns at the median and 3.1 us at p99.9. The same write and
  read on one thread measured about 42 ns, which is as small as that clock can show. There is also no memory ordering
  left in the engine to get wrong.
- **Cost:** nothing is read while a book is being priced. A slow `BookHandler` delays every pair in the shard. If it is
  slow for long enough, Aeron's buffers fill and quotes are lost before they reach us.

### Update on every quote, aggregate only the pair being priced

- **Alternative:** rebuild the whole composite on every quote, as note 04 did. It conflated too, but after the expensive
  part.
- **Why:** with 90 sources and 10 bands, a rebuild took 10 to 11 us. Now `update` takes about 80 ns, and `update` plus
  `aggregate` about 1.4 us. With 3 sources and 5 bands it is about 30 ns and 70 ns. For comparison, decoding a 10-level
  quote takes 27 ns. Two gains are mixed here: conflating first means combining less often, and flat arrays with fixed
  bands make each time cheaper.
- **Cost:** there is no finished book in between. Anything that wants the composite has to ask for it.

### Conflation and aggregation are separate

- **Alternative:** one class that stores the quotes and combines them. This slice first had that, as `CompositeBuilder`.
- **Why:** they change for different reasons. "What is the latest from each source" has one answer. "What do the sources
  say together" has several: the best price, a weighted mid, a median, other LPs for another client tier. The best price
  is also the likeliest to be stale or wrong, so it should not be built into the store. Timed again after the split, the
  cost was the same.
- **Cost:** `LatestQuotes` still maps prices to our bands when it stores them, so every aggregator works per band and none
  can see the raw levels. And `CompositeBook` names one source per price, which a blended price does not have.

### Aggregation stays on the pricing thread

- **Alternative:** an aggregator process that publishes composites to the pricing instances.
- **Why:** each pair is priced by one instance, so its aggregate has one reader. A process in between would add a hop to
  every price and share nothing.
- **Cost:** if risk, or a cross with legs on two shards, needs the same aggregate, it is worked out twice. With several
  readers the answer changes.

### Fixed standard bands

- **Alternative:** price every size that any LP happens to send.
- **Why:** we decide what we price. Before, an LP that sent ten tiny sizes could push our real sizes out of the book.
  Fixed bands also give a fixed array layout, which is why aggregating is a plain walk through memory.
- **Cost:** the bands are the same for every pair in an instance. Detail an LP offers between our bands is lost.

### Full amount, never added up

- **Alternative:** treat levels as sweepable: take 5M from one LP and 5M from another to make 10M.
- **Why:** a full-amount price is the LP's price for the whole size, on the understanding that you deal it with them
  alone. Adding levels up would promise a price that nobody offered.
- **Cost:** it is cautious. Two LPs good for 5M each give no 10M price. A feed that really is sweepable would need
  different treatment.

### A first-in, first-out queue, not a bitmap

- **Alternative:** one bit per pair, scanned for the next one set. Very compact, and quick for a few dozen pairs.
- **Why:** fairness comes free. The oldest change goes first, so a pair waits for at most every other pair once. A scan
  that always starts at bit 0 favours low slots, and needs a moving start to be fair. `mark` and `take` cost the same
  however many pairs there are.
- **Cost:** an `int` and a `boolean` per pair instead of a bit, and no priorities. EURUSD waits its turn behind a pair
  that hardly trades.

### One pair, then poll again, with a limit of 32

- **Alternative:** price every dirty pair, then read. Or read until the feeds are empty, then price.
- **Why:** the first leaves the feeds unread for longer, and prices the last pair from older quotes. The second can
  starve pricing: on a busy day the feeds may never be empty. The limit of 32 quotes per feed and cycle bounds how long
  the next pair waits for reading to finish.
- **Cost:** one poll per feed for every book, even when there is nothing to read. And 32 is a judgement, not a measured
  optimum. With a backlog longer than 32, a book comes from the latest quote we have **read**, not the latest that was
  sent. In `PricingAgentTest`, 320 waiting quotes give 10 books, and only the last is current.

### A rejected quote withdraws the old price

- **Alternative:** drop the bad quote and keep the last good price.
- **Why:** the LP has replaced its price. We do not know what the new one is, but we do know that the old one is dead.
  Quoting from a dead price is how you get picked off: someone trades with you because your price is wrong.
- **Cost:** one garbled quote removes a source until its next good one. With few sources the pair may stop pricing for a
  moment. We prefer no price to a wrong one.

### A refused book marks the pair again

- **Alternative:** keep the finished book and retry it, wait until it can be sent, or drop it.
- **Why:** a retried book ages while it waits. Waiting stops the whole shard. Dropping loses the last price of a pair
  that then goes quiet. Marking the pair again needs no extra storage and always sends something built from the latest
  quotes.
- **Cost:** each retry aggregates the pair again. And a handler that sent half its output before it returned false is
  asked for all of it again, so it must be safe to repeat.

### A handler that throws loses its pair's turn

- **Alternative:** put the pair back, as for a refused book.
- **Why:** false means "not now". An exception means a bug, and the same book would most likely throw again, for ever.
  `take` has already removed the pair, so the others carry on. An `AgentRunner` passes an `Exception` to its error
  handler and calls `doWork` again. It treats an `Error` as fatal, and the thread stops.
- **Cost:** the pair has no new price until its next quote. If the lost book was the empty one, whoever quotes the pair
  has not been told to stop.

### A price names the quote it came from

- **Alternative:** one quote id and one timestamp for the whole book, as before. They belonged to the latest quote read,
  which need not have won any band.
- **Why:** a book mixes sources. In the example the 1M bid is quote 13 from LPBB, and the ask is quote 12 from LPAA.
  Each side of each band now carries feed, LP and quote id, so a price can be traced to its origin. The feed is needed
  because every vendor counts its own sequence.
- **Cost:** three more values per side and band. And the book has no time at all now, so a handler cannot tell how old a
  price is.

### Counters with one writer

- **Alternative:** `AtomicCounter.increment`, which the feed handler still uses.
- **Why:** `increment` is an atomic read-modify-write, safe with many writers. Only the pricing thread writes these
  counters, so `incrementOrdered` is enough: a plain read, then an ordered write. Other threads can still read them, and
  see each value a moment late at worst.
- **Cost:** it is a promise. If a second thread ever increments the same counter, counts go missing without any error.

### When we would go back to two threads

Work is split by pair first: too much load means more shards, each with one thread. A second thread inside a shard earns
its place only when that stops working:

- one pair alone needs more than one core for reading and pricing together, so the shard cannot be made smaller; or
- a single pricing call is slow enough that the feeds overflow while it runs, and it cannot be made faster or moved off
  the thread.

Both are questions for a latency benchmark, which is planned. The classes know nothing about threads, so a split would
add a handoff around them rather than rewrite them. Note 04 says what that handoff has to get right.

## Known gaps

- **Cleansing is not one phase yet.** The rules are spread over `VendorMapper`, `PricingAgent` and the `Cleanser` stub.
  They are in the right place in the sequence, before conflation, because conflation would let a bad tick overwrite a good
  one. The plan is to check each source once, in the feed handler, and to compare sources after aggregation. See
  [ARCHITECTURE.md](../ARCHITECTURE.md).
- **Silence is not noticed.** An LP that goes quiet, or a feed that dies, leaves its last prices in the composite for
  ever.
- **The feed handler keeps bad news to itself.** A tick it rejects, a gap in the sequence, or a quote it could not
  publish is only counted there. The engine goes on with the old price. So the rule "a rejected quote withdraws the old
  price" holds inside the engine, not yet from end to end.
- **Crossed prices are not rejected.** Nothing stops a bid above the ask, within one quote or across sources.
- **A pair whose pricing threw** waits for its next quote.
- **No receive timestamp.** We cannot measure how long a quote took, or how old a price is. The vendor's send time is
  decoded, but the engine does not use it.
- **No runnable `main`,** so nothing has been measured end to end.
- **A replay is not exact by itself.** How many quotes each cycle reads, and how the feeds interleave, depend on timing.
  So do the conflated quotes. An exact replay needs the order in which the pricing thread consumed its input.
- **Some sizes are not priced.** Anything above our largest band has no price, even if an LP quotes it. A source whose
  levels are all below our smallest band prices nothing, and counts as `tooSmall`.

## Check your understanding

1. `priceNext` takes the pair out of the queue before it builds the book and calls the handler. What would go wrong, in
   the refused case and in the throwing case, if it took it out afterwards?
2. An LP sends 1M and 10M. Our bands are 1M, 5M and 20M. What does this source price, and from which level? What does it
   cost us compared with another LP that does quote 5M?
3. A feed sends 100 quotes for EURUSD, then one for GBPUSD, and nothing else. How many cycles pass before GBPUSD is
   priced, and how many EURUSD books are built by the end? What changes if the limit is 100?
4. A `badLevel` quote withdraws the source's price, but a `malformed` one does not. Why not? Is that safe?
5. Someone proposes a second thread because `aggregate` takes 1.4 us with 90 sources. What would you ask to see first, and
   what would you try before a thread?
6. An LP sends one wildly wrong price and corrects it a moment later. Why must the check for that sit before conflation?
   Why can a check against the other LPs not sit there too?
