# isolate-codex-config-in-project-tests

# Isolate Codex configuration writes from project tests

## Operator-observed problem

The operator's real `~/.codex/config.toml` contains several trust entries for
temporary `/tmp/sf-script.*` directories and their `.worktrees/worker`
children. These are test fixtures, not projects the operator opened.

## Root cause

The shared-layer test helper `script_test.clj/run` supplies PATH and a few
hermetic settings but does not set `CODEX_HOME`. Tests that invoke
`swarmforge.bb` startup paths can therefore reach `ensure-codex-trust!`, whose
fallback uses the real user home and appends fixture project tables to the live
Codex configuration.

## Desired outcome

- Every test subprocess that can invoke project startup receives a disposable,
  owner-only `CODEX_HOME`.
- Explicitly isolated tests may override that value with their own temporary
  home.
- The real Codex configuration is never created, read as mutable state or
  modified by project tests.
- Disposable Codex homes are cleaned up after success, failure and interrupted
  runs.
- Other project test harnesses are audited for equivalent live-home fallback
  through `CODEX_HOME`, `HOME`, `CLAUDE_CONFIG_DIR`, or installed client
  registration.
- Existing test-only `/tmp/sf-script.*` project entries are removed from the
  operator configuration only after the source fix is verified, with a backup
  and without touching real project trust entries.

## Plan

1. Make the shared-layer `run` helper construct an isolated `CODEX_HOME` under a
   test-owned disposable directory, unless the test explicitly supplies one.
2. Ensure fixture cleanup covers that directory and does not mask test failures.
3. Add a regression that fingerprints the real Codex config before and after
   representative project-start/trust tests and requires byte identity.
4. Audit MCP, Host and app tests for calls that can reach installed client
   registration or configuration inspection without a temporary home.
5. Fix any other live-home leakage at its owning test harness rather than by
   changing production client behavior.
6. Document the isolated test-environment requirement.

## Testing and evidence

- A project-start test that writes trust succeeds with `CODEX_HOME` under the
  test root.
- An explicit test-owned `CODEX_HOME` override remains supported.
- The operator's real Codex config hash and permissions are unchanged after the
  representative tests and the full relevant suite.
- Failure and interrupted-test paths remove the disposable home.
- Tests cannot use the real user home as an implicit fallback.
- Client-registration preservation tests still pass with unrelated provider,
  project and MCP settings intact.

## Boundaries

- Do not change production behavior solely to detect tests.
- Do not delete real project trust entries during test cleanup.
- Do not use the operator's actual client config as a test fixture.
- Do not weaken registration preservation or path validation.

## Verification

- The shared harness now creates an owner-only `CODEX_HOME` under the fixture,
  supports explicit test-owned overrides, and removes generated homes on
  success and failure without masking the test result.
- `bb test` passed with 576 tests, 4,992 assertions and all 20 dashboard
  Playwright tests. The formal detached `code` stage passed on the committed
  tree.
- The operator config remained byte-identical through the full suite at
  `ddb174b4c7bdd8b72222b502d59b281df69ef105ddb1fcf2636d5dd11434a840`
  with mode `0600`.
- A mode-`0600` backup was written to
  `~/.codex/config.toml.before-sf-script-cleanup-20261204T151347Z`.
  Cleanup removed exactly 14 `/tmp/sf-script.*` project tables and preserved all
  9 real project tables.
- The MCP and Host isolated client-registration preservation suites passed,
  including unrelated provider, trust, MCP, shell-policy and TUI settings.

## Operator acceptance

- owner: operator | environment: installed Forgelet layer and live Codex configuration | checks: after deployment, rerun the relevant project tests, confirm the operator Codex configuration remains byte-identical, and confirm no temporary fixture project tables return | status: pending
