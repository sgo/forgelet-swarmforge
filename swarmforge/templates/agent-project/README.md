# Single-agent project

This is a language-neutral single-agent project. The operator's first card must
choose the implementation language and replace the placeholder lifecycle gates
before product implementation begins.

The project already has one selected agent, a task and feature location, shared
runtime tooling, Git, project status, and the runner entry point:

```sh
./swarm
```

The project language is not assumed. When the first card chooses it, write the
language to `swarmforge/language.conf` and establish that language's build,
test, mutation, documentation, deployment and release gates.

## Specification policy

`swarmforge/spec-policy.conf` records either `spec_policy=project` or
`spec_policy=family`. Project policy includes the `spec` stage, project
`features/*.feature`, spec approval, and Gherkin mutation in `harden`. Family
policy removes the project spec stage and project Gherkin; routed cards enter
the first implementation stage, `harden` uses language mutation only, and the
Family owns acceptance specifications. A missing file keeps the project policy.
Existing idle projects convert only through
`get-agent-project --migrate-spec-policy family`.
