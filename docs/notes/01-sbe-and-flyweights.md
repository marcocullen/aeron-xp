# 01: SBE and flyweights

## What changed

An SBE schema, code generation in the build, and `VendorQuoteCodec` with tests.

## Where to look

- The schema: `src/main/resources/sbe/pricing-schema.xml`.
- The generated code, after `./gradlew generateSbe`: `build/generated/sources/sbe/org/starquake/sbe/`. Start with
  `VendorQuoteEncoder` and read what `wrapAndApplyHeader` and `levelsCount` actually do.

## Check your understanding

1. What state does a flyweight hold, and where does the data live?
2. Why must the group's level count be given before the levels are written?
3. The fields must be read in schema order around the group. Why can't the decoder jump anywhere?
4. The allocation test passes or fails on where you write `new`. Why?

## Trade-offs

| Choice | What we gain | What it costs |
|---|---|---|
| SBE, not Protobuf or JSON | Fixed offsets, no parse step, no allocation | Rigid layout; fields are read in order around groups; schema changes need care |
| Copy into `LadderQuote`, not pass the decoder on | The quote outlives the receive buffer; later stages do not depend on the wire format | One small copy per message |
| Fixed-size arrays of 10 levels | No allocation, contiguous memory | A hard limit, and unused space for shallow ladders |
| `long` in units of 1e-8, not `double` | Exact arithmetic and equality | Scale must be applied at the edges; multiplying two scaled values can overflow |
