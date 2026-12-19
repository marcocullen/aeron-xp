# Architecture

The design we are building, not only what exists today (see the roadmap). Where processes run is in
[TOPOLOGY.md](TOPOLOGY.md).

## The phases

```
 FEED HANDLER, one per vendor
   decode → normalise → [cleanse each source] → publish the quote, [or a withdrawal]

 PRICING INSTANCE, one thread per shard (PricingAgent)
   decode → shard filter → safety checks
     → conflate     LatestQuotes, DirtyPairs: every quote
     → take a pair  [throttle here]
     → aggregate    Aggregator: only the pair being priced
     → [sanity]     checks that compare sources
     → [price]      skew, markup per tier, rounding
     → [publish]    client quotes
```

Phases in `[brackets]` are planned. A phase is a boundary in the code, not a thread. Each has one reason to change:

| Phase | Question it answers | Sees |
|---|---|---|
| Cleanse | Is this source's quote believable? | One source, every tick |
| Conflate | What is the latest from each source? | One source, every tick |
| Aggregate | What do the sources say together? | All sources of one pair, only when priced |
| Sanity | Does that make sense? | All sources of one pair, only when priced |
| Price | What do we show a client? | One book, our configuration |

Everything on the latency path is a plain method call on one thread. A background thread reads counters and does
everything else that must stay off it. The flow is followed step by step, with diagrams, in
[notes/05](notes/05-single-threaded-engine.md).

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

It shares the pricing thread. A process of its own would add a hop to every price, and pays off only when several
consumers need the same aggregate, such as risk, or crosses whose legs sit on different shards.

Prices are mapped to our standard bands when they are stored, which keeps aggregation cheap. The raw levels are lost.
That is fine for full amount prices; sweepable liquidity would need them.

## Where bad ticks are stopped

Cleansing comes before conflation. Conflation keeps only the newest quote, so a bad one would overwrite a good one, and a
rule that looks for spikes has to see every tick. A rule belongs where the data it needs is:

- **One source is enough** (bad price or size, crossed within one LP, a spike against its own last price): the feed
  handler. Each tick is checked once however many instances there are, off the pricing thread, and it scales by vendor.
- **All sources are needed** (too far from the others, a crossed composite): after aggregation.

The engine keeps only the checks that protect itself, such as the bounds of an LP id.

Today the rules are still spread over `VendorMapper`, `PricingAgent` and the `Cleanser` stub. PR6 gathers them.

## A price we cannot trust is removed

A rejected quote replaces nothing, but the price it was meant to replace is dead too. So once the engine knows the source,
a reject withdraws that source's prices for the pair. When no source is left, the book is handed over empty, which tells
pricing to stop quoting.

This stops at the engine for now. A quote that the feed handler rejects or cannot publish is only counted there, so the
old price stays live. So does the price of an LP that goes silent or a feed that dies. In PR6 the feed handler
publishes a withdrawal instead: a quote with no levels, which the engine already understands.

## Determinism

One thread does not make a replay exact by itself. How many quotes are read per cycle, and how the feeds interleave,
depend on timing. Replaying exactly needs the order in which the thread consumed its inputs, including configuration
changes and time.

## Bad input on the hot path

A malformed vendor message is expected data, not an exceptional event. Building an exception captures a stack trace and
allocates, so a burst of bad messages would slow down the good ones. From the feed handler on: check, count with an
Agrona `AtomicCounter`, and drop. Exceptions stay for programming errors, with a `CountedErrorHandler` around
`DistinctErrorLog` as the safety net. `VendorQuoteCodec.decode` returns a
`DecodeResult` for this reason.

## Roadmap

| PR | Slice | State |
|----|-------|-------|
| 0 | Build groundwork | merged |
| 1 | SBE schema and vendor quote codec | merged |
| 2 | Topology and simulated vendor feed | merged |
| 3 | Feed handler: vendor format to internal | merged |
| 4 | Ingress thread and conflating ring | merged, replaced by 5 |
| 5 | Single-threaded engine, conflation before combining | in review |
| 6 | Cleanse phase and source health | |
| 7 | Identity and time on the wire | |
| 8 | Runnable engine, client quotes, latency benchmark | |
| 9 | House configuration and real pricing | |
| 10 | Snapshots, failover, kill switch | |
| 11 | Replay | |
