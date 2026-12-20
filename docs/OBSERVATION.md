# Observation: the contracts

How the pieces of the Observation epic fit together. Each boundary below is fixed, so the pieces can be built side by side.

```
 feed handler ─┐ ring → observer thread → histograms ─┐
               │                                      ├─ Aeron, once a second ─▶ observation service ─ HTTP ─▶ dashboard
 engine ───────┘ ring → observer thread → histograms ─┘                            merges                     draws
```

## 1. Critical thread → observer

`FeedObserver`, `EngineObserver` and `RfqObserver`, in `org.starquake.observe`. The critical thread passes plain times and works nothing out.
The observer subtracts them and records one value for each `Stage`. `NONE` switches observation off.

| Stage | From | To |
|---|---|---|
| `VENDOR_HOP` | vendorSent | received |
| `MAP` | received | mapped |
| `CLEANSE` | mapped | cleansed |
| `FEED_PUBLISH` | cleansed | sent |
| `FEED_TOTAL` | received | sent |
| `ENGINE_HOP` | feedSent | read |
| `STORE` | read | stored |
| `DIRTY_WAIT` | dueSince | taken |
| `AGGREGATE` | taken | aggregated |
| `THROTTLE_HOLD` | heldSince | started. Only for a price the throttle held back, which a breakout sent at once is not |
| `PRICE` | started | priced |
| `CLIENT_PUBLISH` | priced | sent |
| `TICK_TO_QUOTE` | newestReceived | sent. Only for a price that was not held: waiting on purpose says nothing about speed. A breakout counts, if it went in the turn that first saw the move |
| `QUOTE_AGE` | oldestReceived | sent |
| `RFQ_HOP` | engineSent | stored, in an RFQ instance. Only if it was told that the clocks compare |
| `RFQ_SHELF` | stored | started, for the best match of an answer. Waiting to be asked for, so not slow |
| `RFQ_ANSWER` | started | sent, for every answer |

One book is priced for several tiers. `DIRTY_WAIT` and `AGGREGATE` are recorded once for the book, the stages after them once
for each tier that is sent a price.

## 2. Starting observation in a process

One call in each main, whatever the process:

```java
try (Observations observations = Observations.launch(aeron, "engine-1", ProcessKind.ENGINE, channel, countersReader)) {
    ... observations.engine() ...   // or observations.feed(), observations.rfq()
}
```

`countersReader` is the process's own Agrona counters. Every counter is reported by its label, so a new one needs no work.

## 3. Process → observation service

Aeron, stream 3001, to the service's address. Once a second: the histogram of each stage for that second, the counter totals,
and how many records the ring lost. Both ends belong to `org.starquake.observe`, so the message layout is its own business.
Nothing waits for the service: if it is not there, the second is dropped.

## 4. Observation service → dashboard

HTTP on port 8082:
- `GET /events`: server-sent events, one `data:` message a second.
- `GET /snapshot`: the latest one as plain JSON.
- `GET /`: static files, if the dashboard wants to be served from here.
- `Access-Control-Allow-Origin: *`, so a dashboard may also be served from elsewhere.

The message is [`dashboard/sample-snapshot.json`](../dashboard/sample-snapshot.json):
- All durations are nanoseconds.
- `stages` is in pipeline order. A stage with no samples has `count` 0, and zeros.
- `lastSecond`, `lastTenSeconds`: up to `p999` and `max`. `sinceStart` adds `p9999` and `p99999`, which need many samples.
- `buckets` counts the last second's samples. Bucket `i` holds values up to and including `bucketUpperNanos[i]` and above
  the bound before it. The last bucket also holds everything above its bound. The bounds never change while running.
- `counters` are totals since the process started, so a rate is the difference between two messages. One that goes down
  means a restart.
- `silentMillis` is the time since the process was last heard. `lostRecords` is since it started, and must be shown when it
  is not 0: records are lost when it is busiest, which flatters the numbers.

An RFQ instance looks like [`dashboard/sample-rfq-instance.json`](../dashboard/sample-rfq-instance.json). A test checks that an instance reports exactly these counters. `ready` is 1 once it has heard of
every client. The page shows, for each instance, requests a second, answers by status with their share, what was lost or refused, its connections and its three stages:

- One that is silent keeps its last totals, greyed, without rates or times. The other one's rate rises by what it took over.
- One that was started again counts from 0. The page never shows a negative rate, says that it restarted, and shows it as not ready until it has every client.
- With no instance at all there is an empty frame, and no alarm: prices do not need one.

## Addresses

| | Native | Docker |
|---|---|---|
| Engine → clients, a stream per tier, 2101 to 2104 | `aeron:udp?control=localhost:40004\|control-mode=dynamic` | control `10.77.3.20:40004` |
| → observation service, stream 3001 | `aeron:udp?endpoint=localhost:40010` | `10.77.2.30:40010` |
| Dashboard HTTP | `localhost:8082` | published from the service's container |
