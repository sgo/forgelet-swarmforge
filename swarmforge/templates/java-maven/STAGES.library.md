# Stages — library profile

This is a library project. There is no separate operator-facing QA gate, so
public-API verification runs in the explicit **verify** stage. This is a
deliberate profile, not an `n/a` that hides a skipped gate.

The shared engineering rules are in
`swarmforge/constitution/articles/engineering.prompt`; read them before setting
up or changing the build.

`swarmforge/spec-policy.conf` is authoritative. Missing policy means
`spec_policy=project`: the project owns a `spec` stage, its Gherkin, the
acceptance harness, and Gherkin mutation. With `spec_policy=family`, the Family
owns acceptance specifications and this checkout has no `spec` stage,
`features/*.feature`, `acceptance/` harness, spec approval request, or Gherkin
mutation. Routed cards start in `code`; `verify` runs language checks only, and
`harden` runs language mutation only. The project-spec workflow below applies
only to `project` policy. Convert an existing project with
`get-agent-project --migrate-spec-policy family`, never through a hand edit or
ordinary upgrade.

The project tools live in `.swarmforge/bin`. Before running a gate manually:

```sh
export PATH="$PWD/.swarmforge/bin:$PWD/swarmforge/scripts:$PATH"
```

## Vertical slices

A task is one public behaviour through every gate, not a layer of a behaviour.
Do not put "API", "storage", "tests", "clean", "architect", "harden" or
"verify" on the backlog as separate items; they belong to the same slice.
Spec-only and bootstrap tasks need an explicit waiver in the approved spec,
not a deferred gate.

```
spec -> code -> clean -> architect -> harden -> clean-final -> verify -> docs -> deploy -> release?
```

Run `bb swarmforge/scripts/stage.bb list --root .` when you think the work is
finished. `stage complete` refuses while any required stage is todo or stale.

## Source inputs and report metadata

Task-note spec hashes omit only `## Verification` and
`## Operator acceptance`. `stage complete` still reads both in full for report
validation and residuals. Other requirement content still invalidates the spec.

Use focused `:stamp` inputs for files a gate actually consumes rather than
`:whole-tree`. Missing inputs stay stale, unknown values widen visibly to the
whole tree, and completion still requires a committed tree with every
non-optional stage current. README, docs and unrelated task notes should affect
technical freshness only when a gate genuinely consumes them.

Every new or next-touched task report carries `## Verification` and
`## Operator acceptance`. Verification records automated gate counts and source
delivery. Operator acceptance is `None.` or bounded entries:

```markdown
- owner: operator | environment: physical signed iPhone | checks: install and verify save/restore | status: pending
```

An environment-bound check that cannot run yet stays `pending`; it does not keep
a fully automated, pushed card in a gate lane. `stage complete` retains those
safe residuals and `stage list`/`status` distinguishes automation incomplete,
automation complete with pending operator acceptance, and fully complete. Only
the operator can mark a pending check confirmed. Pending acceptance never
replaces a required verification, release approval, destructive confirmation or
policy approval. Older notes remain readable; add both sections next time the
note is touched.

Runtime identity and app-creation verification stay hermetic. Do not create a
test Family, Matrix room or invitation on the live Host or homeserver. A live
released app/Host creation is operator acceptance and requires an explicit
operator request.

The template assumes a Maven reactor with an `architecture` module and the
acceptance script under `scripts/`. Adjust the commands and evidence paths to
the library before the first `stage check`.

## Project-spec workflow

The operator gives a card or chat request with the observed problem. You are
the specifier: read `mission.md` and the public API, then write
`tasks/<name>.md` and one or more `features/<name>*.feature` files. The Gherkin
describes the library's public behaviour, not a user interface. Prune it, run
`gherkin-parser` and `ir-dry-checker`, list every feature file and the task
note in `:spec`, and then run `stage propose spec <file>...`. The operator
approves the exact bundle; they do not fill a template. Ask when the request is
ambiguous; otherwise write the specification yourself and continue as the same
agent.

The template starts with no feature or task files; the specifier's first turn
creates them. The default `:spec` bundle is `features/*.feature` plus
`tasks/*.md`.

Every approved step must be executable through the public API. The template
ships `acceptance/src` with a runner and an empty handler list; add one
handler per step shape and keep `scripts/run-acceptance-tests.sh` green. A
step that can only be checked by reading source is not a scenario.

A bootstrap feature is waived only by naming it, with a reason, in
`acceptance/waived-features.txt`. The runner prints the waiver, so a skipped
feature is visible in the gate log rather than silently ignored.

