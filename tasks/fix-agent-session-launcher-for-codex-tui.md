# fix-agent-session-launcher-for-codex-tui

# fix-agent-session-launcher-for-codex-tui

Creating `object-storex-filesystem` in Innersource from the app creates the
project scaffold, but opening it fails with `project_open_failed`. Host operation
`op-b4d06cde-7ba2-4dfd-af43-fdce8e1f7f05` failed in `opening`, and the project
`start.log` records exit status `101`.

The failure is reproducible with the current shared launcher and Codex
`0.178.0`. `agent-session-launcher.sh` starts the agent in the background with
stdin redirected from `/dev/tty`. Codex panics in `crossterm` with
`reader source not set`. Starting the same Codex command directly in the
foreground under tmux reaches the normal interface. Existing long-running
agents predate this combination; every newly opened project using this launcher
is affected.

The operator asked to fix this shared launcher now, before upgrading or
composing Innersource.

## Ordered work

1. Change the persistent project-agent launch boundary so the TUI agent runs
   in the foreground on the tmux pane's inherited terminal. Do not background
   the agent or redirect stdin from `/dev/tty`.
2. Preserve the runner's bounded operational contract: the persistent tmux
   pane remains available after an agent exits, the actual agent PID and
   exit status are still recorded in the existing bounded files, and the
   runner can continue to detect readiness, perform bounded recovery and
   enforce explicit Close.
3. Preserve pending-request delivery exactly once, login-required handling,
   recovery backoff/exhaustion and open-marker reconciliation. Do not alter the
   operator chat, dashboard or Host contracts in this card.
4. Add a real-tmux regression that fails under the current background
   `/dev/tty` launch shape and passes when the child receives the inherited
   foreground terminal. Keep coverage for normal readiness, unexpected exit,
   recovery, exhausted recovery, explicit Close and login-required behavior.
5. Exercise a disposable composed project with current Codex: open it, verify
   the agent reaches ready, force one agent exit and observe bounded recovery,
   then close cleanly. Do not stop or restart an active forge, and do not open
   the live object-storex-filesystem project from this card.
6. Record the committed launcher change, real-tmux regression evidence,
   disposable project lifecycle result and release boundary in the task note.
   The layer must not be composed into Innersource until the pending Host
   bounded-chat compatibility card is delivered.

## Boundaries

Do not delete or recreate the live `object-storex-filesystem` project, upgrade
Innersource from this card, keep Codex backgrounded, bypass readiness or
recovery, use a live-forge restart as a layer test, or copy conversation
content into a log file.

## Acceptance

The current Codex TUI starts in the foreground from the project launcher under
tmux; a disposable project reliably opens with a ready agent; the persistent
pane, PID/exit record and recovery lifecycle still work; all relevant launcher
and recovery tests pass; and the committed layer is ready to compose only
after the Host dependency is delivered.

## Verification

Implemented on `forgelet` in `72a6e3b` with the executable-entry guard in
`3757228` (gate tree `324c23dac988d8860c34473c8d20e9cc2e677bf3`).

`agent-session-launcher.sh` no longer starts the agent with `&` or redirects
stdin from `/dev/tty`. It `exec`s the foreground `agent-session-child.bb`
boundary, which launches the environment loader and agent with
`ProcessBuilder.inheritIO()`, so the TUI child inherits the tmux pane's stdin,
stdout and stderr directly. The foreground boundary waits for that exact child,
atomically records `agent-process.edn` with the real PID and start identity,
then atomically records `agent-exit.edn` with the same PID, generation and exit
status. It keeps the tmux pane available afterward without copying terminal
content. Existing runner readiness, pending delivery, recovery backoff,
exhaustion, login-required handling, open-marker reconciliation and explicit
Close paths were not changed.

The real-tmux regression in `agent_runner_test.clj` runs the launcher in a
disposable tmux socket with a child that records `tty` and exits `101` if it
sees `/dev/tty`. The pre-fix background shape reports `/dev/tty`; the new
inherited foreground shape reports the concrete pty. The test also proves that
the bounded process record contains the child PID and matching start identity,
that terminating the child writes the matching nonzero exit record, and that
the tmux session remains alive afterward.

The same failure and fix were reproduced with current Codex `0.178.0` under
tmux. The old background `/dev/tty` launch panicked in crossterm with
`reader source not set` and exited `101`. The new boundary reached Codex's
normal TUI instead.

A disposable local forge was composed from the committed launcher change and a
single-agent `disposable-codex` project was created and opened through the
normal `swarmforge.sh --open-project` lifecycle. Current Codex reached ready
with generation `7f661c4d-0a2a-4de4-9ed1-3891de0cb570` and PID `27804`. Forcing
that agent to exit with `SIGTERM` produced an atomic exit record for PID `27804`
with status `143`; the running supervisor recorded backoff and recovery attempt
`1`, then a new generation `e4d7e335-a647-4c77-8779-3567d177d7f6` reached ready
with PID `38489`. `swarmforge.sh --close-project` then stopped the session and
dashboard cleanly and emptied `.swarmforge/open-projects`; no active forge or
live `object-storex-filesystem` project was touched.

Automated gates on the exact implementation tree:

- `code`: 610 tests, 5,664 assertions, 0 failures or errors; all 21 dashboard
  Playwright tests passed; the required bounded-projection E2E passed.
- `clean`: 40 namespaces instrumented; 24 tests and 132 assertions passed;
  `target/coverage/lcov.info` refreshed.
- `docs`: 3 maintained documents and 5 sections passed.

Release boundary: this committed layer is ready for a later composition, but it
must not be composed into Innersource now. Innersource remains unmodified until
the pending Host bounded-chat compatibility card is delivered and the intentional
compatibility-order rollout is performed.

## Operator acceptance

None.
