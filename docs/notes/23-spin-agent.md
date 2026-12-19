# 23: Spinning only our own thread, measured on Linux

> Background, not a setting. These runs tried `SPIN_AGENT=1`: our own thread spins and the Media Driver's thread backs off.
> The setting was not merged. [Note 24](24-six-spinning-threads.md) lets both spin, and **nothing here measures that**.

## The runs

A 9800X3D: 8 physical cores, 16 hardware threads, where `n` and `n + 8` are the two halves of one core. Docker, one vendor, 4
pairs, before tiered pricing (#22). `llama-server` ran throughout, at 100 to 120% of one hardware thread. Vendor and engine
spun. In the bridge runs the feed handler did not, judging by its processor use; in the host network runs it may have.

Engine tick-to-quote, p50 / p99 / p99.9:

| Rate | Setting | Bridge | Host network |
|---|---|---|---|
| 20k | off | 60 / 149 / 227 µs | |
| 20k | spin | 32 / 105 / ~260 µs | |
| 100k | off | 54 / 151 µs / 1.1 ms | 55 / 130 / 170–230 µs |
| 100k | spin | 31 / 105 / ~600 µs | 30 / 100 µs / 0.17–1.1 ms |

At 1M, p50 and the range of p99 over one-second windows:

| Setting | Bridge | Host network |
|---|---|---|
| off | 49 µs, 0.12–0.23 ms, two windows over 2 ms | 50 µs, 0.12–0.57 ms, one window of 4.3 ms |
| spin | 40 µs, 1.1–1.7 ms, three windows of 12–35 ms | 46 µs, 1.2–3.4 ms, two windows of 12–15 ms |

Processor use, in % of one hardware thread, vendor / engine / feed handler, on the bridge:

| Rate | Off | Spin |
|---|---|---|
| 20k | 26 / 43 / 53 | 133 / 137 / 59 |
| 100k | 36 / 54 / 65 | 158 / 149 / 79 |
| 1M | 84–89 / 90 / 114 | 202 / 186 / 145 |

## What they show

- **At 20k and 100k, spinning our thread nearly halves p50** and cuts p99 by about 30%.
- **At 1M it makes the tail worse.** The cause is not known.
- **The network mode hardly changes p50 or p99.** At 100k the host network had a better p99.9 with the setting off. The slow windows
  at 1M come with either, so the bridge does not cause them.
- **Pinning at 100k took p50 from about 30 to 6 µs, but made the far tail worse,** with windows whose p99 was 2 to 9 ms.

## What they do not show

- Anything about `LOW_LATENCY=1`. The one row recorded for it had a p50 above its p99, so it is left out.
- Why the tail is slow. `llama-server` was never stopped, so it remains a suspect.
- The gain from one physical core for each hot thread. A container's `cpuset` covers all its threads, and the engine's two hot
  threads were seen on the two halves of one core.

## For the next runs

1. Stop `llama-server`.
2. Use `./run.sh`, without containers: then there is no virtual network, as with Docker's host mode.
3. Compare `LOW_LATENCY=1` with the default at 20k, 100k and 200k.
4. Then pin each of the six spinning threads to its own physical core.

## Check your understanding

1. Why can pinning improve the median and make the tail worse?
2. The slow windows came with both network modes. What does that rule out, and what not?
3. Why is a p50 above the p99 a sign of a mistake in the record, and not of a strange system?
