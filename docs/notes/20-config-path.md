# 20: Config path and control service

## What changed

What the desk sets now travels from an HTTP request to a map on the pricing thread, without a lock or a wait on that thread.
The rules are in [CONTROL.md](../CONTROL.md). Nothing uses the map yet: tiered pricing (10) and the wiring (22) do.

```mermaid
flowchart LR
    P["control panel"] -->|"POST /changes"| H["ChangesHandler<br/>a thread per request"]
    subgraph S["control service"]
        H --> CS["ConfigStore"]
        CS -->|"first"| F["config.json<br/>audit.jsonl"]
        CS -->|"then swaps<br/>an array"| A["ControlAgent<br/>one thread"]
    end
    A -->|"stream 4001"| C
    subgraph E["pricing instance"]
        C["ConfigAgent<br/>config thread"] -->|"ring"| M["ProductConfigMap<br/>pricing thread"]
    end
    E -->|"quotes, every tier"| A
    A -->|"4 a second"| P
```

A pricing process starts its side in a few lines, and gives `configs()` to the pricing thread:

```java
ConfigPath path = ConfigPath.launch(aeron, configChannel, PairRegistry.DEFAULT, countersManager);
ProductConfigs configs = path.configs();
```

| File in the state directory | What is in it |
|---|---|
| `config.json` | Every cell but House, in the form of a request, each with its `revision` |
| `audit.jsonl` | A line for each cell changed: `time`, `pair`, `tier`, `old`, `new` |

## Worth understanding

- **Repeating replaces asking.** The service says everything again every second. A lost message, an instance that starts late
  and a full ring are then one and the same problem, and the next repeat solves it. It costs 140 small messages a second.
- **It only works if a drop is forgotten.** `ConfigAgent` remembers a revision after the ring has taken it, not before.
  The other way round, the repeat would be "not newer" and the change lost for good.
- **The sender has no queue.** It compares the cells there are with the cells it has sent, and marks the ones that differ.
  A cell that cannot go out stays marked. If it changes twice in the meantime, only the newest goes out.
- **Two ways to share without a lock.** In the engine nothing is shared but the ring, because the pricing thread may not
  allocate: values are copied into objects made at the start. In the service garbage is fine, so a change builds a new array
  and swaps one `volatile` reference. Whoever is reading keeps a complete old one.
- **Saved before sent.** The other way round, a crash could leave clients with a price that no file explains. The file is
  written next to the old one and moved into place, so there is always a whole one.
- **A damaged file stops the start.** Starting with the standard settings instead would quietly undo what people agreed on.
- **The revision is a time that never goes back.** A plain counter would start again at 1 if the file were lost, and every
  instance would ignore the desk until it caught up.
- **A start gives every cell a new revision.** Someone may have repaired the file or put back an older one. Under the old
  revisions an instance that kept running would ignore what is in it, and the panel would still say *live*. The price is
  one `CONFIG` quote for each cell after a restart.
- **Four tiers, one socket.** Aeron opens a socket for each subscription to port 0, and a multi-destination cast sends every
  stream to every one. Reading four tiers would make the pricing box send everything four times. A `tags` parameter in
  the channel makes the four subscriptions share one.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A config thread in the engine | Decoding, checking and 139 useless repeats a second stay off the pricing thread | A ring, and up to a few duty cycles of delay |
| At most 10 changes a cycle | A change to every cell does not hold up a price | The last of 140 waits for 14 cycles |
| Whole cells, never differences | Any one message is enough | 70 bytes where 12 might do |
| Jackson, in the service only | Strict parsing of what strangers send | A dependency. A test keeps it out of everything else |
| Every mistake is refused, also an unknown field | A typing error cannot become a price | A newer panel cannot talk to an older service |
| One thread for sending, reading and the snapshot | No locks around Aeron or the prices heard | While it writes a snapshot, quotes wait in Aeron's buffer |

## What we saw

The service over UDP on an M4 Max, with a stand-in for the engine sending 50,000 quotes a second: all of them counted, nothing
sent again by Aeron, about half a core. It had one socket for the four tiers.

## Known gaps

- `basedOnRevision` must be the cell's revision exactly. One that is higher than ours, from before the state was lost, is also
  a conflict.
- A list with no changes is a 400. Beyond the statuses in CONTROL.md there are 404, 405, and 500 when a change could not be
  saved, in which case nothing has changed.
- A crash between the line in the audit and the move of the file leaves a line for a change that never happened.
- What somebody changes in `config.json` by hand takes effect at the next start, and is not in the audit.
- A panel that was open during a restart gets a 409 for its first edit.
- A wrong request gets at most 200 problems back, with long texts cut short, so that a small one cannot ask for a huge answer.
- The map holds every pair, and the listener is told about every pair. An instance must itself skip those it does not own.
- If two instances price the same pair, the panel shows whichever it heard last, and the sum of their rates.
- The audit file grows for ever, and does not say who made a change: there is no login.

## Check your understanding

1. The ring is full and a change is dropped. Who sends it again, and what if the desk changes the same cell before that?
2. Why may the service build new objects for each change, when the engine may not?
3. Both panels are open and both change EURUSD Gold. What does the slower one see, and how does it know what to do next?
4. The clock of the control host is set back an hour. What are the next revisions?
5. The control service is down for an hour. What do clients see?
