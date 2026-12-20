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

The migration contract and disposable fixtures are covered in
`test/swarmforge/project_policy_test.clj`.

- The public operation is
  `get-agent-project --migrate-spec-policy family <project> [--forge <forge-root>]`
  (the `--migrate-spec-policy=family` spelling is also accepted). It accepts
  only the fixed `family` target and rejects `--template`, `--profile`,
  `--agent`, `--spec-policy`, `--check`, `--apply`, arbitrary helper options
  and targets outside the forge's direct `projects/` children.
- Migration accepts a committed, clean source tree with either an absent policy
  file or explicit `spec_policy=project`, and refuses already-Family projects.
  It records full `HEAD` commit/tree identity, the source policy state/blob,
  both source/target stage blobs, detected template state, selected language
  and timestamp.
- Its complete write set is:
  - tracked and staged: `stages.edn`, `swarmforge/spec-policy.conf`;
  - local owner-only mode-0600 state:
    `.swarmforge/spec-policy-migration.conf`;
  - managed local guard: `.git/hooks/pre-commit`.
- Generic placeholder graphs retain their existing implementation commands and
  fail-closed behavior while removing only `spec`, feature inputs, acceptance
  commands/evidence and Gherkin mutation. No `language.conf` or implementation
  command is invented.
- Standard Family migration records the graph
  `code -> clean -> architect -> harden -> clean-final -> qa -> e2e -> docs -> deploy -> release?`;
  library uses `verify` instead of `qa` and `e2e`. Java/Maven `harden` retains
  only `mvn -Pwith-mutation-tests -DoutputFormats=XML,HTML verify` with
  `target/pit-reports/mutations.xml`, while `qa`/`verify` retain language tests
  and omit project acceptance. No stage references `gherkin-mutation`.
- Before/after assertions prove byte identity for mission, language
  configuration, POM, source, task history, historical features, acceptance
  harness/scripts, and unrelated configuration. The project `:task` name and
  profile remain unchanged.
- The prepared commit stages exactly the two tracked files. The ordinary
  pre-commit hook accepts it without `--no-verify` only while the record's
  source commit/tree, staged Git blobs, file modes and exact two-path status
  match. A rejecting stage helper and conflicting agent environment value do
  not affect that authorization.
- Refusal coverage passes for dirty/untracked work, active cards, queued cards,
  malformed/unsupported source policy, missing/duplicate `spec`, missing or
  duplicate `harden`, generic duplicate stages, conflicting Python/Maven
  template evidence, unsupported migration targets, manual equivalent edits,
  partial conversion, extra staged files, stale source commits and environment
  overrides. Refusals leave the policy, stage graph and migration record
  untouched.
- The migration command installs the canonical hook over an intentionally
  obsolete refusing hook. After the migration commit, ordinary `--upgrade`
  preserves the Family policy file and exact stage graph. Earlier compatibility
  fixtures also prove that absent policy remains project and ordinary upgrades
  never introduce a policy file.
- Documentation review updated `README.md`, `docs/manual.md`, and both generic
  and Java/Maven `AGENTS.md`, `README.md`, `STAGES.md` and `STAGES.library.md`
  templates with the explicit migration path and non-migration behavior.
- All fixtures use `/tmp/sf-project-policy.*`, temporary HOME/XDG/CODEX
  directories, disposable Git repositories, and fake executables. No real
  Host, stage runtime, board, MCP configuration, project runtime or live
  `forgelet-acceptance` checkout is read or changed.
- `bb coverage:discover` resolved 42 Babashka namespaces including
  `migrate-spec-policy`.
- `bb test` passed 618 tests with 5,897 assertions, 21 Playwright tests and the
  bounded-projection E2E.
- `bb crap` passed 24 coverage tests with 132 assertions and instrumented all
  42 Babashka namespaces, including `migrate-spec-policy`, writing
  `target/coverage/lcov.info`.

## Operator acceptance

- owner: operator | environment: released active forge with idle forgelet-acceptance | checks: run explicit migration, confirm checkout remains clean and mission intact, and verify no spec or Gherkin stage remains | status: pending
