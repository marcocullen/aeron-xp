# 17: The topology in Docker

> Since Features 9 and 15, the engine, a client and the observation service run in it too, and the client has a network of
> its own. The dashboard is at http://localhost:8082.

## What changed

The simulated vendor and the feed handler can each run in a container, which plays the part of a host: its own IP address,
Media Driver and shared memory. Every channel is now an argument, so no process has an address compiled in that it cannot
change. The engine and the observation service join as they are built.

```bash
./gradlew shadowJar
TICKS_PER_SECOND=20000 docker compose -f docker-compose-topology.yml up --build
docker compose -f docker-compose-topology.yml down
```

On a host with Docker but no Java 25, build the jar in a container instead of with the first line:

```bash
docker run --rm -u "$(id -u):$(id -g)" -e GRADLE_USER_HOME=/tmp/gradle -v "$PWD":/src -w /src \
    eclipse-temurin:25-jdk ./gradlew --no-daemon shadowJar
```

The dashboard listens on the host's own localhost only. From another machine, tunnel to it:
`ssh -L 8082:localhost:8082 <host>`, then open http://localhost:8082.

The vendor starts 5 seconds after the rest, so that no price waits for the client to connect and counts as latency.

Until something subscribes on the internal network, the feed handler counts every quote as `notConnected`.

```mermaid
flowchart LR
    subgraph vn["vendor-net 10.77.1.0/24"]
        V["vendor-a<br/>10.77.1.100<br/>own Media Driver"]
    end
    subgraph fh["feed-handler-a, on both networks"]
        F1["10.77.1.10:40001<br/>vendor ticks in"] --> F2["10.77.2.10:40002<br/>our quotes out"]
    end
    subgraph in["internal-net 10.77.2.0/24"]
        E["engine, Feature 9"]
        O["observation, Feature 15"]
    end
    V -->|"UDP"| F1
    F2 -.->|"UDP, one copy each"| E
    F2 -.-> O
```

## Worth understanding

- **A Media Driver per host.** A client talks to its driver through files in `/dev/shm`, and drivers talk to each other over
  UDP. Containers do not share `/dev/shm`, so nothing can take a short cut. Two processes on one machine already had a
  driver each; what Docker adds is separate addresses and networks.
- **Which address a channel names.** For the vendor, `endpoint` is the far end, where it sends. The feed handler gives the
  same channel, and there it is its own address, where it listens. `control` is always the publisher's own address:
  subscribers go to it and say "send to me too".
- **Fixed addresses, not names.** The feed handler is on two networks, so its name could resolve to either, and it would
  listen on the wrong one.
- **The vendor cannot see past the feed handler.** It has no route to the internal network. That is the landing point of
  [TOPOLOGY.md](../TOPOLOGY.md) made real.
- **Shared memory fills up.** Docker gives a container 64 MB. Each stream needs three term buffers, 16 MB each by default,
  and the feed handler used 105 MB with one vendor and one subscriber. It has 512 MB.

## What we saw

20,000 ticks a second, with a throwaway subscriber on the internal network and the vendor restarted half way:

- 233,644 quotes, none rejected, no break in the stream sequence.
- Two vendor sessions, one before the restart and one after, and `sequenceResets=1`. So the `vendorSession` of
  [08](08-identity-and-time.md) does tell the two apart.
- From the vendor, the feed handler's vendor address answers, and its internal address is "Network is unreachable".

| Hop, p50 | Native | Docker on a Mac |
|---|---|---|
| Vendor send → feed handler reads it | 29 µs | 86 µs |
| Inside the feed handler | 0.25 µs | 0.21 µs |
| Feed handler send → subscriber reads it | 20 µs | 74 µs |

The network hops cost three to four times as much, and our own code costs the same.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A container per host | Real addresses, real network boundaries, easy restarts | On a Mac it all runs in one virtual machine: no good for latency |
| Multi-destination cast, not multicast | Works the same natively and in Docker | The publisher sends one copy per subscriber |
| The Media Driver inside each process | One container is one process | Production shares one driver per box between instances |
| The feed handler needs all four arguments | It cannot start on the wrong vendor by accident | Longer command lines; `./gradlew feedHandler` fills them in |

## Known gaps

- Nothing on the internal network yet. That is Feature 9.
- All containers share one clock, as they share one kernel, so their times compare. Real hosts would not.
- The older `docker-compose.yml` and `docker-compose-producer-consumer.yml` are the archive demos, and are unchanged.

## Check your understanding

1. The feed handler and the vendor use the same `endpoint` in their channel. Why is that not a mistake?
2. A second pricing box joins the internal network. What changes in the feed handler's configuration, and what does it cost?
3. The vendor restarts and its sequence starts from 0. What does the engine see in `streamSequence`?
4. Why can we believe a p50 from Docker more than a p99.999?
