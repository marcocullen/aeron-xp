# Tier-1 review of 2026-12-19

> **A dated record, not a description of `main` today.** It was written against `2aaf1e0`, before tiered pricing (#22) and
> the control panel (#23). It was checked again after those merged. Where this table and the text below disagree, the
> table is right.
>
> | Finding | After #22 and #23 |
> |---|---|
> | A1 to A7, B1, B2, E | About `walkthrough.html`, which is not kept: it went out of date within a day. The 160 bytes of A1 are tested |
> | A3 no config revision | Closed by #22: every client quote carries the revision it was priced with |
> | C1 feed identity | Open. It cannot happen with one feed handler, which is all we run. **Fix before adding a second on the same subscription.** Pinned by `PricingAgentTest.knownDefectTwoFeedsOnOneSubscriptionReplaceEachOther` |
> | C2 vendor session | Open: the session is not kept with a price, as note 08 already says. The "older quote overwrites" half is **not** a defect: a restarted feed handler numbers from 1 again, and refusing lower numbers would drop live prices. Any such check must include the session |
> | C3 no quote expiry | Open, and the most serious. Feature 7 |
> | C4 clocks of two machines | Partly wrong: the Docker topology runs on one machine. It matters once the processes run on several |
> | C5, C6, C8, C10 | Open, minor |
> | C7 no kill switch | Partly closed: the control panel can pull a tier, a pair or everything. Limits are Feature 11 |
> | C9 too-small quote | No empty quote is sent any more, only one wasted aggregation. Marking the pair is needed: the quote may replace a price that is now gone |

An external-style review of the price path and of `docs/walkthrough.html` (not kept), performed by a
subagent in the persona of a senior algo engineer from a tier-1 bank with an electronic FX desk background. Every
finding below was re-checked against the code on `main` @ `2aaf1e0` before being recorded; line numbers are given
where they were verified in this session, otherwise the class and method are named.

**Verdict of the review.** As a teaching and demo pipeline the design is well above typical and the documented
reasoning survives scrutiny. As a production quoting engine it is not shippable until quote expiry (C3) is closed —
and ideally until feed identity is made real (C1) and provenance across vendor sessions is fixed (C2). The
walkthrough was judged the best onboarding material in the repo, but claimed "verified against code" while
containing two hard factual errors (A1, A2); this record and the tests below fix and prove that.

## Findings

Severity: BLOCKER / MAJOR / MINOR / NIT, as graded by the reviewer. "Proof" names a test added with this record;
"not testable" says why not.

### A — walkthrough vs code

| # | Severity | Finding | Evidence | Proof / status |
|---|----------|---------|----------|----------------|
| A1 | MAJOR | Walkthrough claimed a 4-band `VendorQuote` is published with `tryClaim` of 130 bytes. The wire size is **160**: header 8 + block 53 (`VendorQuoteEncoder.BLOCK_LENGTH`) + group header 3 + 4 × 24. 130 was the schema-v0 size, copied stale from note 05. The code itself is correct — `FeedHandlerAgent` claims `VendorQuoteCodec.encodedLength(levelCount)` (`FeedHandlerAgent.java:217`). | `codec/VendorQuoteCodec.encodedLength`; `VendorQuoteCodecTest.returnsTheBytesWrittenIncludingTheHeader` (3 levels = 134) | `VendorQuoteCodecTest.aFourBandQuoteIsOneHundredAndSixtyBytesOnTheWire`. Walkthrough fixed. |
| A2 | MAJOR | "Feature 21: control panel. Diff vs main: 53 files, +2245/−3090" was the **two-dot** diff of `feature/10-tiered-pricing`, the wrong branch and direction. Real three-dot stats: `feature/21-control-panel` 22 files +3131/−37; `feature/10-tiered-pricing` 25 files +2244/−273. | `git diff --stat main...origin/feature/21-control-panel` etc. | Walkthrough fixed. |
| A3 | MINOR | Walkthrough said the client quote "carries the config revision". Nothing on main sets `ClientQuote.configRevision` — `PricingAgent` assigns tierId, sendReason and pairId only — so every wire quote carries 0. This contradicts the walkthrough's own section 5. | grep: zero references to `configRevision` in `org.starquake.engine` | `PricingAgentTest.everyQuoteCarriesThePlaceholderRevisionUntilThereAreTiers`. Walkthrough fixed. |
| A4 | MINOR | "Side channels that never touch the price path": the observation *service* and HTTP are off-path, but the critical threads write observation records **inline** (`PricingAgent` → `EngineObserver`). That is precisely why `EngineObserver.NONE` exists. | `engine/PricingAgent` constructor (`observer == EngineObserver.NONE ? () -> 0 : clock`), `observe/EngineObserver` | Walkthrough wording fixed. |
| A5 | MINOR | "Tests drive time and replays reproduce exactly" overstates: the vendor sim is deterministic from seed and clock, but a whole-pipeline replay needs the *consumption order*, which conflation makes timing-dependent. ARCHITECTURE.md's "Determinism" section and note 05's gaps say so. | `docs/ARCHITECTURE.md` | Walkthrough wording fixed. |
| A6 | NIT | `75b5ad6` was called a "dangling commit". It is the **tip** of `origin/feature/10-tiered-pricing` (`git branch -r --contains 75b5ad6`), fully referenced; it is simply not on main. | git | Walkthrough fixed. |
| A7 | NIT | "ConfigAgent validates and applies into ProductConfigMap": the agent validates and forwards into the ring; the *pricing thread* applies via `ProductConfigs.applyChanges`, which nothing calls on main. | `config/ConfigAgent`, `config/ProductConfigMap` | Walkthrough fixed. |

### B — the worked EURUSD example

The review checked the example's arithmetic and logic against the code and found it **correct**: the rescale
(`10^(8−5) = 1000`, 108498 → 108498000), the source numbering (`feed × (maxLpId + 1) + lpId` = 2), the cell indices
(8–11), the identity band mapping (the sim's `LadderBuilder.SIZES` equals `StandardBands`), the composite per band
(LPBB bid, LPAA ask, uncrossed), the 4-tick LP spread vs 3-tick composite, and the burst and withdrawal variants
(the 31 + 7 conflation counts match `PricingAgentTest.pricesABurstForOnePairOncePerCycleAndEndsOnTheLatest`).
Two presentation misses:

| # | Severity | Finding | Proof / status |
|---|----------|---------|----------------|
| B1 | MINOR | Step 10 named only LPCC as not having quoted; with five LPs, sources 3–5 (LPCC, LPDD, LPEE) have not quoted. No arithmetic impact — empty cells lose every comparison — but the setup had been updated to five LPs while the reasoning stayed at three. | Walkthrough fixed. |
| B2 | NIT | The setup's "one point tighter" was ambiguous: LPAA's quote sits one point *below* LPBB's with the same 4-tick spread, so its bid is one point wider and its ask one point tighter. | Walkthrough fixed. |

### C — design

What a tier-1 firm would find missing or wrong in the design itself. The reviewer noted the acknowledged-gaps
culture (notes 05/06/09/19/20) is better than most production repos, and that the implemented decisions —
withdraw-on-bad-quote, latest-per-source in `UnsentQuotes`, sequence-after-claim, subtract-then-compare clocks,
fixed full-amount bands — are the right calls.

| # | Severity | Finding | Evidence | Proof / status |
|---|----------|---------|----------|----------------|
| C1 | MAJOR | **Feed identity is positional; the wire `feedId` is decoded and then ignored.** `VendorQuoteCodec.decode` stores `feedId`, but `org.starquake.engine` never reads it: `PricingAgent` numbers sources by subscription index, and `PricingMain` wires exactly one internal channel (`PricingMain.java:66`). Two feed handlers publishing to one internal channel both arrive as feed 0, so the same LP id from two vendors collides in the same `LatestQuotes` cells — silent conflation of two sources, a wrong-price bug class, not a slow one. The glossary's "same LP reached through two vendors is two sources" is unrealisable on main without code changes. | `codec/VendorQuoteCodec` (feedId stored), `engine/PricingAgent` (positional `feed`), grep: zero `feedId` references in the engine | `LatestQuotesTest.aDifferentFeedIdOnTheSameSubscriptionIsTheSameSource` and `theSameFeedIdOnTwoSubscriptionsStaysTwoSources`. **Not fixed** — needs a code change; the reviewer's top-3 item 2: source-number by the wire `feedId` and validate it, or strip the multi-feed claims until `PricingMain` can subscribe to N channels. |
| C2 | MAJOR | **Provenance is ambiguous across vendor sessions, and the code comment is half-wrong.** `quoteId` restarts after a vendor session reset; `vendorSession` is on the wire (v1) and decoded, but never propagated to the book or the client quote. `CompositeBook.java:23` says "feed, LP and quote id together name the quote behind a price" — false across a session reset, because the triple omits the session. Related: `LatestQuotes.update` stores unconditionally, so a duplicated or regressed quote (older `streamSequence`) silently overwrites a newer stored price. Note 09 acknowledges the `streamSequence` half; the session half is unacknowledged. | `engine/CompositeBook.java:23`, `engine/LatestQuotes.update`, `codec/VendorQuoteCodec.decode` | `LatestQuotesTest.anOlderQuoteOverwritesANewerOneWithoutAWord` (the overwrite half). **Not fixed.** An auditor asking "why did we quote 1.08498 on Tuesday?" after a failover cannot identify the quote. |
| C3 | MAJOR (design, acknowledged) | **No quote expiry.** A silent LP or dead feed leaves its last prices in the composite *forever*; the engine keeps quoting a price no one is behind. This is the failure mode that gets a desk picked off, and it is the whole of Feature 7. The walkthrough presents withdrawal-on-bad-quote as complete failure handling; a risk officer will ask why the same logic doesn't run on a timer. | absence of any staleness path in `engine/` | Not testable — it is the absence of a feature, and the store holds no clock. **The reviewer's top-3 item 3: closes before any production use.** |
| C4 | MINOR | **Cross-process clock domains.** `newestReceiveTimeNanos` and the observation stages `TICK_TO_QUOTE`/`QUOTE_AGE` subtract the feed handler's monotonic clock from the engine's. `EngineObserver`'s own comment admits the times are "comparable only if it runs on same machine". The docker topology spans hosts, where those histograms are garbage without PTP. Not mentioned in the docs reviewed. | `observe/EngineObserver`, `engine/PricingAgent.priceNext` | Not fixed; needs PTP or same-machine-only labelling in the docs. |
| C5 | MINOR | **Wall-clock config revisions.** `ConfigStore.nextRevision` is `max(last + 1, timeOfDay.time())` (`ConfigStore.java:117`). A restart after state loss with the clock stepped back can issue revisions below what live instances have seen, so every change is ignored until the clock catches up. Note 20's Q4 gestures at it. Latent while the engine ignores config. | `control/ConfigStore.nextRevision` | Not fixed; latent. |
| C6 | MINOR | **No source authentication on the internal multicast stream.** Anything on the channel can publish a `VendorQuote` and be priced; the engine validates lpId/pairId/spot/levels but not *who* sent it. Network segmentation is the only control. Standard for mcast market data, but it should be stated. | `engine/PricingAgent.onQuote` | Not fixed; state it in the docs. |
| C7 | MINOR | **No kill switch or risk limits.** Today the only way to stop quoting is to kill the process. An auditor flags "no kill switch" before anything else on this list. Feature 11 is planned. | absence in `engine/` | Not fixed; planned. |
| C8 | NIT | **Aggregator guards one side.** `BestPriceAggregator.aggregate` sets `NO_PRICE` only when the *bid* side is empty. A source with an ask but no bid would leak a phantom attribution into a "priced" band. Unreachable through the public API — `update` writes both sides or neither, and the cleanser plus `hasValidLevels` enforce it — but the invariant is enforced two processes away, and the aggregator does not guard both sides itself. | `engine/BestPriceAggregator.aggregate` | Not testable without violating the invariant; guard both sides when convenient. |
| C9 | NIT | **`tooSmall` still marks the pair.** In `PricingAgent.onQuote`, a quote too small for every band counts `tooSmall`, then falls through to `markChanged` unconditionally — so one wasted (empty) book is built and sent per useless quote, even when the source never had a price. Harmless, but the counter alone doesn't show it. | `engine/PricingAgent.onQuote` (update → tooSmall → markChanged fall-through) | `PricingAgentTest.aQuoteTooSmallForEveryBandStillPricesAnEmptyBook`. Not fixed; worth a comment. |
| C10 | NIT | **Registry drift.** The engine and the feed handler each hold their own `LpRegistry.DEFAULT`. Fine while compiled-in; when registries become config, version them on the wire or ids will silently mis-bucket. | `refdata/LpRegistry`, used by both `PricingMain` and `FeedHandlerMain` | Not fixed; future concern. |

### D — latency tail

The benchmarks are honestly labelled ("throwaway", "orders of magnitude", unpinned M4 Max) — and that label does a
lot of work. The reviewer's critique, none of it a doc error:

- An M4 Max on macOS has no NUMA and no cross-socket hops; a 375 ns median / 3.1 µs p99.9 handoff there says little
  about p99.9 on a dual-socket Xeon, where the same handoff is routinely 1–3 µs median.
- The ~42 ns "same-thread write-then-read" baseline is likely dominated by `System.nanoTime()` overhead
  (~20–40 ns/call), so the "hop costs 333 ns net" reading is contaminated.
- No GC or safepoint data anywhere; `run.sh` and `build.gradle` set no GC flags. The zero-allocation hot path makes
  pauses rare, but warm-up and the first seconds are unmeasured, and `run.sh` starts the vendor last, which hides
  cold-start latency.
- Nobody has measured the engine's own saturation point; note 05 says the benchmark is "planned".
- "One pair per cycle + 32 fragments" is **defensible** — the card's reasoning is correct — with two underplayed tail
  risks: (i) sustained publisher refusal re-marks the pair every cycle, so the same pair is re-aggregated at full
  speed (~1.4 µs at 90 sources) while its clients get nothing; (ii) under overload, unread fragments sit in Aeron's
  buffers until the receive window drops them, and the engine silently prices from *older* data with only counters
  as signal — no app-level NAK, no back-pressure to the vendor.

What the reviewer would measure next: a true end-to-end tick→client distribution with a common clock (p50/p99/p99.9/
p99.99/max, not counter totals); a saturation curve (ticks/s at which conflation explodes and Aeron's own overflow
counters move); JFR + `-Xlog:gc*,safepoint`; a replayed news burst at 10–100× the sim's 4× bursts; cold-start tail
with the vendor started first; the overhead of the instrumentation itself; NUMA/pinning sensitivity on x86.

### E — writing for a new engineer

Genuinely good: glossary first; the cost column on every decision card (the honest part most teams skip); the
commit-pinned code links; the variant tabs; the "where the docs disagree with the code" section. Gaps found:

1. No FX domain grounding — LP, pip/point, full-amount vs sweepable, composite, "picked off", mcast appeared
   undefined. *Fixed with this record: the glossary panel in the walkthrough now defines them.*
2. No pointers to the tests as executable spec. *Fixed: the walkthrough footer now points at the test classes.*
3. The topology showed **Control** as if it runs; neither `run.sh` nor `docker-compose-topology.yml` starts
   `ControlMain`. *Fixed: the walkthrough now says so.*
4. The multi-feed limitation (C1) was absent, so someone adding a second feed handler would hit the collision wall
   with no warning. *Fixed: added to the walkthrough's known gaps, with the proving test named.*

## Top 3, in the reviewer's words

1. **The doc's two hard factual errors** — 130→160 bytes and the Feature 21 diff stats — plus qualifying "replays
   reproduce exactly" and "never on the price path". The doc's entire claim is verification; these break it.
   *Done with this record.*
2. **Make feed identity real (C1).** Either source-number by the `feedId` already on the wire and validate it, or
   strip the multi-feed claims until `PricingMain` can subscribe to N channels. Silent source collision between two
   feeds is a wrong-price bug, and wrong-price bugs are the only ones that end desks.
3. **Quote expiry / staleness (C3, Feature 7) before any production use.** Until it is closed the design verdict is
   "not shippable to a quoting desk", whatever the benchmarks say.

## Tests kept

- `VendorQuoteCodecTest.aFourBandQuoteIsOneHundredAndSixtyBytesOnTheWire` (A1)
- `PricingAgentTest.knownDefectTwoFeedsOnOneSubscriptionReplaceEachOther` (C1): change it when the defect is fixed
- `LatestQuotesTest.takesAQuoteWithALowerSequenceThanTheLast` (C2): behaviour to keep

The tests named in the findings above were replaced by these, or dropped because the behaviour changed.
