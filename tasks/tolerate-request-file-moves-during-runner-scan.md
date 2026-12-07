# tolerate-request-file-moves-during-runner-scan

# Tolerate request-file moves during runner scans

## Operator-observed problem

`tictactoe-visual` completed one card and correctly promoted the next card,
`render-turn-loop`, into its board and request store. The card never reached
the idle agent.

The project request runner had exited while scanning the request store. It
listed the previous card's request under `requests/pending`, that request then
moved to `requests/done`, and `parse-request` called `slurp` on the old path.
The resulting `FileNotFoundException` escaped the runner loop and terminated
the process. The next card was created after the runner had exited, so no
delivery record or prompt was ever produced.

## Root cause

Request-directory enumeration and request reading are separate operations:

- `request-files-in` snapshots paths from a directory.
- Callers later pass those paths to `parse-request`, which assumes the path
  still exists.
- `request-record-files` combines pending and done scans, and
  `clarification-state` scans and reads the same paths in separate passes.
- Concurrent answer/completion cleanup can move a request between those
  operations. Listing a file is not a guarantee that it remains readable.

## Desired outcome

Request scans treat a file disappearing between enumeration and read as an
ordinary concurrent lifecycle change, not a fatal runner error.

- A request moved from pending to done during a scan is skipped for that scan.
- The next scan reads it from its new directory without duplicate delivery.
- Pending collection never returns or delivers a request that moved to done.
- Clarification-state projection remains valid when pending/done records move
  during the same scan.
- Persistently malformed, unreadable-for-another-reason, unsafe or symlinked
  records continue to fail closed with bounded diagnostics.
- No malformed request is silently accepted merely to suppress a filesystem
  exception.
- Existing request ordering, deduplication, parking, stage holds, lifecycle
  reconciliation and exactly-once routed-card delivery remain unchanged.

## Implementation shape

Introduce one safe request-read boundary rather than catching
`FileNotFoundException` broadly around the runner loop.

- Read through a helper that distinguishes a file already moved or removed
  (`NoSuchFileException`/`FileNotFoundException`) from other I/O, safety or
  parsing failures.
- Return no record for the moved-file case.
- Keep unsafe path/type checks, ID validation, event classification and
  malformed-record failures authoritative.
- Use the same helper for pending delivery, pending/done record collection and
  clarification-state scanning so behavior cannot diverge.
- If practical, validate the opened path rather than relying only on a separate
  pre-read `regular-file?` check.
- Keep the next loop tick able to observe the request in its new location.

## Testing and evidence

- Reproduce the incident deterministically by listing a pending request and
  moving it to done before the read.
- Prove `all-pending-requests` returns no crashed tick and does not deliver the
  moved request.
- Prove the following scan reads the done record without duplication.
- Prove a new request created after the move is delivered on the next tick even
  when a prior scan encountered the move.
- Cover `clarification-state` with pending-to-done movement between its
  validation and parse passes.
- Cover a request moved before enumeration, moved after enumeration, removed
  entirely, malformed while present, unreadable for a non-move reason and unsafe
  symlink/path cases.
- Add an end-to-end regression with one routed card completing while the next
  routed card is promoted, proving the runner stays alive and delivers the next
  prompt.
- Run the complete `forgelet-swarmforge` layer gates and the composed-project
  request-delivery tests.

## Boundaries

- Work in `forgelet-swarmforge`.
- Do not weaken malformed/unsafe request validation.
- Do not ignore arbitrary I/O failures as if they were normal file moves.
- Do not change route-card approvals, board promotion, request IDs, reply
  policy, stage-job holds or exactly-once delivery semantics.
- Do not patch an active project's ignored request store as the source fix.
- Version-specific operational recovery remains a project restart after the
  fixed layer is deployed; source behavior must recover by itself on subsequent
  scans.

## Verification

- `bb test` passed in detached code stage
  `stage-job-code-1796669061066-e1c7ad7c`, including the composed-project
  request-delivery suite.
- `bb crap` passed with 24 tests and 132 assertions; the coverage gate recorded
  `target/coverage/lcov.info`.
- `scripts/check-documentation.sh` passed with 3 documents, 5 sections and 0
  executable examples.
- Focused runner tests passed with 24 tests and 206 assertions.
- Deterministic scans proved a pending-to-done move and an outright removal are
  skipped without delivery; the following scan reads done once and delivers a
  newly promoted card.
- Clarification projection survived a mid-scan directory move. Malformed
  records remained invalid, while symlinks, unsafe types and non-move I/O
  failures remained fail-closed.
- A routed-card completion followed by next-card promotion no longer stops the
  runner or repastes the completed card, and the promoted prompt is delivered
  on the next tick.

## Operator acceptance

- owner: operator | environment: deployed project runner with an idle agent | checks: complete one routed card that promotes another card and confirm the runner stays alive and delivers the next prompt without a project restart | status: pending
