<p align="center" style="color: red; font-weight: bold; font-size: 2em; font-style: italic; text-decoration: underline;">
Do not spend any money on a bankrbot SWARM token.
</p>

# SwarmForge, installed for Forgelet

SwarmForge coordinates AI agents in isolated git worktrees and tmux sessions.
Agents exchange committed work through durable handoffs, while the operator uses
a local dashboard to start work, inspect agents, handle approval gates, answer
clarifications, and stop the swarm.

![SwarmForge dashboard](project-swarm.jpg)

This repository is
[`forgelet-swarmforge`](https://github.com/sgo/forgelet-swarmforge), the Forgelet
family's fork of SwarmForge. `get-swarm-forge` installs from it, so a forge
composed here runs SwarmForge *plus* the layer this family operates its forges
with — including the bridge that puts a forge on the operator's phone.

## Contents

- [The Forgelet layer](#the-forgelet-layer)
  - [Install the helper](#install-the-helper)
  - [Start a forge](#start-a-forge)
  - [Where your own things go](#where-your-own-things-go)
  - [Update a forge](#update-a-forge)
  - [Hook the forge into a bridge](#hook-the-forge-into-a-bridge)
- [Products](#products)
- [Prerequisites](#prerequisites)
- [For the rest of SwarmForge](#for-the-rest-of-swarmforge)

**Manuals.** A manual lives with whatever owns the thing it describes: the family's own are
in this repository's `docs/`, a project's are in that project's `docs/`, and a forge's are in
that forge's — so the reading copy comes with the values filled in.

- [Layer manual](docs/manual.md) — composition, runtime identity, upgrades and rollout.
- [Architecture](ARCHITECTURE.md) — the ownership boundaries between the composer, the
  deployed forge and the independent Forgelet Host.
- [What a project owns](docs/what-a-project-owns.md) — the files a project provides rather
  than receives: `swarmforge/language.conf`, `swarmforge/release.conf`,
  `swarmforge/hooks/card-complete.sh`, its local articles and helpers, and what reads each of
  them.
- [Adding a forge](https://github.com/sgo/forgelet-bridge/blob/master/docs/adding-a-forge.md)
  — the bridge's runbook for putting a forge on the operator's phone.
- that runbook filled in for one forge lives in that forge's own `docs/`, with its values,
  checks and decisions — filled-in copies stay with the forge they are about.

## The Forgelet layer

| Branch | What it is |
|---|---|
| `main` | Uncle Bob's SwarmForge, unmodified. It is only ever fast-forwarded from upstream. |
| `forgelet` | The shared runtime this family runs: upstream's `main` plus the Forgelet layer. |

The layer is additive and small. It carries the operator's card tools
(`approve_task`, `nudge_role`), the completion-hook runner (`run_hook`), a
dashboard that keeps its address across restarts, a `kitty` terminal adapter, the
language and tool registry, and the homeserver helper
(`matrix-homeserver.sh`) that gives a bridge's rooms a Synapse to run on.

Most of what a Forgelet forge needs comes from `forgelet`. The two packs this
family carries its own copy of come from forks of their own, in the same shape as
this repository: `forgelet-six-pack` and `forgelet-four-pack`, each with `main`
mirroring the upstream pack branch and `forgelet` holding ours - one rule, that a
finished card does not ask the operator for the next one, beside everything
upstream's. A pack with no fork of its own comes from this repository's branch of
the same name, as it always has, and the helper's `SWARMFORGE_*_PACK_REPO` and
`SWARMFORGE_PACK_REF` overrides point it elsewhere if a forge wants Uncle Bob's
packs untouched. Anything upstream should have for its own sake is offered there
first as a pull request; the branches here carry it until it lands, and both
`main` and `forgelet` stay rebaseable onto upstream with no Forgelet history in
the way. `main` is the landing page, installer source, shared runtime, and shared
engineering law — it is not itself a runnable SwarmForge product.

### Install the helper

```sh
mkdir -p ~/cmds
curl -L -o ~/cmds/get-swarm-forge \
  https://raw.githubusercontent.com/sgo/forgelet-swarmforge/forgelet/get-swarm-forge
chmod +x ~/cmds/get-swarm-forge
```

Put `~/cmds` on `PATH`. The helper is the supported entry point because it
composes files from more than one branch, and it keeps itself current from the
layer it downloads, so a stale copy on a machine repairs itself.

### Start a forge

```sh
mkdir -p ~/my-forge && cd ~/my-forge
get-swarm-forge project-manager      # a forge with selectable packs
./swarm                              # dashboard, host lieutenant, projects/ waiting
```

`swarmforge/scripts/swarmforge.sh --help` (or `-h`) prints the lifecycle
operations without requiring a forge root and without creating Git or runtime
state. Unknown leading options and missing command arguments print bounded
usage and fail before any filesystem or tmux mutation.

A modern Lieutenant Family carries its project template at
`.swarmforge/project-pack` and does not need a top-level `packs/` directory.
SwarmForge recognizes that marker for startup, health and project lifecycle
commands; a legacy Family with `packs/` remains supported. A lieutenant-only
configuration with neither marker fails rather than starting as an empty pack.

Each forge dashboard runs in its own `swarmforge-dashboard` tmux session on
`<forge>/.swarmforge/dashboard-tmux.sock`, wrapped in the platform's sleep
inhibitor where one is available. The launcher does not own the dashboard, so it
survives after `./swarm` returns. A restart replaces only that forge's supervisor
and keeps the previous address when it can still be bound. Check it with:

```sh
swarmforge/scripts/swarmforge.sh --dashboard-status <forge-root>
```

That prints the supervisor, dashboard process, PID, URL, preferred port, socket
and log. `dashboard-url` and `pack_web.pid` remain the live bridge-facing and
diagnostic state; stop removes both only after the supervised process has
exited. The separate `dashboard-port` file is the durable bind preference. A
successful start records the serving port there, and every supported start path
tries it before falling back to an available port. A direct
`pack_web.sh --serve <root>` uses and updates the preference itself; an explicit
numeric port still overrides it. Dashboard startup prints the URL for the
operator but never opens a browser. For old state, the launcher seeds the
preference from `dashboard-url`.

Set `SWARMFORGE_REPO_URL` to `https://github.com/unclebob/swarm-forge` and
`SWARMFORGE_BASE_REF` to `main` to compose Uncle Bob's products instead.

An ordinary composition resolves the layer branch once, downloads that exact
commit, and records the same commit in the runtime manifest. The branch may
advance while the product is being fetched; the shared runtime does not follow
it. For deliberate development from a local layer, set `SWARMFORGE_GIT_DIR` to
a clean Git checkout. `SWARMFORGE_BASE_DIR` supplies one complete base tree and
is mutually exclusive with `SWARMFORGE_GIT_DIR`; when it contains the runtime
helper it must be a clean Git checkout. `SWARMFORGE_SOURCE_COMMIT` may pin an
exact commit already present in that local checkout. Conflicting or mixed
sources fail before the forge is composed.

Forge roots and single-agent projects have different entry points. A composed
Project Manager or Lieutenant forge runs `./swarm`, which executes
`swarmforge/scripts/swarmforge.sh`; the layer repository's own `./swarm` remains
its single-agent project launcher and executes `agent-runner.bb`. The composed
forge launcher is product-owned, while every file under `swarmforge/scripts`
and the other shared runtime files still come from the one resolved layer
commit.

The same command composes the bridge, because a forge that cannot reach a phone
is half a forge. It downloads this family's bridge,
[`forgelet-bridge`](https://github.com/sgo/forgelet-bridge), builds it on the
machine that will run it — no cross-compilation and no published binaries —
copies the adapter into the forge's own scripts, and installs the tools and the
rules a bridge's rooms rely on, from that fresh copy rather than from anything
already in the forge. It also lays the built bridge out under
`projects/forgelet-bridge/`, where the adapter's own defaults look for it. A
forge that already keeps the bridge there as a project — that directory is a
checkout, with its own history and its own build — keeps that one instead, and it
is the build the adapter then runs. Starting a bridge is `matrix-bridge.sh
start`, once a configuration exists. See *Hook the forge into a bridge* below.

Three overrides are for development rather than for choice:
`SWARMFORGE_BRIDGE_DIR` builds from a local checkout instead of downloading,
`SWARMFORGE_BRIDGE_REPO` and `SWARMFORGE_BRIDGE_REF` name another repository or
branch, and `SWARMFORGE_SKIP_BRIDGE=1` leaves the bridge out entirely.

### Check and apply a forge runtime upgrade

Every successful `get-swarm-forge` composition writes
`.swarmforge/runtime-manifest.edn` as the forge's local runtime identity. The
manifest records the product, the canonical Forgelet source commit and a
SHA-256 digest over the layer-owned shared files that were actually composed.
Its shared file list includes shared scripts, the five shared constitution
articles, `constitution.prompt`, the layer Lieutenant prompt and layer-carried
skills. The root `swarm` entry point is recorded separately under
`entrypoint_files` with product-specific ownership: `forge-root` for Project
Manager and Lieutenant, and `pack` for a pack composition. The layer project's
own `swarm` is never compared with or copied over a forge root. Runtime state,
project trees, packs, `swarmforge/swarmforge.conf`,
`local-lieutenant.prompt`, forge-owned skills and untracked local files are
outside the digest.

The manifest's `digest` covers the shared `files` list, while
`entrypoint_digest` separately covers `entrypoint_files`. This keeps the v1
digest readable by supported older helpers while the current helper validates
both digests and every ownership/file/hash field strictly. Status normalizes
pre-entrypoint, first entrypoint-aware and split-digest manifests before
comparing them, so a format transition reports `behind` rather than an
unreadable status.

One command reports and applies the contract for a managed forge:

```sh
forge_runtime_upgrade.sh status \
  --forge <forge-root> --source-layer <published-layer-checkout>

forge_runtime_upgrade.sh apply \
  --forge <forge-root> --source-layer <published-layer-checkout>
```

Both modes print one JSON object. Status is one of `current`, `behind`,
`checking`, `unavailable` or `unknown`. It reports installed and available
digests/source commits, whether all open projects are idle, bounded blockers
naming active cards, bounded shared-file changes and the open single-agent
projects requiring a project-template upgrade. Status also stages a disposable
composition under the forge's runtime-upgrade state to compute the available
identity; it never modifies the source layer or projects.

A manifest written before the entrypoint split is still readable. If it records
the layer project's `agent-runner.bb` launcher as root `swarm`, status reports
the forge behind and apply repairs the forge-root launcher or preserves an
already-correct one while writing the current product-owned manifest.

The Host invokes the configured published source-layer
`forge_runtime_upgrade.sh`, not the helper inside the target forge. That
canonical-helper boundary lets an old target whose installed helper predates a
manifest change report availability and reach `current` without an operator
copying files.

Forge-root upgrades use one bridge policy for both that check and apply:
bridge build and installation are skipped, the installed adapter is preserved,
and the bridge project, configuration, state and rooms are left in place.
Status and operation records therefore carry the same `bridge_policy` evidence.
If a published composer reports a different policy, the upgrade fails with
`bridge-policy-mismatch` before comparing installed and preview digests.

Apply takes the forge-scoped lock, rechecks idleness and both identities, then
closes the original open set through the normal forge commands, stops only that
forge's host runtime when it was healthy, composes the published layer, runs the
published `get-agent-project --upgrade` for each supported open project, starts
the host again when needed, reopens the original project names through the same
forge command and verifies host/project health plus the expected digest. A busy
forge or failed preflight exits `3`; execution and verification failures exit
`4`. Failures name a bounded phase, attempt recovery through the normal open
command and remain retryable. Operation records live under
`.swarmforge/runtime-upgrades/operations/`.

A source-tree runtime identity check does not require a Host or Matrix:

```sh
qa/run-runtime-identity-acceptance.sh
```

It clones one explicit source commit into this checkout's `tmp/`, composes from
that local source with bridge installation skipped, and verifies every shared
manifest file against the source, the product-owned entry point, the digest,
source commit and bridge policy evidence. It reads no live Host token or bridge
configuration and contacts no Host or Matrix endpoint.
Creating a real app or Family through a released Host is operator acceptance
and runs only when the operator explicitly requests it.

The host supplies the published source checkout; it does not reconstruct
composition or project-upgrade commands. Tailscale Serve is outside this
contract and is never read or changed.

### Single-agent projects

A forge can hold a project owned by one agent instead of a pack. From a layer
checkout:

```sh
./get-agent-project <name> --forge <forge-root> [--spec-policy project|family] [--agent codex|claude|copilot|grok]
```

The nested project's `swarm` launcher belongs to that project and executes
`agent-runner.bb`. It is independent of the forge root's family launcher and is
never rewritten by forge runtime composition or upgrade.

The default `generic` template chooses no language or build tool. It creates
the single-agent shell, mission, selected agent, Git, board/messaging runtime,
task locations, project-spec feature location when selected, and neutral
instructions. Its implementation and quality stages fail closed through
`scripts/stage-placeholder.sh` until the first card writes
`swarmforge/language.conf`, establishes that language's gates, and replaces the
placeholders. Neither `standard` nor `library` implies a language.

`--spec-policy project` is the default and preserves the project-owned `spec`
stage, Gherkin bundle, and Gherkin mutation in `harden`. A new project created
with `--spec-policy family` records `spec_policy=family` in
`swarmforge/spec-policy.conf`; it has no project `spec` stage or project
Gherkin, starts routed cards in the first required implementation lane, permits
commits under that explicit policy, and keeps language mutation in `harden`.
The composer accepts only `project` or `family`; it does not accept stage
commands or a custom stage list. Existing projects without the file keep the
project policy, and upgrades do not migrate them.

An existing idle, clean project can opt in through the separate migration
transaction:

```sh
./get-agent-project --migrate-spec-policy family <project> --forge <forge-root>
```

The command accepts only the fixed `family` target. It refuses dirty worktrees,
active or queued cards, malformed policies, ambiguous stage graphs, and
conflicting template evidence. It preserves the mission, language, source,
tasks, historical features, and unrelated files, stages only `stages.edn` and
`swarmforge/spec-policy.conf`, installs the current managed
`.git/hooks/pre-commit`, and writes mode-0600 provenance to
`.swarmforge/spec-policy-migration.conf`, bound to the reviewed source commit
and both target blobs. These are its only writes. The ordinary pre-commit hook
accepts that commit without
`--no-verify` only while the staged tree matches the canonical migration.
Ordinary `--upgrade` and project open operations never invoke it.

The complete Java/Maven scaffold remains available explicitly:

```sh
./get-agent-project <name> --forge <forge-root> --template java-maven
```

Only this starter seeds `swarmforge/language.conf` with `Java` and installs the
POM, Maven settings, Java acceptance harness, snapshot and Maven release gates.
The versioned composer cache carries both template roots and the generic
placeholder helper. Existing-project upgrades choose template details from the
project's existing build evidence and never assign a language on their own.

The layer owns the machine-wide composer cache installer:

```sh
./devbox/get-agent-project/install.sh
./devbox/get-agent-project/install.sh --check
```

It writes immutable releases under
`${FORGELET_AGENT_PROJECT_CACHE:-$HOME/.local/share/forgelet-swarmforge}`, points
`current` at the selected complete release, and installs the dispatcher at
`${FORGELET_CMDS_DIR:-$HOME/cmds}/get-agent-project`. The cached release
includes `swarmforge/scripts/agents.conf`; a missing or stale copy makes
`--check` fail and a reinstall rebuilds the release.

It composes `stages.edn`, `STAGES.md`, a one-row `roles.tsv` and the
`.swarmforge/single-agent` marker into `projects/<name>`. Open the project from
the forge dashboard: the row is marked single-agent and links to the project's
own `pack_web` dashboard. `./swarm` starts the runner, which takes one dashboard
request at a time, pastes it into the project's persistent `swarmforge-agent`
tmux session, and appends `stage list` to the answer. The same session is what
`forge-attach <forge> <project> agent` opens, so the phone and the laptop use
one agent rather than two. The selected agent defaults to `codex` and is stored
in the project's one-row `roles.tsv`; the runner constructs that agent's command
from the stored value. `SWARMFORGE_AGENT_COMMAND` remains an explicit override
for tests and recovery. The runner never creates a worktree or a handoff. The
attached tmux window is named for the project, with automatic renaming disabled,
so its status line reads
`swarmforg0:<project>` rather than `swarmforg0:codex`.

Each runner owns one persistent tmux control-mode client attached to its
project's `agent-tmux.sock` and `swarmforge-agent` session. Supervision checks,
pane captures, pane identity, request delivery, continuation nudges and stop
all use that connection; idle polling does not launch a new tmux client. Commands
are serialized and their `%begin`/`%end` (or `%error`) blocks are separated from
asynchronous control notifications. The controller records its live or degraded
state in `.swarmforge/agent-controller.edn`. Connection loss is explicit and
reconnects with bounded backoff; it never falls back to periodic one-shot tmux
queries. Window naming and rename settings are applied once when a runner starts
or adopts the session.

The tmux pane runs a persistent foreground launcher process around each agent
child. The child inherits the pane's stdin, stdout and stderr instead of being
backgrounded or reopening `/dev/tty`, so current terminal UIs see the concrete
tmux pty. The launcher records only bounded process and exit facts, then keeps
the pane available after the child exits. The runner restarts the child with
capped backoff. Request identities and delivery records are preserved, so a
queued request is delivered once and an already-submitted request is not
replayed. A Claude `login-required` state is held instead of becoming a restart
loop. Recovery has a finite restart budget; exhaustion stops the relay,
dashboard and agent, removes the project's open marker and leaves the bounded
cause in `.swarmforge/agent-recovery.edn`.

Closing the project records the stop intent before stopping supervision, waits
for the runner and its control connection to end, and closes the project-owned
tmux server that holds `swarmforge-agent`. It waits for the server, pane
identity, agent child and control client to disappear, then removes the project
socket pointer and controller state. The cleanup is idempotent, is also used
after a failed start, and only targets that project's socket, so another
project's tmux resources remain untouched. `agent-runner.bb --stop-agent`
applies the same agent/server cleanup while holding the agent stopped and
leaving the phone relay running.

MCP-only stage execution is the default for fresh single-agent projects. The
forge's `swarmforge/mcp-only-projects.conf` is the persistent marker:
`get-agent-project` validates the new slug, adds it once with an atomic update
that preserves comments and existing order, and then omits local `stage.sh` and
`stage.bb`. If creation fails after that update, the previous allowlist content
is restored. `stages.edn`, project scripts, task notes and stage history remain
project-owned. The allowlist also keeps both helpers absent when a project
runtime is refreshed or reopened.

An absolute alternate allowlist may be selected with
`SWARMFORGE_MCP_ONLY_ALLOWLIST`. Relative paths, symlinked files or parents, and
non-regular files fail before a project is created.

Existing projects are not migrated automatically. Those outside the allowlist
keep their local helpers and behavior until an explicit
`upgrade-agent-project.bb --mcp-only` migration or an allowlist-driven upgrade.

Fresh and explicitly migrated MCP-only projects receive MCP-first `AGENTS.md`
and `STAGES.md` guidance naming `stage_job_launch`; running a stage still
requires a valid project stage grant.

The project pre-commit hook now asks a shared stage helper for
`approval-status`. It uses the local helper for legacy projects, then
`SWARMFORGE_STAGE_HELPER`, then the shared `stageHome` from the MCP stage
runtime configuration. Missing helpers, invalid output and unapproved specs all
refuse the commit.

Detached spec jobs cross the same approval boundary before job creation.
Automatic single-agent mode reuses a matching approved bundle or records the
normal forge-policy approval and moves the active card from `spec` to `code`.
Operator mode requires an already-current operator-approved bundle. Missing or
stale approval creates no job; every launched spec job and its reconciliation
carry the approved non-nil hash.

While a delivered request is otherwise idle, the runner reads that project's
typed clarification records before considering a continuation nudge. Any open
clarification holds every later nudge pass, including after its attention moves
from unseen to seen. Answering or withdrawing the last open clarification
refreshes activity before normal nudging resumes. Malformed or ambiguous
clarification state also holds the request, with one bounded diagnostic in the
runner state and log. Continuation text directs blocked agents to the typed
`pack_dashboard_request.sh clarify-chat` path.

Each single-agent launch also loads assignment-only defaults from
`${SWARMFORGE_PROJECT_RUNTIME_ENV:-$HOME/.config/forgelet/project-runtime.env}`
when present. Values already present in the launcher environment win, so a
caller can override the file. A missing file is harmless; unreadable or
malformed content fails the launch visibly.

Persistent project and forge-role launches also source one optional
device-local credential hook at
`$HOME/.config/forgelet/agent-credentials.sh`. It must be owned by the current
user, mode `600`, a regular non-symlink shell file, and it must export the
GitHub credentials it reads from the operator's keychain. Hook output is
suppressed and the hook is sourced into the final agent shell, so exports
survive without placing token values in commands, configuration, repositories
or logs. Forge roles store their resolved launch command in an owner-only
runtime script and invoke the loader with only that script path, preserving zsh
cleanup syntax and prompt expansion outside tmux state.

`GH_TOKEN` is available to every persistent agent. `GITHUB_PACKAGES_TOKEN` is
available only when the loaded root declares a package-registry need through
`pom.xml`, `.mvn/`, or `swarmforge/package-registry.conf` containing
`github-packages`. The tokens remain distinct. Explicit caller values override
the hook; an ordinary project never receives the packages token. When
`GH_TOKEN` is present the loader runs `gh auth setup-git` and
`gh auth status`, reporting variable names only on failure. An absent hook is
backward compatible; a present malformed, non-readable, unsafe or incomplete
hook fails before the agent starts. Restart existing persistent agents after
installing or changing the hook.

The non-interactive installer reads the existing `GH_TOKEN` and
`GITHUB_PACKAGES_TOKEN` Keychain services and writes only lookup commands:

```sh
install-agent-credentials.sh --install
install-agent-credentials.sh --check
```

Both commands require the two Keychain items, a usable `gh` authentication
setup, a regular file owned by the current user, mode `600`, and valid shell
syntax. `--install` is idempotent and refuses an unsafe existing hook.
Diagnostics name services and checks but never print credential values.

Every persistent project or forge-role launch boundary removes inherited
`NO_COLOR`, including a value supplied by the runtime environment file. A valid
caller-provided `TERM`, `COLORTERM` and `LANG` is preserved. If a pane inherits
`TERM=dumb`, the role starts with the attached tmux client's usable terminal or
`tmux-256color` when no client is attached; other runtime defaults remain
intact. The launch writes this environment to the role's existing tmux pane, so
repairing a host-started Lieutenant does not recreate its session or touch any
project tmux server.

`--restart-role` and `--restart-dead-roles` accept the legacy host form
`Lieutenant <agent>` as well as window-based project configuration. Restarting
a Lieutenant uses the same configured prompt, permission arguments and forge
worktree. Missing prompts and unsupported agents fail before any role session
is changed.

`--restart-role` is a replacement operation for its exact role session. It
requires one pane with a stable pane identity and process tree, verifies the
credential loader before changing the session, and then replaces the whole pane
process tree with its default shell before launching the role. A live child
therefore makes the role live even when tmux reports a shell-like
`pane_current_command`; launch text is never typed into that child. The
replacement must leave a new process under the same pane, and a process that
cannot be stopped or replaced fails the command. More than one pane in the role
session is ambiguous ownership and is refused without modification.

`--restart-dead-roles` keeps its recovery meaning: a stable shell with no live
child, or a dead pane, is started again, while any live process tree is reported
and left untouched. Both restart forms preserve other role sessions, project
runtime sessions, pane/session identity, terminal environment and the
credential-loader launch boundary.

Single-agent cards use one active lane at a time. The first approved card enters
`spec`; later cards wait in `queued` in creation-time/task-id order with no
dashboard request. `stage complete` is the promotion boundary: it marks the
finished card done, promotes the oldest queued card to `spec`, and creates
exactly one request for it. The dashboard shows `queued` before the gate lanes.
After the completed row is `done`, local and MCP card completion run the project's
`swarmforge/hooks/card-complete.sh` through the shared hook runner. The durable
completion record prevents a replay from running that hook twice.

A queued card's note lives only in ignored
`.swarmforge/board/<card>.txt`; it does not create `tasks/<card>.md`. Promotion
materializes that active note atomically from the board body, or validates an
existing note byte-for-byte without rewriting it. Missing, malformed or
conflicting queued notes fail closed and leave the row queued. Removing a queued
row preserves the board body and removes only an exact tracked copy, so an
active card's reviewed tree is not dirtied by later queued cards.

An operator may approve an administrative route card for work that should not
rerun product stages, such as publishing an already-reviewed artifact. The
proposal carries a structured EDN policy introduced with
`route_card.sh propose ... --administrative-policy <file>`. The declaration
contains exactly a bounded reason, every required non-optional stage name in
`waived-stages`, and one hook:

```edn
{:reason "Publish the already-reviewed artifact"
 :waived-stages ["spec" "code" "clean" "docs"]
 :hook {:kind :verification :event "administrative-verify"}}
```

A `:verification` hook names another executable
`swarmforge/hooks/<event>.sh` that must succeed before completion. A
`:completion` hook must use event `card-complete`; it is the project completion
hook, runs once as the completion gate, and is not run again after promotion.
The ordinary route-card proposal presentation and approval remain the only
approval gate. Promotion binds the approved policy into stage state before it
creates the next routed request, archives the previous completion under
`:completion-history`, and leaves no product-stage records for the
administrative card.

`stage complete` accepts a bound administrative policy only when the board has
exactly the bound active card and task id, the worktree is clean at the exact
completion commit, the live proposal still matches the bound digest, and the
declared hook succeeds without moving `HEAD` or dirtying the tree. Its durable
completion record has `:completion-policy {:kind :administrative-waiver ...}`
with the approved reason and waived stages. It does not set product-stage
records. Normal cards continue to require every non-optional stage.

For one active card created before structured policies existed, an operator may
recover it without editing stage state directly:

```sh
route_card.sh adopt-administrative <proposal-id> \
  --project <project> --card <name> --task-id <id> \
  --policy <edn-file> --approval <answered-operator-request-id> \
  --forge-root <forge>
```

The proposal must already be approved and consumed for that exact active card.
The answered operator request must approve the proposal or card and contain the
policy digest printed with the structured declaration. `--operator-said` is
refused, and no stage or MCP command can bind, force or choose a waiver.

An active card's dashboard request is a no-reply work event with
`event_source: operator`, `event_kind: routed-card`, `reply_policy: none`, and
its exact `task_id`. The agent receives it as a `[system <request-id>]` message;
delivery and inactivity tracking still apply, but no answer file is requested.
Successful local or MCP card completion atomically closes that task's request
with a bounded machine response, allowing the next queued card to be delivered.
Legacy promoted-card rows are recognized only by their reserved request id and
exact task identity. Ordinary operator conversation and typed clarifications
keep their required reply behavior.

Spec approval moves the active card from `spec` to `code` for visibility,
whether approval is automatic or operator-recorded. It does not run or complete
the code gate; the card remains in code until the agent records that gate and
later gates normally.

Every transition into `spec` records `.swarmforge/card-activations/<task-id>.edn`
with `activated_at`, including queue promotion and reopening. A done card's
active completion time runs from that activation to its final `done` timestamp.
Cards without an activation record use their board `created_at` for legacy
compatibility; malformed or negative timestamps are omitted.

Each forge `/api/state` project entry includes `completion_stats` with exactly
`completed_cards`, `median_seconds`, `mean_seconds`, `min_seconds` and
`max_seconds`. The dashboard computes it once in the shared project slice, so
desktop and phone clients consume the same values. With no valid completed
durations, the count is zero and the four statistics are `null`.

Verified completed-card reports have a tracked forge-level history:

```text
completed-card-reports/<report-id>.edn
```

Each record carries the report id and completion time, Family, reporting
Lieutenant, every reported project/task id/card name/completion timestamp,
the active duration snapshot, the verification result, and an explicit
`retained_cards` list. The matching human-readable report is appended to the
forge's `backlog.md`. The generated report text contains no host root, session
token or other credential.

Record a report and then clean only its verified rows:

```sh
completed_card_report.sh record --root <forge-root> ./tmp/report.edn
completed_card_report.sh remove --root <forge-root> <report-id>
```

The report input names each card's `:project`, `:task_id`, and
`:verification` (`"verified"` or `"retained"`). The command derives the card
name, completion timestamp and active duration from the live board rather than
trusting them from input. A retry with an existing report id is refused without
changing the original record. `remove` only removes verified rows whose done
snapshot still matches; retained or subsequently changed rows stay on the
board.

Completion statistics combine the verified durations from all valid historical
records with current `done` rows that no report has covered yet. Historical
cards are counted once and malformed history records are ignored. The
progress-bar done count remains the number of current board `done` rows, so a
verified batch visibly clears when its rows are removed while cumulative
statistics remain available.

Opening a project refreshes its runtime files and records that synchronization in
one `Sync SwarmForge runtime` commit before the runtime starts. The managed
allowlist is `swarmforge/scripts/**`, `swarmforge/roles/**`,
`swarmforge/constitution/articles/**`, `swarmforge/swarmforge.conf` and
`swarmforge/constitution.prompt`. The commit uses a temporary Git index, then
updates only those paths in the real index, so unrelated staged and unstaged
work is preserved. It uses `SwarmForge Runtime
<swarmforge-runtime@localhost>` as its identity and skips when nothing changed.
Detached HEADs and in-progress Git operations are refused before the runtime
starts. The `forgelet-swarmforge` source checkout skips generated runtime copies
so its own source edits are never mistaken for synchronized files.

Open and close work the same way for pack and single-agent projects. The
long-lived project runner is held in a `swarmforge-runtime` tmux session on that
project's `.swarmforge/runtime-tmux.sock`; the forge records the project in
`.swarmforge/open-projects` only after its readiness signals exist. For a
single-agent project those signals are the project dashboard and
`swarmforge-agent` session plus a readiness record that still names a live
agent process; for a pack they are every session named by its generated
`sessions.tsv`. The relay identity and log are recorded in the
project's `.swarmforge/runtime.edn` and `start.log`. A failed start stays closed,
and opening a project whose relay died replaces that relay rather than treating
the stale open marker as healthy. Closing removes that project's runtime,
dashboard and agent sessions without touching another project. Opening a
single-agent project requires its one-row `.swarmforge/roles.tsv`; a missing,
invalid or multi-role identity is rejected rather than silently becoming Codex.

An existing single-agent project can adopt structural additions from the
current template with:

```sh
get-agent-project --upgrade <project-name-or-path> --forge <forge-root>
```

`--check` reports what is missing without changing files. The upgrade adds
only missing template structure: it preserves the project's source, tasks,
features and existing stages, inserts a new required stage in its template
position, and refreshes only managed helper files. It then prints the
project-local work required to make the new gate pass. It also inserts one
managed typed-clarification block into `AGENTS.md`, replacing partial, stale or
duplicate copies without changing project-authored instructions outside that
block.

A six-pack project can be converted in place with:

```sh
get-agent-project --convert <forge-root>/projects/<name> \
  --forge <forge-root> [--profile standard|library]
```

The default is a dry run: it checks the project and reports the worktrees,
branches, pack runtime and cards it will handle. `--apply` performs the
conversion. The project must be a direct child of `<forge-root>/projects`, closed
through that forge, and on a clean primary checkout. Every linked worktree must
be clean, attached, under `.worktrees`, and already merged into the primary
branch. The converter also refuses a live handoff daemon, project dashboard or
tmux socket. The target forge must carry the branch-agnostic single-agent
runtime from layer commit `f5813a0`; an older forge is refused with an upgrade
instruction rather than producing a mismatched project.

Conversion keeps the source, Git history, tasks, features, QA material, local
scripts and completed board rows. It archives the old pack metadata, roles,
daemon/dashboard/stage state, session files, configuration and completion hook
under `.swarmforge/archive/pack-conversion-<timestamp>/`, then removes the
merged worktrees and their branches. Active board rows move to `spec` with their
names and task IDs unchanged; done rows stay in `done`. It installs the
single-agent marker, one-agent roles, current `stages.edn` profile, shared
scripts, instructions, documentation/e2e contracts and hooks. The one-agent
role row names the project's actual checked-out branch, so projects on `main`,
`master` or another branch retain that branch without a rename.

Review the resulting tree and open the first real card before committing the
conversion. The single-agent pre-commit hook requires that card's spec to be
proposed and approved, so conversion does not create a fake approval or bypass
the hook with `--no-verify`.

Single agents commit the approved spec before implementation and then make
coherent checkpoint commits as work lands. They do not wait for every gate or
deploy before the first commit. The pre-commit hook checks only the approved
spec. Each stage records the full worktree tree diagnostically but derives its
freshness from a content hash over the inputs resolved from that stage's
`:stamp`. The spec stage is scoped to the exact approved proposal file bundle.
An unrelated queued task note therefore does not invalidate source, test, clean,
architecture, hardening, QA, documentation or deploy evidence. Changes to the
active task note, feature, source, test, harness, build file or tool still
invalidate the stages that declare them. Missing legacy input hashes are stale;
unknown stamp inputs visibly widen to the whole tree. The upgrader installs this
policy into existing projects' `AGENTS.md` and `STAGES.md`.

Task-note spec hashes omit exactly two report-metadata sections:
`## Verification` and `## Operator acceptance`. The sections remain in the file,
and `stage complete` parses them in full for report validation and operator
residuals, but editing them does not stale the spec or technical gates.
Requirement-bearing content and every other task-note section still count.

Projects should stamp the exact inputs their commands consume. This layer's
`code` stamp covers Babashka task configuration, root launchers, devbox helpers,
scripts, templates, roles, constitution, tests and browser-test configuration;
`clean` covers the CRAP/coverage command, helpers and coverage test sources.
Documentation and task notes are excluded where no gate consumes them. Do not
copy `:whole-tree` as a substitute for identifying real inputs. Missing files
remain visible as missing and make the stage stale; unknown stamp values still
widen to the whole tree. The exact committed-tree and all-stages-current
completion rules are unchanged.

Stage status expands a directory from that directory and a wildcard from its
fixed leading directory, rather than repeatedly walking the project root. One
command also reuses resolved inputs and file hashes across stages. On the
56,482-file Forgelet app checkout, profiling found 100.8 seconds in repeated
fingerprint expansion while the temporary Git index took well under a tenth of
a second per operation. Rooted expansion reduced the complete app snapshot from
more than 120 seconds to roughly 2.3 to 3.2 seconds across cold, warm and
concurrent-gate runs. Freshness still comes only from the declared stamps;
scanning is cheaper, not weaker.

New and next-touched single-agent task reports carry `## Verification` and
`## Operator acceptance`. Verification records automated gate evidence and
source delivery. Operator acceptance is `None.` or bounded entries such as:

```markdown
- owner: operator | environment: physical signed iPhone | checks: install and verify save/restore | status: pending
```

An unavailable physical-device or operator-environment check may stay pending
after all automated stages and source push are complete; `stage complete` closes
the card and persists the safe entries. Only the operator can mark a check
confirmed. Pending acceptance never substitutes for a required stage, release
approval, destructive confirmation or policy-sensitive approval. `stage
list`/`status` distinguishes automation incomplete, automation complete with
pending acceptance, and fully complete. Historical notes without the sections
remain readable and gain them when next touched.

When a routed card exists on the single-agent board, `stage propose spec`
binds that card's name and task ID into the proposal and carries the same board
row through every stage. Older project-named placeholder cards are removed
when the routed card is bound; they are not the work card.
Single-agent specs are automatically approved by default: the agent records the
task note, Gherkin and spec-stage evidence, then proceeds to implementation
without an approval request. A forge can put `spec=operator` in
`swarmforge/local-spec-approval.conf` to restore explicit first-spec approval
for all of its single-agent projects. In that mode, corrections to the same
unfinished card remain automatically approved after the first operator
decision. Pack projects always retain their existing operator gate.
The standard profile also carries a required card-specific `e2e` stage after
`qa`. Cards register their procedure and script in `qa/e2e.edn`; declared input
names must be present at run time, missing values fail rather than skip, values
are redacted from evidence, and a card without an applicable procedure needs an
approved task-note waiver.

The spec stage is the specifier's work: the agent turns the operator's card
into `tasks/<name>.md` and `features/<name>.feature`, validates the Gherkin,
and records the feature for approval under the forge policy. The operator does
not fill a template.

The project carries an `AGENTS.md` that points at `STAGES.md` and the forge's
copied `swarmforge/constitution/articles/engineering.prompt`, so the build,
quality, release and deployment rules travel with the project rather than
being repeated in every operator request.
The required `docs` stage runs `scripts/check-documentation.sh`. The maintained
README, consumer manual and architecture document are linked through
`docs/manual-contract.edn` to public APIs and executable examples, so changed
behaviour makes the owning section fail instead of leaving stale prose in the
tree.
The template's required `deploy` stage runs `scripts/install-snapshot.sh` after
the quality gates. It installs the current `-SNAPSHOT` into the operator's
standard `~/.m2` and deploys timestamped files to the host-supplied
`SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY` coordinate. GitHub Packages is
reserved for deliberate releases through
`swarmforge/release.conf`, so ordinary card completion cannot mutate a registry
shared with other operators.

For a library, pass `--profile library`: the template replaces the acceptance
QA gate with an explicit `verify` stage (property tests, plus the library's API
compatibility check). That is a deliberate profile, not an `n/a` that hides a
skipped gate.

The bridge gives each single-agent project a room inside the forge's space. A
forge needs a bridge build carrying that slice (`f95b54a` or later).

### Where your own things go

Composition writes the paths it names and nothing else, so everything in this
table survives every update with nobody doing anything. Each is either
`local-`-prefixed or sits beside the shared file it belongs to, so the next
session — and the next forge of the family — can see it is ours.

| Yours | Where it goes |
|---|---|
| A helper script for this forge | `swarmforge/local-scripts/`, which is on every session's `PATH` |
| Rules for this forge's lieutenant | `swarmforge/roles/local-lieutenant.prompt`, read after the shared lieutenant prompt |
| Single-agent spec approval policy | `swarmforge/local-spec-approval.conf`, with `spec=operator` to opt out of automatic approval |
| A project's language | the project's own `swarmforge/language.conf`, and nothing else decides it |
| Rules for one project | that project's `local-*.prompt` articles, beside the shared articles |
| What runs when one of its cards lands | that project's `swarmforge/hooks/card-complete.sh` |
| How this forge is configured | the forge's `swarmforge/swarmforge.conf` |

What is *not* yours is the shared runtime: `swarmforge/scripts/` is replaced
wholesale on every update, which is why a helper looks like a sibling of it
rather than a file inside it.

The project-facing half of that table has a manual of its own:
[what a project owns](docs/what-a-project-owns.md) — what each file is for, what reads it,
and what to do when it is missing.

### Skills the layer ships

The layer carries agent skills under `swarmforge/skills/`, one directory per skill holding a
`SKILL.md`. Composition writes them into every forge it builds and replaces only the skills the
layer carries, so a forge's own — anything it keeps in `swarmforge/skills/` that the layer does not
ship — survives an update. The shared skills are the layer's to change; a forge's extras are the
forge's.

The layer currently ships:

- `operator-chat` for safe Markdown, bounded replies and Forgelet chat channel
  semantics shared by Lieutenants and project agents.
- `forge-requests-by-issue` for cross-forge work requests.
- `convert-pack-project-to-single-agent` for in-place pack conversion and the
  project-specific audit that must follow the converter's dry run.
- `java-maven-project` for Maven build wiring, local SNAPSHOT installation and
  release-only registry publishing.

The trial-only DeepSeek Harness ACP runner proof is documented in
[`docs/dsh-acp-runner-proof.md`](docs/dsh-acp-runner-proof.md). It is opt-in
and does not change the existing Codex or project runner boundary.

Cross-forge issues pass through `forge_request.sh` in the receiving forge.
The same helper owns one canonical six-heading request contract in both
directions:

```sh
forge_request.sh template
forge_request.sh render --title "<title>" --sections <sections.json> \
  --output ./tmp/request.md
forge_request.sh validate-body ./tmp/request.md
forge_request.sh validate-issue <issue-url> --title "<expected title>"
```

`render` accepts a JSON or EDN map with exactly `Need`, `Contract`,
`Boundaries`, `Testing`, `Out of scope` and `Consumers waiting`, then emits one
`###` heading for each in order. Both validation modes use the receiving intake
parser: fenced examples are ignored as headings; wrong depth, missing, duplicate,
empty, unexpected or out-of-order sections are refused. Fetched-issue validation
checks the created title when supplied and detects later body changes. These
commands never file an issue or grant execution authority.

Receiving `intake` uses that same parser, validates the repository and
`forge-requesters`, records the issue digest under
`.swarmforge/forge-requests/`, and creates no work. Only local operator words can
`approve` that record. A local route-card proposal is then recorded and
presented before its own operator approval, `bind`-ed, its consumed card is
`link-card`-ed, and `guard` must pass immediately before execution. Pending,
changed, reused or unlinked requests fail closed.

Fetched issue identity is derived from the canonical issue URL,
`https://github.com/<owner>/<repository>/issues/<number>`. The helper asks `gh`
only for fields supported by the installed CLI and verifies that the returned
URL and number agree with the requested URL before applying author, repository,
digest or heading checks.

Composition also creates repo-scoped `.agents/skills/<name>` symlinks in the forge root, pointing at
`swarmforge/skills/<name>`. A lieutenant launched in the forge therefore discovers the shared skills
without a user-scoped link. Project directories are separate Git repositories, so they do not
inherit the forge root's repo scope; the dev box's provisioning links the same skills into
`~/.agents/skills` for those agents and keeps compatibility links in `~/.codex/skills` and
`~/.claude/skills` (`devbox/skills/link.sh`, from `sgo/forgelet-forge`). A running session picks a
new link up the next time it starts.

### The agent's command shell, and where the helpers come from

A Codex agent's command shell can be served by its app-server daemon, which hands the shell its
*own* environment rather than the role's. The symptom is specific and misleading: the agent process
has the forge's helper directories on `PATH` (visible with `ps eww`), while the shell answers
`ready_for_next.sh: command not found`, and a role that works around it by prepending the path to
every command is hiding the fact rather than reporting it. The daemon outlives the role, so a
machine that worked at one session can fail at the next with nothing changed in the tree.

Two mechanisms in this layer make a tree's helpers reachable whichever process spawns the shell,
and both derive the tree from the working directory rather than from anything inherited:

- the shell profile adds `$PWD/swarmforge/local-scripts`, `$PWD/.swarmforge/bin` and
  `$PWD/swarmforge/scripts` when the working directory is a forge tree, for shells that read the
  profile at all;
- small dispatchers linked into `~/.local/bin` — a directory the daemon's environment does carry —
  resolve the named helper from the shell's current directory, and say so plainly when a shell is
  not in a forge tree. They are installed by `devbox/forge-helpers/install.sh` from `sgo/forgelet-forge`,
  which the dev box's bootstrap runs and checks. A shell already holding its tree's directories on
  `PATH` finds the real script first; the dispatchers are the fallback for shells that do not.

Because both are per-directory, a worktree, a project root and a forge root each reach their own
scripts, and no session can reach another forge's.

### Update a forge

Run the same command in the forge again. It updates in place, and it is worth
knowing exactly what that means:

- **Replaced**: the shared runtime (`swarmforge/scripts`), the three shared
  articles, `constitution.prompt`, `lieutenant.prompt`, the `swarm` launcher, and
  every `packs/<name>` — so a forge's behavior follows this fork's `forgelet`
  branch from then on.
- **Kept**: everything the table above names, and everything under
  `.swarmforge/` — the dashboard address, the board, the handoffs, the sessions —
  because that is state rather than composition.
- **Untouched**: `projects/`, with the one exception named under *Start a forge* —
  a forge that does not keep the bridge as a project of its own gets a freshly
  built one laid out at `projects/forgelet-bridge/`, because that is where the
  adapter's defaults look for it. A project carries its own copy of the runtime,
  and that copy is refreshed when the dashboard opens or refreshes the project,
  not by this helper. A directory that is a checkout is left alone.

Run it while the forge is stopped, so nothing is mid-launch.

One thing an update cannot restore is work a bridge installed. The kit — the
route gate, the idler check, the stall watch, and the doorbell — and the rules a
bridge's rooms rely on are *installed into* a forge rather than composed by this
helper, so a bridge-served forge reinstalls them after an update:

```sh
root="<forge root>"
adapter="<bridge repository>/scripts/matrix-bridge.sh"
MATRIX_BRIDGE_FORGE_ROOT="$root" "$adapter" install-kit
MATRIX_BRIDGE_FORGE_ROOT="$root" "$adapter" install-rules
```

### Hook the forge into a bridge

A bridge is what gives a forge its phone: approvals, clarifications, and chat
travel through Matrix, and the bridge does the talking. Two cases when a forge is
new:

- **No bridge yet.** Install one — [`forgelet-bridge`'s
  README](https://github.com/sgo/forgelet-bridge#readme) covers the bridge and its
  homeserver, which `swarmforge/scripts/matrix-homeserver.sh` can initialise,
  start, stop, and create users on — then add this forge to it.
- **A bridge and homeserver are already running.** Add one entry for this forge
  root to the bridge's configuration and restart it. One bridge serves every
  forge it lists, each with its own space and name, and its
  [`docs/adding-a-forge.md`](https://github.com/sgo/forgelet-bridge/blob/master/docs/adding-a-forge.md)
  is the whole runbook.

The forge side is deliberately small, because the bridge reads the forge rather
than the other way round. A running dashboard, found through
`<forge root>/.swarmforge/dashboard-url` and read fresh every time. The endpoints
the bridge calls — `/api/health`, `/api/state`, `/api/automation-state`,
`/api/chat`, `/api/approvals/<id>/<action>`,
`/api/tasks/retry`, `/api/clarifications/<id>/seen`, and
`/api/clarifications/<id>/withdraw` — which mean a forge
whose tooling predates one of them is refreshed first, or left out. And the
forge's own adapter, `swarmforge/scripts/matrix-bridge.sh`, which arrives with
the bridge's installation rather than with this fork.

### Dashboard health and state budgets

`GET /api/health` is liveness only. It returns the constant
`{"ok":true,"live":true}` without scanning projects, boards, handoffs, chat or
tmux, and it makes no claim that dashboard state has been generated recently.
Reachability probes use this endpoint.

`GET /api/state` remains the full authoritative Family snapshot, including all
projects, tasks, approvals, clarifications, bounded conversation metadata,
activity and completion statistics. It does not contain message bodies or full
chat turns. A snapshot reads each project's board directly once, builds one task
view and one work view per project, reads each chat and approval store once, and
reuses those values through active-card, idle, status and work-queue fields.
Independent project slices run with a bound of four workers, chat records with
a bound of eight, and response order is preserved. A failed required project
scan fails the whole request rather than returning a partial Family snapshot.

Project agents can create a typed project-chat clarification with
`pack_dashboard_request.sh clarify-chat clar-<stable-id> <question-file>`.
Creation writes the existing per-project request store and sends no wake. The
dashboard projects the message's author, kind, lifecycle, attention and
timestamps; an operator reply sent with its `clarification_id` both wakes the
project agent and atomically marks the previous open clarification answered.
Each project slice also carries
`clarification_attention: {unseen, unresolved, latest_change_at}` so a Family
client can derive attention without scanning message text. `unseen` is true
exactly when at least one open clarification is unseen; marking it seen leaves
it unresolved. Historical legacy clarification files are ignored. The
`automation-v1` projection retains an empty bounded `clarifications.legacy`
compatibility section while typed chat records remain the only authority.

The repeatable Saibill-scale fixture has 13 projects, 420 tasks and 450 chat
records. With bounded conversation metadata its no-query Family state is about
241 KB and measured p95 generation time was 60 ms on 2026-12-19. The regression
budget remains health p95 under 200 ms and state p95 around one second or
better. State generation latency must not decide Family reachability: a slow
snapshot can leave the previous good state in place while health remains
independently available.

### Dashboard state reuse and automation projection

`GET /api/state` keeps its existing response shape. The dashboard builds one
authoritative snapshot per root and reuses it, plus the rendered state body, for
750 ms. Concurrent misses join one promise-backed build. A successful dashboard
write invalidates that root synchronously before its success response, while
direct workspace changes expire through the same freshness bound. Cache keys
are process-local and root-isolated; no state crosses dashboard processes.

`GET /api/automation-state` returns the bounded `automation-v1` projection used
by automation consumers. It carries Family/project identity, approvals,
resolved approvals, typed clarification lifecycle facts including a bounded
`question_excerpt`, lanes, cards and bounded activity facts. The legacy
clarification section remains present but is always empty. The excerpt is at
most 500 Unicode code points including its ` [truncated]` marker. It
flattens controls and whitespace, redacts filesystem paths and credential-shaped
tokens, and is `null` when the source question is blank or malformed. Approval
review bodies, clarification answers, clarification references, full
clarification bodies, surrounding chat, pane status text, dashboard URLs,
workspace paths and unrelated project state are excluded. Every collection has
a fixed maximum plus `count` and `truncated`; project and card order follows the
authoritative board order.

Stage-job projections keep the board lane authoritative and attach job
evidence independently. `waiting-for-job` means the PID start identity is
verified and the heartbeat is fresh. `identity-unverified`, `heartbeat-stale`
and `process-missing` are bounded blocked states with a sanitized `diagnostic`;
`completed-unconsumed`, signed terminal outcomes and malformed-job `unknown`
remain blocking for lifecycle reconciliation. The public projection includes
only `process_state`, `heartbeat_state`, bounded status/progress/diagnostic and
job identity fields. PID details, start strings, commands, environment and raw
logs remain private. One malformed or partially observable job degrades only
its row; it does not make the board, lane or full state unbuildable.

Resolved approval rows carry their exact authoritative `resolution` as
`approved`, `sent_back`, `automatic_spec_approval`, `auto_approved` or
`superseded`, alongside the existing safe identity fields and the owning
project's name. Project-level responses use their root's project name while
Family-level responses use each row's source project. Pending approvals do not
carry a resolution. A missing, non-string or unknown resolved ending fails the
automation projection closed with the ordinary bounded 502 rather than emitting
a value that a Matrix client could render as a misleading mark. Bridge policy
remains explicit: `approved` selects the manual ➡ mark, `sent_back` selects the
manual ⬅ mark, and automatic or superseded endings retain their exact value
without being presented as either manual decision.

State responses report `X-SwarmForge-Projection`, `X-SwarmForge-Cache`
(`hit`, `miss` or `coalesced`) and `X-SwarmForge-Build-Ms`. Process metrics hold
safe aggregate request/hit/miss/coalesced/build/failure counts, latest build
duration and response bytes, and counts keyed only by bounded invalidation
reason. A failed refresh removes the old entry and returns a bounded 502 instead
of serving stale success.

Full and bounded state responses carry an ETag derived from their exact rendered
body. A matching `If-None-Match` returns 304 with no state body; malformed or
non-matching tags fall back to a full response. The browser dashboard retains
the last rendered state and uses one in-flight refresh at a time. It suspends
periodic reads while hidden, reconciles immediately after visibility or focus
returns, refreshes on reconnect and after successful mutations, and retains a
four-second visible fallback poll for changes made directly on disk. Coalesced
bursts and conditional reads are recorded in bounded
`window.__swarmRefreshMetrics` counters for requests, 304s, full reads, bytes,
latency, visibility, reconnect and mutation refreshes without collecting
endpoint content or identifiers.

### Lieutenant activity markers

Lieutenant activity is classified from explicit markers in the bounded pane
tail. Current Working evidence wins over persistent composer and permission
footers, including `› Ask Codex to do anything`, Claude's shortcuts or bypass
footer, Copilot's empty composer and Grok's `enter:send` footer. A later
non-static marker such as completion or explicit idle still determines the
next state. Current Claude `✢ … thinking` output is working evidence, as are
the older Claude spinner markers. Marker status lines are normalized,
length-bounded and redacted before they enter `/api/state`.

No recognized marker means `unknown`; it is not evidence of idleness. Lieutenant
availability uses the same exact-pane process-tree classifier as role restart. A
shell-backed launch wrapper remains available while it has a live descendant
matching the configured Codex or Claude actor, even when
`pane_current_command` names the wrapper shell. An unrelated live child, a
malformed process tree, a missing session or a shell with no expected live
descendant is `unavailable`, and no pane text is read for that unavailable
state.

Chat entries in `/api/state` carry an optional `proposal_id` when that request
belongs to a proposal discussion and an optional `thread_id` when it belongs to
a durable conversation. An optional bounded `source`, such as
`app.completed-card-report`, identifies an app-originated request. Thread IDs
and sources are opaque safe identifiers; malformed values are omitted without
dropping the chat turn. Ordinary chat requests omit all three fields, and chat
ordering, answering and approval behavior are unchanged.

`POST /api/chat` accepts the optional `request_id`, `thread_id`, `source` and
`proposal_id` fields alongside `text`, and returns the resulting request id.
Supplying any of those fields publishes the pending request atomically, wakes
the master role as part of the same call, and removes the new request if the
wake fails. An
unchanged retry with the same request id returns the existing request without
writing or waking again; reusing that id with different text or metadata is
refused. Calling the endpoint with only `text` retains the original
best-effort-wake behavior. The wake buffer is loaded through
`tmux load-buffer -` with the full request on stdin, then pasted once and
submitted with one Enter. Request bodies, credentials and dashboard paths never
appear in tmux process arguments, so completed-card reports are not limited by
the OS command-line argument size. Answering a request preserves its safe
conversation metadata in the done record, so thread, source and proposal
projection survive the pending-to-done move. Identical re-answers are
idempotent; a different answer cannot overwrite the completed request.

### Route-card answers and actions

Before `pack_dashboard_request.sh answer <id> <file>` moves a pending request
to done, it scans the exact response for standalone proposal ids. If the
response names one or more pending route-card proposals owned by this forge, the
answer is refused until the caller chooses a structured action with
`--approve-route-card <proposal-id>`. The selected id must be one of those exact
response tokens. When several pending proposals appear, the action selects
exactly one; the tool does not choose from prose or attach an action silently.

For a response that only discusses a proposal and must not offer approval,
`--without-route-card-action` records that text-only intent explicitly. Unknown,
malformed, consumed, invalidated, superseded and other-Family proposal ids do
not trigger the guard. A refused answer leaves its pending request unchanged.

The proposal must be pending and owned by the current Family/project. The done
record stores only a bounded descriptor containing the proposal id, Family,
project, task name, label and status. `/api/state` exposes it as an `actions`
array and re-reads the proposal on every state response, so a proposal later
consumed or superseded is reported with `available: false` rather than offered
for approval again. A legacy completed text-only response may gain its action
once by rerunning the identical answer with `--approve-route-card`; that
backfill preserves its response, timestamps and conversation metadata. The
answer tool records metadata only; it never approves or executes the action.

Answers that appear to request a literal operator reply through
``reply with `phrase` ``, ``reply `phrase` `` or ``respond with `phrase` ``
must state their intent. `--reply-with <exact text>` records one bounded
`reply` action with the exact text and a derived label.
`--without-quick-reply` records that the wording is prose and emits no action.
Omitting both is refused with the repair flags. Reply metadata is one line,
control-free, length-bounded and rejects paths, credentials, shell framing and
command-like text. It never executes or sends the phrase.

Answers containing the case-insensitive phrase `tell me`, including `tell me
when`, receive the same reminder. That phrase is only an advisory trigger, not
action authority, and the helper never extracts or infers reply text from it.
Actionable confirmations should be phrased as `Reply with "Done"` and submitted
with `--reply-with "Done"`; otherwise the literal-prose override is still
required.

Answers containing the case-insensitive phrase `confirm when`, including
`confirm when it is ready`, receive the same quick-reply reminder. This is
deliberately narrower than a general imperative use of “confirm”: bare
`confirm`, `confirm that` and descriptive mentions remain ordinary prose. The
helper still requires `--reply-with` or `--without-quick-reply` and never
invents the reply value.

Answers containing a bounded double-quoted `say "..."` instruction receive the
same quick-reply reminder. That text is not parsed into a reply, route action or
approval: the agent must choose the exact action text and submit it explicitly.
Unquoted, multiline and oversized `say` text does not become a quoted reply
invitation.

The route approval and quick-reply action slots are mutually exclusive. A
completed text-only answer may backfill one quick reply by retrying the identical
response with `--reply-with`; retries are idempotent and preserve timestamps
and conversation metadata. `/api/state` exposes the validated reply as
`{type: "reply", reply_text, label, status, available}` in the existing
`actions` array. Host action projection and app button behavior remain later
cards.

When a response names a pending local proposal and explicitly invites approval
with wording such as `Send "approve proposal-<id>"`,
`Approve proposal-<id> if you want`, or `reply approve` in the same paragraph,
completion requires the one matching `--approve-route-card` action.
`--without-route-card-action` is refused for that invitation; the agent must
attach the action or rewrite the response as genuinely discussion-only.
Multiple live invitations are ambiguous and refused. Invitations to consumed,
malformed or foreign proposals are not candidates. Detection is advisory and
bounded; it never approves from prose.

`route_card.sh propose` always writes a pending proposal and records when it was
presented. It rejects `--approval` and `--operator-said`; approval evidence is
accepted only by a later `commit` or machine `approve`. Words from the pane must
name that proposal's exact id or card name. A bare `approve` is accepted only
when a dashboard answer record is tied to the same proposal id. Generic phrases
such as `start`, `go ahead with that`, `sounds good` and `let's do that` are
discussion, not consent, and a negation always wins.

The machine `approve <proposal-id>` operation is itself a structured tie to that
exact proposal, so Forgelet Host can pass the operator's bare `approve` after
selecting the proposal from machine detail. Human `commit` still requires an
exact proposal name or a dashboard record tied to the proposal. This distinction
does not bypass presentation: machine approval still refuses an unpresented
proposal.

A proposal record retains its presentation, approval source, card identity and
audit fields. `route_card.sh invalidate <proposal-id> --reason <text>` marks a
proposal invalid without deleting it and removes an active or queued board row
while preserving the task note, source and recoverable worktree. Completed board
rows and audit records are not removed. Machine `detail` exposes the invalidation
timestamp, reason and whether an active row was removed.

For pending proposals written before `presented-at` existed, the exact legacy
schema can be repaired once without treating creation as approval:

```sh
route_card.sh migrate-presentations --forge-root <forge-root> \
  [--dry-run] [--json]
```

The migration stamps `presented-at` from the legacy `created-at`, records its
source and migration time, and preserves every approval, dependency and audit
field. It never consumes a proposal or creates a card. New-format proposals are
already current; terminal, malformed and unrecognised records are left untouched.
Composition requires both `route_card.sh` and `route_card.bb`, so a forge cannot
be composed with the old incompatible pair.

### Dependent route proposals

A route proposal may name one stable prerequisite:

```sh
route_card.sh propose <project-root> <task-name> <note-file> \
  --depends-on <proposal-id>
```

The prerequisite must exist in the same forge and must not be invalidated,
superseded or form a cycle. `commit` and machine `approve` refuse while it is
pending, approved, or in progress. Approval creates the prerequisite card but
does not release its dependents.

Only `completed_card_report.sh remove`, after validating the report's exact
verified done snapshots, records prerequisite completion. It writes a verified
completion stamp before board cleanup and a separate cleanup-complete stamp
after successful removal. Release requires both stamps and the absence of the
linked board row, so a failed or interrupted cleanup remains blocked and can be
retried without changing the original completion time.

Machine proposal detail exposes `depends_on`, a bounded `dependency` object,
`completion_recorded`, `completed` and derived `blocked` state. The legacy list
continues to return only pending proposals that are actionable; blocked
dependents appear in detail and become listable after verified cleanup. Proposal
records are retained after completion and can contain only one prerequisite in
this schema version.

Hosts that render a proposal forest can opt into the complete active backlog:

```sh
route_card.sh backlog --forge-root <root> [--project <project>] [--json]
```

`backlog` includes every pending proposal, including blocked dependants, plus
consumed proposals that participate in active dependency work: a prerequisite
of a pending/in-progress proposal, or an in-progress dependent. Consumed
historical roots with no active dependency relationship are hidden, as are
superseded, invalidated and verified-completed proposals. The projection still
validates dependency evidence against the complete proposal store. Rows retain
the safe detail fields and add `active_lifecycle`, `actionable`, `blocked`,
dependency status/task/card, a bounded dependency error, and completion state.
Missing, malformed, superseded, invalidated or cyclic dependency evidence fails
closed as an explicit error. Ordering is by `created-at` then proposal id; tree
shape remains the host's concern. The existing `list` command and its
actionable-only semantics are unchanged.

Ordinary project and Family `/api/state` responses replace the unbounded `chat`
array with `chat_conversations`. Each entry has a normalized conversation
identity in `thread_id`, `source_class`, an optional bounded `source`,
`turn_count`, `pending_count`, `pending`, `latest_status`, `latest_at`, an
opaque SHA-256 `revision`, and a bounded `latest` object. `clarification_attention`
remains in ordinary state. No entry contains a message body or response.

Conversation history is read explicitly as a bounded cursor page:

```text
GET /api/state?chat_thread_id=<conversation>&chat_class=<class>&chat_limit=40&chat_cursor=<opaque>
```

`chat_limit` is optional, defaults to 40 and is bounded to 1-100. The first
request has no cursor and returns the newest page in chronological order.
`chat_page.next_cursor` is opaque and stable against newer insertions; sending
it back returns the preceding turns. `has_more` is explicit, so old records are
never skipped by age. The response carries the compatibility `chat` page,
`chat_conversations` summaries for that class, the requested conversation's
latest state, and up to 100 pending turns outside the page with
`pending_has_more` when more exist.

`chat_class` defaults to `lieutenant` for compatibility and accepts:

- `lieutenant` for `app.lieutenant-chat` turns with a thread id;
- `project` for Host-owned `app.project-chat:<32 hex>` project conversations;
- `clarification` for typed clarification question and reply turns;
- `proposal` for proposal discussions;
- `report` for other sourced threads; and
- `direct` for legacy unthreaded dashboard requests.

The default Lieutenant contract keeps its version-1 cursor payload. Other
classes use a version-2 cursor bound to both `chat_class` and `thread_id`, so a
cursor cannot cross conversations or classes. Malformed, repeated, unsupported,
tampered or foreign query values return bounded HTTP errors.

This compact contract requires the Host follow-up: do not compose this layer
over a Host that still requires full `chat` rows in ordinary state. The Host
must first accept both compact and legacy snapshots, read conversation metadata
for discovery and change detection, and use query-scoped page reads before the
layer rollout.

Getting the kit into a forge is the bridge's own step, `install-kit` and
`install-rules` on the adapter. Its paths default to a bridge that lives *inside
the forge it serves*, so there are two shapes:

- **The forge hosts the bridge.** Clone the bridge into `<forge root>/projects/`
  and build it with its `scripts/build.sh` — the defaults then point at that
  build, and a clone that was never built is one the adapter cannot start — and
  the install is two commands:

  ```sh
  root="<forge root>"
  cd "$root"
  ./swarmforge/scripts/matrix-bridge.sh install-kit
  ./swarmforge/scripts/matrix-bridge.sh install-rules
  ```

- **A bridge is already running for other forges.** Point the adapter at that
  bridge's build, at its kit and its rules, and at the forge being served:

  ```sh
  bridge="<bridge repository>"
  root="<forge root>"
  MATRIX_BRIDGE_FORGE_ROOT="$root" \
  MATRIX_BRIDGE_KIT_BINARY="$bridge/build/acceptance/bin/install-kit" \
  MATRIX_BRIDGE_KIT="$bridge/swarmforge/scripts" \
  MATRIX_BRIDGE_RULES_BINARY="$bridge/build/acceptance/bin/install-rules" \
  MATRIX_BRIDGE_RULES="$bridge/rules" \
  "$bridge/scripts/matrix-bridge.sh" install-kit
  # and the same again with install-rules
  ```

Either way the forge gains the route gate, the idler check, the stall watch and
its agent, the doorbell, and the rules a bridge's rooms rely on. The kit
installer also writes the watch's agent, so install into a forge you intend to
keep rather than a throwaway one.

## Products

| Command | Branch | Shape |
|---|---|---|
| `get-swarm-forge two-pack` | [`two-pack`](https://github.com/unclebob/swarm-forge/blob/two-pack/README.md) | Pack installed into the current project: `coder` → `cleaner`. |
| `get-swarm-forge four-pack` | [`four-pack`](https://github.com/unclebob/swarm-forge/blob/four-pack/README.md) | Pack installed into the current project: `specifier` → `coder` → `refactorer` → `architect`. |
| `get-swarm-forge six-pack` | [`six-pack`](https://github.com/unclebob/swarm-forge/blob/six-pack/README.md) | Pack installed into the current project: six separate specification, implementation, cleanup, architecture, hardening, and QA roles. |
| `get-swarm-forge project-manager` | [`project-manager`](https://github.com/unclebob/swarm-forge/blob/project-manager/README.md) | Multi-project forge with selectable two-, four-, and six-pack templates and a host lieutenant. |
| `get-swarm-forge lieutenant` | [`lieutenant`](https://github.com/unclebob/swarm-forge/blob/lieutenant/README.md) | Multi-project forge with one configurable project template and a planning lieutenant. |

A **pack** is composed into an existing project. Running `./swarm` starts that
project's configured roles.

A **forge** is installed into an empty host directory. Running `./swarm` starts
the forge dashboard and host lieutenant; project swarms start when the operator
creates or opens projects beneath `projects/`.

The selected product's README describes its routes, roles, worktrees, project
lifecycle, and dashboard behavior, and its branch configuration — not this
README — is the authority for current backend assignments and topology.

## Prerequisites

- `zsh`
- `git`
- `tmux`
- Babashka (`bb`)
- A Go toolchain, to build the bridge
- At least one configured agent backend: `grok`, `codex`, `claude`, or
  `copilot`

### Test client configuration isolation

Layer tests that launch project or forge startup helpers run with a disposable,
owner-only `CODEX_HOME` under the fixture's `tmp/` directory. The shared harness
creates it per subprocess and removes it after success, failure or interruption;
a test may supply its own temporary `CODEX_HOME` override. Tests must never use
the operator's live Codex or Claude configuration as mutable input. Registration
suites in the MCP, Host and app projects already use explicit disposable client
homes and preserve unrelated provider, project and MCP settings.

## For the rest of SwarmForge

Upstream's README on `main` is the authority for what SwarmForge itself is: the
configuration grammar, what the composition writes and when, the shared articles
and the role prompts that read them, and the runtime components and generated
state under `.swarmforge/`. Nothing here replaces it; this page is what a
Forgelet forge's operator needs on top of it.
