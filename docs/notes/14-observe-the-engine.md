# 14: Observe the engine

## What changed

`PricingAgent` notes the time at every stage and tells an `EngineObserver`. The contract is in
[OBSERVATION.md](../OBSERVATION.md). `PricingMain` still passes `EngineObserver.NONE`: one line changes when the observation
core is merged.

```mermaid
flowchart LR
    subgraph Q["for each quote: onQuoteStored"]
        R["read"] --> S["stored"]
    end
    subgraph P["for each price sent: onPriceSent"]
        T["taken"] --> A["aggregated"] --> PR["priced"] --> SE["sent"]
    end
    S -->|"waits in DirtyPairs<br/>dirtySince"| T
    PR -.->|"refused: not reported,<br/>the waiting times are kept"| S
```

## Worth understanding

- **Three times belong to the pair, not to one quote.** Several quotes can end up in one price. So `UnpricedTimes` keeps,
  for each pair, the newest and the oldest receive time, and when the pair first had something new.
- **Newest and oldest answer different questions.** The newest says how fast we are. The oldest says how long news can wait
  behind a burst. Only showing the newest would hide what conflation costs.
- **They start again only when a price is sent.** If a refusal cleared them, a pair that waited a second would look like it
  waited a microsecond. A pricing step that throws does not clear them either.
- **Newest is worked out, not assumed.** A quote the feed handler had to send again arrives behind newer ones. So we
  compare the receive times instead of taking the last.
- **A withdrawal is timed like a quote.** It changes what the client sees, and "stop" is the message that should be
  fastest. A withdrawal with nothing to remove is not timed, because no price will come of it.
- **No observer, no clock.** With `NONE`, the agent's clock is replaced by one that returns 0. Otherwise it would read the
  time twice per quote and four times per price for nobody. A test fails if the clock is read.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| `stored` is also `dirtySince` | One clock read less per quote | None: it is the same moment |
| Refused attempts are not reported | One record per client quote | Work on refused attempts shows up as waiting |
| The publisher reads the clock itself for the message | The send time is on the wire even with no observer | One more read per price, about 8 ns |
| The clock is swapped once, in the constructor | No `if` at each stage | A reader must know that times are 0 with `NONE` |

## Known gaps

- With no client, pairs wait until one comes. The first price of each pair then reports that whole wait, in
  `DIRTY_WAIT` and `QUOTE_AGE`. That is what the contract asks for, but it sets the maximum since start. Start the client
  before the vendor when measuring.
- Nothing has been measured with a real observer yet.

## Check your understanding

1. Ten quotes are folded into one price. How many calls does the observer get, and which receive times are in the last?
2. A quote is refused twice and then sent. Where does the lost time show up?
3. `TICK_TO_QUOTE` is low and `QUOTE_AGE` is high. What is going on?
4. Why must a price that threw keep its waiting times?
