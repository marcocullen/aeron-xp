# RFQ: questions for a business conversation

General notes on building a request-for-quote service. The figures are from this project's own tests, on one machine.

## Take these three into the room

1. **What does our price promise, and for how long?** Is it firm, or only information?
2. **Why do we reject today?** Can we see examples, with client and time?
3. **Who owns each step,** from request to trade?

Opener: "When we show a client a price, is it a promise or just information? If they click, must we trade at it, and for how long?"

If you can't answer: "I don't want to guess. I'll find out and come back to you by tomorrow."

## The promise and last look

Last look is a final check when the client accepts: has the market moved too far since we quoted?

- **Without it:** "This price is yours for 2 seconds." We carry the risk.
- **With it:** "This price is probably yours." The client carries the risk of a refusal.

Ask:
- Do we refuse only when the move hurts us, or in both directions?
- How long does the check take, and what have clients been told about it?

## If they say...

**"Clients click and get rejected. Can't you make it faster?"**
> Maybe, but I'd like to know why we reject first. It could be a delay between showing the price and getting the click, or our own rule on how far the market may move. Can you give me a few examples?

If most of the time is the client deciding, speed won't fix it. The options are a wider price held for longer, or a looser limit. Both cost money.

**"Let's hold every price for five seconds and never reject."**
> That gives every client five free seconds to see where the market goes, and the sharpest ones will only deal when we're wrong. Could we hold for less time, or only for smaller sizes and clients whose flow we know, and price in the cost?

How to spot it: **markout**. Does the market regularly move against us just after a client's deals? Say "flow that costs us money", not "toxic".

**"How long will it take?"**
> I can't give you an honest date yet. We'll agree the boundary between pricing and RFQ, measure each step, and come back by [day] with where the time goes and what a first release could contain.

## The boundary between pricing and RFQ

Pricing delivers fresh tier prices. RFQ owns everything from the client's request to the trade. To settle:

- **What crosses it?** Price, size, quote id, the time it was made, and a clear "stop using this".
- **How old is too old?** "No older than X ms" can be tested. "As quick as possible" can't.
- **Who does the final price check?** RFQ needs the current price for it.
- **Who owns the whole journey?** Each side can hit its target while the client still waits too long.

## A price for one client

Ask: **who can change a client's price today, is it by hand or from a risk engine, and can we explain each change afterwards?**

A safe order to build it: a trader changes it on a screen, then a risk engine suggests and the trader approves, then it is automatic within limits
the desk sets, with an off switch. Keep two things apart: a **client's margin** (who is asking) and **skew** (what we hold and want to reduce).

## Price rates in this project

All 28 pairs, four tiers.

| | Prices a second |
|---|---|
| Ticks in | 200,000 |
| Out, from the throttle alone | about 9,800 |
| **Out, with breakouts** | **about 10,600** |
| Of these, Platinum | about 6,300 |
| Out, at 1 million ticks in | about 10,900 |

Conflation keeps only the latest price, the throttle sets the pace, and breakouts send big moves early. RFQ is separate: one
instance held 190,000 *requests* a second.

Ask about the real system: what are our rates today, normally and at peak?
