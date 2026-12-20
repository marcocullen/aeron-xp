# 29: RFQ page

## What changed

A page to ask for a quote as any client, at http://localhost:8083/rfq/, and the gateway that serves it: `./gradlew rfqGateway`. It shows the matches, how old each price is
while you look at it, where the time of the round trip went, and the way of one price from the vendor. The contract is [RFQ.md](../RFQ.md), "The page" and "HTTP".

The page alone, against a stand-in with faults such as each status, no answer, or clocks that do not compare:

```bash
node dashboard/mock-rfq.mjs    # http://localhost:8093/rfq/, faults on http://localhost:8093/mock
```

![Asking four times a second. The figures are the mock's](../images/rfq-page.png)

| Asked three seconds ago: stale | On a phone |
|---|---|
| ![Stale prices in the dark](../images/rfq-page-dark.png) | ![Narrow screen](../images/rfq-page-narrow.png) |

```mermaid
flowchart LR
    P["page"] <-->|"POST /quotes<br/>GET /clients"| H["HTTP threads<br/>check, then wait"]
    subgraph gateway
        H -->|"queue, at most 64"| A["GatewayAgent<br/>one thread"]
        A -->|"future"| H
    end
    A <-->|"5001, 5002"| S["RFQ instances"]
    C["control service"] -->|"4002: names and tiers"| A
```

| Class or module | Knows |
|---|---|
| `GatewayAgent` | Who waits for which answer. It alone touches the RFQ client |
| `RequestReader`, `QuoteAnswer` | What the page may send, and what it gets: names for ids, and no number that a browser would round |
| `ClientNames` | Names and tiers, without what the desk has set |
| `QuietIdleStrategy` | When to sleep |
| `rfq/request.js`, `answer.js`, `headline.js`, `parts.js`, `asker.js` | The page without its DOM |
| `ports.js` | Links between pages of three services |

`StrictJson` and `JsonPost` moved from `control` to `json`, as two services use them now.

## Worth understanding

- **Nested times, not four clocks.** The page measures the whole, the gateway its part, the client library the round trip, and the service itself. Each lies inside the one before,
  so each part is a difference of two durations. No clock is compared with another machine's.
- **The way from the vendor does compare clocks.** So it is only shown if that makes sense. The instance says whether the vendor and the engine share its clock. It cannot know whether the gateway
  does, so the gateway looks: an answer that left before we asked, or after we had it, came from another clock.
- **A price never looks younger than it is.** Where we do not know how long something took, such as the way back to the browser, the longest it can be is added.
  The browser's fine clock may stand still while the machine sleeps, so the wall clock counts too, and the larger one wins.
- **A late answer.** Each question has a number, and an answer is shown unless a newer one already is. It always stands under its own question.
  If that is not the one in the form, or not the newest one asked, the answer is dimmed and the heading says "Earlier question" (`headline.js`). Nobody may take a seller's price for a buyer's.
- **Keep asking, when answers are slow.** The next question is out as soon as an answer is there, so the page is always waiting. The last answer stays meanwhile, and its age tells. Saying "waiting" in
  between would hide every answer, and a screen reader would never stop.
- **Rows are kept, and only their text changes.** A click is a press and a release on the same element, and the focus belongs to an element too. Four times a second new rows would lose both.
- **Nobody looks, nobody asks.** In a hidden tab asking stops, as it would keep the gateway awake and use up the client's allowance.
- **The browser is most of it.** Asking over Aeron takes a few hundred microseconds, and the page waits about a millisecond. The page says so, with the figures of this answer. When the first instance
  was silent, the largest part is the wait in the gateway, and it says that instead.
- **Two kinds of nothing.** `NO_PRICE` is an answer, with 200. Nobody answering is 504. The page has different words for each, and for a gateway that is busy or gone.

## What it takes

A trial with the real service, two instances, and quotes and clients from a test: 5,000 clients, 2,000 quotes a second. One shared Linux desktop (9800X3D, 8 cores), load about 1 to 2. **An indication.**

| | |
|---|---|
| Gateway, nobody asks | 0.9% of one core, with 5,000 client records a second coming in, five times the usual |
| Kept awake by a request a second | 24% of one core. It would be this all the time without `QuietIdleStrategy` |
| First request after a quiet time, with `curl` | 1.0 ms |
| The page, four a second, 61 asked | 1.1 ms in the middle, 2.0 ms at most. Over Aeron 233 µs and 361 µs |

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A thread of HTTP waits for its answer | Simple to follow. They are virtual, so waiting is cheap | At most 64 at once, then 503. Enough for a page, not for a platform |
| The gateway checks the request too | The page can say what is wrong at the field | The rules are in two places. `RfqRequest.check` is shared |
| Threads that sleep when nobody asks | A core to spare | 24% of a core while somebody does |
| 502 for a number above 2^53 - 1 | No price is ever rounded without a word | No answer at all, if one match has such a number. No real price has |
| The address names each port that is not the usual one | No configuration, and it works for any set of ports | The first page must be told |
| Stale after 2.5 s, "a newer one" after 1 s | The page agrees with the engine and the service | The two limits are written down in JavaScript again |

## Known gaps

- `run.sh` and Docker do not start the gateway yet. Feature 31 does, and adds `RFQ_PORT`.
- It was tried with the real service and prices made up by a test, not in the whole pipeline.
- There is no login. Whoever can open the page can ask as any client, and it uses up that client's allowance.
- Stopping the gateway may cut a connection before its 503 is out. The page then says that the gateway cannot be reached.
- A browser's clock is coarse on purpose, 0.1 ms in Chrome and up to 1 ms in others. So the browser's part is only as exact as that.
- The age's words follow the usual repeat of a second. They do not know whether the engine really has sent a newer price.

## Check your understanding

1. Why can the page show the round trip in parts when the service is on another machine, but not the way from the vendor?
2. You ask, change the amount and ask again. What is on the screen if the first answer comes before the second one, and what if it comes after?
3. An instance is killed while you keep asking. What does the next round trip look like, and which part has grown?
4. A price shows 0.9 s when it arrives and "there is a newer one" a moment later. Is anything wrong?
5. Why does the gateway's HTTP thread not call the RFQ client itself?
