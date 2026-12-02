# separate-family-and-project-swarm-launchers

# Separate family and project swarm launchers

## Operator-observed problem

Running `get-swarm-forge lieutenant` in a lieutenant forge root can overwrite
the root's correct `swarm` launcher with the shared layer project's
single-agent launcher. The layer project needs that launcher for its own
checkout, but a lieutenant forge must start through `swarmforge.sh`.

The regression was introduced by `d4e8271` while implementing
`compose-new-forges-from-one-runtime-commit`. The new shared-layer overlay
copies `swarm` after the host product launcher and records the wrong file in
the runtime manifest.

## Desired outcome

- `projects/forgelet-swarmforge/swarm` remains the single-agent project
  launcher and continues to invoke `agent-runner.bb`.
- Every composed lieutenant forge root has a launcher that invokes
  `swarmforge.sh`.
- Direct `get-swarm-forge lieutenant` composition does not replace the host
  launcher with the layer project launcher.
- Runtime status and upgrade preserve or repair the host launcher using
  product-specific ownership; the layer project's entry point is not treated
  as a shared runtime file for a forge root.
- Existing forges whose manifest already records the wrong project-launcher
  hash transition to the correct host launcher without manual copying.
- Nested single-agent project launchers remain unchanged.

## Plan

1. Make lieutenant-forge composition establish the host launcher after the
   shared-layer overlay, or exclude `swarm` from that overlay while retaining
   the layer project's own launcher.
2. Separate root entry-point ownership from `layer-shared-files` and
   `composition-files` in runtime status and upgrade. Validate or install the
   product-specific launcher explicitly rather than accepting the layer
   project's hash.
3. Add migration behavior for an existing manifest that names the
   `agent-runner.bb` launcher as the root entry point. Applying the corrected
   runtime must repair or preserve the correct launcher and produce a current
   product-specific manifest.
4. Add regression coverage for direct lieutenant composition, runtime upgrade
   from the legacy manifest shape, an already-correct manually restored root,
   and a nested single-agent project retaining its own launcher.
5. Document the product boundary: forge roots execute `swarmforge.sh`; managed
   single-agent projects execute `agent-runner.bb`.

## Boundaries

- Do not change or remove the layer project's own `swarm`.
- Do not weaken exact source-commit identity for actual shared runtime files.
- Do not reintroduce mutable branch archives or mixed-source composition.
- Do not edit or restart the active forge as a test; use disposable roots.
- Do not implement project-template behavior in this card.

## Testing and evidence

- A disposable lieutenant composition has a root `swarm` that invokes
  `swarmforge.sh`, while `projects/forgelet-swarmforge/swarm` still invokes
  `agent-runner.bb`.
- A disposable single-agent project composed through the same layer has its
  project launcher.
- Runtime status classifies a legacy manifest containing the layer-project
  launcher hash as needing repair, and upgrade reaches a current state with
  the host launcher.
- An already-correct host launcher is preserved through composition and
  upgrade.
- Layer unit, acceptance and dashboard gates remain green.

## Verification

- `bb test`: layer unit, acceptance, dashboard and bounded-projection E2E gates.
- `bb crap`: Babashka coverage and CRAP gate.
- Runtime identity acceptance: exact committed source, shared files, product
  entry point, digest and bridge policy.
- Disposable regression fixtures: direct lieutenant composition, legacy
  manifest migration, already-correct launcher preservation, and nested
  single-agent launcher preservation.

## Operator acceptance

- owner: operator | environment: physical operator workstation | checks: compose and restart one disposable lieutenant forge, then confirm root ./swarm invokes swarmforge.sh without touching the active forge | status: pending
