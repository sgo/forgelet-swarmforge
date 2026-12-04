# persist-detached-stage-wake-request-identity

# Persist the exact detached-stage wake request identity

## Operator-observed problem

A detached `forgelet-swarmforge` code job completed successfully, and its
`req-stage-job-*` completion request was created. The project agent remained
idle because the job record contained:

```clojure
:wake_request_id "nil"
```

The runner compares the pending request identity with the job's recorded wake
identity and therefore rejected the wake with:

```text
metadata does not match its trusted producer
```

Manual status polling consumed the job and resumed work, but automatic
completion delivery failed. The agent was not using MCP; it had launched the
stage through the project-local helper.

## Desired outcome

- Stage-completion creation returns the actual persisted request id for both a
  new request and an idempotent replay.
- `queue-stage-job-wake!` accepts only a non-blank exact
  `req-stage-job-<job-id>` identity.
- Blank, malformed or unmatched helper output fails the handshake loudly with
  bounded diagnostics and does not persist a bogus wake identity.
- The durable job and pending wake agree on exactly one id.
- The runner delivers one completion wake without requiring manual polling,
  then records the job as consumed/reconciled exactly once.

## Ordered plan

1. Make `create-stage-completion!` return the complete created/replayed request
   entry.
2. Make the command boundary emit only the validated request id.
3. Validate the id in `queue-stage-job-wake!` against the job id before updating
   the durable job record.
4. Preserve joined yield-ready/terminal handshakes and terminal-only fallback
   behavior.
5. Exercise the runner's trusted-producer check with the persisted identity.

## Testing and evidence

- Focused tests cover new request creation, replay, joined events, fallback
  terminal-only events, blank output, `"nil"` output and a request id belonging
  to another job.
- A successful detached job records its exact pending wake id and the runner
  delivers one no-reply completion message.
- A malformed wake identity produces a bounded failed handshake and never
  requires manual status polling to discover completion.
- Re-running status or reconciliation consumes the wake only once.
- No project tests, builds, mutation jobs or other gates are rerun merely to
  reproduce this durable-state defect.

## Boundaries

- Do not weaken the runner's trusted-producer identity check.
- Do not synthesize a wake request id when the helper omits one.
- Do not treat process exit alone as stage success.
- Do not change routed-card event classification or operator chat behavior.
- Do not manually poll around the defect as the supported completion path.

## Verification

- Focused creation, replay, command-boundary and handshake tests passed with 63
  assertions. The detached lifecycle test passed with 54 assertions, and the
  runner delivery/reconciliation tests passed with 25 assertions.
- The successful replacement code job recorded
  `req-stage-job-code-1796422458061-92c7438b` in both the durable job and pending
  completion request. That request was delivered and reconciled without manual
  status polling.
- Blank, `"nil"` and another job's request identity all produced a failed,
  bounded handshake and no persisted `:wake_request_id`.
- Joined yield-ready/terminal handshakes and terminal-only fallback both
  persisted the exact deterministic request id and produced one pending wake.
- The detached `code` gate passed on committed tree
  `066736f0ad6f370af19fb022bc88dd3980216388`: 582 tests, 5,083 assertions and
  all 20 dashboard Playwright tests passed.
- The detached `clean` gate passed on the same tree: 24 tests and 132 assertions
  passed, with `target/coverage/lcov.info` recorded as evidence
  (`sha256:6c70510c26e270200a8817aabfb8e95c661070c23e4c130b8f89dff6121fdbc3`).

## Operator acceptance

- owner: operator | environment: disposable composed forge with a project agent left at its normal end-of-turn state | checks: launch one detached code gate and confirm exactly one completion wake arrives without operator prompting or manual polling | status: pending
