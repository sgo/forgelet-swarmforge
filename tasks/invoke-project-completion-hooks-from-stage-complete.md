# invoke-project-completion-hooks-from-stage-complete

# Invoke project completion hooks through the shared stage layer

## Operator-observed problem

The keynest project needs its owned `swarmforge/hooks/card-complete.sh` to run
when a card completes so that completed work is pushed to its new GitHub origin.

The behaviour was prototyped by editing Forgelet's composed runtime
`swarmforge/scripts/stage.bb` directly in commits `550a6eb` and `a574004`.
Those edits are in the wrong repository and bypass the established
`run_hook.sh` contract.

## Decision

The operator accepted the intended behaviour: successful card completion should
run the project-owned completion hook through the canonical shared layer, and
the change should proceed through the normal project pipeline with tests.

## Desired outcome

- `forgelet-swarmforge/swarmforge/scripts/stage.bb` invokes the standard
  `swarmforge/scripts/run_hook.sh` after a successful card completion.
- The hook runs only after the board row is `done`.
- The standard runner supplies event, project, task, branch/commit, origin,
  role and hook-path context without exposing unrelated environment values.
- Missing hooks remain a no-op and non-executable hooks retain the documented
  warning.
- Hook failure is reported with `HOOK_FAILED`; it does not roll back completed
  work or rerun the completion transition.
- Completion replay, including durable MCP replay, does not run the hook twice.
- Pack behavior remains unchanged except for the existing master-worktree
  conditions enforced by `run_hook.sh`.
- The composed forge root receives the behaviour from released source, not by
  preserving the direct-root commits.

## Plan

1. Add a shared completion transition that invokes `run_hook.sh
   card-complete` exactly once after the board reaches `done`.
2. Pass the completed task, HEAD commit, role and originating context through
   the established hook contract.
3. Preserve the runner's bounded output and failure semantics; do not duplicate
   hook execution in `stage.bb`.
4. Ensure the durable completion/idempotency record covers the hook transition
   so replay cannot invoke it again.
5. Add tests for hook ordering, environment, missing/non-executable hooks,
   successful push, failed push, deferred pack behavior, concurrent completion
   and MCP replay.
6. Document that project completion hooks now execute from local and MCP card
   completion through the canonical runner.

## Boundaries

- Do not edit or preserve direct changes to the active forge root as the source
  of truth.
- Do not invoke a project hook before board completion.
- Do not run the hook from a non-master worktree.
- Do not expose credentials or the complete process environment to the hook.
- Do not retry or duplicate the hook on completion replay.
- Do not roll back the completed card when its project-owned hook fails.

## Testing and evidence

- The board is `done` when the hook starts.
- The hook receives the selected task, commit, role and project root.
- No hook is a no-op; an executable hook runs once; a non-executable hook is
  reported and not run.
- A successful push returns the normal completion result.
- A failing push reports `HOOK_FAILED` without changing the already-completed
  board or stage record.
- Local and MCP completion replay do not run the hook twice.
- An MCP-only disposable project completes and invokes its hook without a local
  stage helper.

## Verification

- The focused completion-hook tests pass for board ordering, bounded run-hook
  environment, missing and non-executable hooks, role-worktree deferral,
  successful push, failed push, concurrent completion and replay.
- `bb test` passed with 573 tests and 4,978 assertions, followed by all 20
  dashboard Playwright tests.
- The formal detached `code` stage passed on the committed source tree.

## Operator acceptance

- owner: operator | environment: keynest project through Forgelet MCP | checks: after release and composition, complete one keynest card and confirm its project-owned completion hook pushes the completed branch exactly once | status: pending
