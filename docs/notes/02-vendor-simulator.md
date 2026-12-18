# 02: The simulated vendor feed

## What changed

`vendor-schema.xml` (the external format), a price model and ladder builder, `VendorSimAgent`, and `VendorSimMain`.

```bash
./gradlew vendorSim --args=10000    # messages per second; Ctrl-C to stop
```

## Worth understanding

- **An `Agent` does a little and returns.** `doWork()` sends at most one tick. The `AgentRunner` owns the loop, and the
  idle strategy decides what to do when there was no work.
- **It never waits.** A failed `offer` is counted and dropped. The sequence number is still used, so a receiver sees a gap.
- **Counters live off-heap.** An `AtomicCounter` can be read safely by another thread. In a Media Driver they are in a
  shared file that other processes can read; here they are in the process's own memory.
- **Time is injected.** The agent takes a `NanoClock`, so the rate limit is tested without sleeping.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A separate vendor schema | The mapping problem is real, and vendor changes stay at the edge | Two schemas and a translation |
| `offer`, encoding into our own buffer first | Simple | One copy; `tryClaim` would encode straight into the log |
| Fixed-rate sending | Predictable | Real feeds are bursty; the benchmark will need bursts |

## Check your understanding

1. Why is the next send time advanced from the previous slot rather than from "now"? What does that do after a long pause?
2. The sequence advances even when a tick is dropped. What would go wrong if it did not?
3. `Publication.CLOSED` is counted as just another drop here. Is that right?
