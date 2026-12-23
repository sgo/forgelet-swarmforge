# use-persistent-tmux-control-connection

# Use a persistent tmux control connection

## Operator-observed need

With 23 projects open, `agent-runner` repeatedly launched short-lived `tmux`
clients even while every agent pane was idle. The resulting process-launch
churn overwhelmed macOS user lookup through `opendirectoryd` and prevented new
SSH logins. Closing projects reduced the load, but the runner still creates a
new tmux client for each supervision query.

The tmux server and `swarmforge-agent` session are useful: they keep the
Codex or Claude terminal UI alive for detached supervision and optional
`forge-attach`. The defect is the stream of one-shot tmux clients used to
inspect that session, not the persistent tmux session itself.

Project closing also needs to be an unambiguous ownership boundary. A stopped
project must not leave an agent session, tmux server, control connection,
socket or child process behind.

## Desired outcome

Keep the current terminal-backed Codex and Claude behavior while replacing
steady-state one-shot tmux invocations with one long-lived tmux control-mode
connection for each managed project session.

The control connection must:

- attach to the project's existing agent tmux socket and session;
- serialize commands and delimit each command result from asynchronous control
  events;
- perform session checks, pane captures, pane identity checks, window naming,
  request delivery, continuation nudges and stop without starting a new tmux
  client for each query;
- apply window configuration once when adopting a session instead of on every
  polling pass;
- notice connection loss, close cleanly and reconnect or report an explicit
  degraded state as the session is replaced; and
- start no new tmux client processes during steady-state idle supervision.

Opening or starting a project must be the sole owner that starts the
per-project tmux server, `swarmforge-agent` session and persistent controller.
Closing or stopping the project must terminate and reap all three, wait until
they are absent, remove project-owned sockets and state, and be safe to repeat.
A failed start must run the same cleanup. Stopping one project must never affect
another project's tmux resources.

Preserve the current ready, busy, login-required, request-delivery,
continuation-nudge, recovery, process-identity and stop semantics.

## Boundaries

Do not migrate Codex or Claude to another agent protocol and do not adopt
DeepSeek Harness ACP in this card. Keep the existing per-project tmux socket
and session isolation. Do not silently fall back to periodic one-shot tmux
launches when the persistent connection fails.

Normal and live verification must not start actual Codex or Claude agents and
must not make model or API calls. Use the existing fake-agent pattern and a
deterministic control-mode peer. A real tmux instance may run only a harmless
shell fixture that emits the ready, busy and login-required output the runner
needs and consumes pasted test requests.

## Testing and measurement

- Deterministic tests cover command framing, interleaved asynchronous events,
  command errors, connection loss, reconnect, session replacement and clean
  shutdown.
- A real-tmux exercise with a harmless fake agent covers idle supervision,
  request delivery, response completion, continuation handling, stop and
  restart without using an actual agent or model provider.
- Project lifecycle tests cover open/start, normal close, failed start,
  stop-agent and restart. Each completed close asserts that the matching tmux
  session, tmux server, socket, control connection and child process are gone,
  while another project's resources remain intact.
- An idle measurement records process launches and proves that the runner
  starts no new tmux client while its persistent control connection remains
  healthy.
- Repeated project open/close cycles return the machine to the same process
  and tmux-session set without orphans.

## Verification

The shared-layer tests and harmless real-tmux exercise pass, the idle
launch-rate measurement shows no steady-state tmux client spawns, project
lifecycle tests prove complete per-project cleanup, and the existing runner
behaviors are preserved without changing active forges during development.

Verification evidence:

- The official detached `code` stage
  `stage-job-code-1798062760268-dd0538e4` passed `bb test`: 622 Babashka tests
  with 5,971 assertions, 21 Playwright tests, and the bounded-projection E2E.
- The official `clean` stage passed `bb crap`: 42 helper namespaces
  instrumented, 24 tests with 132 assertions, and `target/coverage/lcov.info`
  recorded.
- The official `docs` stage passed `scripts/check-documentation.sh` with
  3 documents, 5 sections and 0 executable examples.
- The deterministic control-mode peer covered command quoting and framing,
  serialized concurrent commands, asynchronous notifications, `%error`
  results, connection loss, reconnect, missing-session degradation, replacement
  attachment and clean child shutdown.
- The real-tmux fake-agent exercise recorded one persistent control client,
  proved that its process-launch count remained unchanged through idle polling,
  request delivery, response completion and continuation, and proved that
  stop removed the session, server, socket, control connection and agent child.
- Lifecycle tests covered adoption, `--stop-agent`, normal close, failed start,
  two restart/close cycles and isolation from a second project's live tmux
  resources.
- Source delivery is commit `8d869a1` on pushed `forgelet`. The active forge was
  not composed, stopped or restarted during development.

## Operator acceptance

None.
