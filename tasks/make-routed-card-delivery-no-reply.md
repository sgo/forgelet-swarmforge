# make-routed-card-delivery-no-reply

# Make routed-card delivery a no-reply work event

## Operator-observed problem

When an active card is routed to a single-agent project, the runner appends an
`Answer with: pack_dashboard_request.sh answer ...` instruction. The card is
work, not an operator conversation, and the extra instruction directs attention
away from implementation.

If the agent completes through `stage_card_complete` without also writing the
requested answer, the old routed request remains pending. It then blocks
delivery of the next card. A stale clarification can hold that request
indefinitely.

## Decision

The operator requested a routed-card work event with:

```text
event_source: operator
event_kind: routed-card
reply_policy: none
```

`operator` retains approval provenance. `routed-card` identifies the event as
work delivery rather than an operator conversation.

## Desired outcome

- New active-card requests use the routed-card event type and carry an explicit
  `task_id` header.
- The agent receives a `[system <request-id>]` work message containing the card
  prompt and no answer-file instruction.
- The runner continues tracking delivery, activity and inactivity nudges.
- Successful `stage complete` atomically moves the matching routed-card request
  to `done`, with a bounded machine-generated completion response.
- Legacy `req-promote-*` operator-request rows can be reconciled against card
  completion without misclassifying unrelated operator requests.
- Ordinary operator conversations and typed clarifications still require their
  existing replies.
- A completed card request cannot remain pending or block later cards.

## Plan

1. Add a new request classification and corresponding dashboard/runner event
   type for `operator/routed-card/none`.
2. Create routed-card requests with explicit request, task and card identity.
3. Paste routed cards as no-reply system work messages.
4. Add a completion-reconciliation operation that closes the matching routed
   request using the completed task id.
5. Support legacy promoted-card request recognition without converting general
   operator requests.
6. Update the dashboard request model and documentation for the new event kind.

## Testing and evidence

- Route-card creation emits the exact new headers and task identity.
- Agent delivery has no `Answer with` suffix and is visibly a system work event.
- A successful completion moves the matching request to done with a bounded
  response and does not require an agent-written answer.
- The next queued card can then be delivered.
- Unrelated operator requests and clarifications remain pending and retain
  required-reply behavior.
- Legacy promoted-card rows are settled only when their task identity matches
  the completed board card.
- Malformed, mixed and foreign event metadata fail closed.
- Duplicate/concurrent completion does not close a different card or request.
- An MCP-only project completes a card and delivers its next routed card without
  manual request cleanup.

## Boundaries

- Do not turn arbitrary operator chat into no-reply work.
- Do not auto-answer real clarifications.
- Do not infer completion from prose or terminal output.
- Do not allow completion to close a request for another project or task.
- Do not remove delivery or inactivity tracking.
- Do not weaken event-source/kind/reply-policy tuple validation.

## Verification

- Routed-card creation writes `operator` / `routed-card` / `none` with exact
  `task_id`, `task_name`, `card_id`, request identity, and the original prompt.
- Agent delivery is a `[system <request-id>]` work message with no answer-file
  suffix; delivery state and inactivity continuation remain active.
- Stage completion closes only the deterministic request for the completed task
  id, writes a bounded machine response, and leaves the newly promoted request
  pending for the next card.
- Legacy `req-promote-*` requests and untyped promoted rows reconcile only by
  exact task identity. Unrelated operator requests and clarifications remain
  pending and required-reply.
- Mixed, malformed and foreign metadata fail closed. Concurrent completion
  closes only the matching card and leaves another card's request pending.
- `bb test` passed with 580 tests, 5,045 assertions and all 20 dashboard
  Playwright tests. The formal detached `code`, `clean`, and `docs` stages
  passed on the committed tree.

## Operator acceptance

- owner: operator | environment: composed shared layer with an affected project reopened | checks: route one card, confirm the agent receives a system work prompt with no answer-file instruction, complete it, and confirm the request is done and the next queued card is delivered | status: pending
