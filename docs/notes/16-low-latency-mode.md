# 16: Low latency mode

> Since [24](24-six-spinning-threads.md), the Media Driver keeps one shared thread and that one spins: 6 spinning threads, not
> 12. This note, its figures included, describes the mode as it was first built.

## What changed

`LOW_LATENCY=1` stops every thread on a price's path from sleeping. It is off by default, so everything still fits on a
laptop. `LowLatency` holds all the settings, which are those of Aeron's own `low-latency.properties`.

```bash
LOW_LATENCY=1 ./run.sh
LOW_LATENCY=1 TICKS_PER_SECOND=20000 docker compose -f docker-compose-topology.yml up --build
```

On a Linux host, first allow the larger socket buffers. Without it Aeron warns, and goes on with smaller ones:

```bash
sudo sysctl -w net.core.rmem_max=2097152 net.core.wmem_max=2097152
```

| | Off | On |
|---|---|---|
| Media Driver | `SHARED`, one thread | `DEDICATED`: conductor, sender, receiver |
| Sender and receiver when idle | back off, then sleep | no-op: go round again at once |
| Conductor when idle | backs off, then sleeps | busy spin |
| Our critical thread when idle | backs off, then sleeps | busy spin |
| Socket buffers, initial window | defaults | 2 MB |
| Log buffers | filled in as used | allocated and touched up front |
| Agrona bounds checks | on | off |

It applies to the vendor, the feed handler and the engine. The client and the observation service are not on the path.

## What we saw

20,000 ticks a second on an unpinned M4 Max, last ten seconds. The native runs were done twice, in both orders, and agreed
to within a few percent up to p99.9.

| Tick to quote | p50 | p99 | p99.9 |
|---|---|---|---|
| Native, off | 30 µs | 86 µs | 123 µs |
| Native, on | 19 µs | 33 µs | 47 µs |
| Docker, off | 104 µs | 248 µs | 273 µs |
| Docker, on | 5.4 µs | 9.3 µs | 43 µs |

## Worth understanding

- **Sleeping was the cost.** Ticks are 50 µs apart. That is long enough for a thread to doze off, and each hop has three that
  can: the sending driver, the receiving driver and ours. Waking one takes microseconds.
- **The tail gains most.** A sleeping thread sometimes wakes late, so p99 fell further than p50.
- **No-op against busy spin.** Busy spin tells the processor that it is waiting, with a pause instruction. The sender and
  receiver make a system call each time round, so they need no extra pause.
- **Docker became faster than native.** The containers run on Linux, and its loopback is much quicker than that of macOS. It
  was only slower before because waking a thread inside a virtual machine costs so much. So with this mode on, Docker's p50
  and p99 mean something even on a Mac. The far tail is still the virtual machine's.
- **Less conflation.** The engine keeps up with nearly every tick, so almost none are folded together. Conflation follows
  from being busy or asleep, not from a setting.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Never sleep | Two to ten times lower p99 | 12 threads that use a whole core each, also when nothing happens |
| A driver per process | Each process stands for a host | Three spinning threads each. One shared driver would need only three in all |
| Bounds checks off | Fewer instructions | A bug reads the wrong memory instead of throwing. Our codecs check lengths first |

## Known gaps

- No thread is pinned to a core, so the system may still move one or put two on the same core. With fewer cores than
  spinning threads, expect a worse tail than with the mode off.
- The maximum did not improve, and was often higher. One run is too short to say why.

## Check your understanding

1. Why does sleeping hurt more at 20,000 ticks a second than it would at 2,000,000?
2. A machine has 8 cores. Which of the 12 threads would you let sleep first, and why?
3. Why must the bounds checks be turned off on the command line, and not in `LowLatency`?
