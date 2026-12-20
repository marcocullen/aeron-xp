# 22: Run it all together

## What changed

The tiers, the busy market, the config path and the control panel now run as one pipeline, natively and in Docker.

```bash
./run.sh                        # 200,000 ticks a second, 28 pairs. Opens both pages
./run.sh 20000                  # fewer ticks
./gradlew control               # the control service alone
docker compose -f docker-compose-topology.yml up --build     # after ./gradlew shadowJar
```

| Page | Address | If the port is taken |
|---|---|---|
| Dashboard | http://localhost:8082 | `DASHBOARD_PORT` |
| Control panel | http://localhost:8081/control/ | `CONTROL_PORT` |

```mermaid
flowchart LR
    V["vendor<br/>200,000/s"] --> F["feed handler"] -->|"200,000/s"| E["engine"]
    D["control service"] -->|"settings"| E
    E -->|"a stream per tier<br/>about 10,600/s"| C["client"]
    E -->|"the same, and House"| D
    P["control panel"] <--> D
    F -.-> O["observation"]
    E -.-> O
```

- `PricingMain` reads its settings from `ConfigPath`.
- `ClientSimMain` is a client of every tier, or of those it is told, such as `1,4`. It prints each tier's rate and its price of EURUSD.
- What the desk sets is kept in `state/control`, which git ignores and a rebuild does not touch. In Docker it is a volume.
- The engine's card on the dashboard has a row per tier, and says how many ticks go into one client quote.
- `readBoundReached` counts how often the engine priced a pair when there was perhaps more to read.
- A breakout sent in the turn that first sees the move now counts in tick-to-quote.

## Worth understanding

- **The rate is set by the throttle, not by the market.** 28 pairs, each with a price every 5, 10, 25 and 100 ms, make 5,600,
  2,800, 1,120 and 280 a second, whatever the vendor does.
- **A breakout does not add a whole quote.** The interval starts again after it, so the next ordinary price comes later. Platinum
  had 1,581 breakouts a second and only 737 more quotes.
- **After a jump everyone hears "stop" at once, and the new price in turn.** One LP moves first, so the book is crossed for a
  moment, and a band that disappears is withdrawn from all tiers immediately. The new price then waits at least for each tier's
  floor: 1, 2, 5 and 20 ms.
- **Held is not slow, but a breakout is the exception.** With 200,000 ticks a second nearly every price has held something, so
  tick-to-quote had 114 samples a second left, and none of the breakouts that followed a hold. Now it has 1,590. Those are the prices for which speed
  matters most. If a breakout goes in the turn that first sees the move, nothing held *that* move back. If it had to wait for the
  floor, or was refused at first, it was held.
- **The ring is sized from what is written to it.** At this rate the engine writes about 14 MB of times a second. The old 1 MB held
  less than a tenth of a second, so a short pause of the observer thread would have lost records just when it was busiest.
- **Reading four tiers takes one socket.** Aeron would open four, and the engine would send everything to each. `Channels` gives the
  four subscriptions one tag. The control service already did that. Now the client does too.
- **A published port is not the only way in.** The control service is on the clients' network, to hear the tiers. If it listened on
  every address, a client there could read our mid and change prices, though the port is published on this machine only. So in Docker it
  listens on the address of the network that publishes ports, and no other.
- **The vendor starts last**, so that no price waits for a client that is not there yet.

## What we measured

Native, on an M4 Max with no thread pinned to a core, and low latency mode off. Read the rates as facts, and the times as indications.

**It keeps up.** In five minutes at 200,000 ticks a second no tick was missed, no timing record lost and no client quote refused, and
there was no back-pressure. A quarter of the quotes were conflated on arrival.

**Client quotes a second**, over a minute each:

| | Breakouts off | Breakouts on | of which breakouts |
|---|---|---|---|
| Platinum | 5,597 | 6,334 | 1,581 |
| Gold | 2,800 | 2,888 | 220 |
| Silver | 1,120 | 1,122 | 8 |
| Bronze | 280 | 280 | 0.5 |
| **All clients** | **9,797** | **10,624** | **1,808** |
| House | 112 | 112 | 0 |
| Ticks per client quote | 20.4 | 18.8 | |

So the standard breakouts add 8%, nearly all of it for Platinum.

**Changed while it ran**, for EURUSD Gold unless it says otherwise:

