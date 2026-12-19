# support-family-spec-project-policy

# Support Family-spec project policy

## Operator-observed problem

The Family acceptance specifications now live in the forge repository rather
than in each product project. New projects such as `forgelet-acceptance` can
therefore be implemented without a project-owned Gherkin suite, a `spec` stage,
or Gherkin mutation. The current scaffold still assumes every single-agent
project writes and approves project specs and installs Gherkin mutation into
`harden`.

This card establishes the shared-layer contract needed for an opt-in
Family-spec project policy. Host validation and the app creation choice are
separate dependent cards.

## Decision boundary

- `spec_policy=project` remains the default whenever the value is omitted or
  absent, including for every existing project. Existing projects must keep
  their current gates and must not be migrated by inference or ordinary
  template upgrades.
- `spec_policy=family` is an explicit opt-in for newly created projects. The
  project has no `spec` stage, no project-owned `features/*.feature` or
  behavior spec bundle, no spec approval request, and no pre-commit spec-bundle
  guard. Language mutation remains required in `harden`; Gherkin mutation is
  omitted because the project has no project Gherkin.
- The choice is a validated project creation policy, not arbitrary stage
  configuration. Callers cannot supply commands, environment, paths or a
  custom stage list.

## Ordered work

1. Define and persist one validated policy value when composing a new project.
   The recommended spelling is `spec_policy=project|family`, with missing
   values resolving to `project`. The persisted policy must be sufficient for
   the stage engine and pre-commit guard to decide behavior without guessing
   from the absence of a `features/` directory.
2. Extend the project composer and template generation so Family-spec projects
   receive a valid no-spec `stages.edn`, no project spec artifacts, and a
   `harden` stage that runs language mutation but not Gherkin mutation. Preserve
   the other gates and profiles (`standard`, `library`). The Java/Maven starter
   and `forgelet-acceptance`'s first-card language-neutral path must both be
   able to select the policy.
3. Make the stage engine and card lifecycle treat a no-spec graph as a valid
   first-class shape. Completion and active-card selection must not require or
   fake a `spec` stage, and a routed card in a Family-spec project must enter
   its implementation lane without a spec-approval step.
4. Make `agent-pre-commit.sh` allow commits only when the recorded project
   policy explicitly says specs are Family-owned. The exemption must come from
   that project configuration, never from `--no-verify`, an environment
   variable supplied by an agent, or missing files. Projects with a missing or
   invalid policy continue to require an approved spec bundle.
5. Keep ordinary upgrades backward compatible: a missing policy remains
   `project`, and no upgrade changes an existing project to `family`. An
   explicit migration path may be designed later but is outside this card.
6. Cover the full contract with disposable projects:
   - missing policy retains the current spec gate, spec approval and Gherkin
     mutation;
   - explicit `family` creation omits the spec stage and project specs, lets
     card work begin without spec approval, allows guarded commits, passes the
     language-mutation `harden` path, and never runs Gherkin mutation;
   - malformed or unsupported policy values fail closed;
   - an ordinary refresh/upgrade of an existing project does not change its
     policy or stage graph.

## Isolation requirement

This work and its tests must never read or modify the real devbox
configuration or live systems. Use temporary forge roots, projects and home /
XDG directories, disposable Git repositories and fake executables or ports.
Tests must not invoke or modify the live Host configuration, host token, stage
runtime, MCP configuration, LaunchAgents, Tailscale, open-project list, live
project runtimes, real boards, real card state or live Forgelet project checkouts.
Do not run `forgelet` lifecycle commands, start/stop a real forge, attach to a
runtime, or use `/Users/sgo` defaults as test inputs.

## Boundaries

- Work only in `forgelet-swarmforge`.
- Do not modify `forgelet-host` or `forgelet-app` in this card.
- Do not modify Family acceptance specifications or implement the acceptance
  report projector in this card.
- Do not infer a policy from an absent `features/` directory.
- Do not weaken the pre-commit guard for existing or malformed projects.
- Do not make Gherkin mutation appear as passed by reporting an empty result.
  The Family-spec stage configuration must omit that gate from `harden`.

## Verification

Implementation and disposable-project evidence is in
`test/swarmforge/project_policy_test.clj`.

- New projects persist `swarmforge/spec-policy.conf` as:

  ```text
  # Forgelet project specification policy.
  spec_policy=project
  ```

  or the same file with `spec_policy=family`. Omitted creation resolves to
  `project`; existing projects with no file still resolve to `project`.
- The Family standard graph is
  `code -> clean -> architect -> harden -> clean-final -> qa -> e2e -> docs -> deploy -> release?`.
  The Family library graph replaces `qa` and `e2e` with `verify`. Neither has
  `spec` or any feature input. Java `harden` contains only
  `mvn -Pwith-mutation-tests -DoutputFormats=XML,HTML verify` with evidence
  `target/pit-reports/mutations.xml`; it contains no Gherkin command or
  evidence. The generic starter retains its fail-closed placeholders, with no
  spec stage, `features/` directory, or Gherkin mutation configuration.
- Missing policy retains the `spec` stage, project spec approval, and the
  Gherkin mutation runs and evidence in `harden`. An unapproved commit is
  refused even when an environment value says `family`; after spec approval
  the same guarded commit passes. Removing the policy before an ordinary
  upgrade leaves it absent and leaves the stage graph unchanged.
- Malformed and unsupported values fail closed in creation, the stage engine,
  upgrade, and the pre-commit guard. The guard refuses malformed policy even
  when a fake helper reports approval, and refuses a working-tree change from
  project to Family because Family policy is not recorded at `HEAD`.
- The Family fixture routes a card through `route_card.sh` directly into
  `code`, reports `approval-status` as `not-required`, refuses
  `stage propose spec`, queues a second card, and promotes it to `code` after
  completion. The first guarded commit succeeds with a deliberately rejecting
  stage helper and conflicting agent-supplied environment value. Every
  required stage passes with fake executables; `harden` invokes only the
  language mutation command and never Gherkin mutation. `stage complete`
  records no `spec` stage or required `spec` stage and moves the card to
  `done`. A subsequent ordinary upgrade preserves the policy file and exact
  `stages.edn`.
- The isolated lifecycle uses only `/tmp/sf-project-policy.*`, temporary
  `HOME`, XDG and `CODEX_HOME`, disposable forge/project Git repositories,
  fake `mvn`/CRAP/DRY executables and a loopback-only fake snapshot coordinate.
  No live forge, Host, stage runtime, MCP configuration, board or project
  checkout is read or changed.
- Documentation review updated `README.md`, `docs/manual.md`, and the generic
  and Java/Maven `AGENTS.md`, `STAGES.md`, `STAGES.library.md` and `README.md`
  templates so project and Family ownership, routing, commits and mutation are
  described separately.
- `bb coverage:discover` resolved 41 Babashka namespaces including
  `project-policy`.
- `bb test` passed 614 tests with 5,788 assertions, 21 Playwright tests and the
  bounded-projection E2E.
- `bb crap` passed 24 coverage tests with 132 assertions and instrumented all
  41 Babashka namespaces, including `project-policy`, writing
  `target/coverage/lcov.info`.

## Operator acceptance

None for the shared-layer contract; app creation and installed-app acceptance
belong to the dependent Host and app cards.
