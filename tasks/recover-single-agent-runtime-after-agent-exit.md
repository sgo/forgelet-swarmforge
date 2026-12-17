# recover-single-agent-runtime-after-agent-exit

# recover-single-agent-runtime-after-agent-exit

An app-opened single-agent project can become ready, then later lose its agent
while the forge still lists the project as open.

Observed on 2026-12-17 for `saibill`: Host operation
`op-b81e42ba-3ed3-3c35-9c59-354e0b733e07` completed
`project-open:saibill` after the runtime and agent first became ready. About
four minutes later both the runtime and agent tmux servers were gone. The
runner log ended with `Agent session is not running` and `Agent session did not
become ready`, while the project remained in `open-projects` and failed
`--health-project`.

The same failure left `saibill-neutral` open but unhealthy on 2026-12-15. This
is not the already-fixed startup-readiness case: initial readiness is required,
but nothing keeps an open project recoverable after the agent exits.

## Desired behavior

- Launch the single-agent child from a persistent tmux shell that stays alive
  after the child exits and exposes a bounded exit cause to `agent-runner`.
- When the agent exits unexpectedly while the project is still open, restart
  it with capped backoff instead of letting both tmux servers disappear.
- Do not copy agent conversations into a new log. Preserve only bounded
  process/exit diagnostics.
- Keep explicit Close authoritative: stop supervision before stopping the
  agent, and never respawn it after Close.
- Keep `login-required` as a held state rather than a crash/restart loop.
- Preserve request identity and delivery state across recovery so a queued or
  in-flight request is delivered at most once after the agent returns.
- If recovery exhausts its bound, stop the relay and dashboard and reconcile
  the open marker so the app, dashboard and catalogue do not claim a usable
  open project.

## Boundaries

Work in `forgelet-swarmforge` on the `forgelet` branch. Do not change route-card
approval, request completion semantics, the Host API, or a project's source.
Tests must use disposable fixture projects and fake agent executables with real
tmux; they must not touch a live forge, use the real agent login, restart an
active forge or stop a running project runtime.

## Verification

1. Reproduce an agent exiting after initial open readiness; recovery produces a
   ready, attachable agent without recreating the project or losing state.
2. Prove bounded retry/backoff and exhausted recovery, including removal of the
   stale open marker and a bounded machine-readable cause.
3. Prove an explicit Close racing recovery cannot allow a later respawn.
4. Prove pending and in-flight requests survive recovery and are delivered
   exactly once.
5. Prove Claude/login-required remains held and does not enter the crash loop.
6. Prove diagnostics contain exit/process facts only and do not copy the agent
   transcript.
7. Exercise a disposable composed project through open, forced agent exit,
   recovery, `--health-project`, and Close.

Verification evidence:

- The official detached code stage
  `stage-job-code-1797545125158-4d00fc03` passed `bb test`: 603 Babashka tests
  and 5,402 assertions, 20 Playwright tests, and the bounded-projection E2E.
- The official clean stage passed `bb crap`: 38 helper namespaces instrumented,
  24 tests and 132 assertions, and `target/coverage/lcov.info` recorded.
- The official documentation stage passed `scripts/check-documentation.sh` with
  3 documents, 5 sections and 0 executable examples.
- Real-tmux fixture tests forced an agent exit after readiness and proved that a
  replacement agent became ready and attachable while preserving project state,
  the request identities and the submitted delivery record. Pending requests
  were delivered exactly once and in-flight requests were not replayed.
- Recovery attempts used 20 ms then the 40 ms cap; exhaustion removed the stale
  open marker, stopped the fake dashboard and agent session, and left a bounded
  `:exhausted` / `:restart-limit` record with only process and exit facts.
- A Close issued during recovery backoff stopped the supervisor without a later
  respawn. A logged-out Claude fixture remained held without entering the
  restart loop, including after its process exited.
- A disposable composed project was opened, its agent process forced to exit,
  recovered into a ready session under the same runtime relay, passed
  `--health-project`, and then closed without leaving tmux sessions or an open
  marker.

## Operator acceptance

None.
