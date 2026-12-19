# 23: Spin the agent only

## What changed

`SPIN_AGENT=1` is the middle ground between the two knobs. The agent thread busy-spins, but the Media Driver stays
`SHARED`, so a process takes one core instead of four. `LOW_LATENCY=1` subsumes it; `SPIN_AGENT` alone leaves the driver,
the feed handler and everything else exactly as they are when off.

```bash
# vendor and engine spin, feed handler backs off, all drivers shared
SPIN_AGENT=1 TICKS_PER_SECOND=100000 docker compose -f docker-compose-topology.yml up -d
```

| | Off | `SPIN_AGENT=1` | `LOW_LATENCY=1` |
|---|---|---|---|
| Agent thread | backs off, then sleeps | busy spin | busy spin |
| Media Driver | `SHARED` | `SHARED` | `DEDICATED` (3 more spinning threads) |
| Cores per process | ~0.5 | 1 | 4 |
| Bounds checks | on | on | off |

## What we saw

The docker topology on a 9800X3D, unpinned, hyper-threading on, five containers, one vendor. Engine tick-to-quote,
p50 / p99 / p99.9, steady state:

| Rate | Off | `SPIN_AGENT=1` | `LOW_LATENCY=1` |
|---|---|---|---|
| 20k | 60 / 149 / 227 µs | **32 / 105 / ~260 µs** | 3.4 / 2.9 / 3.0 ms |
| 100k | 54 / 151 / 1.1 ms | **31 / 105 / ~600 µs** | not measured |
| 1M | 49 / 122–230 µs¹ | 40 / 1.1–1.7 ms² | not measured |

¹ Re-measured twice under matched host conditions; eight one-second windows, six at or under 0.72 ms, two over 2 ms.
² Seven windows; three of them 12–35 ms, recurring over minutes. Median still better than off.

Conflation at 20k fell from 22% to about 10% when the agent spins. Vendor drops are a startup transient in every
configuration and flat afterwards. The feed handler is the same in all of them — p50 140–220 ns, p99 240–750 ns,
`lostRecords=0` — its backoff was never the problem, so spinning it is pure waste.

CPU per container (vendor / engine / feed handler):

| Rate | Off | `SPIN_AGENT=1` | `LOW_LATENCY=1` |
|---|---|---|---|
| 20k | 26 / 43 / 53% | 133 / 137 / 59% | ~400% each |
| 100k | 36 / 54 / 65% | 158 / 149 / 79% | ~400% each |
| 1M | 84–89 / 90 / 114% | 202 / 186 / 145% | ~400% each |

## Worth understanding

- **Fewer spinning threads gave a better tail.** Full `LOW_LATENCY` at 20k had a p99 of about 2.9 ms — twelve spinning
  threads on an unpinned host fight the scheduler. Spinning only the two agent threads gave a p99 of 105 µs. The tail is
  a property of how much you spin, not of spinning at all.
- **At saturation the order flips.** At 1M the engine is the bottleneck either way, and off keeps a tighter tail
  (p99 0.12–0.23 ms) than spinning (1.1–1.7 ms, plus the 12–35 ms windows). The engine heap is empty and collects
  nothing, so it is not GC. The host is interrupt-bound in both runs — about 2M packets a second through the veth
  bridges, 240–340k context switches a second — and the spinning vendor, at 203% CPU, is the suspected source of the
  bursts. That is unconfirmed: spinning the vendor alone, or the engine alone, has not been tried.
- **Inside the engine container with `SPIN_AGENT=1`,** the pricing thread sits at 99% in user space and the shared
  driver thread (`[sender,receiver,driver-conductor]`) at about half a core, most of it in the kernel's `receive0`. The
  spinning agent does not stop the driver from doing its share; it just means the two hot threads now compete for time
  instead of taking turns politely.
- **Conflation follows busyness.** A spinning agent keeps up with nearly every tick at 20k, so quotes stop arriving
  while a pair is already dirty. At 1M both configurations conflate about 44%: the engine simply cannot keep up, and no
  idle strategy changes that.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Spin the agent only | Halves p50, ~30% better p99, half the conflation below saturation | One whole core per spinning process, even when idle |
| Spin at 1M | Better median (40 vs 49 µs) | Worse tail: 1.1–1.7 ms p99 and recurring 10–35 ms windows |
| Keep the driver shared | One core, not four; the driver still polls the socket each time round | The driver sleeps between bursts, adding a wake-up per hop |

## Known gaps

- `LOW_LATENCY=1` was only measured at 20k in this comparison; the 100k and 1M on-columns are missing.
- The 12–35 ms windows at 1M are not attributed to a mechanism yet. Vendor-only or engine-only spinning would isolate it.
- Nothing is pinned to a core. On a busy host even two spinning threads can land on the same core as the driver.
- The per-second histogram windows are noisy; single-window extremes are not conclusions.

## Check your understanding

1. Why does `SPIN_AGENT=1` at 20k beat `LOW_LATENCY=1` at 20k on p99, while using a third of the cores?
2. At 1M the feed handler is identical in every configuration. What does that tell you about where to spend cores?
3. Conflation is 44% at 1M whatever the idle strategy. What would actually reduce it?