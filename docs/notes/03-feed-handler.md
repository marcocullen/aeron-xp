# 03: The feed handler

> Since [06](06-cleanse-phase.md), a tick we cannot use is published as a withdrawal, a quote that cannot be sent is kept
> and sent later, and the mapper no longer needs its scratch arrays.

## What changed

`FeedHandlerAgent` reads the vendor stream, `VendorMapper` translates each tick into our `VendorQuote`, and it is
published on a dynamic multi-destination cast channel. `VendorQuoteCodec.decode` now returns a reason instead of throwing.

```bash
./gradlew vendorSim --args=10000   # one terminal
./gradlew feedHandler              # another; prints its counters every second
```

Until something subscribes to the output (Feature 4), every good quote is counted as `notConnected`.

## Worth understanding

- **`tryClaim` against `offer`.** `offer` copies a finished message into the log. `tryClaim` reserves the space first, so
  the encoder writes straight into the log. The length must be known up front, and the claim must be committed: an
  abandoned one blocks the stream until Aeron times it out.
- **A symbol as a `long`.** Six ASCII bytes fit in 48 bits, so the lookup builds no `String` and boxes nothing.
- **Rescaling.** `mantissa x 10^(8 + exponent)`. A negative shift would round, and a large mantissa would overflow
  silently, so both are rejected. The overflow test divides `Long.MAX_VALUE` by the factor before multiplying.
- **Gaps and resets.** A sequence that jumps forward means ticks were lost. One that goes back means the vendor started a
  new session. A tick we reject is not a gap: it arrived.
- **Not throwing on bad input takes checks.** A truncated message would read past its end, and an unknown enum byte makes
  the generated decoder throw. Both are checked before the decoder sees them.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Drop when the publication will not take a quote | The feed handler never falls behind the vendor | Consumers miss that quote and wait for the next |
| Ids fixed in code (`PairRegistry`, `LpRegistry`) | Simple, no lookup service | A new pair needs a release, and every process must agree |
| Reject the whole tick for one bad band | No half ladders | Good bands are thrown away with the bad one |
| Scratch arrays in the mapper | A rejected tick leaves the target untouched | One extra copy per tick |

## Check your understanding

1. Why is there no `FragmentAssembler`, and what would make one necessary?
2. The sequence is tracked before the tick is mapped. What would `ticksMissed` show if it were the other way round?
3. `Publication.CLOSED` is counted as `notConnected`. Is that right?
4. Why does the publisher not retry on back-pressure, when `ADMIN_ACTION` gets one retry?
