# bind-spec-stages-to-the-current-card

# bind-spec-stages-to-the-current-card

## Dependency

Follows `proposal-20261204T221149543468Z`
(`bind-non-spec-stages-to-current-card`), because both repairs share stage-card
authority in `forgelet-swarmforge`.

## Operator-observed problem

After one card completes and another is promoted to `spec`, MCP spec launch
reports `STAGE_HELPER_INVALID` before creating a job. The persisted stage state
still names the completed card, and its old spec files still hash current.
`ensure-current-spec-approval!` therefore reuses the completed card's approved
spec without considering the newly active board card.

## Desired outcome

Spec-stage approval and launch always bind to the authoritative current board
card.

- Resolve exactly one active nonterminal board card before consulting approved
  spec state.
- Ignore current-file approvals whose card id belongs to a completed or stale
  card.
- In automatic single-agent mode, rebuild the current spec transition from the
  active card's current task and Gherkin files.
- In operator approval mode, request approval for the current card and never
  reuse the previous card's approval.
- Preserve non-spec current-card binding, approval evidence, fingerprints and
  detached job behavior.

## Ordered plan

1. Add one authoritative current-card resolver for spec approval.
2. Require stored approval identity to match the active card id.
3. Reuse the existing automatic spec proposal transition when no current
   approval exists.
4. Keep operator approval mode fail-closed until the current spec is approved.
5. Cover sequential cards where the old spec remains current, a restart
   occurs, and the new task/feature files are already present.
6. Prove two consecutive MCP spec launches after the layer is composed.

## Testing and evidence

- Completed strict card plus new active player-controller card launches the new
  card's spec without a manual state repair.
- The old approved proposal is not selected even though its files still hash
  current.
- Automatic and operator approval modes behave correctly.
- Restart does not resurrect the completed card.
- Non-spec staging, app/dashboard protocol and completed-card evidence remain
  unchanged.
- A composed disposable project completes two consecutive MCP spec launches.

## Boundaries

- Change `forgelet-swarmforge`; do not patch `game-components` state around the
  bug.
- Do not rewrite completed-card proposals, weaken approvals or synthesize a
  card.
- Do not combine the previously active non-spec fix into this card.

## Verification

- `bb test` passed in detached code stage
  `stage-job-code-1796487127157-f652609f`.
- `bb crap` passed with 24 tests and 132 assertions; the coverage gate recorded
  `target/coverage/lcov.info`.
- `scripts/check-documentation.sh` passed with 3 documents, 5 sections and 0
  executable examples.
- Stage tests prove an old approved proposal whose files still hash current is
  ignored for a different active card, automatic mode rebuilds approval for two
  consecutive cards after fresh processes, and operator mode remains
  fail-closed until the current card is proposed and approved.
- A composed disposable project completed two consecutive detached spec
  launches through the shared MCP-facing stage helper, with each job recording
  its current card id.
- Existing non-spec binding, approval evidence, retries, cancellation and
  detached wake behavior remain covered.

## Operator acceptance

- owner: operator | environment: active player-controller-abstraction project after composition | checks: launch its spec through MCP and confirm it advances normally while the completed strict card remains historical evidence | status: pending
