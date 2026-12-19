# 00: Build groundwork

## What changed

- Gradle 8.10 to 9.9.4. Gradle 8.10 cannot run on JDK 25 (`Unsupported class file major version 69`).
- Java 25 toolchain, and the Docker base image to match.
- Shadow plugin moved to its current id, `com.gradleup.shadow`.
- Added the LMAX Disruptor and JUnit.
- Added `AeronIpcSmokeTest`.

## Worth understanding

**The smoke test is the smallest complete Aeron system.** A Media Driver moves the bytes, an `Aeron` client talks to it
through shared memory, and a `Publication` and `Subscription` meet on a channel and stream id. `aeron:ipc` never touches
the network. `offer` returns a negative value when it cannot accept the message and `poll` returns 0 when there is nothing
to read, so both sides decide for themselves how to wait.

**`--add-opens java.base/sun.nio.ch=ALL-UNNAMED`** lets Aeron and Agrona reach JDK internals they use for performance.

**Version pinning.** Aeron 1.46.7 requires Agrona 1.x. Recent `sbe-tool` releases require Agrona 2.x, so Feature 1 should use
`sbe-tool` 1.33.2 unless we upgrade Aeron too.

## Known and left alone

- On JDK 25, Agrona 1.23.1 prints a `sun.misc.Unsafe` deprecation warning. Upgrading Aeron and Agrona would be its own PR.

## Run it

```bash
./gradlew clean test shadowJar
```
