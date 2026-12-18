# remove-full-chat-history-from-dashboard-state

# remove-full-chat-history-from-dashboard-state

Forgelet Family `/api/state` has grown to 2,111,708 bytes because it embeds a
1,940,475-byte `chat` array containing 1,127 entries. Forgelet Host enforces a
2,097,152-byte state-body limit, invalidates its cache and returns
`502 dashboard_unavailable`. The existing chat page contract is not enough
because ordinary no-query `/api/state` still embeds the complete `list-chat`
result for Family and project dashboards.

The operator decided on 2026-12-19 to fix the growth by removing full chat
history from ordinary `/api/state` snapshots. Preserve authoritative chat
history and serve turns only through explicit bounded reads.

## Ordered work

1. Replace the unbounded `chat` array in ordinary project and Family
   `/api/state` responses with bounded per-conversation metadata sufficient
   for conversation discovery and change detection: identity, source class,
   bounded counts, latest status/time, pending state and an opaque revision.
   Keep `clarification_attention` bounded and available in ordinary state.
   Do not include message bodies or full conversation turns in the snapshot.
2. Preserve the existing cursor-based general-chat read, including stable
   `(created_at, id)` pagination, limits, `has_more`, `next_cursor` and pending
   turns. Extend the query-scoped bounded conversation read to Host-owned
   project conversations so project chat does not depend on the embedded array.
   Reject malformed, repeated, foreign and unsupported query parameters as the
   existing contract does.
3. Update the browser dashboard in the shared layer to use bounded metadata and
   explicit query-scoped reads instead of `data.chat` from ordinary
   `/api/state`. Keep message sending, pending updates and newest-message
   visibility working without loading full history into each snapshot.
4. Add regressions with a large synthetic Family/project chat history proving:
   ordinary `/api/state` stays well below the Host 2 MiB cap independently of
   history size; state does not contain turn bodies; all turns remain reachable
   through bounded reads without silent truncation; pending and attention facts
   survive; and malformed/foreign cursors fail safely.
5. Record the exact new state fields and query contract, the bounded-size
   measurements, pagination/attention evidence, and the compatibility boundary
   for the Host follow-up in the task note. Do not deploy the layer over an
   older Host that still requires full chat rows.

## Boundaries

Do not raise the Host body cap, prune or age out chat history, rewrite
committed request files, embed a truncated history as a substitute for
pagination, or change the general-chat wire contract without an explicit
compatibility path. Do not edit Host or app source from this project.

## Acceptance

Ordinary project and Family `/api/state` responses contain bounded chat
metadata but no conversation turn bodies; response size does not grow with
history length; clarification attention remains present; and the existing
paged conversation API plus the new bounded project-conversation read can
still traverse every committed turn.

## Verification

Implemented on `forgelet` in commit `40c2076` (tree
`9ca7100577e934c7e94f2efa2185b58699b2a067`). No Host or app source was edited
and the layer was not composed or deployed.

Ordinary no-query project and Family `/api/state` responses no longer contain
`chat`. They contain `chat_conversations`, with one bounded record per
conversation:

- `thread_id` is the normalized conversation identity.
- `source_class` is one of `lieutenant`, `project`, `clarification`, `proposal`,
  `report`, or `direct`.
- `source` is present when the conversation has one safe bounded source.
- `turn_count`, `pending_count`, `pending`, `latest_status`, and `latest_at`
  carry discovery and status facts.
- `revision` is an opaque SHA-256 digest over the conversation state.
- `latest` is limited to `id`, `status`, `created_at`, and `updated_at`.

`clarification_attention` remains in ordinary state and in every Family project
slice. Message bodies, responses, and complete turns remain only in explicit
conversation reads.

The query-scoped contract is
`GET /api/state?chat_thread_id=<id>&chat_class=<class>&chat_limit=<1..100>&chat_cursor=<opaque>`.
`chat_class` defaults to `lieutenant`, preserving the existing
`app.lieutenant-chat` query and its version-1 cursor. `project` reads
`app.project-chat:<32-hex>` conversations; `clarification` reads typed question
and reply turns; `proposal` reads proposal discussions; `report` reads other
sourced threads; and `direct` reads legacy unthreaded dashboard requests.
Non-Lieutenant cursors are version 2 and bind both class and conversation id,
so a cursor cannot cross a conversation or class. `chat_limit` defaults to 40,
ordering remains `(created_at, id)`, and pages return `has_more`,
`next_cursor`, the conversation summary, and at most 100 pending turns outside
the page plus `pending_has_more`. Malformed, repeated, unsupported, tampered,
cross-conversation, and cross-class inputs return bounded HTTP 400 errors.

The browser receives only `chat_conversations` in ordinary state. It uses
those records to discover conversations and detect revision changes, fetches
the selected conversation through the bounded query contract, keeps the
newest page live, and prepends older pages through `next_cursor` while
preserving scroll position. The message composer follows selected Lieutenant
or project conversations and retains clarification replies. The dashboard
Playwright suite passed 21 tests, including the new 70-turn bounded-page,
older-page, metadata-only state, and newest-pending regression.

Boundary measurements on 2026-12-19:

- The 13-project, 420-task, 450-chat scale fixture produced a 240,934-byte
  no-query Family state at 60 ms p95, with no turn body in the response.
- A synthetic project and Family each holding 1,200 committed turns with
  1,917-byte bodies (2,300,400 bytes, about 2.19 MiB, per source history)
  remained bounded. The project state was 1,230 bytes at 120 turns and 1,231
  bytes at 1,200 turns; the Family state was 1,526 bytes and 1,527 bytes
  respectively.
- At 1,200 turns, a 40-turn project page was 93,498 bytes and a 40-turn Family
  page was 91,961 bytes. A cursor traversal of each returned all 1,200 unique
  turns without duplication or truncation.
- The synthetic project retained `clarification_attention` with one unresolved
  unseen clarification, and the bounded project page retained its pending turn.

Automated gates on the exact committed implementation tree:

- `code`: 609 tests, 5,645 assertions, 0 failures or errors; all 21 dashboard
  Playwright tests passed; the required bounded-projection E2E passed.
- `clean`: 39 namespaces instrumented; 24 tests and 132 assertions passed;
  `target/coverage/lcov.info` refreshed.
- `docs`: 3 maintained documents and 5 sections passed.

Compatibility boundary: this layer must not be composed over a Host that still
requires full `chat` rows in ordinary `/api/state`. The Host follow-up must
accept both compact and legacy snapshots during rollout, use bounded
conversation metadata for discovery and change detection, and use the
query-scoped page reads for Lieutenant and Host-owned project conversations
before the compact layer is deployed. The Host body cap remains 2 MiB.

## Operator acceptance

None.
