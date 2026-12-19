# 25: RFQ contracts

## What changed

Everything that Features 26 to 30 build against, and the proof of the one thing the design could not do without. The contract is
[RFQ.md](../RFQ.md).

| What | Where |
|---|---|
| Requests and answers, schema 400 | `rfq-schema.xml`, `RfqRequest`, `RfqAnswer` and their codecs |
| Clients and overlays, and who has them | `config-schema.xml` version 1: `ClientRecord`, `ClientListState`, `ClientListDigest` |
| When the vendor sent the newest tick, and how long the throttle kept it back | `ClientQuote` version 4, filled by the engine |
| One answer's time in parts | `PriceJourney` |
| The interfaces | `PriceBoard` (26 for 27), `RfqClient` (28 for 29) |
| Messages of both pages | `dashboard/sample-rfq.json`, `dashboard/sample-clients.json` |

## The proof

`ResponseChannelTest` runs two Media Drivers over UDP, with two sessions that use the same request ids. Each gets its own answers, in
order, and nothing else. One that stops reading holds up only itself.

```mermaid
sequenceDiagram
    participant C as client
    participant S as service
    C->>C: subscribe for answers, control-mode=response
    C->>S: requests, response-correlation-id = that subscription
    Note over S: a new image
    S->>C: answers, response-correlation-id = that image
```

Two things came out of it:

- **Aeron calls this experimental.** The 1.46 driver refuses it unless `enableExperimentalFeatures` is set. It is set in the processes that
  ask and answer, and not in the engine's.
- **`isConnected` lies about a session that has gone.** When another one joins, the old answer stream says it is connected again, as
  both share a control address. It takes nothing, and nobody hears it. So a service must close it when the requests' image goes.

## Worth understanding

- **"Has it heard everything?" needs an answer from the sender.** An instance cannot know how many clients there are. So the control service
  says its count and digest behind what it has sent. The stream keeps the order, so an instance with the same digest at that point has it all.
- **A digest that can be changed in one step.** It is a sum of one scrambled number for each client and revision. So the order makes no
  difference, and a change takes one subtraction and one addition, not a walk over 5,000 clients.
- **Kept back is not the same as late.** `heldNanos` ends when the throttle's rules would have let the price go, not when we got to it.
  Otherwise our own delay would hide in the wait that we chose, and the flight time would look better than it is.
- **A repeated price is an old tick.** The engine repeats a price after a second of silence. Without counting that second as chosen, a
  quiet pair would seem to have a flight time of a second.
- **One byte is enough for a side, if 257 does not arrive as 1.** What does not fit is sent as 0, which is never allowed.

## What it costs the engine

Measured before and after in turn, twice each, at 200,000 ticks a second, for 30 s after 25 s of warming up. On one shared Linux desktop (9800X3D, 8 cores) in the normal mode,
so compare the two and do not take them for the best the design can do.

| Mean | Before | After |
|---|---|---|
| Price one tier (`engine.price`) | 106, 106 ns | 120, 120 ns |
| Publish (`engine.publish`) | 216, 203 ns | 194, 192 ns |
| Tick to quote | 59.5, 59.8 µs | 59.8, 59.1 µs |
| Tick to quote, p99 | 139, 141 µs | 142, 139 µs |
| Client quotes a second, House included | 10,730, 10,731 | 10,732, 10,731 |

So working out the new times costs some 14 ns for each client quote, which does not show in tick to quote. Nothing was lost, refused or held up by back-pressure in any
run.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| The whole client in one message, at most 28 pairs | Never half changed | Changing one number sends up to 814 bytes |
| A record has room for every pair | A change never allocates | About 1.5 KB for each client, though most have no pair of their own. 5,000 are some 7 MB in an instance, not the 5 MB of the plan |
| Currency as three packed letters | No list of ids to keep | A typo is found when it is checked, not when it is compiled |
| Times as they were, not durations | The client can take an answer apart, and check it | They mean nothing across machines, so an instance must be told |
| An old engine's quotes are refused | No price without the new times | Engine and RFQ service are updated together, the engine first |

## Check your understanding

1. An instance has 5,000 clients, and so has the control service. Why is that not enough to be ready?
2. A tick arrives 2 ms before the interval ends, and the engine gets to it 40 µs after that. What is `heldNanos`?
3. Two requests with the same id arrive from two sessions. What tells the answers apart?
4. Why must the state of the list travel through the same ring as the records?
