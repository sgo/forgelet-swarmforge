# bind-non-spec-stages-to-current-card

# Bind non-spec stages to the current active card

## Operator-observed problem

A new card was routed into `forgelet-swarmforge` lane `spec`. The agent then ran
the project-local code stage. The durable stage state still named the previous
completed card, so `stage check code` moved that old card from history back into
`code`. The new card remained in `spec`, producing two active rows.

The running detached job was consequently associated with the wrong card:

```text
stage-job-code-1796422085350-24e6adff
card: make-routed-card-delivery-no-reply
```

while the agent was implementing:

```text
persist-detached-stage-wake-request-identity
```

## Desired outcome

- Every stage launch, including non-spec stages, resolves its card from the
  authoritative board before creating a job or mutating a lane.
- Only one non-project row may be in a live lane. `done` and `queued` rows and
  the project pseudo-row are ignored.
- The selected card's board name, task id and lane become the durable stage
  state card before launch.
- Zero active cards fails with `STAGE_ACTIVE_CARD_MISSING`.
- Multiple active cards fails with `STAGE_ACTIVE_CARD_AMBIGUOUS` and names the
  bounded card names without choosing one.
- Stale state may not recreate or move a completed card.
- Detached jobs carry the selected card id, and completion/reconciliation uses
  that same identity.
- Ordinary spec approval and detachable execution semantics remain unchanged.

## Ordered plan

1. Add one board-authoritative active-card resolver shared by spec and
   non-spec stage paths.
2. Move the resolver ahead of job creation and board mutation.
3. Persist the selected card into stage state before launch.
4. Keep the stage check failure before any board update when resolution is
   empty or ambiguous.
5. Use the same resolved card for immediate and detached stages.

## Testing and evidence

- A state file containing a completed card plus one new active board card binds
  the new card for a non-spec check.
- The old completed row is not recreated.
- Two active rows fail before job creation and leave both rows unchanged.
- Zero active rows fail before job creation.
- The project pseudo-row, queued cards and done cards are ignored.
- The detached job record and events carry the current card id.
- Completion advances only the current card.
- Previous spec approval, retry and cancellation behavior remains covered.

## Boundaries

- Do not infer a card from the most recent task note when the board has no
  unique active card.
- Do not delete completed task notes or history.
- Do not let stage commands repair multiple active rows by silently choosing
  one.
- Do not change MCP card completion behavior.
- Preserve the local stage helper for projects outside the MCP-only allowlist.

## Verification

- `bb test` passed in detached code stage
  `stage-job-code-1796486039767-9795f3e7`.
- `bb crap` passed with 24 tests and 132 assertions; the coverage gate recorded
  `target/coverage/lcov.info`.
- `scripts/check-documentation.sh` passed with 3 documents, 5 sections and 0
  executable examples.
- Focused stage tests prove foreground and detached non-spec launches replace a
  stale completed state card, retain the completed row as `done`, persist the
  current card before launch, and record the current card name, id and lane in
  the detached job and events.
- Zero active cards and multiple active cards fail before state, job or board
  mutation. Project pseudo-rows, queued rows and done rows are ignored.
- The full composed-project suite passes with 48 tests and 871 assertions,
  preserving spec bootstrap, approval, retry, cancellation and bounded
  execution behavior.

## Operator acceptance

- owner: operator | environment: disposable fixture and repaired forgelet-swarmforge runtime | checks: confirm a stale completed card cannot be resurrected and a non-spec stage job records the one current card | status: pending
