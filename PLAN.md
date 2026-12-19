# Plan

Slices of the FX pricing engine, one branch and PR each (`slice/NN-name`). Design: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/TOPOLOGY.md](docs/TOPOLOGY.md).

## PR0: Build groundwork
Status: done (#1)

## PR1: SBE schema and vendor quote codec
Status: done (#2)

## PR2: Topology doc and simulated vendor feed
Status: done (#3)

## PR3: Feed handler (`org.starquake.feed`)
Status: done (#4)
- `VendorMapper`: vendor `VendorTick` → internal `VendorQuote`; symbol → pairId via `PairRegistry`; rescale mantissa × 10^exponent to 1e-8 units. Unknown symbol or bad price → counted reject.
- `VendorQuoteCodec.decode` returns a reject reason instead of throwing, and checks `schemaId`.
- `FeedHandlerAgent` + `FeedHandlerMain`: subscribe to the vendor stream, map, `tryClaim` into the internal publication (MDC). Never sleep on a failed publish: count and continue.
- Tests: mapping table, rejects counted, end to end over IPC; first real UDP check against `VendorSimMain`.

## PR4: Pricing instance, ingress thread and conflating ring (`org.starquake.engine`)
Status: in review
- `ShardConfig` (instance id, owned pair ids → dense slots); `IngressAgent` polls every feed handler stream: decode → shard filter → LP id, spot and level checks → `Cleanser` (no-op) → `CompositeBuilder` → `LatestBookStore` write → publish to ring.
- `CompositeBuilder`: latest ladder per (feed, LP), private to ingress; composite is best bid/ask per volume band (full amount) with feed and LP ids.
- `LatestBookStore`: one pre-allocated `CompositeBook` per pair, per-slot seqlock.
- `ConflatingRing`: Disruptor ring of slots, sized 2 × pairs, plus a per-slot `pending` flag set and cleared with `getAndSet`. A throwing reader consumes its slot.
- Tests only, no runnable main.

## PR5: Pricing thread, quote store, counters
Status: pending
- `PricingAgent` (EventPoller → read slot → `Pricer` pass-through → `ClientQuoteSink`); `InMemoryQuoteStore` (Agrona `Int2ObjectHashMap`); background `CountersReporter`, including seqlock read retries.
- Add `ClientQuote` message and `ClientTier` enum to `pricing-schema.xml`.
- `Topology.SINGLE` / `SPLIT` assembly via `AgentRunner` and `CompositeAgent`.
- Tests: end to end in both topologies; on output back-pressure the pair stays dirty and the latest price is sent next.

## PR6: House configuration and real pricing
Status: pending
- `PairConfig`, `PairConfigStore`; `Pricer` reads the `CompositeBook`: mid → skew → per tier and band markup → round away from mid; per-pair throttle driven by input time, not wall clock.
- Tests: table-driven pricing, rounding, throttle.

## PR7: Run the whole topology, archive replay
Status: pending
- `docs/RUNNING.md` and a script: vendor sim, feed handler, 2 pricing instances on different shards, as separate processes; `QuoteTail` prints client quotes.
- Archive records the internal market data at the feed handler; replay in `SINGLE` gives identical quotes. Note on recording post-conflation input for exact replay in `SPLIT`.

## PR8: Latency and staleness benchmark
Status: pending
- HdrHistogram tick-to-quote latency and staleness under burst, `SINGLE` vs `SPLIT`; archive write-rate sizing note. macOS numbers indicative only.

## Backlog
Real cleanse rules, LP quote expiry (stale LP removed from the composite), crossed composite rule, keep spot and forward books apart, A/B feed arbitration, per-shard multicast groups, Linux pinning, Docker multi-host, RFQ service.

## Notes

**Changed from the original plan**
- Numbering shifted: topology doc joined PR2, the feed handler became PR3, and the run/replay and benchmark slices moved to PR7 and PR8.
- No ring between every stage. Thread A (decode, filter, cleanse) and thread B (pricing) use plain method calls; the only queue is the conflating ring. `Topology` is just `SINGLE` and `SPLIT`.
- Vendor → internal mapping happens once, in the feed handler, not in each pricing instance.
- The multi-LP composite book moved from the backlog into PR4.
- Shards are by pair, never by vendor.
- The same LP on two vendor feeds is two separate prices, so ladders are keyed by feed and LP.
- `ClientQuote` and `ClientTier` were deferred from PR1 to PR5.
- Marco reads, reviews and is quizzed; Claude writes the code.

**Schemas and types**
- Internal: `pricing-schema.xml`, package `org.starquake.sbe`, schema id 1. `VendorQuote` (template 1) is our normalised LP quote: prices `int64` in 1e-8 units, `pairId` int32, `lpId` uint16, levels group count uint8.
- Vendor: `vendor-schema.xml`, package `org.starquake.vendor.sbe`, schema id 100. `VendorTick`: 6-char symbol, 4-char LP code, price = mantissa × 10^exponent (int8), per-session `sequence` that advances even on a drop, so gaps mean loss.
- Both packages generate their own `MessageHeaderEncoder`/`Decoder`: import from the right one.
- `LadderQuote` is mutable and pre-allocated, max 10 levels (`MAX_LEVELS`). `VendorQuoteCodec` is not thread safe; `decode` returns a `DecodeResult` and never throws on bad input.

**Decisions**
- Bad market data is counted (`AtomicCounter`) and dropped; exceptions are for our bugs (`CountedErrorHandler` + `DistinctErrorLog`).
- Publishers never wait on a consumer: count and continue. Output back-pressure keeps the pair dirty rather than dropping the newest price.
- Clocks are injected (`NanoClock`) so rate limits and throttles are tested without sleeping, and replay stays exact.

**Gotchas**
- `sbe-tool` is pinned to 1.33.2: Aeron 1.46.7 needs Agrona 1.x; newer sbe-tool needs 2.x.
- Agrona 1.23.1: `ShutdownSignalBarrier` is not `AutoCloseable`; a `sun.misc.Unsafe` warning prints on JDK 25.
- Tests and runs need `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` (set in `build.gradle`).
- Test pattern: embedded `MediaDriver` with `CommonContext.generateRandomDirName()`, `dirDeleteOnShutdown(true)`, `aeron:ipc`.
- `FeedHandlerMain` publishes on `aeron:udp?control=localhost:40002|control-mode=dynamic`, stream 2001.
- Background jobs in a script ignore SIGINT: stop the processes with SIGTERM.
- `VendorSimMain` publishes on `aeron:udp?endpoint=localhost:40001`, stream 1001, and counts drops until something subscribes.
- Docker images were not rebuilt after the Java 25 bump: untested.
- `git push` over HTTPS has no stored credential here; push with the `gh` credential helper or run `gh auth setup-git`.
- The repo is public: no employer names in code, docs, commits or PRs.
