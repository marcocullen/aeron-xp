# 28: RFQ client and simulation

## What changed

A client library that finds another instance when one fails, and a program that plays 5,000 clients with it and measures. The rules are in
[RFQ.md](../RFQ.md), "Rules for the client".

```mermaid
flowchart LR
    subgraph load thread
        T["Timetable<br/>when"] --> A["LoadAgent<br/>accounts for each request"]
        M["RequestMix<br/>who and what"] --> A
        A --> C["32 x AeronRfqClient"]
        K["AnswerChecker<br/>optional"] --- A
    end
    C <--> D["Media Driver,<br/>one thread"] <--> S["RFQ instances,<br/>or EchoService"]
```

| Class | Knows |
|---|---|
| `AeronRfqClient` | One session with every instance: which to ask, when to give up, and what an answer belongs to |
| `RfqLoadMain`, `RfqLoad` | The simulator's arguments, threads and output. `./gradlew rfqLoad --args="scenario=burst out=figures.json"`, and a wrong argument lists them all |
| `LoadAgent`, `PhaseResult` | Every request due is in exactly one of: not sent, answered by status, unanswered. If not, the exit code is 2 |
| `AnswerChecker` | Optional: quote plus overlay, worked out apart from the service |

## Worth understanding

- **An instance that was started again was never heard from.** Aeron ties a subscription for answers to the first service that answers on it. Requests reached the new one, and its answers
  went nowhere, for good. So the client opens both streams anew once a connection is lost, without waiting for the driver.
- **When is an instance good again?** No timer. It must answer something that it was asked *after* it failed. One that loses some answers still sends the others, so an answer to
  an older request says nothing. If both look bad, each request tries both, so the first to recover is found by the next request. A session moves at most once for each failure.
- **A request id is a number and a slot.** The lowest bits say where the request is kept, so nothing is looked up and nothing allocated. The rest counts attempts, so an old answer
  for a slot used again does not fit.
- **Late or just not read?** After a pause of our own thread the answers may be here, waiting. So when the oldest request is overdue, all that is here is read first, and then it is
  given up on, in the same turn. That look costs nothing as long as nothing is overdue, because the oldest is always first.
- **Unknown must not look like right.** The checker finds a price of another tier by the time it was sent. It says "unknown" only if it never heard the quote or the record, or if two
  engines used the same number. The summary counts each of these and gives their share. More than 0.1% in a phase, or a run in which nothing could be checked, is not right: the pairs asked for
  least get 0.5% of the requests, so a fault in one whole pair cannot hide there. A price stored 2.5 s or sent 3 s before the request is wrong even if its quote is long forgotten.
- **A test can block itself.** With service and client on one thread, the service may not wait for room: only the client, in its next turn, can make it. The real ones cannot: the
  service drops an answer that does not fit, and counts it, and the client never waits. If it stops reading for 100 ms with 8,000 requests under way on one session, some of the
  answers are dropped, and those requests are given up on after 250 ms. Large answers are dropped without any pause too: the service reads
  requests faster than a window of 128 KB at a time takes the answers away. Of 8,000 requests at once for ten matches on one session (893 bytes an answer), about 2,000 answers
  were dropped with terms of 4 MB and 3,700 with 1 MB. For up to four matches none were. A gateway that asks for many clients at once should spread them over its sessions.
- **From when it should have gone.** A simulator that waits for answers before it asks again sends less when the service is slow, and so hides it. Here 1,000 requests were due
  in a stall of a second whether or not anyone answered, and each has waited since it was due.
- **How far is a thread from its limit?** Processor time does not say. The Media Driver looks at 32 sockets again and again, and is at 98% long before it is at its limit. So `WatchedIdle`
  adds up the time of the turns that had work.

## How fast the simulator is

It talks to `EchoService`, which answers at once, over the same path: `echo=1 scenario=step`. 5 s for each rate. One shared Linux desktop (9800X3D, 8 cores), load 2.7
before and 2.2 after.

| Requests a second | Answered | p50 | p99 | p99.9 | Sent late, p99 | Load thread | Driver: processor, with work |
|---|---|---|---|---|---|---|---|
| 10,000 | all | 158 µs | 409 µs | 532 µs | 53 µs | 5% | 57%, 5% |
| 50,000 | all | 119 µs | 285 µs | 340 µs | 53 µs | 8% | 88%, 20% |
| 100,000 | all | 106 µs | 237 µs | 1,138 µs | 52 µs | 11% | 98%, 36% |
| 190,000 | all | 112 µs | 195 µs | 299 µs | 52 µs | 15% | 100%, 59% |

So it is not what limits a measurement up to 190,000 a second, near the most that 5,000 clients may ask for. Its limit was not found.

**Shared memory:** some 260 MB at 32 connections with one echo and 510 MB with two, both ends counted. Request streams have terms of 256 KB, so 1,300 requests can wait in each, and more wait
in the client. A real service maps its answers with terms of 4 MB, which its own `term-length` can change.

**The precision:** its threads sleep instead of spinning, and Linux wakes them some 50 µs late. A request goes out up to about 60 µs late, and an answer may lie there for 100 µs. Both
are in the figures. So the round trip of a fast service is mostly our sleeping, and at low rates more than at high ones.

## Against the real service

A trial with the service of Feature 27 in processes of its own, quotes and clients from a test, 10,000 quotes a second, load about 3. **An indication. Feature 31 measures it with the
pipeline.**

| | |
|---|---|
| One instance, 10,000 / 50,000 / 100,000 a second, 6 s each | All answered, none `BUSY`. p99 260 / 212 / 196 µs |
| Burst of 10,000 in a second out of a calm | All answered, p99 228 µs |
| `kill -9` of one of two at 10,000 a second | All answered, 1,223 by the other one at the second attempt. **The slowest after 251.5 ms** |
| Nine in ten requests from one client | 31,543 `BUSY`, all of them for that client |
| Checked against the quotes and records, with 100 clients changed a second | 58,105 prices, none wrong, none unknown |

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Those in flight wait out their own 250 ms | A single lost answer does not double the load | Up to 250 ms for each when an instance dies without a word |
| One answer that does not come moves the whole session | New requests are safe at once, and one that loses answers is left | One dropped answer is enough |
| One thread for 32 connections | The second busy thread is the driver, and that is all | One stall delays all, and shows as lateness |
| The checker runs on that thread, on a sample | No handover | Processor time, so it can be left out |
| The checker has its own arithmetic | A mistake in the service's is not in both | The overlay is written down twice |

## Known gaps

- The checker looks at the prices it is given. It does not notice a better match that was left out, nor a wrong `NO_MATCH`. `QuoteMatcherRandomTest` does that.
- An instance that is killed and started again within seconds is reached again only after Aeron has given up the old answer stream, about 12 s. Until then the other one answers.
- If an address cannot be resolved when the client is made, the constructor throws. Later it tries again every 5 s.
- The tier of a client is known only for the first four, unless the simulator listens to the control service (`clientsFrom`).
- The simulator waits for connections, not for instances to be ready. Until they are, `NOT_READY` is counted in the warm-up.

## Check your understanding

1. Instance A does not answer, and B is not ready. What does the listener hear, after how long, and where does the next request go?
2. The service stalls for 100 ms at 1,000 requests a second. Roughly how many requests took more than 50 ms, and what would a simulator that waits for answers have said?
3. Why can an answer with the right request id still be refused?
4. The driver's thread is at 98% processor time. Why is the result not marked as limited by the simulator?
