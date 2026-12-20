# Stages

This project is language-neutral and uses the library work shape. The first card
must choose the implementation language, write `swarmforge/language.conf`,
establish the language's build, test, mutation and documentation tools, and
replace every placeholder gate before implementation.

`swarmforge/spec-policy.conf` records spec ownership. Under the default
`project` policy, the `spec` stage exists and is usable immediately. Family
policy removes that stage and project Gherkin, starts routed cards at the first
implementation stage, and leaves Family specifications outside this checkout.
A missing policy means `project`.
Convert an existing project with
`get-agent-project --migrate-spec-policy family`, never through a hand edit or
ordinary upgrade.

Every implementation and quality stage runs
`scripts/stage-placeholder.sh` and fails closed until replaced. The library
project-spec lifecycle is:

```text
spec -> code -> clean -> architect -> harden -> clean-final -> verify -> docs -> deploy -> release?
```

Family policy keeps the same profile without `spec`. Language mutation remains
required in `harden`; Gherkin mutation is absent.

`verify` is the library profile's public-interface lifecycle placeholder. The
profile does not imply a language, build tool or documentation checker.

Detached stages return a durable job id; end the turn without polling and
reconcile the completion wake later.

Under project policy, commit the approved spec before implementation. Commit
coherent working checkpoints as they are completed under either policy. Do not
use `--no-verify`.
