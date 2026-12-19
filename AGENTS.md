# AGENTS.md

Conventions for agents working in this repository.

## Branching and worktrees

- Never commit on `main`. Work on a branch: `feature/NN-name` for features, `fix/...` for fixes, `docs/...` for docs (see PLAN.md for feature naming).
- Work in a git worktree by default: `git worktree add ../aeron-xp-<name> -b <branch>`. Several agents often work here at once, and switching branch in the main checkout changes the files under whoever else is using it.
- Work in the main checkout only if the owner asks for it, and only if `git status` is clean.
- Remove a worktree once its branch is merged or abandoned, but only one you created yourself, and never with `--force`.

## Project specifics

- Tests need `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` (Aeron and Agrona reach into JDK internals). The Gradle tasks and `run.sh` already pass it; add it to any hand-run `java` command.
- Run the Java tests with `./gradlew test` and the dashboard tests with `node --test dashboard/test/*.mjs`. A filtered Gradle run replaces the results of a full one, so finish with an unfiltered run.
- Run only one pipeline at a time on a machine. `run.sh`, the Gradle run tasks and the Docker topologies use fixed ports.
- The price path is hot: no allocation on the hot path, no exceptions, single-writer counters (`incrementOrdered`). Keep it that way.
