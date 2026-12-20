# 27: RFQ service

## What changed

A process that answers requests for quotes from memory: `./gradlew rfqService`. The rules are in [RFQ.md](../RFQ.md).

```mermaid
flowchart LR
    E["engine<br/>4 tiers"] --> Q
    C["control service<br/>stream 4002"] --> T["ClientRecordAgent<br/>own thread: check,<br/>drop what is not new"]
    T -->|ring| B
    subgraph one thread, each step bounded
        Q["1. QuoteReader"] --> B["2. ClientBook"] --> R["3. RequestServer"]
    end
    R <-->|"a stream of its own<br/>for each session"| S["clients"]
    B -->|"once a second, stream 4003"| C2["control service"]
```

| Class | Knows |
|---|---|
| `RfqServiceAgent` | The order of a turn, and says once a second which clients we have |
| `QuoteReader` | The engines' images, and whose price counts |
| `ClientBook`, `KnownClient` | Every client, its allowance, and whether the list is complete |
| `RequestServer` | The order of the statuses, fair turns, and one answer for each request |
| `RfqSession` | One connection: opening and closing its answer stream, and how long requests have waited |
| `RfqService`, `RfqServiceMain` | Putting it together, and the process |

## What was decided

| Question | Decision |
|---|---|
| Which status, if several apply? | `NOT_READY`, `BAD_REQUEST`, `UNKNOWN_CLIENT`, `BUSY`, then the board's. An instance that is not ready can say nothing certain about a client |
| Requests before the answer stream is usable? | Their image is not read yet. They wait in Aeron's buffer, and when that is full the client is held back. No memory of ours |
| What is "too much is waiting"? | A request that is known to have waited over 100 ms. See below |
| Who sends `ClientListState`? | The service thread. It owns the map, so there is nothing to share, and it reports what it really answers with. It costs about one answer a second |
| A session that names no answer stream? | Aeron refuses to open one. The session is never read, and counted in `sessionsRefused` |

**Every request is counted once:** `requestsReceived` = the seven `answered...` + `requestsUnreadable` + `answersDropped`. An answer counts as its status only when it has gone out.
In the same way `quotesReceived` = `quotesKept` + `quotesSuperseded` + `quotesRefused` + `quotesMalformed`. No counter ever goes down, because the dashboard would take that
for a restart.

## Limits

| | Value | Why |
|---|---|---|
| Quotes | 32 for each image and round, at most 8 rounds a turn | As in the engine. An answer should use the newest |
| Changed clients | 32 a turn | A whole list of 5,000 is in after some 160 turns |
| Requests | 16 for each session, 64 a turn | The quotes wait less than 100 µs |
| Term of an answer stream | 4 MB | Half of it may wait to be sent. That holds the answers to 5,000 requests at once, as many as fit in a session's request stream, if none has more than three matches (`RfqServiceTest`). 1 MB did not, see [note 31](31-run-it-all.md). Aeron's own 16 MB would take 1.5 GB for 32 connections |
| Term of a request stream | 1 MB | Room for 5,000 requests that wait to be sent |
| Window | Aeron's 128 KB | Enough for 10 MB a second in one session if it is read every 10 ms. A larger one only lets a longer queue build up |
| Longest sleep when idle | 100 µs, also in the driver | Aeron's 1 ms is all that a round trip may take |
| Socket buffers | 2 MB | So that a burst from all sessions at once is not lost and sent again |
| Ring for clients | 1 MB | A whole list at once, if few clients have pairs of their own |

## Worth understanding

- **How long has a request waited?** It does not say when it was sent, and clocks may differ. But the driver counts how far a session's requests have arrived. So we note that position
  and the time. Until we have read up to there, each request before it has waited at least since then. That costs one read of a counter, and is never unfair. It can be late: a request
  that came just after the mark may wait nearly twice as long before anyone knows. Hence 100 ms, where the client gives up after 250.
- **`BUSY` drains the queue.** Such an answer is short and needs no matching, so we catch up with what is still worth answering.
- **An engine that was replaced can come back from its buffer.** Its last quotes may be read after the new engine's first. If they counted, the price would be old, and belong to the old
  engine again, so that losing it removed the good price. So each price has an owner, and one that came earlier cannot take it.
- **No handler says that an image has gone.** Aeron calls those on a thread of its own. But it marks an image as closed first, and nothing can be read from it after that. So the service
  thread looks for itself, and no quote can slip in after the prices were removed.
- **`ADMIN_ACTION` is not a refusal.** Aeron was moving to the next term. The second attempt goes through.
- **A change is whole because there is one thread.** It is applied between two requests, never during one.

## What it takes

A trial with a throwaway program, the service in a process of its own over UDP, 32 sessions, 5,000 clients and 10,000 to 20,000 quotes a second. **An indication, from a shared desktop
(9800X3D, load 2 to 3), without the pipeline, 6 s for each rate, and a client thread that spins. Feature 31 measures it properly.**

| Requests a second | Round trip p50 | p99 | p99.9 |
|---|---|---|---|
| 10,000 | 143 to 154 µs | 166 to 246 µs | 191 to 595 µs |
| 50,000 | 30 to 32 µs | 35 to 37 µs | 68 to 73 µs |
| 150,000 | 17 to 19 µs | 26 to 52 µs | 107 to 409 µs |

All were answered, and none with `BUSY`. It is slower when there is less to do, because then the threads sleep between requests.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Threads that sleep at most 100 µs | A core to spare for everything else | They wake some thousands of times a second even when idle |
| An answer that a session does not take is dropped | One slow client delays nobody | That client must ask again |
| The service thread opens the answer streams itself | No handover | Aeron takes a lock of its own for that, and for closing. Only when sessions come and go, never for a request |
| `BAD_REQUEST` before the rate | Nobody pays for a mistake | Bad requests are not limited. They cost us less than good ones |

## Known gaps

- The number of sessions is not limited, as only our own gateways may connect. Each one takes 15 MB of shared memory once its buffers have been used.
- A session whose answer stream Aeron refused is not tried again. Its client hears nothing and must connect anew.
- If the newest engine dies without a word, an older one that is still there takes over only once Aeron has given up the image, after 10 s.
- Thousands of requests at once on one session, each for ten matches, cause more answers than may wait. The rest are dropped and counted in `answersDropped`. See note 28 for figures.
- Time that a request spends in the socket or the driver before it is read does not count as waiting.

## Check your understanding

1. The ring was full when a client's change came. How does the instance get it, and how does the desk see that it is missing?
2. Why does the list's state have to be compared by the service thread, and not by the thread that reads it?
3. A session has 1,000 requests waiting and another one has one. When is that one answered?
4. A request is answered `BUSY`. Which two counters tell why, and which one did not change if the session had stopped reading?
