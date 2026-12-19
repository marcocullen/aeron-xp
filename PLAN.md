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
Status: done (#6)
- `PricingAgent`: one thread per shard. Each cycle polls every feed (at most 32 fragments each), then builds and hands over one dirty pair.
- `LatestQuotes` (conflation): per quote, keeps one source's prices per standard band.
- `Aggregator` (interface) and `BestPriceAggregator`: per priced pair, combines all sources into a `CompositeBook`.
- `DirtyPairs`: FIFO of changed pairs, each queued once. Replaces `ConflatingRing`, `LatestBookStore` and the Disruptor dependency.
- A rejected quote from a known source withdraws the price it would have replaced. A refused book is offered again, rebuilt from the latest quotes.
- Tests only, no runnable main.

## PR6: Cleanse phase (`org.starquake.feed`)
Status: in review
- `QuoteCleanser`: every tick, before publishing. Rejects only what can never be a price: bad size or price, crossed ladder. It keeps no history, so a spike passes. PR7 judges it against the other sources.
- `VendorMapper` only translates. A reject with a known pair and LP is published as a withdrawal (a quote with no levels).
- `UnsentQuotes`: the latest quote or withdrawal of each source that could not be sent, retried every cycle.
- The engine's `Cleanser` stub is gone. `CompositeBook.NO_SOURCE` marks a price that is missing or blended.

## PR7: Source health and cross-source sanity
Status: pending
- Engine: last-update time per source from an injected clock, read on arrival, so it needs nothing new on the wire. A quiet source expires, with a limit per pair.
- Engine: a feed whose Aeron image goes away takes all its sources down.
- Feed handler: a vendor disconnect, a new session or a sequence gap withdraws every source of that feed. We cannot tell which source a gap hit.
- Sanity phase after aggregation: a source too far from the others (one limit per pair; this is the only spike check), a crossed composite. Decide what to do with two sources that disagree, and with a pair that has only one.
- Simulator: switches to inject bad ticks, gaps and silence, so all of this can be watched running.

## PR8: Identity and time on the wire
Status: pending
- Feed id, vendor session, our own stream sequence (quote ids are no longer in order after a resend), feed handler receive timestamp and registry version in `pricing-schema.xml`. Registries loaded, not compiled in.
- `FeedHandlerMain` stops importing `VendorSimMain`.

## PR9: Runnable engine and latency benchmark
Status: pending
- `ClientQuote` message, `ClientTier` enum, pass-through `Pricer`, `PricingMain`, `CountersReporter`.
- HdrHistogram tick-to-quote latency and staleness, steady and under burst, with busy-spin dedicated threads. macOS numbers indicative only.
- Use it to decide: one thread or two, the fragment limit of 32, and whether the feed handler should sit on the pricing box.
- Two instances sharing a driver and an endpoint: a stalled one must not silence the other.

## PR10: House configuration and real pricing
Status: pending
- `PairConfig` (bands, distance from the other sources, expiry and throttle per pair), `PairConfigStore`.
- `Pricer`: mid → skew → per tier and band markup → round away from mid.
- Per-pair throttle where the dirty pair is taken, so a suppressed price is never aggregated, with a timer so the last one is still sent.
- Choose the aggregation: best price, weighted mid, median, LP pools per tier.
- Tests: table-driven pricing, rounding, throttle.

## PR11: Snapshots, failover, kill switch
Status: pending
- A restarted instance gets the current price of quiet pairs, from a last-value cache in the feed handler. `UnsentQuotes` already keeps one quote per source and is the place to start.
- Standby feed handler and A/B arbitration. Stop quoting per pair and globally.

## PR12: Run the whole topology, replay
Status: pending
- `docs/RUNNING.md` and a script: vendor sim, feed handler, 2 pricing instances on different shards.
- Record raw vendor ticks at the feed handler, before cleansing, for audit.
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
- `ClientQuote` and `ClientTier` were deferred from PR1 to PR9.
- The cleanse phase and source health were one slice. Split in PR6 and PR7: the first judges what a source says, the second notices when it says nothing.
- Marco reads, reviews and is quizzed; Claude writes the code.

**Schemas and types**
- Internal: `pricing-schema.xml`, package `org.starquake.sbe`, schema id 1. `VendorQuote` (template 1) is our normalised LP quote: prices `int64` in 1e-8 units, `pairId` int32, `lpId` uint16, levels group count uint8.
- Vendor: `vendor-schema.xml`, package `org.starquake.vendor.sbe`, schema id 100. `VendorTick`: 6-char symbol, 4-char LP code, price = mantissa × 10^exponent (int8), per-session `sequence` that advances even on a drop, so gaps mean loss.
- Both packages generate their own `MessageHeaderEncoder`/`Decoder`: import from the right one.
- `LadderQuote` is mutable and pre-allocated, max 10 levels (`MAX_LEVELS`). `VendorQuoteCodec` is not thread safe; `decode` returns a `DecodeResult` and never throws on bad input.

**Decisions**
- No spike rule per source. One was built in PR6 (within 50 bps of the source's last good mid, or 3 quotes agreeing) and removed in review: one source cannot tell a bad tick from a real jump, and on a real jump every source went dark at once.
- Phases: cleanse (per source) → conflate → aggregate → sanity (across sources) → price → publish. Aggregation is a phase on the pricing thread, not a process, until several consumers need the same aggregate.
- Bad market data is counted (`AtomicCounter`) and, when its source is known, replaced by a withdrawal. It is never silently dropped. Exceptions are for our bugs (`CountedErrorHandler` + `DistinctErrorLog`).
- Publishers never wait on a consumer, and never lose the newest price: the feed handler keeps the latest unsent quote per source, and the engine keeps the pair dirty.
- A composite price names the one quote it came from, or `NO_SOURCE` if it is missing or blended. A blended price is explained by replay, not by a list of sources in the book.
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
