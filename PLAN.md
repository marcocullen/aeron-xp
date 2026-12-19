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
Status: done (#5), replaced by PR5
- `ShardConfig` (instance id, owned pair ids → dense slots); `IngressAgent` polls every feed handler stream: decode → shard filter → LP id, spot and level checks → `Cleanser` (no-op) → `CompositeBuilder` → `LatestBookStore` write → publish to ring.
- `CompositeBuilder`: latest ladder per (feed, LP), private to ingress; composite is best bid/ask per volume band (full amount) with feed and LP ids.
- `LatestBookStore`: one pre-allocated `CompositeBook` per pair, per-slot seqlock.
- `ConflatingRing`: Disruptor ring of slots, sized 2 × pairs, plus a per-slot `pending` flag set and cleared with `getAndSet`. A throwing reader consumes its slot.
- Tests only, no runnable main.

## PR5: Single-threaded engine (`org.starquake.engine`)
Status: in review
- `PricingAgent`: one thread per shard. Each cycle polls every feed (at most 32 fragments each), then builds and hands over one dirty pair.
- `LatestQuotes` (conflation): per quote, keeps one source's prices per standard band.
- `Aggregator` (interface) and `BestPriceAggregator`: per priced pair, combines all sources into a `CompositeBook`.
- `DirtyPairs`: FIFO of changed pairs, each queued once. Replaces `ConflatingRing`, `LatestBookStore` and the Disruptor dependency.
- A rejected quote from a known source withdraws the price it would have replaced. A refused book is offered again, rebuilt from the latest quotes.
- Tests only, no runnable main.

## PR6: Cleanse phase and source health
Status: pending
- A cleanse phase in the feed handler, before publishing, for every rule that needs one source only: bad price or size, crossed within one LP, spike against its own last price. It replaces the checks in `VendorMapper`, and the engine's `Cleanser` stub goes.
- A rejected tick with a known pair and LP publishes a withdrawal (a quote with no levels). One that cannot be sent is kept and retried.
- A sanity phase after aggregation for rules that compare sources: too far from the others, crossed composite.
- Per-source state (live, stale, down) and last-update time; expiry for quiet LPs; feed disconnect takes its sources down.
- The feed handler tells the engine about gaps and dropped quotes, instead of only counting them.

## PR7: Identity and time on the wire
Status: pending
- Feed id, vendor session, receive timestamp and registry version in `pricing-schema.xml`. Registries loaded, not compiled in.
- `FeedHandlerMain` stops importing `VendorSimMain`.

## PR8: Runnable engine and latency benchmark
Status: pending
- `ClientQuote` message, `ClientTier` enum, pass-through `Pricer`, `PricingMain`, `CountersReporter`.
- HdrHistogram tick-to-quote latency and staleness, steady and under burst, with busy-spin dedicated threads. macOS numbers indicative only.
- Use it to decide: one thread or two, and whether the feed handler should sit on the pricing box.
- Two instances sharing a driver and an endpoint: a stalled one must not silence the other.

## PR9: House configuration and real pricing
Status: pending
- `PairConfig` (including bands per pair), `PairConfigStore`; `Pricer`: mid → skew → per tier and band markup → round away from mid; per-pair throttle where the dirty pair is taken, so a suppressed price is never aggregated, with a timer so the last one is still sent.
- Choose the aggregation: best price, weighted mid, median, LP pools per tier. Decide how a blended price names its sources.
- Tests: table-driven pricing, rounding, throttle.

## PR10: Snapshots, failover, kill switch
Status: pending
- A restarted instance gets the current price of quiet pairs. Standby feed handler and A/B arbitration. Stop quoting per pair and globally.

## PR11: Run the whole topology, replay
Status: pending
- `docs/RUNNING.md` and a script: vendor sim, feed handler, 2 pricing instances on different shards.
- Record inputs in the order the pricing thread consumed them, with configuration and time; replay gives identical quotes.

## Backlog
Keep spot and forward books apart, per-shard multicast groups, Linux pinning, Docker multi-host, RFQ service, remove the old archive demos from the jar and rewrite the README.

## Notes

**Changed from the original plan**
- Numbering shifted: topology doc joined PR2, the feed handler became PR3, and the run/replay and benchmark slices moved to PR7 and PR8.
- One thread per shard, not two. The two-thread design with a seqlock and a conflating ring was built in PR4 and replaced in PR5: it rebuilt the composite on every tick, before conflating, and added a handoff to every price. `Topology` `SINGLE` / `SPLIT` is gone.
- The roadmap after PR5 was reordered: source health, identity and a benchmark come before real pricing. `InMemoryQuoteStore` was dropped because nothing would read it.
- Vendor → internal mapping happens once, in the feed handler, not in each pricing instance.
- The multi-LP composite book moved from the backlog into PR4.
- Shards are by pair, never by vendor.
- The same LP on two vendor feeds is two separate prices, so ladders are keyed by feed and LP.
- `ClientQuote` and `ClientTier` were deferred from PR1 to PR8.
- Marco reads, reviews and is quizzed; Claude writes the code.

**Schemas and types**
- Internal: `pricing-schema.xml`, package `org.starquake.sbe`, schema id 1. `VendorQuote` (template 1) is our normalised LP quote: prices `int64` in 1e-8 units, `pairId` int32, `lpId` uint16, levels group count uint8.
- Vendor: `vendor-schema.xml`, package `org.starquake.vendor.sbe`, schema id 100. `VendorTick`: 6-char symbol, 4-char LP code, price = mantissa × 10^exponent (int8), per-session `sequence` that advances even on a drop, so gaps mean loss.
- Both packages generate their own `MessageHeaderEncoder`/`Decoder`: import from the right one.
- `LadderQuote` is mutable and pre-allocated, max 10 levels (`MAX_LEVELS`). `VendorQuoteCodec` is not thread safe; `decode` returns a `DecodeResult` and never throws on bad input.

**Decisions**
- Phases: cleanse (per source) → conflate → aggregate → sanity (across sources) → price → publish. Aggregation is a phase on the pricing thread, not a process, until several consumers need the same aggregate.
- Bad market data is counted (`AtomicCounter`) and dropped; exceptions are for our bugs (`CountedErrorHandler` + `DistinctErrorLog`).
- Publishers never wait on a consumer: count and continue. Output back-pressure keeps the pair dirty rather than dropping the newest price.
- Clocks are injected (`NanoClock`) so rate limits and throttles are tested without sleeping, and time can be replayed.
- Composite prices are kept for fixed standard bands, set by us, so an LP cannot change which sizes we price.

**Gotchas**
- In tests, wait for `Subscription.isConnected()` as well as the publication's: the publication can connect before the subscription has its image.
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
