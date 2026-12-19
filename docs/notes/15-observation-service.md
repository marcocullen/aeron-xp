# 15: Observation service

## What changed

A process of its own hears from every other process once a second, puts their histograms together and serves the result over
HTTP. It is the only place that sees the whole pipeline.

```bash
./gradlew observation                    # or --args="<observationChannel> <httpPort> <staticDir>"
curl localhost:8082/snapshot
curl -N localhost:8082/events            # one a second, until you stop it
```

```mermaid
flowchart LR
    F["feed-handler-1"] -->|"ProcessReport"| A
    E["engine-1"] -->|"ProcessReport"| A
    subgraph S["observation service"]
        A["ObservationServiceAgent<br/>one thread"] --> H["ProcessHistories<br/>last 10 reports,<br/>sum since start"]
        H -->|"once a second"| L["LatestSnapshot"]
        L --> W1["browser 1's thread"]
        L --> W2["browser 2's thread"]
    end
```

## Worth understanding

- **Add histograms, never average percentiles.** 99 quotes of 100 ns in one second and a single one of 2,000 ns in the next:
  the average of the two p99s is 1,050 ns. The p99 of the 100 quotes is 100 ns. A test holds us to this.
- **The last ten seconds are ten reports, added up again each time.** Taking the oldest away from a running sum would be
  cheaper, but then the maximum could never come down.
- **A restart is recognised by a run id.** Each process picks a random one when it starts. With a new one, everything the
  service knows about that process begins again, as the process's own counters do. A late report from the run before it is
  ignored.
- **Silence empties the windows.** After two seconds without a report `lastSecond` is empty, and `lastTenSeconds` drains.
  Otherwise a dead process would show its last good second for ever. `sinceStart` stays.
- **A slow browser misses snapshots.** Each has a virtual thread, which takes the newest one when it is ready for it. This is
  the conflation of the engine again: nobody needs a one second old picture of the last second.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| The JDK's own web server | No framework, no dependency | Plain HTTP/1.1, no encryption, meant for a trusted network |
| JSON written by hand | No library for one fixed shape | A test must compare it with `dashboard/sample-snapshot.json`, and does |
| Reports over Aeron, in SBE | One transport and one format for everything | A report is larger than a packet, so it must be put together again |

## What we saw

Vendor, feed handler, engine, client and service natively, 20,000 ticks a second:

- Every stage showed 20,000 samples a second, or 17,400 for those that happen per price. Nothing lost.
- Tick to quote: p50 31 µs, p99 90 µs. Nearly all of it is `engine.hop`, from one process to the other.
- The feed handler restarted: its counts began again and the engine's carried on. The service restarted: both processes were
  back within seconds, and neither had noticed.

## Known gaps

- "Since start" is since the service first heard of a process. If the service restarts, it begins again, while the counters
  and lost records do not.
- The service and the processes each count their own seconds. If two of those fall together, a snapshot may now and then hold
  no new report, and the next one two. A rate worked out from two counters then shows 0 and then double.
- The reports of two processes are from slightly different moments, so their counters never match exactly.
- A process that is gone for good stays in the list until the service restarts.
- Two processes with the same name: the one that started last wins, and the other is ignored.
- The web server listens on all addresses, as a container needs. It only reads, but anybody on the network can look.

## Check your understanding

1. Why can the service not work out the p99 of the last ten seconds from ten p99s, however many decimals they have?
2. The feed handler restarts with the same name. What would `sinceStart` show if there were no run id?
3. A laptop goes to sleep with the dashboard open. What happens to the other browsers, and what does it see when it wakes up?
4. `feed.total` counts 20,000 a second, but `total.tick-to-quote` only 17,400. Where did the others go?
