# Architecture

The design we are building, not only what exists today (see the roadmap). Where processes run is in
[TOPOLOGY.md](TOPOLOGY.md).

## The phases

```
 FEED HANDLER, one per vendor
   decode → normalise → cleanse each source → publish the quote, or a withdrawal

 PRICING INSTANCE, one thread per shard (PricingAgent)
   decode → shard filter → safety checks
     → conflate     LatestQuotes, DirtyPairs: every quote
     → take a pair
     → [sanity]     leave out sources far from the others
     → aggregate    Aggregator: only the pair being priced
     → for each tier
          → throttle   send now, or hold
          → price      skew, markup, rounding
          → publish    a stream per tier
```

Phases in `[brackets]` are planned. A phase is a boundary in the code, not a thread. Each has one reason to change:

| Phase | Question it answers | Sees |
|---|---|---|
| Cleanse | Can this be a price at all? | One quote, every tick |
| Conflate | What is the latest from each source? | One source, every tick |
| Sanity | Is a source far from the others? | All sources of one pair, only when priced |
| Aggregate | What do the sources say together? | All sources of one pair, only when priced |
| Throttle | Does this tier hear about it now? | One book's mid, what the tier was last sent, our configuration |
| Price | What do we show a client? | One book, our configuration |

Everything on the latency path is a plain method call on one thread. A background thread reads counters and does
everything else that must stay off it. The flow is followed step by step, with diagrams, in
[notes/05](notes/05-single-threaded-engine.md).

## Asking for a quote

The stream per tier is also the input of the RFQ service, so the engine never sees a request. What it pays is one more listener for
each instance, and a few more times on each quote:

```
 RFQ INSTANCE, one thread for prices and requests (RfqServiceAgent). Two or more run side by side
   every tier's stream   → LastQuotes: the newest price of each pair, size and tier
   the desk's clients    → ClientBook: tier, allowance and overlay of each client
   a request             → known? within its allowance? → QuoteMatcher: add the overlay, filter, cheapest first → answer
```

- **Nothing is shared between instances.** Each hears all prices and all clients, so any of them can answer anyone, and a client library moves to the next one if an answer does not come within 250 ms.
- **The price is the tier's, plus what the desk has set for that client.** The overlay is applied when the request comes, before the filters, so a
  client's widest spread is checked against its own price.
- **Not sure means no price.** An instance says `NOT_READY` until it knows every client the control service knows, and leaves out a price that has gone silent.

The contract, with all rules, is in [RFQ.md](RFQ.md).

## Why one thread

Work is split by pair, across shards, not by stage, across threads. Splitting by stage needs a lock and a queue between
the halves, and each price then pays for the hop. An earlier version did that (see
[notes/04](notes/04-ingress-and-conflating-ring.md)).

A second thread would let ingress keep draining while pricing is busy. It would be worth it only if reading and pricing
together need more than one core, and a shard can be made smaller first. Stages stay plain classes that know nothing about
threads, so the choice can be reversed if the benchmark says so.

## Conflation

A queue appears only where the event rate changes: many quotes in, one price out.

- `LatestQuotes.update` runs for every quote. It replaces one source's prices and touches nothing else. A source is one LP
  on one feed, so the same LP reached through two vendors is two separate prices.
- `DirtyPairs` holds each changed pair once, oldest change first.

Each duty cycle reads up to a fixed number of quotes per feed, then prices one pair. When pricing is slow, more quotes
arrive per cycle and more of them are folded together, so the engine does less work per quote as load rises.

## Aggregation

An `Aggregator` turns the latest prices of all sources into one book, only for the pair about to be priced. It is an
interface because there is more than one right answer. `BestPriceAggregator` takes the highest bid and lowest ask per
band. That is the simplest rule, and a trusting one: the best price is also the likeliest to be stale or wrong. A weighted
mid, a median, or a different set of LPs per client tier would be other implementations.

A book names the quote behind each price: feed, LP and quote id. A blended price comes from many, so it is marked
`NO_SOURCE`. To explain one, aggregate the recorded quotes again: a list of names in the book would cost space on every
price and still not say how they were weighted.

