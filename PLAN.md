# Plan

Features of the FX pricing engine, one branch and PR each (`feature/NN-name`, titled "Feature N: ..."). **"Feature N" is always our own number.** GitHub numbers its PRs separately, so those are written "GitHub #N". Features 0 to 6 were built on `slice/NN-name` branches, with PRs titled "PRn". Design: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/TOPOLOGY.md](docs/TOPOLOGY.md).

## Order
Feature numbers are names, not an order. Done: 0 to 6, 8 to 10, 13 to 15, 17 to 22. Then:

**25 → 26 to 30 side by side → 31**, the request for quote service. Then rest of 16, on Linux → 7 → 11 → 12

| Epic | Features |
|---|---|
| Pipeline: a tick becomes a client quote | 0 to 6, 8, 17, 9 |
| Observation: how long each stage takes, live | 13 to 16 |
| Trust: never price from a bad source | 7 |
| Tiers and control: each client tier its own price, set live by the desk | 18, 19, 10, 20, 21, 22 |
| Request for quote: a client asks, and gets the best matches at its own price | 25 to 31 |
| Operations | 11, 12 |

Until Feature 7, a silent source stays live and a spike reaches the price. That is fine against a simulator, not for real use.

## Feature 0: Build groundwork
Status: done (GitHub #1)

## Feature 1: SBE schema and vendor quote codec
Status: done (GitHub #2)

## Feature 2: Topology doc and simulated vendor feed
Status: done (GitHub #3)

## Feature 3: Feed handler (`org.starquake.feed`)
Status: done (GitHub #4)
- `VendorMapper`: vendor `VendorTick` → internal `VendorQuote`; symbol → pairId via `PairRegistry`; rescale mantissa × 10^exponent to 1e-8 units. Unknown symbol or bad price → counted reject.
- `VendorQuoteCodec.decode` returns a reject reason instead of throwing, and checks `schemaId`.
- `FeedHandlerAgent` + `FeedHandlerMain`: subscribe to the vendor stream, map, `tryClaim` into the internal publication (MDC). Never sleep on a failed publish: count and continue.
- Tests: mapping table, rejects counted, end to end over IPC; first real UDP check against `VendorSimMain`.

## Feature 4: Pricing instance, ingress thread and conflating ring (`org.starquake.engine`)
Status: done (GitHub #5), replaced by Feature 5
- `ShardConfig` (instance id, owned pair ids → dense slots); `IngressAgent` polls every feed handler stream: decode → shard filter → LP id, spot and level checks → `Cleanser` (no-op) → `CompositeBuilder` → `LatestBookStore` write → publish to ring.
- `CompositeBuilder`: latest ladder per (feed, LP), private to ingress; composite is best bid/ask per volume band (full amount) with feed and LP ids.
- `LatestBookStore`: one pre-allocated `CompositeBook` per pair, per-slot seqlock.
- `ConflatingRing`: Disruptor ring of slots, sized 2 × pairs, plus a per-slot `pending` flag set and cleared with `getAndSet`. A throwing reader consumes its slot.
- Tests only, no runnable main.

## Feature 5: Single-threaded engine (`org.starquake.engine`)
Status: done (GitHub #6)
- `PricingAgent`: one thread per shard. Each cycle polls every feed (at most 32 fragments each), then builds and hands over one dirty pair.
- `LatestQuotes` (conflation): per quote, keeps one source's prices per standard band.
- `Aggregator` (interface) and `BestPriceAggregator`: per priced pair, combines all sources into a `CompositeBook`.
- `DirtyPairs`: FIFO of changed pairs, each queued once. Replaces `ConflatingRing`, `LatestBookStore` and the Disruptor dependency.
- A rejected quote from a known source withdraws the price it would have replaced. A refused book is offered again, rebuilt from the latest quotes.
- Tests only, no runnable main.

## Feature 6: Cleanse phase (`org.starquake.feed`)
Status: done (GitHub #7)
- `QuoteCleanser`: every tick, before publishing. Rejects only what can never be a price: bad size or price, crossed ladder. It keeps no history, so a spike passes. Feature 7 judges it against the other sources.
- `VendorMapper` only translates. A reject with a known pair and LP is published as a withdrawal (a quote with no levels).
- `UnsentQuotes`: the latest quote or withdrawal of each source that could not be sent, retried every cycle.
- The engine's `Cleanser` stub is gone. `CompositeBook.NO_SOURCE` marks a price that is missing or blended.

## Feature 7: Source health and cross-source sanity
Status: pending
- Feed handler: a sequence gap or reset, a new Aeron session or a lost vendor image withdraws every live source of that feed. We cannot tell which source a gap hit. The withdrawals go through `UnsentQuotes`, so the resend limit paces them and a newer quote replaces its own.
- Engine, expiry: arrival time per source in `LatestQuotes`, from an injected `NanoClock` read once per cycle. After polling, each cycle checks one pair for expired sources. The limit is per pair, in `SourceLimits`.
- Engine, dead feed: a lost image or a new session takes down all the feed's sources. Checked on the pricing thread, not in Aeron's callback.
- Engine, sanity: just before aggregation, `SourceSanity` leaves out a source whose mid is too far from the median of all sources, per band. Left out, not withdrawn, so it counts again once the others catch up. Before, not after, because best price would already have picked the outlier. This is the only spike check.
- Two sources that disagree: no price. A single source: priced and counted. A crossed composite: kept, flagged and counted, so Feature 9 must never publish one.
- Starting limits, to tune: 5 s expiry and 20 bps for every pair.
- Network delay and loss between the containers of Feature 17.
- Simulator: options to inject spikes, gaps and silence. Only the feed handler's reaction can be watched running until Feature 9.

## Feature 8: Identity and time on the wire
Status: done (GitHub #10)
- `VendorQuote` (schema version 1) gains: feed id, vendor session, our own stream sequence (quote ids are no longer in order after a resend), and the feed handler's receive and send times.
- `FeedHandlerMain` stops importing `VendorSimMain`.

## Feature 9: Runnable engine
Status: done (GitHub #13)
- `ClientQuote` message, `ClientTier` enum, pass-through `Pricer`, `PricingMain`.
- A crossed price is never sent to a client.

## Feature 10: Tiered pricing (`org.starquake.engine`)
Status: done (GitHub #22)
- `TierPricer`: mid → skew → markup per tier and band → round away from mid. A pure function, so an RFQ service can use it later.
- `TierThrottle`, per pair and tier: an interval, a breakout in bps that skips it, a floor under the breakouts, and a timer so the last price is still sent.
- One book for all tiers, then a publication per tier.

## Feature 11: Snapshots, failover, kill switch
Status: pending
- A restarted instance gets the current price of quiet pairs, from a last-value cache in the feed handler. `UnsentQuotes` already keeps one quote per source and is the place to start.
- Standby feed handler and A/B arbitration. Stop quoting per pair and globally.

## Feature 12: Run the whole topology, replay
Status: pending
- `docs/RUNNING.md` and a script: vendor sim, feed handler, 2 pricing instances on different shards.
- Record raw vendor ticks at the feed handler, before cleansing, for audit.
- Record inputs in the order the pricing thread consumed them, with configuration and time; replay gives identical quotes.

## Epic: Observation
A live histogram per stage for the feed handler and the engine, without slowing either down.
- The critical thread notes the time at each stage boundary and writes one small record per tick or price to a ring. It never waits: if the ring is full the record is dropped and counted. The drop count is always shown, because drops happen at the busiest moments and flatter the numbers.
- An observer thread in the same process drains the ring into one HdrHistogram per stage. Once a second it publishes them on an Aeron stream, and a separate service merges and shows them. Histograms can be merged; percentiles cannot be averaged.
- The ring is Agrona's `OneToOneRingBuffer`, not the Disruptor: one writer, one reader, a message type on each record, and already a dependency. The Disruptor earns its place if several consumers must read the same records.
- Every tick is timed at first. Sample 1 in N if Feature 16 shows that it costs too much.

The contracts between the pieces are in [docs/OBSERVATION.md](docs/OBSERVATION.md).

## Feature 13: Observation core, on the feed handler
Status: done (GitHub #14)
- `observation-schema.xml`, the ring, the observer thread, the histograms. The feed handler prints live percentiles.
- Stages: vendor send → receive, decode and map, cleanse, publish.
- Shows p50, p99, p99.9, p99.99, p99.999 and max, with the sample count. At 20,000 ticks a second, about 100 samples lie beyond p99.99 after 50 seconds, and beyond p99.999 after 8 minutes. So the last two are shown since start only, not per second.
- Tests: exact timings with a fake clock, a full ring never blocks, no allocation.

## Feature 14: Observe the engine
Status: done (GitHub #13, #14)
- Per quote: feed handler send → engine read, decode and store.
- Per price: wait in `DirtyPairs`, aggregate, price, publish.
- End to end: feed handler receive → client quote sent, and the age of the oldest quote folded into that price.

## Feature 15: Observation service
Status: done (GitHub #14, #15)
- Its own process. Shows a live histogram per stage for the last second, the last 10 seconds and since start. A web page, served by the service itself.
- The dashboard is static files in `dashboard/public`, drawn with ECharts. `node dashboard/mock-server.mjs` feeds it made-up data and faults.

## Feature 16: Benchmark and decisions
Status: next, on a Linux machine
- Done: `LOW_LATENCY=1`, for `run.sh` and Docker, off by default. One spinning driver thread and one spinning critical thread in each process, so 6 in all. See [notes/16](docs/notes/16-low-latency-mode.md) and [notes/24](docs/notes/24-six-spinning-threads.md).
- Open: on a Mac the low latency mode is slower than the default, and the cause is not known (notes/24). Measure it on Linux first.
- Thread placement: 6 spinning threads want 6 cores. Pinning, hyper-threading, one driver shared by several processes.
- The vendor on another machine, over a real network. `VENDOR_HOP` compares the clocks of two machines, so it needs time of day from synchronised clocks, or half a round trip.
- Steady and burst load, with busy-spin threads. Timed from when a tick should have been sent, so that a stall is not hidden. macOS numbers indicative only.
- The cost of observing: on against off.
- Use it to decide: one thread or two, the fragment limit of 32, and whether the feed handler should sit on the pricing box.
- Two instances sharing a driver and an endpoint: a stalled one must not silence the other.

## Feature 17: Topology in Docker
Status: done (GitHub #11)
- The vendor simulator and the feed handler in a container each: own IP address, Media Driver and shared memory. A vendor network and an internal network, with only the feed handler on both. Later processes join as they are built.
- Every channel comes from arguments, our internal one included, so one machine can run several feed handlers.
- For the shape of the topology, not for latency: on a Mac, containers run in a virtual machine, and the tail percentiles would measure its scheduling.

## Epic: Tiers and control
Four client tiers, each with its own spread, skew and throttle per pair, changed live by the desk. The contracts are in [docs/CONTROL.md](docs/CONTROL.md).

## Feature 18: Tier and control contracts
Status: done (GitHub #19)
- `config-schema.xml`, `TierConfig`, `ProductConfigs`, `ClientTier`, `ClientQuote` version 3, 28 pairs and 5 LPs in the registries.
- `SnapshotServer` in `org.starquake.web`, shared by the observation and the control service.

## Feature 19: Busy market (`org.starquake.vendor`)
Status: done (GitHub #20)
- 28 pairs at 200,000 ticks a second, crosses that agree, movement by the clock rather than per tick, jumps and bursts.

## Feature 20: Config path (`org.starquake.config`, `org.starquake.control`)
Status: done (GitHub #21)
- The config thread and the Agrona map in the engine. The control service: HTTP, saved state, audit file, repeats.

## Feature 21: Control panel (`dashboard/public/control`)
Status: done (GitHub #23)

## Feature 22: Run it all together
Status: done (GitHub #28)
- Wiring, `run.sh` and Docker, tiers on the dashboard, measured with breakouts off and on. From 200,000 ticks a second: 9,797 client quotes a second with breakouts off, 10,624 with them on. See [notes/22](docs/notes/22-tiers-end-to-end.md).

## Epic: Request for quote
The design, the contract and what done means for each feature are in [docs/RFQ.md](docs/RFQ.md).

| Feature | What | Status |
|---|---|---|
| 25 | RFQ contracts, and proof that Aeron response channels work for us | done (GitHub #36) |
| 26 | Last quotes and matching | done (GitHub #37) |
| 27 | RFQ service | done (GitHub #39) |
| 28 | RFQ client with failover, and a simulation of 5,000 clients | done (GitHub #40) |
| 29 | RFQ page, with the live age of a price and the round trip | done (GitHub #41) |
| 30 | Client overlays: set by the desk, for one named client | done (GitHub #38) |
| 31 | Run it all with two instances, and show how many clients it carries and the time from vendor to client | built, to be measured (GitHub #43) |

## Backlog
Before a second feed handler joins one subscription: tell feeds apart by the `feedId` in the message. Today they would replace each other's prices ([review C1](docs/reviews/2026-12-19-tier-1-review.md)).
Choose the aggregation (weighted mid, median, LP pools per tier). Registries loaded, not compiled in. A login for the control panel.
Keep spot and forward books apart, per-shard multicast groups, Linux pinning, quotes a client can deal on, remove the old archive demos from the jar.

## Notes

**Changed from the original plan**
- Numbering shifted: topology doc joined Feature 2, the feed handler became Feature 3, and run/replay and the benchmark moved later, now Feature 12 and Feature 16.
- One thread per shard, not two. The two-thread design with a seqlock and a conflating ring was built in Feature 4 and replaced in Feature 5: it rebuilt the composite on every tick, before conflating, and added a handoff to every price. `Topology` `SINGLE` / `SPLIT` is gone.
- Observation became its own epic (Features 13 to 16), built around Features 8 and 9. Feature 7 waits until after it: measuring the pipeline comes first. The benchmark moved from Feature 9 to 16, and loading registries from 8 to 10.
- `InMemoryQuoteStore` was dropped because nothing would read it.
- Vendor → internal mapping happens once, in the feed handler, not in each pricing instance.
- The multi-LP composite book moved from the backlog into Feature 4.
- Shards are by pair, never by vendor.
- The same LP on two vendor feeds is two separate prices, so ladders are keyed by feed and LP.
- `ClientQuote` and `ClientTier` were deferred from Feature 1 to Feature 9.
- The cleanse phase and source health were one feature. Split into Feature 6 and Feature 7: the first judges what a source says, the second notices when it says nothing.
- Marco reads, reviews and is quizzed; Claude writes the code.

- Throttling moved from where the pair is taken to after aggregation, per tier: a breakout can only be seen in the new mid. Aggregating costs about 90 ns, and is done once for all tiers.

**Schemas and types**
- Internal: `pricing-schema.xml`, package `org.starquake.sbe`, schema id 1. `VendorQuote` (template 1) is our normalised LP quote: prices `int64` in 1e-8 units, `pairId` int32, `lpId` uint16, levels group count uint8. Version 1 added identity and times; version 0 is rejected. Add fields at the end of the block with `sinceVersion`.
- Vendor: `vendor-schema.xml`, package `org.starquake.vendor.sbe`, schema id 100. `VendorTick`: 6-char symbol, 4-char LP code, price = mantissa × 10^exponent (int8), per-session `sequence` that advances even on a drop, so gaps mean loss.
- Both packages generate their own `MessageHeaderEncoder`/`Decoder`: import from the right one.
- `LadderQuote` is mutable and pre-allocated, max 10 levels (`MAX_LEVELS`). `VendorQuoteCodec` is not thread safe; `decode` returns a `DecodeResult` and never throws on bad input.

**Decisions**
- No spike rule per source. One was built in Feature 6 (within 50 bps of the source's last good mid, or 3 quotes agreeing) and removed in review: one source cannot tell a bad tick from a real jump, and on a real jump every source went dark at once.
- Phases: cleanse (per source) → conflate → sanity (across sources) → aggregate → price → publish. Aggregation is a phase on the pricing thread, not a process, until several consumers need the same aggregate.
- Bad market data is counted (`AtomicCounter`) and, when its source is known, replaced by a withdrawal. It is never silently dropped. Exceptions are for our bugs (`CountedErrorHandler` + `DistinctErrorLog`).
- Publishers never wait on a consumer, and never lose the newest price: the feed handler keeps the latest unsent quote per source, and the engine keeps the pair dirty.
- A composite price names the one quote it came from, or `NO_SOURCE` if it is missing or blended. A blended price is explained by replay, not by a list of sources in the book.
- Clocks are injected (`NanoClock`) so rate limits and throttles are tested without sleeping, and time can be replayed.
- Composite prices are kept for fixed standard bands, set by us, so an LP cannot change which sizes we price.

**Gotchas**
- `./run.sh [ticksPerSecond]` runs everything natively and opens the dashboard on port 8082. Run only one pipeline at a time: two on the same ports feed each other and the numbers are nonsense.
- Start the client before the vendor. Otherwise the wait for a client is counted as latency, and sets the maximum since start.
- On an M4 Max `System.nanoTime` costs about 8 ns to read but moves in steps of about 42 ns. Shorter stages show as 0 or 42: compare averages, or use a microbenchmark.
- Times from two processes compare only on one machine. Across hosts they need synchronised clocks.
- In tests, wait for `Subscription.isConnected()` as well as the publication's: the publication can connect before the subscription has its image.
- `sbe-tool` is pinned to 1.33.2: Aeron 1.46.7 needs Agrona 1.x; newer sbe-tool needs 2.x.
- Aeron 1.46.7 refuses response channels unless the driver has `enableExperimentalFeatures(true)`. `RfqChannels.driverContext` sets it.
- Agrona 1.23.1: `ShutdownSignalBarrier` is not `AutoCloseable`; a `sun.misc.Unsafe` warning prints on JDK 25.
- Tests and runs need `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` (set in `build.gradle`).
- Test pattern: embedded `MediaDriver` with `CommonContext.generateRandomDirName()`, `dirDeleteOnShutdown(true)`, `aeron:ipc`.
- `FeedHandlerMain` needs `<feedId> <vendorChannel> <vendorStreamId> <internalChannel> <observationChannel>`; `./gradlew feedHandler` defaults to the simulator. It publishes on `aeron:udp?control=localhost:40002|control-mode=dynamic`, stream 2001.
- Background jobs in a script ignore SIGINT: stop the processes with SIGTERM.
- `VendorSimMain` publishes on `aeron:udp?endpoint=localhost:40001`, stream 1001, and counts drops until something subscribes.
- The Docker image works on Java 25 with `docker-compose-topology.yml`. The two older compose files, for the archive demos, are untested since the bump.
- A container needs more than Docker's default 64 MB of `/dev/shm` for a Media Driver.
- `git push` over HTTPS has no stored credential here; push with the `gh` credential helper or run `gh auth setup-git`.
- The repo is public: no employer names in code, docs, commits or PRs.
