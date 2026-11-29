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

## Verification

The shared checker now supplies `process/sh` with a single argument sequence
whose first element is the process-options map. Commands, options and quoted
arguments therefore reach the executable unchanged.

The generated-project regression composes a project from the shared layer and
runs five documentation examples, including plain arguments, command options
and an argument containing spaces. The same contract passes after the project
directory is moved to a path containing spaces. The composed copy is
byte-identical to the shared checker.

The generated-project suite passed 41 tests with 790 assertions. The full
`bb test` gate passed 555 tests with 4,654 assertions, all 20 dashboard browser
tests, and the detached lifecycle E2E in 1,502 ms. The `bb crap` clean gate
passed 24 tests with 132 assertions and wrote `target/coverage/lcov.info`. The
layer documentation contract passed 3 documents and 5 sections.

Shared source commit `e6eb328e9ea93f51bd73d304cb9f5b0b32add33f` was pushed to
`forgelet` and composed into the active forge without stopping or restarting
it. The runtime manifest records that source commit, and the forge-owned and
shared `check-documentation.bb` files have the same SHA-256 digest,
`5647bd9b5daae5c2ccb7afff0e54d359a8a804e6ca304868ca772ab3b6c6e7ec`.

Core was reopened through the supported project lifecycle. MCP `docs` job
`stage-job-docs-1795982586965-08f1f35a` completed successfully and recorded
current evidence hash
`7eed71d77d622d1ec4a04cf5d1441500347cbead7bacffb03038b8d14cc3da01`;
the Core state records that job id for the current docs stage.

After docs became current, MCP `deploy` job
`stage-job-deploy-1795982699011-3a08d92b` passed with 61 tests, zero failures
and zero errors. It selected
`devbox-snapshots::default::file:///Users/sgo/.m2/forgelet-snapshots/` and
uploaded `forgelet-core-0.1.0-20261129.200500-1.jar`; the local and uploaded
JAR SHA-256 is
`c53d9fec8167e8c7de32e705c0d9556a62d8c3ce96481641d08d45dea63add63`.
The deploy path used the Family snapshot-service coordinate rather than
`project-runtime.env`.

No active-forge stop, restart or teardown was performed. The Core close/open
cycle was limited to the requested project lifecycle.

## Operator acceptance

None.
