# 09: The runnable engine

## What changed

A vendor's tick now becomes a quote that a client can read. `PricingMain` runs the engine as its own process, and
`ClientSimMain` is a small client that prints what it gets. Between them is a new message, `ClientQuote`.

```bash
./gradlew feedHandler      # each in its own terminal, no arguments needed
./gradlew pricingEngine
./gradlew clientSim
./gradlew vendorSim --args=20000
```

```mermaid
flowchart LR
    F["Feed handler"] -->|"VendorQuote<br/>stream 2001"| L
    subgraph E["PricingMain, one thread: PricingAgent"]
        L["LatestQuotes<br/>DirtyPairs"] -->|"one pair"| A["Aggregator"]
        A -->|"CompositeBook"| P["Pricer<br/>leaves out bad bands"]
        P -->|"ClientQuote"| Q["QuotePublisher<br/>tryClaim"]
        Q -.->|"refused:<br/>the pair stays dirty"| L
    end
    Q -->|"ClientQuote<br/>stream 2101"| C["ClientSimMain"]
```

`BookHandler` is gone. It would have hidden pricing and publishing in one call, and we want to time them apart. The agent now
calls the three steps itself, and `PricingSteps` holds them.

## The message

| Field | Answers |
|---|---|
| `sequence` | Where is it in what this instance sent? A jump means a client quote was lost |
| `sendTimeNanos` | When did it leave the engine? |
| `newestReceiveTimeNanos` | When did the feed handler read the newest tick behind it? |
| `pairId` | Which pair? |
| `bands` | Volume, bid and ask, for the whole of that size. None at all means stop trading |

## Worth understanding

- **A crossed band is never shown.** It means one source bids at least what another asks. A client could buy from us and
  sell back to us at once, and keep the difference. The band is left out and counted as `bandsCrossed`. Bid equal to ask
  counts too.
- **An empty quote is still a quote.** If we sent nothing, the client would go on trading on our last price. Silence looks
  the same as a quiet market.
- **No client means refused, and refused means dirty.** Aeron turns every quote away while nobody is subscribed. The pairs
  stay in the queue, so the first client gets the latest price of each pair at once. No extra code was needed.
- **Refused work counts as no work.** `doWork` returns 0 when a quote is refused and nothing was read, so the thread may
  rest. With a pair that cannot be sent, it wakes about once a millisecond to try again.
- **The sequence number is taken after the claim.** The same rule as in [08](08-identity-and-time.md): a refused quote leaves
  no hole.
- **A slow client does not slow the others.** With multi-destination cast, Aeron by default goes at the pace of the fastest
  subscriber. A client that cannot keep up may lose messages. It would see the jump in `sequence`.
- **Why schema version 2.** Both messages share one schema, so they share its version. `ClientQuote` is marked
  `sinceVersion="2"`. Not one byte of `VendorQuote`'s body changed, so a version 1 feed handler and a version 2 engine
  understand each other. A version 1 reader that meets a `ClientQuote` sees an unknown template and drops it.

## What we saw

20,000 ticks a second for two minutes. Four processes on an unpinned M4 Max, over UDP on loopback.

| | Count |
|---|---|
| Quotes the feed handler published | 2,397,903 |
| Quotes the engine read | 2,397,903 |
| Folded into a later price (`conflated`) | 428,569, or 18% |
| Client quotes sent | 1,969,334 |
| Client quotes the client read | 1,969,334 |
| Refused, malformed, or missed by the feed handler | 0 |
| Bands left out because they were crossed | 160,911, or 2.0% |
| Client quotes with no band at all | 0 |

So nothing was lost, and 2,397,903 less 428,569 is exactly the number sent.

**Why are 2% of bands crossed, with a healthy feed?** Because of how the simulator works. All its LPs follow one random
walk, and each quotes a later step of it. For EURUSD two steps can move the mid by 4 points or more, and the smallest band
is only 4 points wide. So an older quote from one LP crosses a newer one from another. The odds of that, worked out for the
four pairs, come to 8.2% of the smallest bands. We measured 8.2%. The larger bands are too wide to cross. So this is a property
of the simulator, not of a real market.

**A late client.** The vendor ran for ten seconds with nobody listening. The engine folded 197,298 quotes into four
waiting pairs. Then the vendor stopped, and the engine used about 1% of a core while it waited. A client joined and got
exactly four quotes, one per pair.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| The agent calls each step, no `BookHandler` | Each step can be timed and replaced | The agent knows about pricing and publishing |
| A crossed band is left out, not repaired | Never a price we cannot stand behind | The client has no price for that size until the next quote |
| Left out bands are counted only for quotes that were sent | The count can be compared with the quotes sent | The agent counts, not the pricer. A crossed book that nobody receives is not seen |
| `tryClaim`, straight into Aeron's log | No copy | The message must fit in one packet. Ten bands are 279 bytes |
| Both messages in one schema | One generator, one header | A change to either moves the version of both |
| The client sim prints on the thread that reads | Very small | It can fall behind. It is a tool for looking, not for measuring |

## Known gaps

- Only the first client is sent every pair at once. A second one gets a pair when it next changes. The same goes for a
  client that leaves and comes back within a few seconds, before Aeron has noticed. Feature 11 adds snapshots.
- Nothing tells a client that the engine has died. It must treat silence as "stop" after a while, so we will need a
  heartbeat.
- A source that went silent still counts, and a spike reaches the client. That is Feature 7.
- The engine does not check `streamSequence`, so it would not notice a lost quote. We compared totals by hand.
- `PricingMain` takes one internal channel, so it reads one feed handler. The agent can already read several.
- No margin, no client tiers, no throttle. That is Feature 10.

## Check your understanding

1. Every source withdraws EURUSD. Why is it dangerous to send nothing?
2. A quote is refused, and a newer tick arrives before the pair's next turn. Which price goes out, and what does the client
   see in `sequence`?
3. The 5M band is crossed and the 1M band is not. What does the client get, and how does it know that 5M is gone?
4. `VendorQuote` did not change, but its header now says version 2. Why does an older engine still read it?