| Change | Seen |
|---|---|
| Interval 50 ms, then 2 ms, breakouts off | 20.0, then 500.0 quotes a second |
| Interval 0 | 28,600 a second |
| Interval 100 ms, breakout 0.5, 0.1, then 0.02 bps | 10.0, 14.9, then 160 a second |
| Skew 30 ticks | Bid and ask about 30 ticks higher against the market |
| Markup 10 ticks more | About 10 ticks wider on each side |
| Silver pulled for all pairs | No price, and one empty quote a second. Gold stayed at 100 a second |
| Platinum skew 101, together with a good change | 400, and neither was taken |
| Bronze changed from an old revision | 409, with the newer revision |

**Restarts.** The engine was stopped for 4 seconds. The new one was sending within a second, with the desk's settings, to the same
client and control service. The control service was stopped for 6 seconds, and the engine kept sending 10,600 a second. When the
service came back, every cell was live again about a second later, with the settings from its file.

**A jump.** In four and a half minutes, 111 times a pair jumped. Each time all four tiers were told to stop within 12 µs, first
Platinum, then Gold, Silver and Bronze. The new price came in that order 100 times. The other times the book stayed crossed for
milliseconds, and when it was whole again the floors of several tiers were over.

| After the first word, median | Platinum | Gold | Silver | Bronze |
|---|---|---|---|---|
| New price | 3.3 ms | 3.6 ms | 5.3 ms | 20.3 ms |

**The backlog.** The engine reads at most 256 quotes before a price. That bound was reached 63 times in the first five and a half
minutes. In another run, a third of the turns that read anything read one quote, 6% read nine or more, 0.15% read 33 or more, and 25 of
5.5 million reached 256. At this rate 256 quotes arrive in 1.3 ms, or in 0.3 ms during a burst, so the thread must have been
away for that long. It was away for over 1 ms 42 times in that run. It sleeps when idle and shares its core. We did not
measure which of the two it was.

**In Docker** on the same Mac the topology holds 200,000 ticks a second too, for the minute we watched: the same quotes per tier, and
no timing record lost. Two thirds of the quotes were conflated instead of a quarter. A setting survived replacing the control service's container.

## Not measured

- **How fast it is with `LOW_LATENCY=1`, and tick-to-quote beside the table in [note 16](16-low-latency-mode.md).** In one minute with six
  spinning threads it kept 200,000 ticks a second and lost nothing. More says little here: on this machine the mode can even be
  worse, as threads that spin compete for the cores with a client, two services, and the config and observer threads. It is left for
  a Linux machine.
- **The cause of the tail.** In a typical second 0.1% of quotes took more than 0.3 ms from the feed handler to the engine, and in
  the worst one more than 8 ms. Threads that sleep and are not pinned would explain it, but we have not shown that they do.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A ring of 8 MB in each process | The observer may pause for half a second | Memory, and the critical thread writes through more of the cache |
| One client process for all tiers | Four tiers to look at, one thing to start | A slow client of one tier cannot be shown |
| `run.sh` stops everything if one process dies | Never half a pipeline by accident | To try a restart, start the processes by hand |
| Fixed ports, with two variables to change them | The pages find each other | With other ports, the address must say where the other page is: `?other=9081`. Since [note 29](29-rfq-page.md) by name, `?control=9081` |
| House is left out of the dashboard's client figures | "Client quotes" means clients | `booksTaken`, in the list of every counter, is a little higher |

## Known gaps

- Without the control service, House has nobody to send to, and is tried again 28,000 times a second. The clients' rates did not
  change, but the dashboard warns that a stream has no subscriber.
- A withdrawal after something was held still counts as held, although it too goes at once.
- All pairs are on one engine. Two instances on different pairs is Feature 12.

## Check your understanding

1. Breakouts are off and the vendor sends twice as many ticks. What happens to the client quotes, and to the ticks per client quote?
2. Platinum's 1,581 breakouts add only 737 quotes. Where did the rest go?
3. Why does Bronze hear of a jump at the same time as Platinum, but get the new price 17 ms later?
4. A move is seen 0.5 ms after the last price, and the floor is 1 ms. Does the breakout count in tick-to-quote? And a move first seen
   after 2 ms?
5. The engine is started without a control service. What do clients get, and what if the service stops an hour later?
