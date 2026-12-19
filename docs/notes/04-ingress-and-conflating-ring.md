# 04: The ingress thread and the conflating ring

> **Replaced by [05](05-single-threaded-engine.md).** The classes below are no longer in the code; see them in
> [PR #5](https://github.com/marcocullen/aeron-xp/pull/5). The note stays because the memory ordering it explains is worth
> knowing, and because it shows what a second thread costs.

## What changed

`org.starquake.engine` is the first half of a pricing instance. `IngressAgent` reads every feed handler's stream, keeps
the pairs in its `ShardConfig`, combines the ladders of every LP on every feed into one `CompositeBook` per pair, writes it to
`LatestBookStore` and announces the pair on `ConflatingRing`. There is nothing to run yet: Feature 5 adds the pricing thread.

```bash
./gradlew test --tests 'org.starquake.engine.*'
```

## Worth understanding

- **A seqlock with one writer.** The lock is not there for a second writer but for the reader on another thread. The
  writer makes the version odd, writes, then makes it even. A reader that saw an odd or changed version reads again. The
  writer never waits.
- **Reading torn data safely.** A reader may copy half of one book and half of another before it finds out. That copy
  must not crash: `levelCount` is read once, cannot tear, and is never more than the array length.
- **The store then load trap.** The writer stores the book, then loads `pending`. The reader stores `pending`, then loads
  the book. A CPU may let a load overtake an earlier store, so with only release and acquire both can see old values and
  the last update is never announced. `getAndSet` on each side prevents it: one of the two comes first, and the later
  one reads what the earlier one wrote.
- **Why not compare-and-exchange.** It looks natural for "set it if it is clear". But when the flag is already set it
  fails, and a failed exchange is only a volatile read. The reader then has nothing of the writer's to read from, so
  nothing guarantees that it sees the new book. An earlier version of this slice had that mistake, and no test on an
  arm64 Mac ever caught it: the guarantee comes from the specification, not from a passing stress test.
- **A reader that throws.** The poller does not move past an event whose handler threw. With `pending` already cleared the
  pair could be queued again each time, until the ring filled and ingress failed. So `drain` consumes the event first and
  rethrows afterwards.
- **False sharing.** Versions and flags for different pairs are 128 bytes apart, so a write to one busy pair does not
  take the cache line another is using.
- **Why the ring cannot fill.** A pair is queued at most once, but `EventPoller` frees entries only after a whole batch.
  While a batch of every pair is held, every pair can be queued again, hence twice as many entries as pairs.
- **The composite.** Bands are full amount: a source's price for size V is that of its smallest band of at least V. The book
  has every size any source quotes, with the best bid and ask among those that can fill it. A source is one LP on one
  feed. A tie goes to the lower feed, then the lower LP id.
- **Ids off the wire are input too.** The LP id indexes an array that every rebuild scans. Unchecked, one quote with id
  65535 made each later update for that pair hundreds of times slower.
- **Shard by pair, not by vendor.** See [TOPOLOGY.md](../TOPOLOGY.md).

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Seqlock, not a triple buffer per pair | One copy of the book, no index swapping | A reader may have to retry, without bound if the pair never pauses |
| Disruptor ring, not a hand-rolled SPSC `int` ring | Proven sequencing and padding | An event object per entry, and batch release forces 2 x pairs |
| Combine in ingress | Only one finished book crosses threads | Ingress does work for updates that are later conflated |
| Decode into a scratch quote, then copy | Codec unchanged, rejects touch nothing | One extra copy per quote |
| Seqlock even when both agents share a thread | One code path, so replay tests the real thing | A few ordered stores for nothing |
| Ladders in an array indexed by feed and LP id | No hashing, stable iteration order | Sized by the highest LP id, so ids must stay dense |
| A pair whose pricing threw is not retried | One bad pair cannot spin or block the rest | It stays unpriced until its next quote |

## Known gaps

- An LP that goes quiet stays in the composite for ever.
- The composite can be crossed (best bid above best ask), and nothing rejects it.
- Books are keyed by pair only, so anything but spot is counted and dropped.

## Check your understanding

1. There is only one writer. What goes wrong without the seqlock?
2. The reader clears `pending` before it reads the book. What is lost if it clears it afterwards?
3. The ring has one entry per pair and no batching. Could it fill? What changes with batching?
4. LP A quotes 1M and 5M, LP B quotes only 3M. Which LPs can set the price at 1M, 3M and 5M?
