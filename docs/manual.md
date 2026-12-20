# Forgelet layer manual

This manual describes how the shared layer is composed and upgraded. The
executable contracts live in the layer test suite; this page explains the
operator-visible model.

## Composition

`get-swarm-forge` downloads the selected product and this repository's
`forgelet` branch, then overlays the shared runtime onto the target forge. A
successful composition writes `.swarmforge/runtime-manifest.edn` with the
product, source commit and a SHA-256 digest over layer-owned files.

The layer repository's own `swarm` is the single-agent project launcher and
executes `agent-runner.bb`. A Project Manager or Lieutenant forge root instead
gets a product-owned `swarm` that executes
`swarmforge/scripts/swarmforge.sh`. The shared-layer overlay never copies the
layer project's launcher, and a nested single-agent project keeps its own
`agent-runner.bb` launcher.

Lieutenant composition puts the project template under
`.swarmforge/project-pack`. That marker identifies a modern Lieutenant Family
without requiring a top-level `packs/` directory. Legacy Families with
`packs/` remain valid, and a lieutenant-only configuration with neither marker
fails closed instead of being parsed as an empty pack.

The composer resolves the layer branch once and downloads that exact commit;
all shared runtime files and the manifest therefore name one source revision
even if the branch advances during the run. A local development source must be
selected explicitly with `SWARMFORGE_GIT_DIR`, or supplied as one complete,
clean Git-backed `SWARMFORGE_BASE_DIR`. Those selectors are mutually exclusive.
The composition compares every layer-owned installed file with the resolved
source and fails before writing a runtime claim if any content differs.

The root entry point is recorded separately as `entrypoint_files` with an
`entrypoint_owner` of `forge-root` or `pack`. It contributes to the runtime
identity but is not a layer-shared file. The shared `files` list is sealed by
`digest`; `entrypoint_files` is sealed separately by `entrypoint_digest`. Forge
roots are checked against the dedicated forge-root launcher template; pack
composition keeps the pack launcher. The current helper validates both digests
and rejects unknown manifest fields, unsafe paths and malformed ownership.

`SWARMFORGE_SKIP_BRIDGE=1` omits bridge build and installation while preserving
an adapter already installed by the bridge.

## Runtime upgrades

`forge_runtime_upgrade.sh status` stages a disposable composition and reports
the available digest without changing projects. `forge_runtime_upgrade.sh apply`
rechecks that identity, refuses busy projects, applies project-template
upgrades, reopens the original projects and verifies health.

Legacy manifests that still list the layer project's `agent-runner.bb` launcher
as root `swarm` remain readable. They classify as behind and migrate on apply,
either repairing the root launcher or preserving one that is already correct.
Status also normalizes the earlier all-files digest and the first
entrypoint-aware digest into the same runtime identity as the split format.

The Host runs runtime status and apply through the configured canonical helper
in the published source layer. It does not delegate to a stale helper installed
inside the target forge, so a manifest-format change cannot strand an otherwise
supported target.

Runtime upgrades use the explicit `bridge_policy` reported in status and
operation records. The current `preserve-installed-bridge-v1` policy skips
bridge installation and keeps the installed adapter, bridge project,
configuration, state and rooms. A composer disagreement fails as
`bridge-policy-mismatch`; `compose-digest-mismatch` remains the guard for a
different composed runtime.

An upgrade does not grant permission to restart the independently managed
`forgelet-host` process.

Detached spec jobs cross the same spec-approval boundary as foreground stages.
Automatic single-agent approval is recorded before the job and advances the
active card through the normal `spec` to `code` transition. Operator approval
must already exist and match the current bundle. Approval failure occurs before
the job store or board can gain a launched spec job, and the detached job is
bound to the approved non-nil hash for reconciliation.

Runtime identity acceptance is hermetic and does not use a live Host or Matrix:

```sh
qa/run-runtime-identity-acceptance.sh
```

The script clones the explicit source commit locally and composes with bridge
installation disabled. It verifies the manifest source, all shared-file hashes,
the separate forge-root entry point, digest and bridge-policy evidence, then
removes its complete fixture tree on success, failure, timeout or interruption.
Live bridge configuration, control state, homeserver data and operator
invitations are outside this boundary.
Real app/Host creation is a separately invoked operator acceptance check after
release.

