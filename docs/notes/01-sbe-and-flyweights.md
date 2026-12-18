# 01: SBE and flyweights

## The exercise

Implement `VendorQuoteCodec` until `VendorQuoteCodecTest` passes. The test is the specification.

```bash
./gradlew test
```

## Where to look

- The schema: `src/main/resources/sbe/pricing-schema.xml`.
- The generated code, after `./gradlew generateSbe`: `build/generated/sources/sbe/org/starquake/sbe/`. Start with
  `VendorQuoteEncoder` and read what `wrapAndApplyHeader` and `levelsCount` actually do.

## Questions to answer in your own words

1. What state does a flyweight hold, and where does the data live?
2. Why must the group's level count be given before the levels are written?
3. The fields must be read in schema order around the group. Why can't the decoder jump anywhere?
4. The allocation test passes or fails on where you write `new`. Why?
