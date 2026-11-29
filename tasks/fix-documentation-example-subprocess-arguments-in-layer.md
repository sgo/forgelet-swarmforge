# fix-documentation-example-subprocess-arguments-in-layer

# Fix documentation example subprocess arguments in the shared layer

## Operator-observed need

The `forgelet-core` docs gate was repaired by project commit `9fea289`, but
reopening Core at 19:21 synchronised the runtime-owned
`swarmforge/scripts/check-documentation.bb` back to the broken shared-layer
version. The checker again appends the Babashka process-options map after the
executable tokens, so `rg` treats the map as a filename and docs becomes stale.

The subsequent deploy retry was correctly blocked because docs was no longer
current. MCP never started a new Maven deploy.

## Desired outcome

Fix the documentation checker in the shared layer so every generated project
receives the correct subprocess argument order and the correction survives
runtime sync and project reopen.

For each executable documentation example, the launcher must pass its
process-options map before the executable tokens, followed by the configured
arguments. No optional map may become a command-line token.

## Plan

1. Correct `check-documentation.bb` in `forgelet-swarmforge`.
2. Add regression coverage for plain commands, commands with options, quoted
   arguments and project paths containing spaces.
3. Run the layer's relevant unit, generated-project, documentation and clean
   gates.
4. Release the corrected layer and compose it into this forge.
5. Reopen Core through the supported lifecycle and run one MCP `docs` stage
   against the corrected runtime-owned file.
6. Only after docs records a current input hash, retry MCP `deploy` and verify
   that the Family snapshot-service coordinate reaches Maven.

## Boundaries

- Do not repeat the fix only inside `forgelet-core`; runtime sync will replace
  it again.
- Do not waive, bypass or mark docs current without executing its evidence.
- Do not change the MCP snapshot-service discovery behavior; it remains the
  intended deploy-coordinate source.
- Do not test by stopping or restarting the active forge.

## Verification

- The shared checker passes executable examples using the corrected
  process-options ordering.
- Generated project copies contain the corrected implementation.
- Core's reopened MCP docs stage succeeds and is current.
- Core deploy reaches Maven using the Family snapshot service and does not use
  `project-runtime.env`.

## Operator acceptance

None.
