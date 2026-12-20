# Stages

This project is language-neutral. The first card must choose the project
language, write `swarmforge/language.conf`, establish that language's build,
test, mutation and documentation tools, and replace the placeholder gates in
`stages.edn` before product implementation.

`swarmforge/spec-policy.conf` records spec ownership. Under the default
`project` policy, the `spec` stage exists and is usable immediately. Under
explicit `family` policy, there is no project `spec` stage or `features/`
directory, routed cards start at the first implementation stage, and Family
specifications are not part of this checkout. A missing policy means `project`.
Converting an existing project is an explicit
`get-agent-project --migrate-spec-policy family` operation, never a hand edit
or ordinary upgrade.

Every implementation and quality stage runs `scripts/stage-placeholder.sh` and
fails closed until replaced. A placeholder must never be treated as passing
evidence.

The standard project-spec lifecycle is:

```text
spec -> code -> clean -> architect -> harden -> clean-final -> qa -> e2e -> docs -> deploy -> release?
```

Family policy omits only the leading `spec` stage and project Gherkin. Its
`harden` stage remains required for language mutation and must not run Gherkin
mutation.

The library profile uses `verify` instead of `qa` and `e2e`; the language is
still not implied by the profile.

Under project policy, an operator or automatic spec approval moves the active
card to `code`. Family-routed cards enter `code` directly without a spec
proposal or approval. Neither transition runs the code gate.

Detached stages return a durable job id. End the turn without polling. The
completion wake enables `stage status --json` or `stage check <name>` to
validate the exit, evidence and source stamps once.

Every new or next-touched task note carries `## Verification` and
`## Operator acceptance`. Pending acceptance does not replace a required gate.

Under project policy, commit the approved spec before implementation. Commit
coherent working checkpoints as they are completed under either policy. Do not
use `--no-verify`.

The first card may retain this profile's work shape while changing all language
specific commands, evidence, tooling and documentation contracts.