It shares the pricing thread. A process of its own would add a hop to every price, and pays off only when several
consumers need the same aggregate, such as risk, or crosses whose legs sit on different shards.

Prices are mapped to our standard bands when they are stored, which keeps aggregation cheap. The raw levels are lost.
That is fine for full amount prices; sweepable liquidity would need them.

## Where bad ticks are stopped

A rule belongs where the data it needs is:

- **One quote is enough** (bad price or size, crossed within one LP): the feed handler. Each tick is checked once
  however many instances there are, off the pricing thread, and it scales by vendor.
- **All sources are needed** (too far from the others): on the pricing thread, just before aggregation, or the best
  price would already have picked the outlier. A crossed composite can only be seen after it. Planned for Feature 7. A spike
  belongs here: on its own, a source's bad tick looks the same as a real jump. Until then a spike reaches the book.

The first kind is `QuoteCleanser`, explained in [notes/06](notes/06-cleanse-phase.md). The engine keeps only the checks
that protect itself: the bounds of an LP id, and positive prices, because zero means "no price" to it.

## A price we cannot trust is removed

A rejected quote replaces nothing, but the price it was meant to replace is dead too. So when the source is known, the
feed handler publishes a withdrawal in its place: a quote with no levels. The engine then removes that source's prices
for the pair. When no source is left, the book is handed over empty, which tells pricing to stop quoting.

Nothing the feed handler has to say is lost to back-pressure. It never waits, but keeps the latest unsent quote or
withdrawal of each source and sends it when it can.

An LP that goes silent and a feed that dies still leave their last prices live. That is Feature 7.

## Determinism

One thread does not make a replay exact by itself. How many quotes are read per cycle, and how the feeds interleave,
depend on timing. Replaying exactly needs the order in which the thread consumed its inputs, including configuration
changes and time.

## Observation

Each boundary is described in [OBSERVATION.md](OBSERVATION.md). The critical thread only notes the time at each stage boundary and writes a record to a ring.
An observer thread turns the records into histograms, and a separate service merges those of every process.

```
 critical thread ──ring──▶ observer thread ──once a second, Aeron──▶ observation service
   one record per tick       one histogram per stage                   merges and shows
   full? drop and count
```

A full ring must never slow a price down, so records can be lost, and the count of lost ones is part of the result.

## Bad input on the hot path

A malformed vendor message is expected data, not an exceptional event. Building an exception captures a stack trace and
allocates, so a burst of bad messages would slow down the good ones. From the feed handler on: check, count with an
Agrona `AtomicCounter`, and drop. Exceptions stay for programming errors, with a `CountedErrorHandler` around
`DistinctErrorLog` as the safety net. `VendorQuoteCodec.decode` returns a
`DecodeResult` for this reason.

## Roadmap

In build order. Feature numbers are names, so they do not change when the order does.

| Feature | What | State |
|----|-------|-------|
| 0 | Build groundwork | merged |
| 1 | SBE schema and vendor quote codec | merged |
| 2 | Topology and simulated vendor feed | merged |
| 3 | Feed handler: vendor format to internal | merged |
| 4 | Ingress thread and conflating ring | merged, replaced by 5 |
| 5 | Single-threaded engine, conflation before combining | merged |
| 6 | Cleanse phase in the feed handler, withdrawals | merged |
| 8 | Identity and time on the wire | merged |
| 17 | Topology in Docker | merged |
| 13 | Observation core, on the feed handler | merged |
| 9 | Runnable engine, client quotes | merged |
| 14 | Observe the engine | merged |
| 15 | Observation service and dashboard | merged |
| 18 | Tier and control contracts | merged |
| 19 | Busy market: 28 pairs, 200,000 ticks a second | merged |
| 10 | Tiered pricing and throttle | merged |
| 20 | Config path and control service | merged |
| 21 | Control panel | merged |
| 22 | Run it all together | merged |
| 25 to 31 | Request for quote: matching, two instances, client overlays, the page that asks, measurements | merged |
| 7 | Source health and cross-source sanity | |
| 16 | Benchmark and decisions | low latency mode done |
| 11 | Snapshots, failover, kill switch | |
| 12 | Replay | |
