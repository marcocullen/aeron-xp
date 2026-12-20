# 31: Run it all

> **In short:** on a shared desktop, one instance answers 10,000 requests a second from 5,000 clients, the busiest second we size for, with a p99 of 0.31 ms. The target was 1 ms. It also held 190,000 a second, 19 times as many. That is the most our
> simulator asks for, so the instance may well carry more. The engine pays a little for it: its rates are the same, but a price takes longer to make.

## What changed

`./run.sh` starts the whole pipeline with two RFQ instances and the page that asks for quotes. The dashboard shows how the instances do. And `./measure-rfq.sh` measures, with one command, everything that
[RFQ.md](../RFQ.md) asks for.

![The RFQ instances on the dashboard. The figures are the mock's](../images/dashboard-rfq.png)

| | |
|---|---|
| `run.sh` | Nine processes, each with a heap of its own size. Kill an RFQ instance and the other one takes over. It is started again a moment later |
| `docker-compose-topology.yml` | The same, with a container for each instance and the gateway |
| `dashboard/public/instances.js` | What the dashboard says about the instances, without the DOM |
| `RfqCounters.ready`, `serviceWorkingNanos`, `driverWorkingNanos` | Whether an instance can answer, and how close its two threads are to their limit |
| `measure/verdict.py` | What a figure means: whether a step held, what gave way, how many clients that makes |
| `measure/search.py` | Which rate to try next, and what counts as the highest. Tested against simulated services |
| `measure/pipeline.py`, `machine.py`, `interrupts.py`, `changes.py`, `report.py` | Starting, watching and stopping, whenever Ctrl-C comes; the machine; the desk's changes; the summary |

```mermaid
flowchart LR
    M["measure-rfq.sh"] -->|"the commands of run.sh"| P["pipeline"]
    M -->|"one run for each step"| L["rfqLoad<br/>5,000 clients"]
    L <-->|"requests, answers"| P
    M -->|"100 clients a second"| C["control service"] --> P
    P -->|"counters, once a second"| M
    S["/proc: threads, sockets, memory"] --> M
    M --> R["summary.md<br/>results.jsonl"]
```

## How it is measured

- **Sustained** means two good minutes out of at most three. In a good minute every request is answered rightly and accounted for on both sides, none `BUSY`, with a round trip p99 under 1 ms, counted from when
  a request should have gone. The target of 10,000 a second has to pass the same. The summary prints the count, such as "held in 2 of 3 minutes".
- **Why not one, why not all three?** If one bad minute settled it, a stall that has nothing to do with the rate would make the result far too low. If one good minute were enough, a rate that fails two times in
  three could be the result. Two of three allows for one chance either way.
- **The search.** 10,000 a second gets its minutes first, whatever comes of the rest. Then steps of 10 s look for the rate: it doubles until one fails (or halves until one holds), and the gap is halved down to
  5%. A step may be tried three times and needs to hold once, as it only says where to look. What was found gets its minutes, also below 10,000. If it is not sustained, the rate goes down by 5%, 10%, 20% and so
  on until one is, and the gap above is searched again, with minutes. Every attempt is in the table, the failed ones too.
- **Clients supported** is that rate divided by 2. All requests go to instance 1, and instance 2 is up but idle.
- **No allowance is the limit.** The load is spread over 5,000 clients, none of which asks more than 80% of what it may. The simulator refuses a rate at which that cannot be, so the search ends at
  190,000. Each step also counts how many were refused for a client's rate.
- **What gave way first?** Each step shows the share of the time that the service's thread, its Media Driver and the simulator's two threads had work, how late requests went out, how busy the machine was, and
  datagrams lost in a full buffer of the service or of the simulator. Those of the feed handler are not on the way of a request. Only if the service was at its limit in each attempt that failed is the result its limit.
  In every other case, also if nobody knows why a rate failed, the result says "at least".
- **Accounted for, on both sides.** What the simulator sent must be what the instances received, and what they received must be what they answered, dropped or could not read. If not, the exit code is 2.
- **What else ran** is written down before and during each run, by kind of program and never by name. With more than one processor in use by others, the summary says "not quiet".
  A program that lives for less than a second may be missed, so it also says how often something had to wait for a processor.
- **The engine** is watched three times for a minute: with no RFQ instance, with two idle ones, and with 10,000 requests a second. Whether those were all answered stands beside it.
- **Killed and started again.** Clients that have moved to the other instance stay there, so nobody would notice when the first one serves again. So a second, small simulator asks only that one, from the
  moment it is started.

## Figures

Measured on 20 December 2026 from `main` at 6071ee9, with `./measure-rfq.sh`, 23 minutes. Machine: AMD Ryzen 7 9800X3D, 8 cores and 16 processors, 31 GB, Linux 7.0, Corretto 25.0.2, frequency governor
`powersave`. Ticks a second: 200,000. Normal mode, two instances, no pinned threads. A browser, an editor and the desktop ran beside it and used 0.6 to 0.8 of a processor.

**These are honest figures for one shared desktop, with the simulator on the same machine. They are not the best the design can do.**

**How many clients**

| | |
|---|---|
| Highest rate that one instance sustains for a minute | **at least 190,000 a second**, held in 2 of 2 minutes |
| Clients supported | By the definition in RFQ.md, half the rate: **at least 95,000**. The target is 5,000. This is about requests only: 5,000 clients were loaded, never more. With the 128 MB heap that `run.sh` gives an instance, so many client records do not fit (a trial ran out of memory at 85,000). They need a larger heap, and were not tried |
| What gave way first, and at which rate | Nothing did. 190,000 is the most our simulator asks for, so it is a lower bound. (It spreads the load evenly and gives no ordinary client more than 80% of what a Bronze client may ask. All clients together may ask for 600,000.) The closest to its limit was the service's Media Driver, at work 80% of the time. Its service thread was at 22% |
| 10,000 a second for a minute | Target met, in 2 of 2 minutes: all 600,000 answered each time, none `BUSY`, p99 307 and 305 µs against 1 ms |

| Requests a second | Held | p50 | p99 | p99.9 | Service thread | Its Media Driver | Simulator, its Media Driver | Machine |
|---|---|---|---|---|---|---|---|---|
| 10,000 for 60 s | yes | 132 µs | 307 µs | 754 µs | 3% | 11% | 8%, 7% | 35% |
| 10,000 for 60 s, again | yes | 132 µs | 305 µs | 770 µs | 3% | 10% | 8%, 7% | 35% |
| 20,000 for 10 s | yes | 123 µs | 282 µs | 647 µs | 4% | 16% | 10%, 11% | 37% |
| 40,000 for 10 s | yes | 113 µs | 274 µs | 557 µs | 6% | 25% | 13%, 20% | 40% |
| 80,000 for 10 s | yes | 103 µs | 268 µs | 587 µs | 10% | 41% | 17%, 33% | 42% |
| 160,000 for 10 s | yes | 99.5 µs | 214 µs | 683 µs | 20% | 71% | 23%, 57% | 44% |
| 190,000 for 10 s | yes | 102 µs | 263 µs | 1.07 ms | 23% | 78% | 24%, 64% | 45% |
| 190,000 for 60 s | yes | 102 µs | 294 µs | 1.62 ms | 22% | 80% | 24%, 64% | 45% |
| 190,000 for 60 s, again | yes | 101 µs | 269 µs | 1.24 ms | 22% | 78% | 24%, 64% | 45% |

The median gets shorter as the rate rises, as threads that have work do not sleep. The slowest do not: p99.9 goes from 0.75 ms to between 1.2 and 1.6 ms.

**Vendor to client at 10,000 a second**

| Tier | Whole p50 | p99 | p99.9 | Without the waits p50 | p99 | p99.9 |
|---|---|---|---|---|---|---|
| Platinum | 2.66 ms | 5.82 ms | 8.05 ms | 233 µs | 437 µs | 1.19 ms |
| Gold | 5.32 ms | 10.5 ms | 12.9 ms | 238 µs | 445 µs | 1.38 ms |
| Silver | 12.9 ms | 25.2 ms | 27 ms | 240 µs | 440 µs | 1.93 ms |
| Bronze | 50.3 ms | 99.4 ms | 101 ms | 237 µs | 446 µs | 2.29 ms |

So a lower tier mostly waits longer by choice. Without the two waits, all four are the same at p50 and p99. At p99.9 they are not: 1.19 ms for Platinum and 2.29 ms for Bronze, and we do not know why.

One answer in parts, for Platinum, near the median: market to engine 33.4 µs, pricing 42 µs, *held by the throttle 940 µs*, to the service 19.5 µs, *on the shelf 1.54 ms*, answering 0.24 µs, flight 83.3 µs. Whole: 2.66 ms. Without
the two waits: 178 µs.

**The rest**

| | |
|---|---|
| The busiest second as a burst out of a calm | All 10,000 answered, p50 128 µs, p99 283 µs, p99.9 1.11 ms |
| Nine in ten requests for one pair | No difference: p99 301 µs, all answered |
| Nine in ten requests from one client | 486,144 of its 547,143 were `BUSY`, and none of the others'. Their p99 was 302 µs |
| 100 clients changed a second: prices checked, right, wrong, unknown | 1,459,420 checked and right, 0 wrong, 0 unknown. 6,259 changes |
| One instance killed: timed out, never answered, slowest answer | 896 timed out and were asked again, 0 of 600,000 never answered, slowest 252 ms. Of all requests: p50 129 µs, p99 340 µs, p99.9 250 ms |
| Started again: until its first price | 6.1 s after the start, 7.2 s after the kill |
| Every request accounted for | Yes, in each part, except that `kill` cannot check it on the side of the instance that died |
| The engine without RFQ, with two idle instances, with 10,000 a second | Same rates (200,000 in, 10,614 to 10,619 out), no tick missed, nothing refused. Tick to quote p50 62.8, 60.3, 58.8 µs and p99 141, 147, 149 µs. Feed handler to engine p99 141, 146, 152 µs. Processors used by the engine 0.64, 0.73, 0.78 |
| Datagrams lost in a full buffer, and sent again by Aeron | On the whole machine in a minute: 99, 333 and 714 in the same three states. Mostly the feed handler's, 611 to 823 in a run. The engine lost 26 while clients were changed, the RFQ service and the simulator none |
| Memory, shared memory included | At most 5,989 MB, of which 4,503 MB is shared memory |

**The engine before and after Features 25 to 31**, two runs of each in turn (25 s to warm up, 30 s measured, requests idle): rates the same, nothing lost or refused. **It did get slower**, so the condition in RFQ.md, "it must not get slower", is not met:

| Stage of the engine, on average | Before | After |
|---|---|---|
| Aggregate | 87 ns | 101 ns |
| Price | 100 ns | 149 ns |
| Publish | 212 ns | 240 ns |
| Tick to quote, p50 | 62.8 µs | 59.7 µs |
| Tick to quote, p99 | 141 µs | 149 µs |

Feature 25, which puts more times on each quote, had cost 14 ns in the pricing stage by itself. Where the rest comes from has not been looked into. The machine also does more than before: two instances take every quote.
Against a price every 5 ms it is little, but it is not nothing.

**Not measured:** where an instance really gives way. Up to 190,000 a second, nothing says so.

## Worth understanding

- **Busy is not the same as near the limit.** A Media Driver with 32 sockets takes most of a core to look at them, with little to do. So we add up the time of the turns that had work, in the service and in the
  simulator. Processor time is shown next to it.
- **Linux's total is too low here.** `/proc/stat` looks at each processor now and then, and mostly misses a thread that sleeps and wakes thousands of times a second. In a trial our processes had used more time than
  the whole machine. So the machine's share is the sum of all programs' own times.
- **A goodbye holds up the others.** The first trials had one stall of 17 to 20 ms in nearly every run, in the service's driver, with no part near its limit. At 40,000 a second it decided whether a short step held.
  It was the *previous* simulator: some 10 to 18 s after a client has gone, the driver gives back the buffers of its 32 connections, and on one shared thread nothing is sent meanwhile. So the script waits until
  those buffers are gone before the next run.
- **A shorter stall or no lost answers?** With answer streams of 1 MB a term instead of 4, the stall was 5 to 6 ms instead of 19 to 27, and the whole pipeline took 1.2 GB less. We tried it and went back. Only half
  a term may wait to be sent, so of 5,000 requests at once on one connection some 1,600 to 3,100 answers were dropped if the client paused for 60 ms. With 4 MB none were. A stall makes an answer late, and it
  only comes when many connections come or go. A dropped answer is gone. A figure from a steady load hid it: spread over 32 connections, nothing was ever lost.
- **One list of commands.** `LIST=1 ./run.sh` prints what it would start, and the measurement starts exactly that. Two lists would drift apart, and then it would measure something else than we run.
- **A killed process leaves its shared memory behind.** Only a Media Driver that stops in order removes its buffers, and an instance with 32 connections has hundreds of megabytes of them. So each process has a
  directory with a name we know, and whoever started it removes what is left.
- **Percentiles of seconds cannot be added up to those of a minute.** The observation service sends them for each second. So the engine's times are those of the median second, and say so. The simulator keeps its own
  histograms for the whole minute.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| The simulator runs on the same machine | One command, and one clock for vendor to client | It takes cores from the service. So the result says what gave way first |
| A fresh simulator for each step | Nothing left over from an overloaded step | Some 12 s more for each |
| Instance 2 runs along | As in production, where it takes every quote too | It uses about half a processor |
| Instances are asked once a second what they did | No extra work for them | When one serves again is known to a second |
| `run.sh` starts a dead instance again | The other pages go on, and you can watch it recover | One that dies within 10 s stops everything, or a mistake would go round for ever |

## Known gaps

- With other programs running, the figures are not only ours. The summary says how much they used.
- On a Mac there is no share of each thread's processor time and no loss for each socket.
- If the script itself is killed with `kill -9`, what it started goes on. Any other way to stop it cleans up.
- When 32 connections come or go at once, everybody else waits 19 to 27 ms. An instance whose driver had a thread of its own for that would not have it, but would take more of the machine.

## Check your understanding

1. A step at 80,000 a second has a p99 of 1.4 ms. The service's thread had work 40% of the time, the simulator's 90%. What do we know about the service?
2. Why does a search with steps of 10 s not settle how many clients we support?
3. Requests come from 5,000 clients at 100,000 a second. Why does nobody run into an allowance of 50 a second?
4. An instance was killed and all requests were answered. Where do you see the kill in the figures?
5. Why does the engine have to be watched with two idle instances too, and not only without any and with load?
