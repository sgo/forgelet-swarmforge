# keep-runtime-upgrade-status-readable-across-manifest-changes

# Keep runtime upgrade status readable across manifest changes

## Operator-observed problem

After the stable project composer was refreshed, the app showed Innersource's
runtime upgrade status as `Upgrade status unavailable`. Innersource was idle and
healthy, and the published layer could not be applied through the app.

The installed Innersource helper was from source `42ea5c9`. Its status check
composed the new layer successfully, then rejected the new manifest because the
old validator hashed only `:files` while the new manifest digest includes both
`:files` and `:entrypoint_files`. The old helper never reached the comparison
that would have reported `behind`.

The current source-layer helper read the old installed manifest correctly,
reported `behind`, and successfully upgraded Innersource to `1c3b23e`.

## Desired outcome

- An installed supported runtime can inspect a newer published runtime well
  enough to report `behind`, `current` or a truthful bounded compatibility
  failure.
- A manifest-format change cannot create a status/apply dead end requiring
  manual copying of the newer helper.
- Entrypoint ownership checks and exact shared-file validation remain strict.
- The app-facing Host path has a reliable way to use the canonical published
  helper when the installed helper predates a manifest change.
- Future old-version fixtures exercise upgrade status and apply through the
  same path the app uses.

## Plan

1. Add a regression fixture that runs the `42ea5c9` status helper against an
   entrypoint-aware manifest from the current layer and reproduces
   `published composition could not be checked`.
2. Choose one backward-compatible boundary:
   - preserve legacy digest readability while validating entrypoint files in
     the new format; or
   - make Host perform runtime status and apply through the canonical
     source-layer helper rather than the stale target copy.
3. Keep malformed, missing, mismatched and policy-invalid manifests fail-closed
   with bounded reasons.
4. Test old-to-new and new-to-new status/apply in disposable roots, including
   bridge policy preservation and no-open-project behavior.
5. Verify one disposable old runtime reaches `current` through the app-facing
   status/apply contract without manual file changes.

## Boundaries

- Do not weaken root-launcher or shared-file validation.
- Do not trust arbitrary unknown manifest fields.
- Do not modify an active forge root directly as the test.
- Do not require an operator to copy the newer helper manually.
- Do not change unrelated forge lifecycle semantics.

## Testing and evidence

- Pre-entrypoint installed runtime plus new published runtime yields `behind`,
  not `unavailable`.
- Current installed and published runtimes yield `current`.
- Manifest digest, entrypoint owner/name/hash, source commit and bridge-policy
  failures remain bounded and rejected.
- Disposable apply upgrades the old runtime and preserves its launcher,
  configuration and bridge policy.
- Host/app-facing fixture proves the chosen compatibility path works.

## Verification

The old runtime can be upgraded through the supported app-facing operation
without manual helper replacement, and all manifest integrity checks remain
strict.

## Operator acceptance

- owner: operator | environment: Forgelet app | checks: an old disposable runtime reports upgrade availability and reaches current through the normal upgrade action | status: pending