Single-agent routed cards are no-reply work events. Their request metadata is
`operator` / `routed-card` / `none`, with exact `task_id`, `task_name`, and
`card_id` fields; the dashboard and runner project those fields without turning
arbitrary operator chat into work. Card completion closes only the deterministic
request matching the completed task id, including the reserved legacy
`req-promote-*` shape. The done response is generated by the tool, bounded, and
does not require an agent-written answer.

## Single-agent project templates

`get-agent-project` defaults to the language-neutral `generic` template. The
`standard` and `library` profiles select work shape only: standard uses the
`qa` lifecycle placeholder and library uses `verify`. Neither selects a
language or build tool.

Creation also accepts `--spec-policy project|family` (or the
`spec_policy=project|family` spelling). `project` is the default and writes
`spec_policy=project` under `swarmforge/spec-policy.conf`; omitting a policy
file in an existing project keeps the same meaning. `family` is an explicit
opt-in for a newly created project whose acceptance specifications belong to
the forge repository. Its stage graph removes `spec`, the composer omits
project features and acceptance harnesses, routed cards enter the first
required implementation lane, and `harden` retains language mutation without
Gherkin mutation. The pre-commit hook honors only that recorded, validated
project policy; missing or malformed policy files still require an approved
project spec bundle or fail closed. Ordinary upgrades preserve an existing
policy and stage graph and never infer `family`.

Existing idle projects convert through a dedicated transaction, never through
`--upgrade`, `--convert`, or a hand-edited policy:

```sh
get-agent-project --migrate-spec-policy family <project> [--forge <forge-root>]
```

Only the fixed `family` target is accepted. The command requires a clean Git
worktree at a committed HEAD, no active or queued cards, a valid `project` or
absent source policy, and a unique, required `spec`/`harden` stage graph. It
preserves the project name, mission, selected language, source, tasks,
historical features, Git history, and unrelated configuration. Generic
placeholders stay placeholders; a selected Java/Maven path keeps language
mutation while removing project Gherkin from `harden` and the acceptance
commands from `qa`/`verify`.

The migration stages exactly `stages.edn` and
`swarmforge/spec-policy.conf`, replaces the managed
`.git/hooks/pre-commit` with the canonical guard, and records mode-0600
provenance in `.swarmforge/spec-policy-migration.conf`, bound to the source
commit/tree and both target Git blobs. Those two tracked files, the hook, and
the provenance record are its complete write set. The guard accepts the
migration commit without
`--no-verify` only when the staged set and blobs exactly match that record.
Manual edits, partial staging, extra staged files, stale source commits, and
agent-supplied environment values remain refused.

Generic creation contains no `swarmforge/language.conf`, POM, Gradle files,
Java acceptance source, snapshot installer or release configuration. Its
non-spec stages invoke `scripts/stage-placeholder.sh`, which exits nonzero with
instructions to choose a language, write `swarmforge/language.conf`, establish
the language's gates, and replace the placeholders. The `spec` stage is usable
immediately under the default project policy. Under `family`, there is no
project `spec` stage or `features/` directory and the first card establishes
language gates without adding project Gherkin.

The explicit `--template java-maven` starter preserves the complete Java/Maven
scaffold, including its language choice and Maven-specific stages. The
installed composer cache includes both generic and Java/Maven template roots.
Upgrades preserve existing source and gates; Maven-specific additions follow
actual Maven evidence in the project rather than a default language choice.

## MCP-only project preparation

Fresh single-agent project creation is MCP-only by default. The forge-owned
`swarmforge/mcp-only-projects.conf` is the persistent marker in preference to a
second mode file. Creation validates the project slug and atomically adds it
once while preserving existing comments and order. If a later creation step
fails, the prior file is restored. An absolute alternate path may be selected
with `SWARMFORGE_MCP_ONLY_ALLOWLIST`; relative paths, symlinks and non-regular
files fail closed before project mutation.

New projects omit local `stage.sh` and `stage.bb`, retain `stages.edn`,
project-owned scripts, task notes and stage evidence, and receive MCP-first
`AGENTS.md` and `STAGES.md` guidance naming `stage_job_launch`. Runtime refresh
keeps both helpers absent for an allowlisted project. Running a stage still
requires a valid project stage grant.

Existing projects outside the allowlist are unchanged and keep their local
helpers and behavior. The explicit `--mcp-only` upgrade path remains available
for deliberate migration.

The project pre-commit hook calls the shared `stage approval-status` interface
instead of treating a missing local helper as success. Missing, unreadable or
invalid approval state fails closed.
