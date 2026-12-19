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
