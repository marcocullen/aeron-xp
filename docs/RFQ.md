# Request for quote

A client says what it wants, and gets back the best matches from the prices its tier is being streamed. This is the plan and the
contract for Features 25 to 30. If the code has to differ, change this page in the same PR.

## The idea

28 pairs for 4 tiers make 112 last quotes, a few kilobytes. So every service instance subscribes to every tier, keeps all of them in
plain arrays, and answers from memory. Any instance can answer any request.

```
                         ┌─▶ RFQ service 1 ◀──requests──┐
 pricing engine ─tiers──▶┤    all last quotes            ├── RFQ client ◀── gateway ◀── page
   (2101 to 2104)        └─▶ RFQ service 2 ◀──requests──┘    picks one       HTTP
```

| Question | Decision | Why, and what it costs |
|---|---|---|
| Shard by pair? | No | What grows is the number of requests, not of prices. A busy pair is read more often, but it is the same few cache lines. Splitting would also stop one instance from comparing pairs. Cost: every instance receives every quote, 10,000 to 100,000 small messages a second |
| How do prices reach the instances? | Each subscribes to the engine's client channel | Today that is Aeron's multi-destination cast, where the engine's driver sends once for each subscriber. Fine for a few. With many, use real multicast: one send, and only the channel in the arguments changes |
| A load balancer? | In the client library, not a box in the middle | Aeron keeps a session between two ends, which a UDP balancer would break, and it would add a hop. The client knows the instances, picks one and moves on if it fails. Cost: clients need the list |
| Routing the answer | Aeron response channels | Each client gets a stream of its own back. No client address in a message, so nobody can direct our traffic at someone else |
| A fresh price, or the last one streamed? | The last one streamed | A client never sees two prices from us for the same thing at the same time. Cost: up to one interval old by design, 100 ms for Bronze. The answer says how old. Pricing each request from the book with `TierPricer` is possible later |
| State? | None in these features | An answer is indicative: it cannot be dealt on. See [Later](#later-quotes-a-client-can-deal-on) |

## What a request says

| Field | Meaning |
|---|---|
| `requestId` | The client's own, echoed. Unique within its session |
| `clientId` | Who asks. The **tier comes from this**, through `ClientRegistry`. A client cannot name a tier |
| `pairId` | One pair, or 0 for any |
| `baseCurrency` | Only pairs with this base currency, or 0 for any. Not together with `pairId` |
| `side` | `BUY` or `SELL` the base currency, or `TWO_WAY` |
| `amount` | In base currency, above 0 |
| `maxSpreadMilliBps` | Widest spread accepted, or 0 for no limit |
| `maxQuoteAgeMillis` | Oldest accepted, by when this service received it, or 0 for our own limit |
| `maxResults` | `k`, from 1 to 10 |

## How matches are found

A candidate is one size band of one pair, from the client's tier. It must pass every filter:

1. The pair or the base currency fits.
2. The band is at least the amount. Prices are for the full amount, so sizes are never added up.
3. The quote is not older than allowed, and the spread is not wider.

The rest are ranked. The first difference decides, so the same quotes and request always give the same answer:

1. **Lowest cost for the side asked**, in bps. Without another reference the cost is half the spread over the quote's own mid, which
   is comparable between pairs. It is the same for both sides; the side is kept for the page and for dealing later.
2. The smaller band.
3. The lower pair id.

Compare by multiplying, in 128 bits where needed as `TierThrottle.hasBrokenOut` does. No floating point.

With at most 28 × 4 candidates for a tier, scan all of them and keep the best `k` in a small sorted array. No index, no heap: measure
before adding either. For one pair and one size the best match is simply the smallest band that is large enough. Ranking earns its place
when a request leaves the pair open, such as "sell 10 million euros against anything".

**Never reveal** another tier's price, our skew or the House mid.

## What an answer says

Every request gets exactly one answer, with its `requestId`, the instance, and one status:

| Status | When |
|---|---|
| `QUOTED` | At least one match, best first |
| `NO_MATCH` | Prices exist, but none passes. With the first filter that left nothing: pair, amount, age or spread |
| `NO_PRICE` | The tier has no usable price for what was asked: off, withdrawn, or the engine is silent |
| `BAD_REQUEST` | A field is unknown or out of range |
| `UNKNOWN_CLIENT` | The id is not in the registry |
| `BUSY` | Over the client's rate, or the instance has too much waiting |

Each match has pair, band size, bid and ask (always both), the quote's stream sequence and `configRevision`, and two ages:

- **Quote age:** since this service received the quote. One clock, so always right.
- **Market age:** since the feed handler read the newest tick in it. Two processes' clocks, so right on one machine only. Otherwise it
  is sent as unknown.

It also has the service's receive and send times, to tell its own time from the network's, and echoes the client's send time.

## Rules for the service

- One thread. Each turn it first reads waiting quotes, bounded as in `PricingAgent`, then answers a bounded batch of requests. So an
  answer uses the newest quotes that have arrived, and a flood of requests cannot starve the quotes.
- The engine's rules hold: nothing allocated per message, no locks, no waiting, no exceptions for bad input, clocks injected,
  single-writer counters.
- A quote without bands removes the price. So does a lost or replaced engine image, for what came from it.
- The engine repeats every price within a second. One not heard for 2.5 s is not used: the engine is gone or unreachable.
- An answer that a client's stream will not take is dropped and counted. One slow client never delays another.
- It must not slow the engine. An instance that falls behind loses quotes itself, and the next repeat heals it.

## Rules for the client

- It knows all instances, starts with a random one and keeps to it.
- No answer in time, 250 ms unless told otherwise, or no connection: it moves to the next instance and asks once more, with a new
  `requestId`. Asking twice is harmless, because nothing is dealt.
- A late answer to a request it has given up on is dropped.
- It measures the round trip with its own clock: send to receive.

## The page

`http://localhost:8083/rfq/`, served by the gateway: a small Java process that holds an RFQ client and speaks HTTP to the browser.
Like the control panel, it listens on this machine only, checks `Host` and `Origin` (`SnapshotServer`, `Access.OWN_PAGES`) and shares the
dashboard's stylesheet, themes and links.

- Ask by client, pair or base currency, side, amount, widest spread and `k`. Show the matches, best first, with the side asked for emphasised.
- **The age of each price counts up live**, and turns stale in plain sight.
- **The round trip, in parts:** browser to gateway, gateway to service and back over Aeron, and the time inside the service. The browser's
  part is usually by far the largest. The page says so instead of hiding it.
- "Keep asking" repeats the request a few times a second and draws the round trips.
- `POST /quotes` takes and returns JSON. Jackson is allowed here, as in the control service, and nowhere near the service's thread.

## Addresses

| | Native | Docker |
|---|---|---|
| Requests to instance 1 and 2, stream 5001 | `localhost:40031`, `localhost:40032` | on the client network |
| Answers from instance 1 and 2, stream 5002, `control-mode=response` | control `localhost:40041`, `localhost:40042` | the same |
| Page | `127.0.0.1:8083`, `RFQ_PORT` to change it | on the network that publishes ports, and published on `127.0.0.1` only |

Messages are in `rfq-schema.xml`, schema 400. Port 8080 stays free: the owner uses it.

## Features

Each is a branch `feature/NN-name`, a PR and a note in `docs/notes/`. 25 comes first, 26 to 29 can then go side by side, and 30 is last.

| Feature | What | Done means |
|---|---|---|
| 25 RFQ contracts | `rfq-schema.xml` and codecs, `ClientRegistry` with a demo client for each tier, the interfaces between 26, 27, 28 and 29, a sample answer for the page. **First a small test that proves Aeron response channels between two Media Drivers**, with two clients that get only their own answers. If that fails, settle another way here | Round-trip and bad-input tests for both messages. The proof is a test in the suite |
| 26 Last quotes and matching | `org.starquake.rfq`: the arrays of last quotes, and `QuoteMatcher`. No Aeron | Each filter, each tie-break, yen pairs, 25 million and above, and withdrawn and silent prices are tested. A slow, obvious reference version agrees on thousands of random cases. No allocation |
| 27 RFQ service | The agent, its main class, limits per client, counters | Over real Aeron: one answer for each request, every status, a client that stops reading, an engine that restarts or goes silent, a quote flood and a request flood |
| 28 RFQ client and load generator | The client library with failover, and `RfqLoadMain`, which asks at a fixed rate and times each request from when it **should** have been sent | Killing the instance in use: the client gets answers from the other within 1 s. No answer is ever given to the wrong request |
| 29 RFQ page | The gateway, the page, a mock for working on the page alone | Screenshots in light and dark, and on a narrow screen. The logic is in a module without the DOM, tested with `node --test` |
| 30 Run it all | `run.sh` and the compose file with two instances and the page. A link from the other pages. Service time and request rate on the dashboard. Measurements | See below |

**Feature 30 is done when** all of this has been run and the figures are in its note:

- `./run.sh` at 200,000 ticks a second starts everything. All pages answer, and the engine's rates and losses are as before.
- Every request sent by the load generator is accounted for: answered, or timed out and counted.
- Round trip p50, p99 and p99.9 at 1,000, 10,000 and 50,000 requests a second, and the rate at which one instance first says `BUSY` or falls
  behind. Say what the machine was. There is no target: the first honest figures are the result.
- The same with nearly all requests for one pair. If the plan is right, it makes no difference.
- One instance killed under load, and started again.
- Prices in answers equal to those streamed to the same tier at that moment.

## Later: quotes a client can deal on

Not part of Features 25 to 30.

- **Feature 7 first.** Without expiry of silent sources, an old price could be dealt on.
- **Firm quotes:** an answer gets a quote id and is good for a moment, say 500 ms. The state belongs to the *quote*, not to the pair, so there is
  still no reason to shard by pair. The instance that gave it keeps it and the client accepts on the same session, so no router is needed. If
  that instance dies, its open quotes are void and the client asks again.
- **Deals, positions and credit** must survive a crash and be decided once. That is a different service: replicated, such as with Aeron Cluster,
  and reached only when a client accepts. Asking for a price stays stateless and scales out as before.
- Sharding becomes worth it when one replicated service cannot keep up, and then by client or account, because that is what credit is checked on.
- Amounts in the other currency, a login, and answers priced fresh from the book.

## How the work is run

- The orchestrator keeps its context clean. It does Feature 25 itself, then gives each feature to a sub-agent in its own worktree, with this page as
  the brief. It may run 26 to 29 side by side.
- Each PR gets a fresh reviewer, who follows [REVIEWING.md](reviews/REVIEWING.md), posts the report on the PR and returns only a verdict. The author fixes, the
  same reviewer checks again. After three rounds the orchestrator decides and records why on the PR.
- The orchestrator merges with a merge commit, when nothing blocking is open and all Java and dashboard tests pass on top of current `main`.
- Only one pipeline runs on a machine at a time, so only Feature 30 and the orchestrator start `run.sh` or Docker. Tests use IPC or free ports.
- The repository is public: no employer names, personal details or local paths.
- Progress lives on GitHub and in `PLAN.md`, so that a new session can go on from there: look at the open and merged PRs first.
