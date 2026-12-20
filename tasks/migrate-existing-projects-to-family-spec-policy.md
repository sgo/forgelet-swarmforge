# migrate-existing-projects-to-family-spec-policy

# Migrate existing projects to Family-spec policy

## Operator-observed need

The create-only Family-spec policy is now implemented. The operator wants the
existing `forgelet-acceptance` project converted to that policy now rather
than waiting for the app project-creation choice and recreating the project.

`forgelet-acceptance` is idle and has no cards, so it is a safe first target.
The current creator rejects `--spec-policy` outside creation, and the
pre-commit guard deliberately refuses an ordinary commit that introduces a
Family-spec policy because the policy is not recorded at `HEAD`. A manual edit
plus `--no-verify` is therefore not an acceptable conversion.

## Desired outcome

- Provide one explicit, auditable command for converting an existing project
  from the default/absent project-owned-spec policy to the Family-spec policy.
- Accept only the fixed `family` target policy; do not accept an arbitrary
  stage list, command, template, path or environment override.
- Require a clean worktree, a valid pushed or otherwise reviewed HEAD, a
  well-formed existing project configuration and no active or queued cards.
  Refuse the conversion rather than interrupting or rewriting card work.
- Preserve the project name, mission, selected language, source, tasks,
  historical features, Git history and any unrelated configuration. Convert
  only the policy and the project-owned stage graph needed by that policy.
- Write the validated `spec_policy=family` configuration and a valid no-spec
  stage graph, removing Gherkin mutation while preserving language mutation
  and the remaining gates. Do not infer the language or install commands a
  generic scaffold has not chosen yet.
- Record durable migration provenance in the resulting commit or owner-only
  project state so the transition is explainable later.
- Make the ordinary pre-commit guard recognize only the canonical completed
  migration operation. There must be no general `--no-verify` instruction, no
  agent-supplied environment bypass and no path for ordinary refresh/upgrade
  to migrate a project silently.
- Ordinary upgrades and opens continue to treat a missing policy as `project`
  and never migrate existing projects.

## Ordered work

1. Define the migration command surface, source/target policy checks and the
   exact files it may write. It should be a dedicated operation, not another
   meaning for `--convert` and not a hidden side effect of `--upgrade`.
2. Build the Family stage graph from the project's already-recorded language
   and template state. Preserve generic placeholders when no language is
   chosen; remove the `spec` stage and Gherkin mutation without inventing
   implementation gates.
3. Add the narrow pre-commit authorization for the exact migration tree or
   trusted migration record. A random hand-edited policy file, partial
   conversion, stale record or mismatched tree remains refused.
4. Add disposable-project coverage for:
   - a clean card-free project with missing or explicit `project` policy
     migrations to `family`;
   - dirty worktrees, active/queued cards, malformed/unsupported policies and
     missing or ambiguous stages fail closed;
   - mission, language, source, tasks, historical features and unrelated
     configuration remain byte-identical;
   - `spec` disappears from the stage graph and language mutation remains;
   - the migration commit is accepted without `--no-verify`, while a manual
     equivalent change and an environment override are refused;
   - ordinary refresh/upgrade does not migrate any project.
5. After the capability is verified, use it on the real idle
   `forgelet-acceptance` project with explicit operator approval, then verify
   the committed Family-spec stage graph and that its mission and
   language-neutral scaffold remain intact.

## Isolation

All automated work uses temporary forge roots, Homes/XDG directories,
disposable Git repositories and fake lifecycle tools. It never reads or
modifies the live Host configuration, host token, stage runtime, MCP
configuration, LaunchAgents, Tailscale, open-project list, live project
runtimes, real boards or live project checkouts. Do not invoke the real
`forgelet` lifecycle from tests.

## Boundaries

Work in `forgelet-swarmforge`. Do not modify Host or app creation UIs. Do not
delete or recreate `forgelet-acceptance`, remove historical task/feature files,
force a language choice, accept custom stage configuration or use
`--no-verify`. The real-project conversion is a separate post-verification
operator step.

## Verification

Record migration-command and policy validation, exact stage graphs,
preservation checks, guarded-commit behavior, refusal cases, upgrade
non-migration and the disposable fixture result.

## Operator acceptance

After the migration path is released, convert `forgelet-acceptance`, confirm
it remains present and clean with its mission intact, and confirm its stage
graph has no spec stage or Gherkin mutation while language mutation remains
available once Java/Maven is selected.
