# Architecture

The design we are building, not only what exists today (see the roadmap). Where processes run is in
[TOPOLOGY.md](TOPOLOGY.md).

## A pricing instance

```
 internal market data      one pinned thread per shard (PricingAgent)
 ───────────────────▶  decode → shard filter → checks → cleanse → keep the source's prices → mark the pair dirty
        (SBE)                                                                                    │
                       client quotes ◀── skew → tiers → throttle ◀── build composite ◀── take one dirty pair
                                              (planned)
```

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

- `CompositeBuilder.update` runs for every quote. It replaces one source's prices and touches nothing else. A source is one
  LP on one feed, so the same LP reached through two vendors is two separate prices.
- `DirtyPairs` holds each changed pair once, oldest change first.
- `CompositeBuilder.build` runs only for the pair about to be priced: the best bid and ask for each standard band across
  all sources, and the quote each came from.

Each duty cycle reads up to a fixed number of quotes per feed, then prices one pair. When pricing is slow, more quotes
arrive per cycle and more of them are folded together, so the engine does less work per quote as load rises.

## A price we cannot trust is removed

A rejected quote replaces nothing, but the price it was meant to replace is dead too. So once the engine knows the source,
a reject withdraws that source's prices for the pair. When no source is left, the book is handed over empty, which tells
pricing to stop quoting.

This stops at the engine for now. A quote that the feed handler rejects or cannot publish is only counted there, so the
old price stays live. So does the price of an LP that goes silent or a feed that dies. All of that is PR6.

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
| 6 | Source health: expiry, dead feeds, crossed books | |
| 7 | Identity and time on the wire | |
| 8 | Runnable engine, client quotes, latency benchmark | |
| 9 | House configuration and real pricing | |
| 10 | Snapshots, failover, kill switch | |
| 11 | Replay | |
