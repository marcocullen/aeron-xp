# aeron-xp: a low-latency FX pricing engine

A learning build of the pipeline that turns liquidity providers' prices into prices for clients, in Java 25 on
[Aeron](https://github.com/aeron-io/aeron), [Agrona](https://github.com/aeron-io/agrona) and
[SBE](https://github.com/aeron-io/simple-binary-encoding). It is built from the ground up in small features, each with a
note on how it works and what was traded away.

A simulated vendor sends 200,000 ticks a second, from 5 liquidity providers in 28 currency pairs. The engine combines them
into one book per pair and prices it for four client tiers, each with its own spread, skew and throttle. A trader changes
those live from a control panel, and a dashboard shows how long every stage takes. A client can also ask for a quote: two services
keep the last prices of every tier and answer with the best matches, adjusted by what the desk has set for that client.

**New here? Start with the [interactive walkthrough](https://marcocullen.github.io/aeron-xp/walkthrough.html)**: the idea in plain words,
one tick followed from end to end, and a running model of the throttle. From a clone, `docs/walkthrough.html` opens offline too.

The market and the clients are simulated. **It is not for real trading:** a provider that goes silent keeps its last price,
and a bad tick that looks like a price can reach a client. That is the next gap to close, see [PLAN.md](PLAN.md).

## Run it

Needs Java 25 on the path and `lsof`, on macOS or Linux.

```bash
./run.sh
```

It builds the jar, starts nine processes and opens the pages if it can. Ctrl-C stops everything. It takes 3 to 4 GB of memory, most of it shared memory.

| Page | Address |
|---|---|
| Dashboard: latency per stage, rates, drops, and how the two RFQ instances do | http://localhost:8082 |
| Control panel: spread, skew and throttle per pair and tier | http://localhost:8081/control/ |
| Client overlays: what the desk sets for one client, on top of its tier's price | http://localhost:8081/control/clients/ |
| Ask for a quote, and see how old it is and where the time went | http://localhost:8083/rfq/ |

| To | Run |
|---|---|
| Send fewer ticks | `./run.sh 20000` |
| Not open a browser | `NO_OPEN=1 ./run.sh` |
| Use other ports | `DASHBOARD_PORT=9082 CONTROL_PORT=9081 RFQ_PORT=9083 ./run.sh` |
| See one RFQ instance take over from the other | `pkill -9 -f -- '-rfq-1 '` while the page keeps asking, with the number of the instance that the page names, and at least 10 s after the start (an instance that dies sooner stops everything). `run.sh` starts it again. Docker does not |
| Have 5,000 clients ask | `./gradlew rfqLoad` beside it, 10,000 requests a second. With it, up to 6 GB in all |
| Measure how many clients it supports | `./measure-rfq.sh`, with nothing else running ([note 31](docs/notes/31-run-it-all.md)) |
| Spin the threads on the price's path | `LOW_LATENCY=1 ./run.sh`. Needs 6 free cores. Meant for Linux: on a Mac it was slower than the default ([note 24](docs/notes/24-six-spinning-threads.md)) |
| Go back to the standard settings | Stop it and remove `state/control`, where the desk's settings and their audit file are kept |

Logs are in `build/run/`. Run one pipeline at a time: the UDP ports are fixed.

### In Docker

One container per host, each with its own Media Driver, on separate vendor, internal and client networks. It starts the
same nine processes, with both RFQ instances and their page. It shows the topology; use `run.sh` for latency.

```bash
./gradlew shadowJar
docker compose -f docker-compose-topology.yml up --build
```

The pages are at the same addresses.

## How it works

```mermaid
flowchart LR
    V["vendor simulator"] -->|"200,000 ticks/s"| F["feed handler<br/>normalise, cleanse"]
    F -->|"quotes and withdrawals"| E["pricing engine<br/>conflate, aggregate,<br/>throttle, price"]
    E -->|"a stream per tier"| C["client simulator"]
    P["control panel"] <-->|HTTP| D["control service"]
    D -->|"settings"| E
    E -->|"tier and house prices"| D
    F -.->|"timings"| O["observation service"]
    E -.->|"timings"| O
    O -.->|HTTP| B["dashboard"]
    E -->|"a stream per tier"| R["2 x RFQ service<br/>last quotes, match"]
    D -->|"clients and overlays"| R
    G["gateway and its page"] <-->|"request, answer"| R
    R -.->|"timings"| O
```

- **One thread per shard.** Work is split by currency pair, not by stage, so a price never waits for a lock or a hop between
  threads.
- **Conflation.** Every quote updates the latest price of its source. A book is built only when its pair is about to be
  priced, so the engine does less work per quote as load rises.
- **A price we cannot trust is withdrawn.** A rejected quote also takes down the price it would have replaced.
- **Nobody waits for a slow reader.** Publishers keep the newest price and send it when they can.
- **The price path does not allocate or throw.** Bad input is counted.
- **Measuring does not slow a price down.** The critical thread writes times to a ring, and another thread makes the
  histograms. If the ring is full, the record is dropped and counted.

On an M4 Max, in five minutes at 200,000 ticks a second, no tick was missed and about 10,600 client quotes a second were sent.
The conditions, and the latency figures so far, are in [note 22](docs/notes/22-tiers-end-to-end.md). 
On a Linux desktop with 8 cores (9800X3D), with `LOW_LATENCY=1` and no pinned threads, tick to quote was 5.0 µs at p50 and 13.8 µs at
p99 with 1,000,000 ticks a second coming in. That is one window of 10 seconds, counts only prices the throttle did not hold, and leaves
out the way from the vendor to the feed handler. A proper benchmark, with pinned threads, is still to come.

**Asking for a quote:** on the same desktop in normal mode, at 200,000 ticks a second and with everything on one machine, one RFQ instance answered 10,000
requests a second from 5,000 clients with a round trip of 0.13 ms at p50 and 0.31 ms at p99. It also held 190,000 a second for a minute, the most our
simulator asks for. With an instance killed under load, every request was answered, the slowest after 0.25 s. The engine's rates stayed the same, but a price
takes longer to make than before: 149 ns instead of 100. All figures are in [note 31](docs/notes/31-run-it-all.md).

## Where to read on

| Document | What is in it |
|---|---|
| [ARCHITECTURE](docs/ARCHITECTURE.md) | The phases of a price, and why they are where they are |
| [TOPOLOGY](docs/TOPOLOGY.md) | Which process runs where, and sharding |
| [CONTROL](docs/CONTROL.md) | Client tiers, what a price is and when it is sent |
| [RFQ](docs/RFQ.md) | Asking for a quote: clients, overlays, matching, and how many clients we size for |
| [OBSERVATION](docs/OBSERVATION.md) | What each latency stage measures |
| [GLOSSARY](docs/GLOSSARY.md) | FX and low-latency terms |
| [notes/](docs/notes) | One per feature: what to understand, trade-offs, questions to test yourself |
| [PLAN](PLAN.md) | What is done, what is next, decisions and gotchas |

## The code

Java is in `src/main/java/org/starquake`, the message schemas in `src/main/resources/sbe`, and the web pages in
`dashboard/public`.

| Package | Role |
|---|---|
| `vendor` | The simulated market |
| `feed` | Feed handler: vendor format to ours, cleansing |
| `engine` | Conflation, aggregation, tier pricing, throttle |
| `config`, `control` | The desk's settings on their way to the engine, and the service behind the control panel |
| `rfq` | Request for quote: last quotes, matching, and the service that answers and the client library |
| `rfqload` | 5,000 simulated clients that ask for quotes, and what they measure |
| `gateway` | HTTP for the page that asks for quotes, and an RFQ client behind it |
| `observe` | Timings, histograms and the service behind the dashboard |
| `client` | A stand-in client of every tier |
| `codec`, `refdata`, `runtime`, `web`, `json` | Shared pieces |
| `archive`, `producer`, `consumer`, `recording` | The Aeron Archive demo this repository began as. Not part of the pipeline |

## Test it

```bash
./gradlew test
node --test dashboard/test/*.mjs
python3 -B measure/test_measure.py
```

[AGENTS.md](AGENTS.md) has the conventions for working in this repository.

## The Aeron Archive demo

The project started as a publisher, an archive and a consumer that replays what was recorded. `docker-compose.yml` and
`docker-compose-producer-consumer.yml` still describe it, but have not been tested since the move to Java 25.
