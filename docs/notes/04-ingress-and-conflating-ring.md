# 04: The ingress thread and the conflating ring

## What changed

`org.starquake.engine` is the first half of a pricing instance. `IngressAgent` reads every feed handler's stream, keeps
the pairs in its `ShardConfig`, combines the LPs' ladders into one `CompositeBook` per pair, writes it to
`LatestBookStore` and announces the pair on `ConflatingRing`. There is nothing to run yet: PR5 adds the pricing thread.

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
  the last update is never announced. A full-fence atomic on each side prevents it.
- **False sharing.** Versions and flags for different pairs are 128 bytes apart, so a write to one busy pair does not
  take the cache line another is using.
- **Why the ring cannot fill.** A pair is queued at most once, but `EventPoller` frees entries only after a whole batch.
  While a batch of every pair is held, every pair can be queued again, hence twice as many entries as pairs.
- **The composite.** Bands are full amount: an LP's price for size V is that of its smallest band of at least V. The book
  has every size any LP quotes, with the best bid and ask among the LPs that can fill it. A tie goes to the lower LP id.
- **Shard by pair, not by vendor.** See [TOPOLOGY.md](../TOPOLOGY.md).

## Trade-offs

| Choice | Gain | Cost |
|---|---|---|
| Seqlock, not a triple buffer per pair | One copy of the book, no index swapping | A reader may have to retry, without bound if the pair never pauses |
| Disruptor ring, not a hand-rolled SPSC `int` ring | Proven sequencing and padding | An event object per entry, and batch release forces 2 x pairs |
| Combine in ingress | Only one finished book crosses threads | Ingress does work for updates that are later conflated |
| Decode into a scratch quote, then copy | Codec unchanged, rejects touch nothing | One extra copy per quote |
| Seqlock even when both agents share a thread | One code path, so replay tests the real thing | A few ordered stores for nothing |
| LP ladders in an array indexed by LP id | No hashing, stable iteration order | Sparse if ids are large |

## Known gaps

- An LP that goes quiet stays in the composite for ever.
- The composite can be crossed (best bid above best ask), and nothing rejects it.
- The composite is keyed by pair only, so a forward would mix with spot. The feed handler sends only spot today.

## Check your understanding

1. There is only one writer. What goes wrong without the seqlock?
2. The reader clears `pending` before it reads the book. What is lost if it clears it afterwards?
3. The ring has one entry per pair and no batching. Could it fill? What changes with batching?
4. LP A quotes 1M and 5M, LP B quotes only 3M. Which LPs can set the price at 1M, 3M and 5M?
