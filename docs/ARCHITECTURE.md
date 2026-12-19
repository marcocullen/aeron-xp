# Architecture

The design we are building, not only what exists today (see the roadmap). Where processes run is in
[TOPOLOGY.md](TOPOLOGY.md).

## A pricing instance

```
 internal market data     thread A: ingress                 conflating ring              thread B: pricing
 ───────────────────▶  decode → shard filter → cleanse ──▶ latest book per pair ──▶  skew → tiers → throttle ──▶ client
        (SBE)                       (plain method calls)    + "pair changed"              (plain method calls)   quotes
```

A background thread reads counters and does everything else that must stay off the two critical threads.

## Stages are not threads

Splitting logic into small stages and deciding which thread runs them are separate decisions. Stages are plain classes.
Threads are assigned to Agrona `Agent`s (a `doWork()` that does a bounded amount of work and returns), as Aeron's own
Media Driver does with `ThreadingMode`.

| Topology | Threads | Use |
|---|---|---|
| `SPLIT` (default) | ingress and pricing each have one | Ingress keeps draining while pricing is busy |
| `SINGLE` | both agents share one | Deterministic replay tests |

A queue appears only where the event rate changes. Between decode and cleanse, one tick in is one tick out, so a hop would
cost a cache-line transfer and buy nothing.

## The conflating ring (PR4)

The Disruptor does not conflate: it never overwrites an unread slot. Neither it nor Agrona ships a keyed conflating
buffer, so we build one:

- `LatestBookStore`: one pre-allocated book per pair, guarded by a sequence lock so a reader never sees half a write.
- A ring carrying only pair indexes, and a `pending` flag per pair.
- **Writer:** update the book; publish the pair only if it was not already pending.
- **Reader:** clear `pending` *first*, then read the book, so a write that lands afterwards announces itself again.

Each pair is in the ring at most once, so a ring with at least as many slots as pairs can never be full.

## Determinism

With two threads, *which* ticks get conflated depends on timing, so replaying the market data does not reproduce the
quotes exactly. Recording what the pricing thread actually read restores it, provided configuration changes and time also
arrive as recorded inputs.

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
| 3 | Feed handler: vendor format to internal | in review |
| 4 | Ingress thread and conflating ring | |
| 5 | Pricing thread, quote store, counters | |
| 6 | House configuration and real pricing | |
| 7 | Run the whole topology, archive replay | |
| 8 | Latency and staleness benchmark | |
