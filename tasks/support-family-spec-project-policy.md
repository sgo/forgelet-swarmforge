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

Record the exact persisted policy and stage graph; missing-policy compatibility;
family-mode routing, completion and guarded-commit evidence; language-only
mutation behavior; upgrade non-migration evidence; documentation review; and
the isolated fixture used to prove the full lifecycle.

## Operator acceptance

None for the shared-layer contract; app creation and installed-app acceptance
belong to the dependent Host and app cards.
