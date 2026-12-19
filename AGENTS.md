# AGENTS.md

Conventions for agents working in this repository.

## Branching and worktrees

- Never commit on `main`. Work on a branch: `feature/NN-name` for features, `fix/...` for fixes, `docs/...` for docs (see PLAN.md for feature naming).
- Default to working on a branch in the main checkout. Branch switches are cheap here and every worktree pays its own costs: a full re-checkout, its own `build/` directory, and a fresh Gradle build.
- Use a git worktree (`git worktree add ../aeron-xp-<name> -b <branch>`) when:
  - work must be isolated from an in-progress checkout — long-running experiments, risky refactors;
  - another agent is working in the main checkout, or you need to build or test while that checkout stays on another branch;
  - untracked files in the main checkout must not follow you across branch switches.
- Remove a worktree when its branch is merged or abandoned: `git worktree remove ../aeron-xp-<name>`.

## Project specifics

- Tests need `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` (Aeron and Agrona reach into JDK internals). The Gradle tasks and `run.sh` already pass it; add it to any hand-run `java` command.
- Run the suite with `./gradlew test`. A filtered run leaves stale results in `build/test-results/`; check the counts, not just the exit code.
- The price path is hot: no allocation on the hot path, no exceptions, single-writer counters (`incrementOrdered`). Keep it that way.