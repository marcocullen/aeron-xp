# 24: Six spinning threads, not twelve

## What changed

`LOW_LATENCY=1` still means that no thread on a price's path sleeps, but each Media Driver now has one thread instead of three.

| Each of vendor, feed handler, engine | Off | `LOW_LATENCY=1`, before | `LOW_LATENCY=1`, now |
|---|---|---|---|
| Media Driver | 1 thread, backs off | 3 threads, spin | 1 thread, spins |
| Our critical thread | backs off | spins | spins |
| Spinning threads, all three processes | 0 | 12 | **6** |

Larger socket buffers, log buffers touched up front and no bounds checks stay as they were in [note 16](16-low-latency-mode.md).

```bash
LOW_LATENCY=1 ./run.sh
```

## Why

A spinning thread helps only while it has a core to itself. With twelve on a machine that cannot spare twelve cores, the
system takes turns between them, and a thread that has lost its core waits for milliseconds, far longer than waking up
would have taken. That is the likely reason why the old mode did worse than the default on an 8 core machine; the measurements
still have to show it.

Aeron's three driver threads pay off when one driver carries many streams at high rates. Each of ours carries only a few.

## Worth understanding

- **What the driver's one thread does.** Conductor, sender and receiver take turns in one loop. A packet that arrives while
  it is sending waits for that turn to end: far less than a lost core costs, but more than nothing.
- **Both threads of a process are on the path.** A quote goes through the driver's thread and ours, so letting either one sleep
  adds a wake-up to every hop. That is why both spin, or neither.
- **One mode, not a choice of several.** Settings in between, such as spinning only our own thread, have to be explained and
  measured each time. This one can replace them.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| One driver thread | Half the spinning threads, so it fits an 8 core machine | Sending and receiving share a thread, which may limit the highest rates |
| Driver spins too | No wake-up on any hop | One more busy core for each process than spinning only our own |

## Known gaps

- **Not measured yet.** It will be, on Linux, against the default, at 20,000, 100,000 and 200,000 ticks a second.
- On 8 cores, six spinning threads leave two for the system, the client, the observation service and the control service. That
  may be too few. If so, let the vendor back off first: it is only the simulator.
- No thread is pinned. With only two hot threads in each process, pinning becomes practical: one physical core for each, and
  never the two halves of one core.

## Check your understanding

1. Why can twelve spinning threads be slower than none?
2. Why is it not enough to spin only our own thread?
3. At what point would you give the driver its three threads back, and what would you measure to know?
