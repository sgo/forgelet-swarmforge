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
