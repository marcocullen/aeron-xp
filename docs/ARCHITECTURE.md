# Architecture

This describes the pricing engine we are building, not only what exists today. See the roadmap for progress.

## The pipeline

```
 simulated LP feed            pricing engine                                   consumers
┌─────────────────┐     ┌───────────┐  ring  ┌─────────┐  ring  ┌──────────┐     ┌───────┐
│ VendorFeedAgent │────▶│ Normalise │───────▶│ Cleanse │───────▶│ Conflate │     │       │
└─────────────────┘ SBE └───────────┘        └─────────┘        └────┬─────┘     │       │
                   over                                   latest book per pair   │       │
                   Aeron                                     + changed pairs     │       │
                                                                ┌────▼─────┐     │       │
                                                                │  Price   │────▶│ quotes│
                                                                └──────────┘ SBE └───────┘
```

| Stage     | One job                                                              |
|-----------|----------------------------------------------------------------------|
| Normalise | Decode the vendor's message into our internal tick event             |
| Cleanse   | Reject prices that fail sanity checks                                |
| Conflate  | Keep only the latest book per currency pair, and note what changed   |
| Price     | Apply house configuration (skew, markup, throttle) per client tier   |

## Stages are not threads

Two decisions that are easy to blur together:

1. **How the logic is split into stages.** Thin stages give small hot methods, a small working set each, an explicit
   contract between neighbours, and tests that need no threads.
2. **Which thread runs each stage.** This is configuration.

Each stage is an Agrona `Agent` (a `doWork()` that does a bounded amount of work and returns). It reads from its input
ring and writes to the next one. Because a stage never blocks and never owns a thread, we can schedule it anywhere.

Aeron's own Media Driver works this way. Its conductor, sender and receiver are agents, and `ThreadingMode` decides
whether they get three threads or share one.

| Topology              | Threads                                  | What it shows                            |
|-----------------------|------------------------------------------|------------------------------------------|
| `SINGLE_CRITICAL`     | 1 critical + 1 background (default)      | No cross-core traffic, deterministic     |
| `SPLIT_AT_CONFLATION` | 2 critical + 1 background                | Ingest keeps up while pricing is busy    |
| `DEDICATED`           | 1 per stage + 1 background               | The cost of hops that buy nothing        |

The **background thread** does everything that must stay off the critical path: reading counters, logging, admin.

### Why one critical thread by default

- Handing data to another core costs a cache-line transfer, typically tens to hundreds of nanoseconds. On one thread the
  event a stage has just written is still in L1 cache for the next stage.
- Replaying the same input gives the same output, provided conflation and throttling are driven by the input rather than
  by wall-clock time.

### When a second thread earns its cost

At the conflation boundary the event rate changes: many ticks become few price updates. With a thread on each side, the
book stays current while pricing is busy, and the hop is paid per conflated update instead of per tick. The price is that
*which* ticks get conflated now depends on timing, so replay is no longer exact.

These are expectations to be measured (roadmap, PR7), not results.

Exact replay can be recovered: record what the price stage actually read, after conflation. Replaying that stream gives the
same quotes, provided configuration changes and time also arrive as recorded inputs. This answers "why did we show that
client that price?" without giving up the second thread.

### Trap: a ring shared by one thread

If the producer and consumer of a ring are on the same thread, the producer must never wait for space. `next()` on a full
`RingBuffer` spins until the consumer frees a slot, and that consumer cannot run: a self-deadlock. Use `tryNext()` and
decide what a full ring means (drop and count, or stop reading input until there is room).

## Bad input on the hot path

A malformed vendor message is expected data, not an exceptional event. Building an exception captures a stack trace and
allocates, so a burst of bad messages would slow down the good ones. From the normalise stage on: check, count with an
Agrona `AtomicCounter`, and drop. Exceptions stay for programming errors, with a `CountedErrorHandler` around
`DistinctErrorLog` as the safety net. `VendorQuoteCodec.decode` still throws today and changes in PR3.

## Roadmap

| PR | Slice                                                  |
|----|--------------------------------------------------------|
| 0  | Build groundwork and these docs                        |
| 1  | SBE message schema and code generation                 |
| 2  | Simulated vendor feed                                  |
| 3  | Stage framework and the normalise stage                |
| 4  | Cleanse, conflate and price stages (no-op), quote store |
| 5  | House configuration and real pricing                   |
| 6  | Runnable vertical slice and archive replay             |
| 7  | Topology benchmark                                     |
