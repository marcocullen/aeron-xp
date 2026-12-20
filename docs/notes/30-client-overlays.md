# 30: Client overlays

## What changed

The desk can set a price for one named client: for all pairs or for one, or pull it. The control service makes up 5,000 clients, keeps
what is set for them, sends it to the RFQ instances and says which of those have it. The contract is [RFQ.md](../RFQ.md), "Overlays" and "HTTP".

The page is http://localhost:8081/control/clients/, or `.../clients/#2` for client 2. It and the control panel link to each other. The stand-in
from [note 21](21-control-panel.md) has it too, with faults such as an instance that lags or is gone:

```bash
node dashboard/mock-control.mjs    # http://localhost:8091/control/clients/, faults on http://localhost:8091/mock
```

![The page: the clients found, what is set for one of them, and the staged changes](../images/client-overlays.png)

| In the dark, with an instance that lags: a pull is not confirmed | On a phone |
|---|---|
| ![Alarm: not confirmed off](../images/client-overlays-dark.png) | ![Narrow screen](../images/client-overlays-narrow.png) |

```mermaid
flowchart LR
    P["page"] -->|"POST /clients/changes"| S["ClientStore<br/>check, save, then publish"]
    S -->|"one line, synced"| L["clients-changes.jsonl"]
    S -->|"newest list"| A["ClientAgent<br/>the control thread"]
    A -->|"4002: changes, the list,<br/>count and digest"| R["RFQ instances"]
    R -->|"4003: count and digest"| A
    A -->|"GET /clients/events, 1/s"| P
```

| Class or module | Knows |
|---|---|
| `ClientReader`, `ClientValues` | What a request may say, and its limits |
| `ClientStore`, `ClientFiles` | Who may change what, and how it is saved |
| `ClientSender`, `Pace` | What goes out when |
| `RfqInstances` | What each instance has |
| `clients/overlay.js`, `book.js`, `reader.js`, `unusual.js`, `words.js` | The page without its DOM. `staging.js`, `sender.js`, `tray.js`, `fields.js` and `ask.js` are shared with the control panel |

`ControlMain` has a new argument, `<instancesChannel>`, after the client channel.

## Worth understanding

- **Saving has to be cheap, and cannot be skipped.** An answer of 200 promises that the change survives a crash. So each request is one line at the end of a file, and one
  sync. Requests that arrive during a sync wait for the next, and share it.
- **The state message counts what was sent, not what is set.** It follows the records on the same stream. If it counted a change that still waits, an instance
  with everything it was sent would not match. If it went out during the first round, an instance with a part of the list would think it had it all.
- **A digest says whether, not what.** The service remembers the digest after each change. So a report from a moment ago still tells up to which revision an instance has
  everything, and a change is "live" though others have followed it.
- **One thread, small steps.** The thread that sends the tier settings also does this. It sends at most 50 changes and 10 repeats in one turn.
- **A pair's own setting replaces the general one completely.** So pulling only the general one would leave those pairs on. "Pull client" switches off both.
- **What looks off is pulled too.** The page reads a client again at most once a second, so someone may have resumed it since. A pull always goes to the service, and tries again on the
  newest revision after a conflict. It counts as off when the service has taken the pull, or shows the client off at a later revision than we sent. The control panel does the same.
- **Pulls and edits are kept apart as on the panel.** A pull goes at once, retries and leaves staged edits alone. Resuming a client first names the pairs that were off for
  another reason.

## What we measured

One shared Linux desktop (9800X3D, 8 cores, btrfs on NVMe), other work running, load average 2 to 3. The service in one process over IPC, reading 50,000 quotes a second
at the same time, and not in the whole pipeline. So compare the rows, and do not take them for the best it can do.

| How a change is saved | p50 | p99 | One by one |
|---|---|---|---|
| Rewrite the list, sync it and the audit | 27.4 ms | 34.2 ms | some 36 a second. Too slow |
| Append to two files, both synced | 12.1 ms | | 83 a second. Too slow |
| **Append to one, synced** | 6.7 ms | 11.8 ms, max 73.5 | 100 a second held, 158 at most |

The last row is the whole request over HTTP at 100 a second. With 8 senders at once it took 460 a second, with 32 1,696, because they share syncs.

The turns in which the client part had work, with 5,000 clients and 100 changes a second, took 0.38 µs at p50, 4.2 µs at p99 and 72 µs at most.

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| A log of changes, folded in at a start | 100 changes a second, one by one | Two files to read together. They must fit, or the service does not start |
| The audit is not synced each time | Half the syncs | It is repaired from the log after a power cut, so there is more code |
| On the channel of the tier settings | No new address for the instances to know | The engine's driver receives 1,000 small messages a second, and drops them |
| A silent instance holds nothing up | One that was killed does not leave everything pending | After 3.5 s a pull is shown as off without it. The alarm says that it may still answer with what it had |
| The page asks again when a revision is new | No 5,000 clients in each event | A change by someone else shows after up to a second |

## Known gaps

- Nobody reads stream 4002 until Feature 27. Until then the page says that no instance was heard, and everything is pending. Instances were tested as a stand-in over real Aeron.
- An instance that the service has not heard since its own start is not shown, and there is no alarm for it: the service does not know how many there should be. A pull is
  then confirmed by the others only.
- An instance that was replaced for good, under another id, stays on the page as "not heard" until the control service restarts.
- A pulled pair keeps a copy of the general setting from that moment. If the general one changes before it is resumed, the pair keeps the old values. The dot and "As all" show it.
- After a restart of the service nothing is confirmed until the instances have taken over the new revisions, up to 6 seconds.
- The audit file grows for ever, and does not say who made a change: there is no login.

## Check your understanding

1. The power goes after the sync and before the answer. What does the desk see, what is set after the restart, and is it in the audit?
2. An instance reports the right count and another digest. What can be the reason, and how does it heal?
3. Gold client 2 has its own setting for EURUSD. The desk changes the markup for all pairs. What does the client get in EURUSD?
4. Why is `ClientListState` not sent in the first 5 seconds?
5. Why may eight people at once save more changes a second than one?
