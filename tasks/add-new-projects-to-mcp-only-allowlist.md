# add-new-projects-to-mcp-only-allowlist

# Add new projects to the MCP-only allowlist

## Dependency

Builds on the completed `prepare-mcp-only-project-runtime` card.

## Operator-observed need

MCP-backed stage execution is the intended default. Fresh single-agent projects
currently receive local `stage.sh` and `stage.bb` unless their slug already
appears in the forge's `mcp-only-projects.conf`. Project creation should use the
existing allowlist as the persistent MCP-only marker rather than introduce a
second mode mechanism.

Existing projects may have local stage helpers. They must not be migrated,
modified or removed by this change.

## Desired outcome

- Project creation forces MCP-only mode regardless of prior allowlist contents.
- The validated new project slug is added to the configured allowlist exactly
  once, atomically, preserving comments and existing entries.
- If project creation fails after the entry is written, remove only the newly
  added entry and preserve all pre-existing allowlist content.
- New projects receive MCP-first `AGENTS.md`/`STAGES.md` guidance and keep
  `stages.edn`, project-owned scripts, task notes and evidence.
- New projects do not receive project-local `stage.sh` or `stage.bb`.
- Open-time runtime refresh sees the project in the allowlist and does not
  restore either helper.
- Existing projects outside the allowlist retain their current helper files and
  behavior.
- The explicit `--mcp-only` upgrade path remains available for deliberate
  migration of existing projects.

## Plan

1. Make fresh-project creation set MCP-only in memory before template
   composition.
2. Add one fixed helper that safely updates the configured allowlist:
   absolute/default path, no symlink, existing regular file or safe new file,
   preserved comments/order, deduplicated project slug and atomic replacement.
3. Apply that update transactionally around creation and roll back only the new
   entry on failure.
4. Keep open/refresh behavior on the existing allowlist check.
5. Preserve the current allowlist-based explicit upgrade path for old projects.
6. Add tests for a missing allowlist, existing entries/comments, duplicate
   creation, unsafe allowlist paths, failed creation rollback, fresh generic and
   Java projects, and existing projects with both helpers present.
7. Update project-creation documentation and exercise one disposable project
   through a bounded MCP stage.

## Boundaries

- Do not remove `stage.sh` or `stage.bb` from an existing project.
- Do not migrate existing projects automatically.
- Do not remove `stages.edn` or project-owned gate scripts.
- Do not weaken pre-commit spec approval.
- Do not accept an arbitrary allowlist path from the app or project.
- Do not change pack-project behavior outside single-agent composition.
- Do not restart active projects or the active forge during tests.

## Testing and evidence

- Creating the first MCP-only project safely creates the allowlist and omits
  both local helpers.
- Existing comments and project entries survive byte-for-byte except for the new
  line.
- Re-creating or retrying does not duplicate the project entry.
- A failed creation removes the newly added entry and preserves prior content.
- Symlinked or unsafe allowlist files fail closed before project mutation.
- Existing generic and Java projects keep both local helpers when unlisted.
- Open/refresh for a listed project keeps both helpers absent.
- Pre-commit spec approval still fails closed without an approved spec and works
  through the configured shared/MCP helper.
- Full layer tests, CRAP/coverage, documentation and runtime-identity gates pass.

## Verification

A fresh single-agent project is added once to `mcp-only-projects.conf`, contains
no local stage executables, retains its declarative stages, and can run one
bounded stage through MCP. Existing projects retain their helper state.

## Operator acceptance

- owner: operator | environment: Forgelet app and one disposable new project |
  checks: create/open the project, confirm it was added to the allowlist, and
  run one stage through MCP without local helpers | status: pending
