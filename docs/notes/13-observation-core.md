# 13: Observation core

## What changed

The feed handler and the engine now time every stage of every tick, live, without waiting for anything. Their consoles
print one line a second, and the numbers of all stages go to the [observation service](15-observation-service.md).
The contract is in [OBSERVATION.md](../OBSERVATION.md).

```bash
./gradlew feedHandler    # the fifth argument is the address of the observation service, which need not be running
feed.total: count=20000 p50=292ns p99=1083ns p99.9=3417ns lostRecords=0
```

```mermaid
flowchart LR
    subgraph C["critical thread"]
        A["read the clock<br/>at each stage boundary"] --> B["ObservationRing<br/>tryClaim, 5 longs, commit"]
        B -.->|"full"| L["count it as lost,<br/>carry on"]
    end
    subgraph O["observer thread, ObserverAgent"]
        D["subtract"] --> H["one HdrHistogram<br/>per stage"]
        H -->|"once a second"| R["ProcessReport<br/>then start from empty"]
    end
    B --> D
    R -->|"Aeron, stream 3001"| S["observation service"]
    R -.->|"nobody there"| X["that second is dropped"]
```

`Observations.launch(...)` starts all of this in one call, whatever the process.

## Worth understanding

- **The critical thread only writes down times.** One record is five plain numbers in memory we already own: no lock, no
  allocation, no system call. Subtracting, finding the right histogram slot and sending are all somebody else's work.
- **Full means drop, never wait.** Waiting would make the measuring change the thing measured. But records are lost when
  the process is busiest, so the worst times go missing first. That is why the lost count travels with the numbers.
- **The ring holds about 20,000 records.** That is one second of ticks in the feed handler and half a second in the engine,
  which writes two records per tick. The observer thread sleeps at most a millisecond at a time, so it is normally nearly
  empty. The space is for when the operating system takes that thread away. Since Feature 22 the ring is eight times as large: see
  [22](22-tiers-end-to-end.md).
- **A histogram, not a list.** HdrHistogram counts values in slots whose width grows with the value, so each is right to one
  part in a thousand. It is the same size after a thousand ticks or a billion, and two can be added together exactly.
- **The send time on the wire did not move.** It is read just before encoding, because it has to be inside the message. The
  observer's `sent` is read after the commit. So `feed.total` is longer than send time less receive time, by the encoding.
- **Only a straight run is timed.** A quote that had to wait for a subscriber has no meaningful stages, and a withdrawal we
  made from a bad tick did not pass them all. So `feed.total` can count fewer than `received`.
- **No observer, no extra clock reads.** With `NONE` the feed handler reads the clock twice per tick as before, and with an
  observer five times.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Agrona's `OneToOneRingBuffer` | Made for one writer and one reader, with a type on each record | A second reader would need another ring |
| Drop when full | Observing can never stop pricing | The numbers flatter us when it happens, so the count must be shown |
| Histograms made in the process, not in the service | A few KB a second on the network instead of every record | The service can only show what a histogram keeps: no single slow tick to look at |
| Values above one minute count as one minute, negative ones as 0 | Recording never throws | A price that waited ten minutes for a client shows as one minute |
| Send once and forget | Nothing queues up for a service that is away | What happened while it was away is gone |
| The observer thread sleeps when idle | It leaves the cores to the critical thread | It can be a millisecond late, which the ring absorbs |

## What it costs

20,000 ticks a second, one subscriber, unpinned M4 Max, 30 seconds each after a 10 second warm-up, two runs of each. Both
columns are send time less receive time as it is on the wire, so they compare the same thing. An indication, not a
benchmark: that is Feature 16.

| | Without observation | With |
|---|---|---|
| p50 | 250 and 209 ns | 250 and 250 ns |
| Mean | 272 and 225 ns | 261 and 268 ns |
| p99 | 0.96 and 0.71 µs | 0.96 and 1.00 µs |

The difference is no larger than the difference between two runs of the same thing. This does not include writing the record
itself, which comes after the send time.

What the observer reports as `feed.total`, with encoding and commit, is p50 292 ns, p99 2.0 µs and p99.9 6.3 µs over 670,000
ticks, with nothing lost. With an engine, a client and the service on the same machine the p50 was 458 ns: five processes
with a Media Driver each compete for the cores.

## Known gaps

- The clock on an M4 Max moves in steps of about 42 ns. `feed.cleanse` is therefore mostly 0, 42 or 83: believe its mean, not
  its percentiles.
- The time spent writing the record belongs to no stage. It delays the next tick, and shows up there as `feed.vendor-hop`.
- The observer thread allocates a little once a second, in the same heap as the critical thread. It adds to the garbage
  that one day causes a collection.
- The last part of a second is not sent when a process stops.
- With nobody subscribed to its quotes, the feed handler sends nothing, so all its stages stay at 0.

## Check your understanding

1. The ring is full and 500 records are lost. Is the p99 you see now too high or too low, and why?
2. Why does the critical thread write five times instead of four differences?
3. `feed.map`, `feed.cleanse` and `feed.publish` each have a p99. Why do these not add up to the p99 of `feed.total`?
4. Somebody suggests waiting "just a microsecond" when the ring is full. What would you answer?
