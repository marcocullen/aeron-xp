# Request for quote

A client says what it wants, and gets back the best matches from the prices its tier is being streamed, adjusted by what the desk has set
for that client. This is the plan and the contract for Features 25 to 31. If the code has to differ, change this page in the same PR.

## The idea

28 pairs for 4 tiers make 112 last quotes, a few kilobytes. So every service instance subscribes to every tier, keeps all of them in
plain arrays, and answers from memory. Any instance can answer any request.

```
                        ┌─▶ RFQ service 1 ◀──requests──┐
 pricing engine ─tiers─▶┤    all last quotes            ├── RFQ client ◀── gateway ◀── page
  (2101 to 2104)        └─▶ RFQ service 2 ◀──requests──┘    picks one       HTTP
                              ▲
 control service ──clients and their overlays (4002), to every instance
```

| Question | Decision | Why, and what it costs |
|---|---|---|
| Shard by pair? | No | What grows is the number of requests, not of prices. A busy pair is read more often, but it is the same few cache lines. Splitting would also stop one instance from comparing pairs. Cost: every instance receives every quote, 10,000 to 100,000 small messages a second |
| How do prices reach the instances? | Each subscribes to the engine's client channel | Today that is Aeron's multi-destination cast, where the engine's driver sends once for each subscriber. Fine for a few. With many, use real multicast: one send, and only the channel in the arguments changes |
| A load balancer? | In the client library, not a box in the middle | Aeron keeps a session between two ends, which a UDP balancer would break, and it would add a hop. The client knows the instances, picks one and moves on if it fails. Cost: clients need the list |
| Routing the answer | Aeron response channels | Each client gets a stream of its own back. No client address in a message, so nobody can direct our traffic at someone else. Cost: Aeron 1.46 calls them experimental, and its driver must be told to allow them. Only the processes that ask and answer do, see `RfqChannels` |
| A fresh price, or the last one streamed? | The last one streamed | Stream and answer agree, apart from the client's own overlay. Cost: up to one interval old by design, 100 ms for Bronze. The answer says how old. Pricing each request from the book with `TierPricer` is possible later |
| Where are clients kept? | In every instance, all of them | 5,000 clients, each with a setting of its own for all 28 pairs, are some 7 MB. Any instance can then serve any client |
| State? | None in these features | An answer is indicative: it cannot be dealt on. See [Later](#later-quotes-a-client-can-deal-on) |

## Clients

- A client has a unique `clientId`, above 0, a name and a tier. The list is the control service's, kept with its other state.
- **A request arrives already identified.** Whoever connects to us, such as a bank's own gateway, has established who the client is, and we take
  its word. So there is no login here, and the request ports must not be reachable by anyone else.
- A session is not a client. One connection may carry requests for thousands of clients, as a gateway's does. Limits and overlays go by `clientId`,
  never by session.
- With nothing saved, the control service makes up 5,000 clients, always the same ones: 2% Platinum, 8% Gold, 30% Silver and 60% Bronze. The first four,
  one for each tier, are for the page.

## Overlays

What the desk sets for one client, on top of the tier's price. One setting for all pairs, and, where wanted, another for a single pair, which then
replaces the general one completely.

| Field | Meaning | Limits |
|---|---|---|
| `enabled` | Off: no price for this client | |
| `markupTicks` | Added to each side. Negative is a discount | -50 to 200 |
| `skewTicks` | Added to both sides, as for a tier | -100 to 100 |
| `minSpreadTicks` | After the above, a tighter price is widened evenly, rounding away from the middle | 1 to 5,000 |
| `maxAmount` | Larger requests get no price | 1 to 2^53 - 1 |
| `maxRequestsPerSecond` | For the client, not per pair | 1 to 10,000 |

`bid = tier bid - markup + skew`, `ask = tier ask + markup + skew`, then the minimum spread. All in ticks, so nothing needs rounding except the widening. No
price if the bid is not positive. A discount that takes bid and ask past each other leaves the minimum spread around the same middle, so a price is never crossed.

The way there is that of the tier settings, see [CONTROL.md](CONTROL.md) sections 2 and 3:

- **One message is one client, complete:** tier, general setting and every pair's own. So a client is never half changed, and a pair's setting that is
  missing is gone. At most 28 pairs, so it fits in one packet; a test proves it.
- Stream 4002 from the control service. A change goes out at once. The full list is repeated evenly over 5 seconds, about 1,000 messages a second,
  not as a burst.
- `revision` rises with each change, by the rule of the tier settings. An older one is ignored.
- In the service a thread of its own reads, checks and drops what is not new. The rest crosses a ring to the service thread, which alone owns the map. Nothing is
  allocated when a known client changes.
- **No client record, no price.** A client not heard of yet gets no price, and never the plain tier price: its overlay might say otherwise. Until an
  instance has heard the whole list it answers `NOT_READY`, and the client library moves to the next one. So a restart costs that instance up to 6 seconds, the list and then the next word about it, while the other serves.
- **When has it heard the whole list?** Once a second the control service says on stream 4002, behind everything it has sent so far, how many clients it has and the digest of them,
  `ClientListState`. An instance whose own count and digest are the same at that point has all of it. From then on it is ready, and stays so: if the control service stops, it goes on with
  what it has. Both messages go through the same ring, so their order holds.
- A client is never removed, only switched off.
- **Is it live?** Once a second each instance sends the number of clients it has, and a digest of all their ids and revisions, on stream 4003, as `ClientListState` too. If it equals the
  control service's own, everything set is live on that instance. The desk's page shows this for each instance.

What a client starts with: on, no markup and no skew, a minimum spread of 1, at most 25 million, and 1,000, 500, 100 or 50 requests a second from Platinum to Bronze. Name and tier cannot be
changed on the page.

The rate is an allowance of that many requests, full at the start and refilled evenly over a second. A change of the client's record gives it nothing extra: the new rate counts from then on.

**Pulling a client** for all pairs switches off its general setting and every pair's own, because a pair's own would otherwise go on. Pulling one
pair without a setting of its own gives it a copy of the general one, switched off.

**Saved state.** Three files in the control service's state directory. Rewriting 5,000 clients for each change takes 27 ms, too slow for 100 changes a second, so:

| File | What is in it |
|---|---|
| `clients-changes.jsonl` | A line for each request that was accepted, synced to disk before the answer and before anything is sent. Requests that wait at the same moment share one sync |
| `clients.json` | The whole list. The changes are folded into it, atomically, at each start, at a clean stop, and when their file passes 16 MB |
| `clients-audit.jsonl` | A line for each client changed, old and new. Not synced each time. What a power cut takes is put back from the changes |

- A torn last line of the changes was never answered, and is ignored. If the files do not fit together the service does not start, rather than guess.
- At a start every client gets a new revision, as the tier settings do, so an instance that kept running takes over what is saved.

The desk's page is `/control/clients/`: find a client by name or id, see its tier, change or pull it, for all pairs or one, and see whether each instance has it. Staging,
conflicts, limits, the audit file and the warnings for unusual changes work as on the control panel.

## What a request says

| Field | Meaning |
|---|---|
| `requestId` | The client's own, echoed. Unique within its session |
| `clientId` | Who asks. Its record gives the **tier** and the overlay. A request cannot name a tier |
| `pairId` | One pair, or 0 for any |
| `baseCurrency` | Only pairs with this base currency, or 0 for any. Not together with `pairId` |
| `side` | `BUY` or `SELL` the base currency, or `TWO_WAY` |
| `amount` | In base currency, above 0 |
| `maxSpreadMilliBps` | Widest spread accepted, or 0 for no limit |
| `maxQuoteAgeMillis` | Oldest accepted, by when this service received it, or 0 for our own limit |
| `maxResults` | `k`, from 1 to 10 |

## How matches are found

A candidate is one size band of one pair, from the client's tier, **with the client's overlay applied**. It must pass every filter:

1. The pair or the base currency fits.
2. The band is at least the amount. Prices are for the full amount, so sizes are never added up.
3. The amount is within the client's limit for the pair.
4. The quote is not older than allowed, and the spread is not wider.

A price that cannot be used is not a candidate at all: switched off for the client, either for all pairs or for this one, not positive after the overlay, withdrawn, or not heard for 2.5 s. If
that leaves nothing for the pairs asked for, the answer is `NO_PRICE`. Only then do the filters count, so `NO_MATCH` means that there was a price.

Each filter is applied to all that the one before it left. The reason is the first that left nothing: amount, client, age, then spread. It is never the pair: without a price
for the pairs asked for, the answer is `NO_PRICE`.

The limits: an age or a spread that is exactly the one asked for passes. A quote not heard for exactly 2.5 s does not.

Quotes come from the network, so a band is left out when they are stored if its size or its bid is not positive, its ask is not above its bid, or its ask is above 2^60 units, which is over 11 billion.
The engine sends none of these. Widening them would invent a price. If no band is left, the price is removed.

The rest are ranked. The first difference decides, so the same quotes and request always give the same answer:

1. **Lowest cost for the side asked**, in bps. Without another reference the cost is half the spread over the quote's own mid, which
   is comparable between pairs. It is the same for both sides; the side is kept for the page and for dealing later.
2. The smaller band.
3. The lower pair id.

If a quote names a size twice, which the engine does not, the one it names first.

Compare by multiplying, in 128 bits where needed as `TierThrottle.hasBrokenOut` does. No floating point.

With at most 28 × 4 candidates for a tier, scan all of them and keep the best `k` in a small sorted array. No index, no heap: measure
before adding either. For one pair and one size the best match is simply the smallest band that is large enough. Ranking earns its place
when a request leaves the pair open, such as "sell 10 million euros against anything".

**Never reveal** another tier's or client's price, that there is an overlay, our skew or the House mid.

## What an answer says

Every request that can be read gets exactly one answer. One that cannot be read has no id to answer to, and is counted. An answer comes with its `requestId`, the instance, and one status:

| Status | When |
|---|---|
| `QUOTED` | At least one match, best first |
| `NO_MATCH` | Prices exist, but none passes. With the first filter that left nothing: amount, client, age or spread |
| `NO_PRICE` | There is no usable price for what was asked: the tier or client is off, the price was withdrawn, or the engine is silent |
| `BAD_REQUEST` | A field is unknown or out of range. With the field |
| `UNKNOWN_CLIENT` | No record of this client, though the list is complete |
| `NOT_READY` | The instance has not heard the whole list of clients yet |
| `BUSY` | Over the client's rate, or the instance has too much waiting: this request is known to have waited over 100 ms |

The first that applies is the answer: `NOT_READY`, `BAD_REQUEST`, `UNKNOWN_CLIENT`, `BUSY` for waiting, `BUSY` for the rate, and then what the prices say. So only a request that
gets as far as the prices takes something from the client's allowance.

Each match has pair, band size, bid and ask (always both), the quote's stream sequence and `configRevision`, and the times below. The answer carries the revision of
the client's record.

## From vendor to client

The time that matters in the end: from the moment the vendor sent the newest tick in a price, until the client has that price in its hand. The answer carries
the times to take it apart, and the client adds the last one:

| Part | From | To | What it is |
|---|---|---|---|
| Market to engine | vendor sends the tick, `newestSourceTimeNanos` | feed handler reads it, `newestReceiveTimeNanos` | transport |
| Pricing | feed handler reads it | engine sends the quote, `sendTimeNanos` | work, **and any wait for the throttle** |
| To the service | engine sends | service stores it | transport |
| On the shelf | service stores it | service starts on the request | waiting to be asked for. Up to an interval by design |
| Answering | service starts | service sends the answer | work |
| Flight | service sends | client has it | transport |

- The parts add up to the whole for **one** answer. Percentiles of parts do not add up to the percentile of the whole, so show a single answer in parts, and
  report the whole with percentiles.
- **Two figures, never mixed.** *Round trip*: request sent to answer received, which is how fast we answer. *Vendor to client*: how old the market in the answer is.
  Waiting for the throttle and on the shelf is chosen, not slow, so report vendor to client also **without those waits**: that is the flight time, what the system itself costs.
  For that the engine says how long the throttle made **that newest tick** wait, `heldNanos`, also because the tier was off: until it was free to go, so if we are late, that is our time.
  A price repeated without a newer tick adds the time since it was last sent, because that is the throttle's choice as well. Not how
  long the oldest change in the price was held, which the dashboard shows as "Held by the throttle": with ticks arriving all the time, that one is much longer.
- These are different processes' clocks. On one machine they are one clock. Across machines the parts are sent as unknown, until clocks are synchronised. An instance is told at its start
  which of the two it is. What is measured within one process, such as the time on the shelf, is always sent.
- `PriceJourney` takes one answer apart. Everything that shows or reports these times uses it.
- It needs two new fields at the end of `ClientQuote`, version 4: `newestSourceTimeNanos`, of the same tick as `newestReceiveTimeNanos`, and `heldNanos`.
  The engine keeps them beside the receive time it already keeps. Measure the engine before and after: it must not get slower.

## Rules for the service

- **A session's answer stream lives as long as the image of its requests.** `isConnected` does not tell: after a session has gone, its stream can report that it is connected again when another one
  joins, though it takes nothing and nobody hears it (`ResponseChannelTest`). Opening one must not wait for the driver: ask, and look again next turn.
- Requests that arrive before their answer stream is usable are left in Aeron's buffer until it is. So they are answered late, not lost. Opening a session took about a third of a second
  in a trial, so a client should connect to every instance beforehand, not when the first one fails.
- One thread for prices and answers. Each turn it first reads waiting quotes, bounded as in `PricingAgent`, then answers a bounded batch of requests. So an
  answer uses the newest quotes that have arrived, and a flood of requests cannot starve the quotes.
- The engine's rules hold: nothing allocated per message, no locks, no waiting, no exceptions for bad input, clocks injected,
  single-writer counters.
- A quote without bands removes the price. So does a lost or replaced engine image, for what came from it.
- If two engines price the same pair, the one whose image came last counts. What still waits from the older one is not kept, until the newer one has gone.
- The engine repeats every price within a second. One not heard for 2.5 s is not used: the engine is gone or unreachable.
- An answer that a client's stream will not take is dropped and counted. One slow client never delays another. `ADMIN_ACTION` is no refusal: Aeron was only moving on to its next
  buffer, so offer again.
- It must not slow the engine. An instance that falls behind loses quotes itself, and the next repeat heals it.

## How many clients

These are our own estimates to design against, not figures from any bank. Change them here if better ones turn up. A tier one bank's electronic FX desk may serve a few thousand institutions, many of them through
a few dozen platforms and gateways. We take:

| | Figure | Where it comes from |
|---|---|---|
| Clients | 5,000 | assumed |
| Requests on a busy day | 2.5 million | 500 a client, assumed. Only about 30 a second on average |
| **Busiest second** | **10,000** | two from every client at once, when news breaks. Over 300 times the average, and what we size for |
| Connections | 32 | platforms and gateways, each carrying many clients |
| Headroom | 5 times, 50,000 a second | so that growth is not a redesign |

**The target:** at 200,000 ticks a second, *one* instance carries the busiest second, 10,000 requests from 5,000 clients, with every request answered and a round trip p99 under 1 ms.
One and not two, because the other may be down.

**Clients supported = the highest rate one instance sustains, divided by 2.** Sustained means for a minute, with everything answered, no `BUSY` and the p99 above, in two minutes out of
at most three. Give that number, and say
which part gives way first. If the target is missed, that is a result too: report it and why, do not change the target.

## Rules for the client

- It knows all instances, starts with a random one and keeps to it.
- No answer in time, 250 ms unless told otherwise, no connection, or `NOT_READY`: it moves to the next instance and asks once more, with a new
  `requestId`. Asking twice is harmless, because nothing is dealt.
- The last attempt counts: if the second instance is `NOT_READY` too, that is the answer, and if it says nothing there is none.
- Those in flight wait out their own time, but new ones go to the next instance at once. If the connection is gone, those in flight go at once too. So a killed instance costs
  no request more than one timeout.
- An instance that failed is trusted again once it has answered in time a request sent to it after that, such as a second attempt, or has connected anew. Answers to earlier requests do not count:
  one that loses some answers still sends the others. If all have failed the session stays where it is. So it moves at most once for each failure, and there is no time to wait before trying again.
- **Once the connection to an instance is lost, both streams to it are opened anew.** Aeron ties a subscription for answers to one service for good, so the answers of one that was
  started again would never arrive.
- Back-pressure is not a lost request: it waits in the client and goes out in order. Its 250 ms run all the same.
- A late answer to a request it has given up on is dropped.
- It measures the round trip with its own clock: send to receive.

## The page

`http://localhost:8083/rfq/`, served by the gateway: a small Java process that holds an RFQ client and speaks HTTP to the browser.
Like the control panel, it listens on this machine only, checks `Host` and `Origin` (`SnapshotServer`, `Access.OWN_PAGES`) and shares the
dashboard's stylesheet, themes and links.

- Ask by client, pair or base currency, side, amount, widest spread and `k`. Show the matches, best first, with the side asked for emphasised.
- A list of clients to ask as. The answer shows that client's price, so a change on the desk's page shows up here.
- **The age of each price counts up live**, and turns stale in plain sight.
- **The round trip, in parts:** browser to gateway, gateway to service and back over Aeron, and the time inside the service. The browser's
  part is usually by far the largest. The page says so instead of hiding it.
- **From vendor to client, in the parts above,** for the answer on the screen, with the two waits set apart from the flight time.
- "Keep asking" repeats the request a few times a second and draws the round trips.
- `POST /quotes` takes and returns JSON. Jackson is allowed here, as in the control service, and nowhere near the service's thread.
- **A late answer to an older question never replaces a newer one.** If nothing newer is there yet it is shown, over its own question.
- **An answer to another question than the one in the form, or the newest one asked, is marked:** dimmed, with "Earlier question: ..." in the heading. Asking the same again marks nothing.
- While it keeps asking, the last answer stays until the next one is there, also if that takes long: its age says how old it is. In a hidden tab it does not ask.
- An age counts from what the gateway said, plus the whole of the browser's part, as nobody knows how much of that was the way back. It counts on by two clocks, and the
  larger one wins, as one of them may stand still while the machine sleeps. So no price looks younger than it is. From 1 s on there is a newer one at the engine, and from 2.5 s on it is stale: the service would not use it either.
- While nobody asks, the gateway's threads sleep up to 5 ms at a time. A request wakes them, and they stay awake for a second.

**The pages and their ports.** The dashboard, the control panel with the clients' page, and this page come from three services, and link to each other on their
usual ports. A page is told of each service that is elsewhere, by name: `?control=9081`, `?dashboard=9082`, `?rfq=9083`. It knows its own port from its address, and each link
hands on what the next page needs. So it is enough to tell the page that is opened first, or each page that a script opens (`dashboard/public/ports.js`).

To work on the page alone: `node dashboard/mock-rfq.mjs`, then http://localhost:8093/rfq/, with faults on http://localhost:8093/mock.

## HTTP

Both services answer only their own pages, and report mistakes as the control panel's does: `{"problems": [{"field": ..., "text": ...}]}`, with 400, 403, 413 or 415.

**The gateway, port 8083.** The messages are in [`dashboard/sample-rfq.json`](../dashboard/sample-rfq.json): `request`, then `answer`, and `clients`.

- `GET /clients?find=text` finds clients whose name contains the text, or whose id it is. At most 50, lowest id first, and without `find` the first 50. They come from stream 4002.
- `POST /quotes` answers 200 with the service's answer, whatever its status, and 504 with `{"status": "NO_ANSWER", "attempts": 2, ...}` if nobody answered. `attempts` is 0 if
  the gateway has no connection to any instance.
- Every field must be there, and none else. The gateway checks them as the service does and answers 400 itself, so `BAD_REQUEST` is only seen if the two differ. `amount` is at most 2^53 - 1,
  and a request at most 4 KB. A client that nobody knows is for the service to say: `UNKNOWN_CLIENT`.
- 503 if 64 requests wait already or the gateway stops, and 502 if an answer has a pair the gateway does not know or a number above 2^53 - 1, which a browser would round.
- Prices are in units of 1e-8, times in nanoseconds. `pair` and `baseCurrency` are symbols or `null`.
- `gatewayNanos` is all the time in the gateway, `roundTripNanos` the part of it over Aeron, and `serviceNanos` the part of that inside the instance. The page measures the whole itself, so it can tell them apart.
- `ageNanos` is how long ago the instance stored the quote when the gateway had the answer. The page counts on from there. `journey` is `null` if the clocks do not compare.
  The gateway also looks for itself whether its clock is the instance's: the answer must have left after we asked and before we had it. If not, `ageNanos` is the time at the instance plus all
  the time on the way there and back, the most it can be.

**The control service, port 8081.** The messages are in [`dashboard/sample-clients.json`](../dashboard/sample-clients.json): `found`, `events` and `changes`.

- `GET /clients?find=text` finds clients in the same way, with all that is set for them, and says how many there are in all.
  `GET /clients?ids=2,7` gives these, 1 to 50 of them.
- `GET /clients/events`: server-sent events, once a second: what the control service has, and each instance it has heard, with whether everything set is live there.
  `revision` is that of the newest change. An instance's `revision` says that it has every change up to that one, or is `null` if we cannot tell. So a change is in use once
  every instance that can be heard is there. One not heard for 3 s is never `live`.
- `POST /clients/changes` changes all of these clients, or none. A client is complete: a pair that is left out has no setting of its own any more. 200, 400, 403, 409, 413, 415 and 500 as for `POST /changes`.
  At most 1,000 clients in one request. A problem names the `client`, `pair` and `field`, each `null` if it is not about one. `maxAmount` is at most 2^53 - 1, the largest whole number a browser can hold.

## Addresses

| | Native | Docker |
|---|---|---|
| Requests to instance 1 and 2, stream 5001 | `localhost:40031`, `localhost:40032` | `10.77.3.51:40031`, `10.77.3.52:40031`, on the client network |
| Answers from instance 1 and 2, stream 5002, `control-mode=response` | control `localhost:40041`, `localhost:40042` | control `10.77.3.51:40041`, `10.77.3.52:40041` |
| Prices to the instances, streams 2101 to 2104 | control `localhost:40004`, as for any client | control `10.77.3.20:40004`, to port 40005 of each |
| Clients and overlays, stream 4002 | control `localhost:40020`, the channel of the tier settings | control `10.77.2.40:40020`, to port 40022 of each instance and the gateway |
| What an instance has, stream 4003 | to `localhost:40023`, where the control service listens | to `10.77.2.40:40023` |
| What an instance did, stream 3001 | to `localhost:40010`, the observation service | to `10.77.2.30:40010` |
| Page, the gateway | `127.0.0.1:8083`, `RFQ_PORT` to change it | `10.77.4.50:8083`, on the network that publishes ports, and published on `127.0.0.1` only |

`./run.sh` starts both instances and the gateway, and starts an instance again if it is killed. In Docker a stand-in client shares the client network with the instances, so it could ask as
anybody. A real network must not allow that.

Aeron maps three terms for each stream, 16 MB each unless told. So `RfqChannels` makes them 4 MB for answers and 1 MB for requests: 15 MB of shared memory for a connection instead of 96,
in the instance's driver. The client's driver has the same. It is not only to save memory: when 32 connections come or go at once, the instance's driver stands still while it takes or gives
back theirs, for everybody. That was 19 to 27 ms in a trial. With 1 MB for answers it was 5 to 6, but then answers to a burst on one connection were lost, which is worse.

`GatewayMain <requestChannels> <answerChannels> <configChannel> <listenAddress> <httpPort> <staticDir>`: with several instances there is a comma between their channels, and both lists are
in the same order.

Requests and answers are in `rfq-schema.xml`, schema 400. Client records and what an instance has are in `config-schema.xml`. Port 8080 stays free: the owner uses it.

## Measuring

`./measure-rfq.sh` starts the pipeline of `run.sh` by itself and does everything that is listed under "Feature 31 is done when". [Note 31](notes/31-run-it-all.md) says how.

## Features

Each is a branch `feature/NN-name`, a PR and a note in `docs/notes/`. 25 comes first, 26 to 30 can then go side by side, and 31 is last.

What each builds against is in the code: `PriceBoard` (26 for 27), `RfqClient` (28 for 29), `RfqRequest`, `RfqAnswer`, `ClientRecord`, `ClientListState` and `ClientListDigest`, with their codecs.

The service is observed like the engine, with a `ProcessKind` of its own. Feature 27 adds it and these stages to `org.starquake.observe`: `rfq.hop` from engine sent to stored, `rfq.shelf` on the shelf, for the
best match of each answer, and `rfq.answer` from start to sent. Feature 31 puts them on the dashboard.

| Feature | What | Done means |
|---|---|---|
| 25 RFQ contracts | `rfq-schema.xml`, client records in `config-schema.xml`, `ClientQuote` version 4 with the engine filling it, all codecs, the interfaces between 26 to 30, sample data for both pages. **First a small test that proves Aeron response channels between two Media Drivers**, with two sessions that get only their own answers. If that fails, settle another way here | Round-trip and bad-input tests for every message. A reader of version 3 still works. The largest client record fits in one packet. The proof is a test in the suite |
| 26 Last quotes and matching | `org.starquake.rfq`: the arrays of last quotes, the overlay applied, and `QuoteMatcher`. No Aeron | Each filter, tie-break and overlay field, discounts that would cross the price, yen pairs, 25 million and above, withdrawn and silent prices. A slow, obvious reference version agrees on thousands of random cases. No allocation |
| 27 RFQ service | The service thread, the thread and ring for client records, limits per client, counters, the digest | Over real Aeron: one answer for each request, every status, a session that stops reading, an engine or control service that restarts or goes silent, a quote flood and a request flood. A client's change never shows half |
| 28 RFQ client and simulation | The client library with failover. `RfqLoadMain`: 5,000 clients over 32 connections, a few of them very active, busy pairs asked for most, calm, steady and news-burst scenarios. Requests go out on a timetable whether or not answers come back, and each is timed from when it **should** have gone | Killing the instance in use: answers from the other within 1 s. No answer ever goes to the wrong request or client. The simulator is shown to be faster than what it measures |
| 29 RFQ page | The gateway, the page, a mock for working on the page alone | Screenshots in light and dark, and on a narrow screen. The logic is in a module without the DOM, tested with `node --test` |
| 30 Client overlays | In the control service: the clients, their overlays, HTTP, saved state, audit, sending and the comparison of digests. The desk's page | As for the tier settings: out of limits, conflicts, restart, lost messages, another site's page refused. Screenshots as for 29 |
| 31 Run it all | `run.sh` and the compose file with two instances and both pages. Links between all pages. RFQ rate and times on the dashboard. `./measure-rfq.sh`, which does all measurements below with one command, also on Linux | See below |

**Feature 31 is done when** all of this has been run and the figures are in its note and on the dashboard:

- `./run.sh` at 200,000 ticks a second starts everything. All pages answer, and the engine's rates and losses are as before.
- **How many clients:** the rate raised step by step on one instance until it no longer holds, and from that the number of clients. With p50, p99 and p99.9 of the
  round trip at each step.
- **Vendor to client:** p50, p99 and p99.9 at the busiest second, for the whole and for the flight time without the waits, for each tier, and one answer in parts.
- The busiest second as a burst out of a calm market, not only as a steady rate.
- Nearly all requests for one pair, and nearly all from one client. If the plan is right, the first makes no difference and the second hits only that client's limit.
- Overlays changed for 100 clients a second under load, with every answer priced by the old or the new record of that client and nothing between.
- One instance killed under load, and started again: how many requests timed out, and when it served again.
- Every request accounted for: answered, or timed out and counted. Prices equal to the tier's stream at that moment plus the overlay.

The figures from a Mac are provisional, with the simulator sharing its cores. The owner repeats them on Linux with the same command. Say what the machine was, every time.

## Later: quotes a client can deal on

Not part of Features 25 to 31.

- **Feature 7 first.** Without expiry of silent sources, an old price could be dealt on.
- **Firm quotes:** an answer gets a quote id and is good for a moment, say 500 ms. The state belongs to the *quote*, not to the pair, so there is
  still no reason to shard by pair. The instance that gave it keeps it and the client accepts on the same session, so no router is needed. If
  that instance dies, its open quotes are void and the client asks again.
- **Deals, positions and credit** must survive a crash and be decided once. That is a different service: replicated, such as with Aeron Cluster,
  and reached only when a client accepts. Asking for a price stays stateless and scales out as before.
- Sharding becomes worth it when one replicated service cannot keep up, and then by client or account, because that is what credit is checked on.
- Amounts in the other currency, a login and proof of who a client is, and answers priced fresh from the book.

## How the work is run

- The orchestrator keeps its context clean. It does Feature 25 itself, then gives each feature to a sub-agent in its own worktree, with this page as
  the brief. It may run 26 to 30 side by side.
- Each PR gets a fresh reviewer, who follows [REVIEWING.md](reviews/REVIEWING.md), posts the report on the PR and returns only a verdict. The author fixes, the
  same reviewer checks again. After three rounds the orchestrator decides and records why on the PR.
- The orchestrator merges with a merge commit, when nothing blocking is open and all Java and dashboard tests pass on top of current `main`.
- Only one pipeline runs on a machine at a time, so only Feature 31 and the orchestrator start `run.sh` or Docker. Tests use IPC or free ports.
- The repository is public: no employer names, personal details or local paths.
- Progress lives on GitHub and in `PLAN.md`, so that a new session can go on from there: look at the open and merged PRs first.
