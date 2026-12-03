# keep-dashboard-state-live-for-active-stage-jobs

# Keep dashboard state live for active stage jobs

## Operator-observed problem

During a live MCP harden job, the authoritative Host board file contained the
card in `harden`, but the app continued to show the previous `architect`
snapshot.

The project dashboard `/api/state` returned 502 with
`Authoritative dashboard dashboard-state-v1 build failed`. Invoking the state
builder directly reproduced `No matching clause: unknown`. The unknown value
came from the active stage-job projection even though the supervisor PID, child
process and fresh heartbeat were present. Host consequently retained the last
cached snapshot and the app showed stale card state.

## Desired outcome

A live, stale or partially observable stage job must never make the whole
dashboard state unbuildable. The authoritative board and displayed lane remain
available, with bounded stage-job status and diagnostics attached separately.

Every process-identity and heartbeat combination has an explicit representation:

- running and verified;
- heartbeat present but process identity not yet verified;
- process present but heartbeat stale;
- heartbeat or process missing;
- completed but awaiting reconciliation;
- signed terminal success, failure, timeout, cancellation or interruption; and
- malformed or unavailable job evidence.

Unknown evidence is displayed as unknown evidence; it is not allowed to escape
as an unhandled Clojure value that collapses the entire state projection.

## Plan

1. Audit stage-job state derivation and remove unhandled status values from the
   dashboard path.
2. Fix the false process-identity mismatch using a stable, race-safe PID plus
   start-time comparison. Preserve fail-closed behavior for mismatches, but
   classify a fresh, running supervisor separately from genuinely missing or
   stale evidence.
3. Keep board lane, active card, job stage and job process evidence independent.
   One bad job record must degrade only that job projection.
4. Return a bounded `status` and diagnostic reason for incomplete process
   evidence. Never expose PID start strings, commands, environment or raw logs.
5. Preserve cache freshness semantics: a successful projection updates the
   cache; a malformed active job with other valid state still produces 200 and
   a diagnostic rather than serving an older lane as fresh.
6. Add focused unit, property and dashboard state acceptance coverage.
7. Verify the deployed source against a disposable long-running job and then in
   the real MCP harden flow.

## Boundaries

- Do not weaken project/file safety or blindly trust a reused PID.
- Do not treat unknown process evidence as success.
- Do not hide a real failure or advance a gate.
- Do not change the board lane semantics; the lane remains the current gate.
- Do not expose local paths, command lines, environment values or raw job logs.
- Do not depend on the current live `runtime.edn`; tests use temporary roots.

## Testing and evidence

- A running job with matching PID/start identity reports running.
- A running supervisor with temporarily unverifiable identity but a fresh
  heartbeat reports a bounded active/unknown-identity state without failing
  `/api/state`.
- A stale heartbeat or missing process is classified explicitly and remains
  blocking.
- Terminal and completed-unconsumed states retain their existing behavior.
- Malformed job evidence affects only that job's projection.
- Mixed valid and invalid job records still return authoritative board state.
- Dashboard state remains 200 during a long-running job and displays the lane
  from the authoritative board.
- Completion updates the projection and stale cache is invalidated.

## Verification

A running, partially observable, stale or malformed stage job degrades only its
own projection while the authoritative board lane and the rest of dashboard
state remain available and fresh.

## Operator acceptance

- owner: operator | environment: Forgelet app | checks: during a disposable MCP harden job, the app shows the authoritative harden lane and a bounded stage-job state, then updates when the job completes | status: pending
