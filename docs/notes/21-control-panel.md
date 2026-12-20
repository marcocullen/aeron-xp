# 21: The control panel

## What changed

A page where the desk sees every price it shows, per pair and tier, and changes how it is made. It reads the messages of the
control service and sends changes back ([CONTROL.md](../CONTROL.md), sections 1, 5 and 7). The service serves it at
http://localhost:8081/control/. The dashboard and the panel link to each other.

To see it without the rest, there is a stand-in with a made-up market. It needs only Node.

```bash
node dashboard/mock-control.mjs                # http://localhost:8091, faults on http://localhost:8091/mock
node dashboard/mock-control.mjs --fault=slow   # start with a fault
node --test dashboard/test/*.mjs
```

| Part of the page | What it is for |
|---|---|
| Blotter | 28 pairs by 4 tiers, for 1M: bid, ask, spread, skew and state. ✕ pulls a cell or a pair, Pull a tier. Nothing here resumes |
| Ticket | The selected pair: every field for the four tiers, pull and resume, what the throttle really does, and the price of every size |
| Staged | What will change, what is wrong with it, and what became of the last request |
| Line under the header | The keys, and in their place an alarm when something is wrong. Always one line, so nothing moves |

```mermaid
flowchart LR
    S["control service"] -->|"events, 4/s"| T["stream.js"]
    T --> D["desk.js<br/>states, staged edits,<br/>conflicts, pending"]
    F["fields.js<br/>units and limits"] --> D
    P["price.js<br/>the pricing rules"] --> D
    D --> V["blotter, ticket, tray<br/>the only code with a DOM"]
    D --> N["sender.js<br/>send, pull, resume"] -->|"POST /changes"| S
```

## Worth understanding

- **Staged, sent, pending, live.** Four different things. Staged is only on this page. Sent is accepted and saved by the service.
  It is pending until an engine has put the new revision in a price, and only then live. "Pulled" without "off" means that
  clients may still have the price.
- **A pull is not an edit.** It goes at once and leaves staged edits out. It also does not give up: after a conflict or a lost
  connection it reads the newest configuration and tries again for 10 seconds, because off is right whatever else has changed. It
  waits only 1 second for each answer, or one lost request would use up all ten. If the late request was taken after all, the
  revision makes the next one harmless. A send is never repeated by itself: what the trader decided was based on what they saw.
- **Off is only off when an engine says so.** A pull that failed or takes more than a second is named in the alarm until an
  engine has confirmed it, and "Pull again" pulls all of those. After the service restarts it has not heard the engine yet. Then
  every cell is pending, also those that are set to off.
- **What looks off is pulled too.** Someone may have resumed it since the last message. Only the service knows, so a pull is always sent.
- **Pull and Resume never share a place.** A button that changes from one to the other turns a second click into the opposite, and
  with two traders the first click may not be yours. A pull button only ever pulls.
- **Resuming is never urgent.** One cell goes at once. More than one always asks, and names those that the last pull from this page
  did not switch off: they may be off for a reason. Then it resumes the cells it asked about, and none that changed since.
- **On and off are not a field.** So they are never staged or copied, no send can resume anything, and a pull never conflicts with
  an edit. The preview of a cell that is off shows the price it would have if it were on.
- **No answer is not a no.** After a timeout the change may have been taken. The edits stay staged, and if the next message shows
  them in place they are dropped.
- **Whose change is it?** Each edit remembers the configuration it was made on. A higher revision that we did not cause is a
  conflict, often seen before sending. "Keep mine on top" moves the edit to their configuration. Our own pull is not a conflict.
- **Whole numbers until the last moment.** `0.1 + 0.2` is not `0.3` in floating point. Values stay in ticks and microseconds, and the
  decimal point is put in and taken out of the *text*.
- **The preview doubles everything.** The middle of an odd spread is half a tick. Doubled, it is a whole number, so the rounding
  is that of the pricer.
- **The preview can be a tick off.** The pricer starts from the book. The panel only has the house view, which has been rounded
  out to a tick already. Close to the maximum spread, that tick can decide whether there is a price at all.
- **Stale depends on the cell.** An idle cell is sent every second, but never sooner than its interval. So it is stale 1.5 s after the
  longer of the two.

## When it asks again

The service would take these changes. They are guards against a slip of the finger, in `unusual.js`.

| Change | Asks when |
|---|---|
| Markup, minimum spread | It moves by more than 2 pips |
| Skew | It moves by more than 1 pip |
| Interval, breakout, floor | It becomes 10 times larger or smaller, or a time goes to 0 |
| Price | A size that has a price would lose it, or our bid reaches the market's ask, or our ask its bid |
| Number of cells | More than 28, which is one tier on every pair |
| Pull | Only for everything |
| Resume | Always, but for a single cell |

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Staged edits | Several changes become one, and can be checked first | One more step, and one more state to explain |
| All or none | The desk never ends up half changed | One conflict holds back the rest until it is settled |
| The pricing rules again, in JavaScript | The effect is seen before it is sent | Two copies of the rules. The test compares ours with the prices in `sample-desk.json` |
| A send freezes the edits until it is answered | No doubt about what was sent | Up to 10 s without editing if the service hangs. Pulling still works |
| The page writes only what changed | 28 x 4 cells four times a second cost little | More code than building the table again |
| A row of 22 to 30 pixels | Everything on one screen | Small type |

## Known gaps

- The page only knows about its own last pull, until it is reloaded. Before that, or after someone else's, it names every cell.
- If one of the cells to resume is changed in the moment that the request is on its way, none of them is resumed.
- The time to live is counted from the click to the message that shows it, so up to 250 ms of it is waiting for the message.
- Staged edits and pulls that are still being tried live in the page. A reload loses them, after a warning from the browser.
- No login and no name: the panel says that someone else made a change, and cannot say who.

## Check your understanding

1. You pull EURUSD for Gold and the cell says "Pulling" for five seconds. Can a client still deal on the last price?
2. Why may a pull be sent again after a conflict, when a changed skew may not?
3. Market 100 / 101 in ticks, minimum spread 2, no markup. What does the client see, and why not 2 wide?
4. You stage a skew, and then pull the cell. What happens to the skew, and what happens if you press Send after that?
5. The stream is down, but `POST /changes` still works. Why can you pull but not send?
