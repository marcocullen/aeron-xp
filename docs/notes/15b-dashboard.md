# 15b: The dashboard

## What changed

A web page shows the pipeline live: what flows, what is refused, and where the time goes. It reads the messages the
observation service sends once a second ([OBSERVATION.md](../OBSERVATION.md), section 4). The service also serves the page,
so there is nothing else to run:

```bash
./gradlew vendorSim --args=20000   # each in a terminal of its own
./gradlew feedHandler
./gradlew pricingEngine
./gradlew clientSim
./gradlew observation              # then open http://localhost:8080
```

To see it without the rest, there is a stand-in with made-up numbers. It needs only Node.

```bash
node dashboard/mock-server.mjs                # http://localhost:8090, faults on http://localhost:8090/mock
node dashboard/mock-server.mjs --fault=stall  # start with a fault; --uptime=0 starts as if the processes were new
node --test dashboard/test/model.test.mjs
```

To point the mock's page at the real service: `http://localhost:8090/?events=http://localhost:8080/events`.

## What each view tells you

| View | Question | How to read it |
|---|---|---|
| Status, top left | Is this page current? | Anything but "Live" means the rest of the page is the past. It fades to grey |
| Pipeline | Is it flowing, and what is lost on the way? | The big numbers are messages a second. Inside each process, a triangle marks trouble happening now; a bold total, trouble at some time |
| Where the time goes | Which stage costs most? | Three dots a stage: p50, p99, p99.9. A long line means an uneven stage, not just a slow one |
| Distribution | What shape is it? | Width is latency on a log scale, height is samples |
| History | Was it always like this? | A column a second. A spike that the last ten seconds have forgotten is still here |
| All the numbers | What exactly? | Everything in the charts as figures, with the tail since start |

```mermaid
flowchart LR
    S["observation service<br/>one message a second"] -->|"server-sent events"| T["stream.js<br/>reconnects"]
    T --> M["model.js<br/>rates, restarts, gaps,<br/>5 minutes of history"]
    M --> A["app.js<br/>words and tables"]
    M --> C["charts.js<br/>ECharts"]
```

## Worth understanding

- **The scale is logarithmic.** A network hop is tens of microseconds and our own stages are tens of nanoseconds. On a linear
  scale all of our own code would be one pixel. The price: equal distances are equal *ratios*, so the lines do not add up.
- **Percentiles do not add up either.** The p99 of the stages does not sum to the p99 of the whole, because the slow ticks of
  one stage are not the slow ticks of another.
- **A tail needs samples.** p99.999 of 100,000 samples is one sample: luck. We fade a percentile with fewer than 100 samples
  beyond it. For p99.999 that takes 10 million, about eight minutes at 20,000 a second.
- **The clock has steps.** It moves about 42 ns at a time, so a 35 ns stage reads as 0 or 42 and its percentiles jump between
  the two. Over many samples the mean still comes out right. The page says so when you pick such a stage.
- **Unknown is not zero.** A silent process shows dashes and a "no data" band. A zero would say "no traffic", which is another
  fault with another cure.
- **A rate is a difference.** The counters are totals. We divide by the time between when the process was *heard*, not between
  messages, or a late report would look like a dip and then a burst. A total that goes down means a restart.
- **Lost records flatter.** They are lost when the process is busiest, so the slowest ticks are the likeliest to be missing.

## Why ECharts

A static page with one vendored library file (ECharts 5.6.0, Apache 2.0). No Node server, no build step, no internet.

| Choice | Gain | Cost |
|---|---|---|
| ECharts | Log histogram, heatmap, dots, tooltips from one library | A 1 MB file in the repo |
| Not uPlot | | It is far smaller and faster, but draws lines over time; we would draw the rest by hand |
| Not Grafana | | Very good at history and alerts, but two more servers to run, and Docker on this Mac |
| Vendored, not a CDN link | Works offline, and never changes under us | We update it by hand |
| History kept in the page | Nothing to store or run | A reload starts again |
| Plain modules, no framework | Nothing to install or build | We update the page elements ourselves |

## What we saw

The five processes natively, 20,000 ticks a second, on an unpinned laptop. An indication, not a benchmark.

- 20,000 quotes a second in, 17,400 client quotes out: conflation, not loss.
- Tick to quote: p50 30 µs, p99 86 µs. The chart shows at a glance that nearly all of it is the hop between our processes.
- Engine killed: its card, its stages and a band in the history said so, and the feed handler reported nobody to send to.
- Service killed: the page went grey, reconnected by itself, and marked the gap.

## Known gaps

- The distribution covers the last second or ten. The message has no buckets since start.
- The vendor and the clients do not report. Their numbers are what our own processes received and sent.
- Two engines or feed handlers get a card each and their own stages, but no view merges their latencies: percentiles cannot
  be averaged. The service would have to merge the histograms.
- A process that restarts and passes its old totals within a second would not be noticed.

## Check your understanding

1. Tick to quote has a p50 of 30 µs. The stages inside the engine add up to about 1 µs. Where is the rest?
2. p99.9 jumps for one second and p50 does not move. What kind of fault is that, and which view shows the stage to blame?
3. Why does the page show a dash and not 0/s when the engine goes silent?
4. The engine receives 20,000 quotes a second and sends 15,000. Is anything lost?
5. The feed handler has lost 1,000 timing records. Are the true latencies better or worse than those shown?
