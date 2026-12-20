# Topology

Where the processes run, and why. This is a representative design for a colocated FX pricing estate, not a description of
any particular firm's.

## Production picture

```
 vendors (each covers       landing host                                   pricing box 1
 many LPs)                                                              ┌──────────────────────┐
                        ┌────────────────────┐                          │ Media ─┬─ instance 1 │
  vendor A ──session──▶ │ feed handler A     │──┐                  ┌───▶ │ Driver └─ instance 2 │
  vendor B ──session──▶ │ feed handler B     │──┼──▶ multicast ────┤     └──────────────────────┘
                        │ vendor → internal  │  │    (the switch   │       pricing box 2
                        └─────────┬──────────┘──┘     copies)      │     ┌──────────────────────┐
                                  │                                └───▶ │ Media ─┬─ instance 3 │
                              archive (records)                          │ Driver └─ instance 4 │
                                                                         └──────────────────────┘
```

## Decisions and why

| Decision | Why | What it costs |
|---|---|---|
| One session per vendor, plus a standby, at a landing point | Sessions are limited and cost money; decode once | The feed handler needs failover |
| Feed handler maps to our format | Vendor quirks stop at one place; instances never see them | One more process on the path |
| Multicast on the internal network | One send however many boxes; no relay per host | Loss is possible, and recovery must be designed |
| One Media Driver per box, shared | The stream is received once and read by every instance | The driver is a shared dependency |
| Each instance owns a shard of pairs | Single writer per pair; scales out | A shard map to manage |

A republishing feed handler on every pricing host would remove a network hop at the price of a vendor session and a
decode per host. That is only worth it when single microseconds matter more than sessions.

## Sharding

- **Everyone receives everything** and drops what it does not own. Simple; every box pays network and read cost.
- **A multicast group per shard.** Unwanted data never arrives; moving a pair between shards is harder.

We start with the first.

**Shard by pair, never by vendor.** Each vendor session has its own feed handler, and an instance subscribes to all of
them. Pricing a pair needs every source for it; splitting by vendor would scatter those sources across instances.

Two traps either way:
- Traffic is very uneven. EURUSD is far busier than most pairs, so balance shards by message rate, not pair count.
- A synthetic cross is priced from two legs, so the instance that prices it needs both.

## In Docker

`docker-compose-topology.yml` runs one container per host, on a vendor, an internal and a client network. Only the feed
handler joins the first two. The engine and the control service join the last two: the control service listens to the tiers like a
client, and so do the two RFQ instances. The gateway joins all but the vendor's. A fourth network exists just to publish the pages, and the control panel and the gateway answer on
that one only. See
[notes/17](notes/17-docker-topology.md). Use it to check the topology, not to measure latency.

## On one machine

| Production | Here |
|---|---|
| Vendor's network | `VendorSimMain`, its own process and Media Driver, UDP to `localhost:40001` |
| Feed handler host | A process of its own, `FeedHandlerMain` (`./gradlew feedHandler`) |
| Multicast | Aeron multi-destination cast over UDP (macOS multicast on loopback is awkward) |
| RFQ instances | Two processes, `RfqServiceMain`, each with a Media Driver of its own. Any can answer anything, so nothing is sharded. See [RFQ.md](RFQ.md) |
| Pricing boxes | Separate processes, one shard each (Feature 12) |

## Inside a pricing instance

See [ARCHITECTURE.md](ARCHITECTURE.md).