`harden` runs PIT and then the explicit `gherkin-mutation:check` Maven-plugin
goal from the pinned Innersource release. The plugin uses the persistent
`acceptance/runner-worker.sh` boundary and writes structured evidence to
`target/gherkin-mutation/reports/mutation-report.json`. A survivor or an
infrastructure error fails the gate. The plugin mutates copies, so it never
rewrites approved feature files. The project POM controls feature roots, runner
command, hard level, four workers, project identity and dependency fingerprints;
the goal is not bound to ordinary lifecycle phases. No global mutator or legacy
mutation shell script is required. The adapter mutates example cells only:
value-driven scenarios must be Scenario Outlines, and a non-waived feature that
reports zero mutations must be parameterized or have its exemption recorded in
the task note.

- **spec**: the approved feature bundle. `stage propose spec <file>...` prints
  it; `stage approve <id> --words "<their
  words>"` records the exact answer. Approval is single-use and stale when the
  bundle changes.
  The pre-commit hook refuses a commit until the current bundle is approved.
  The proposal is also posted to the project dashboard and the phone's
  approvals room; `stage approve` or `stage reject` clears it. Only the
  operator's words approve a spec.
  While a proposal is pending, a new proposal is refused; decide it, or pass
  `--replace` to supersede it explicitly. The old proposal is recorded as
  superseded and the bridge reports that ending.
- **code**: `mvn -Pwith-unit-tests verify`.
- **clean**: CRAP at or below 6 and DRY deltas against the task's base commit.
- **architect**: invariant tests plus `ARCHITECTURE.md`; refactoring only.
- **harden** (project policy): PIT with XML output, acceptance preparation,
  then the explicit `gherkin-mutation:check` Maven goal. A PIT survivor on a
  touched line blocks unless the project records why it is equivalent; a
  Gherkin survivor or error blocks.
- **harden** (Family policy): PIT with XML output only.
- **clean-final**: the same clean check on the hardened tree.
- **verify** (project policy): property tests and the Gherkin acceptance suite.
  `scripts/run-acceptance-tests.sh` parses every feature and dispatches every
  step to a handler under `acceptance/src`; the handlers call the public API.
  A missing handler, an ambiguous handler, or a failed assertion fails the
  gate. If the library publishes an API, also add the compatibility check
  (for example japicmp or revapi) to this stage, so a binary or source
  incompatibility cannot pass unnoticed.
- **verify** (Family policy): property and compatibility tests only; no project
  Gherkin acceptance command is configured.
- **docs**: required for every card. Update `README.md`, `docs/manual.md` and
  `ARCHITECTURE.md` where their audiences require it. `docs/manual-contract.edn`
  links each document section to the public APIs it explains and to executable
  examples whose output checks the prose. `scripts/check-documentation.sh`
  verifies required documents, headings, API ownership, examples and local
  links. The task report records what changed or why a surface was unchanged.
- **deploy**: required for every completed card. After every earlier gate is
  current, commit and push the card, then run `stage check deploy`. The stage
  executes `scripts/install-snapshot.sh`, which requires a `-SNAPSHOT` version,
  activates `with-release-tests`, installs into the operator's standard `~/.m2`,
  and deploys timestamped files to the host-supplied repository coordinate in
  `SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY`. A missing or malformed value
  fails the gate. `stage complete` refuses while this stage is absent, optional
  or stale.
  GitHub Packages is written only by the separate release path, configured by
  `swarmforge/release.conf`.
- **release**: optional; `n/a` is not a pass for a release that was skipped.

Each `stage check` moves the project's card on `.swarmforge/board/tasks.tsv`,
which is what the phone's activity room reads. `stage complete` moves it to
`done`.

Stages marked `:detached true` start one durable supervisor job and return its
id immediately. The agent must end its turn without polling. The supervisor
records heartbeat, progress and a bounded exit record, then queues one
`Work complete for stage job <id>` request. On the next status or check call,
the stage validates exit, evidence and source stamps and records completion
once without rerunning the command. `stage job`, `stage jobs`, `stage cancel`
and `stage retry` are the bounded inspection and recovery commands. A running
or unconsumed job keeps the project non-idle.

Completion is joined from two durable events: terminal after exit/evidence, and
yield-ready when the launching turn ends. A filesystem watch provides the normal
join; a bounded fallback still queues the terminal result if yield readiness is
missing. Both events carry job and project/card scope for revalidation.

<!-- forgelet:single-agent-correction-policy:begin -->
## Spec corrections after the first approval

The first spec proposal for each card requires the operator's approval. After
that approval, corrections to the task note or Gherkin for the same unfinished
card are approved automatically by the stage tool; do not create another
approval request. Completing the card resets this policy for the next card.
<!-- forgelet:single-agent-correction-policy:end -->

`stage propose spec` binds one active board card to the proposal and keeps its
name and `task_id`. Every later stage moves that same row. A project-named row
created by older stage tooling is removed when the routed card is bound; it is
not a second card. If several routed cards are active and the task note cannot
identify the intended one, the stage tool refuses rather than guessing.

Do not create worktrees or hand work to another role. The project root is the
checkout.
