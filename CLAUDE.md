# StreamRS

StreamRS is a read-only RuneLite plugin that filters gameplay events using a remotely served config.
The server picks events, predicates and reporting; the player approves what is shared and where it goes.
Java 11 and Gradle. Docs are in `README.md` and `design/`; fixtures and manual walkthroughs are in `fixtures/README.md`.

## Commands

Run from the repository root in PowerShell. Extra arguments go to Gradle; quote `-P` options.

- `.\tools\dev.ps1 test` runs the Java tests.
- `.\tools\dev.ps1 check <config> [cases]` compiles a config offline and replays cases. Add `-Ploopback` for fixtures.
- `.\tools\dev.ps1 serve <fixture>` starts the loopback fixture server (long-running).
- `.\tools\dev.ps1 run` launches RuneLite against the fixture server (long-running).
- `.\tools\dev.ps1 jar-check` builds the player jar and fails if test or dev code is in it. Run it after touching `src/main`.
- `.\tools\dev.ps1 coverage` prints line and branch coverage of `src/main` per class.
- `.\tools\dev.ps1 live-check` runs the tests, then the TLS loopback live check (about 2 minutes).
- `.\tools\dev.ps1 bump <version>` sets the plugin version.

## Rules

- Nothing test or dev related goes in `src/main`: no fixture URLs, loopback allowances, auto-approval or launcher hooks. Those belong in `src/test` or `src/fixtureServer`.
- When interacting with Cloudflare, use the cf CLI unless the project has a Wrangler configuration file.
- Whenever a change is ready for the user to test, include the exact copy-pasteable commands in the final response, even if they are unchanged or already documented. Show required setup commands in order and say which terminal runs each long-running process.
- RuneLite launch commands given to the user must include the output filter. `dev.ps1 run` and `dev.ps1 serve` apply it, so give those rather than raw `gradlew` commands. Narrow the output further when the test calls for it.

## Current work

A behavior-preserving cleanup is in progress: no new features, less code and fewer redundant tests. The plan is kept in the StreamRS Claude project chat; there is no copy in this repository.
