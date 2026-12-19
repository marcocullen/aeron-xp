# 08: Identity and time on the wire

> Since [17](17-docker-topology.md), the internal channel is an argument of the feed handler too.

## What changed

Every quote the feed handler sends now says where it came from, where it is in our stream, and when it was read and sent.
`VendorQuote` is at schema version 1. The feed handler is told which vendor it serves instead of importing the simulator.

```bash
./gradlew vendorSim --args=10000
./gradlew feedHandler    # feed 1 on the simulator; or --args="<feedId> <vendorChannel> <vendorStreamId>"
```

## The fields

| Field | Answers | Set |
|---|---|---|
| `feedId` | Which feed handler? | Once, from configuration |
| `vendorSession` | Which of the vendor's sessions? | When the tick is read |
| `quoteId` | Which of the vendor's ticks in that session? | When the tick is read |
| `streamSequence` | Where is it in what *we* sent? | When it is sent |
| `sourceTimeNanos` | When did the vendor send it? | By the vendor, on the vendor's clock |
| `receiveTimeNanos` | When did we read it? | When the tick is read |
| `sendTimeNanos` | When did it leave us? | When it is sent |

```mermaid
sequenceDiagram
    participant V as Vendor
    participant F as Feed handler
    participant E as Engine
    V->>F: tick 5 (LPBB)
    Note over F: receive time noted<br/>no room: waits in UnsentQuotes
    V->>F: tick 6 (LPAA)
    Note over F: waits too
    V->>F: tick 7 (LPBB)
    Note over F: replaces tick 5
    F->>E: quoteId 7, streamSequence 1
    F->>E: quoteId 6, streamSequence 2
    Note over E: quote ids go backwards,<br/>the stream sequence does not
```

## Worth understanding

- **Two numbers, two questions.** A jump in `quoteId` means nothing to the engine: the quote may have been replaced while it
  waited. A jump in `streamSequence` means a message we sent did not arrive.
- **The number is taken after the claim succeeds.** Taken before, every refused send would look like a lost message.
- **A waiting quote keeps its receive time.** So send time less receive time is all the time it spent in the feed handler,
  waiting included. Stamping it again on a resend would hide exactly the delay worth seeing.
- **Receive time is when we read the tick,** not when it reached the machine. Time spent in Aeron's buffer falls between the
  vendor's time and ours.
- **Monotonic clocks.** `System.nanoTime` never jumps, but its zero is arbitrary. In practice processes on one machine share
  it; Java does not promise that. Two machines never do: there only differences between times from the same machine count.
- **Changing an SBE schema.** New fields go at the end of the block with `sinceVersion`, so a reader of version 0 skips them
  by the block length. The other way round we refuse: a version 0 message is too short, as it cannot say where it is from.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Times on every quote | Any reader can measure latency with no second stream to match up | 30 more bytes per quote, two clock reads of about 8 ns |
| Aeron's session id as the vendor session | Nothing to add to the vendor's format | A vendor that restarts its sequence without reconnecting keeps the same id |
| Version 0 is rejected | No half-known quotes | Feed handler and engines must be released together |
| Vendor address from arguments | The feed handler knows nothing of the simulator | The process will not start without them |

## A first look

Simulator at 20,000 msg/s, feed handler and a throwaway subscriber as three processes on an unpinned M4 Max, over UDP on
loopback. 98,165 quotes, no break in the stream sequence. An indication, not a benchmark: that is Feature 16.

| | p50 | p99 |
|---|---|---|
| Vendor send → feed handler reads it | 29 µs | 86 µs |
| Inside the feed handler | 0.25 µs | 1.7 µs |
| Feed handler send → subscriber reads it | 20 µs | 70 µs |

Our own code is about 1% of the trip. The rest is the network stack, the media drivers and threads waking up.

## Known gaps

- The engine decodes the new fields but does not use them yet. It still knows a feed by its position in the subscriptions.
  Feature 14 reads the times.
- `CompositeBook` names a price by feed, LP and quote id, without the vendor session.
- The internal channel is fixed, so two feed handlers cannot yet run on one machine.

## Check your understanding

1. A quote arrives with `quoteId` 90 after one with 95. Is anything wrong? And if `streamSequence` goes from 90 to 95?
2. Why is the receive time read before we check that the message is complete?
3. The engine runs on another host and subtracts `sendTimeNanos` from its own clock. What does the answer mean?
4. Why was adding these fields at the front of the message not an option?
