# distinguish-stage-completion-wakes-from-operator-chat

# Distinguish stage-completion wakes from operator chat

## Operator-observed need

A detached docs stage completed while its originating deploy request remained
unanswered. The completion wake appeared in the project queue, but the runner
kept monitoring the older operator request. Only a continuation nudge moved the
agent forward. The completion message is process-generated work, so it should
not enter the operator-reply lifecycle or block later delivery merely because
no agent answer is expected.

## Desired outcome

Represent stage-completion messages as typed, allow-listed system events with
an explicit no-reply policy. Deliver them with a bounded instruction to
reconcile and continue the work, without an answer-file or operator-response
command. Record the event as consumed after confirmed delivery and let the next
message become deliverable once the agent is ready.

Operator app/phone messages remain typed operator requests. They retain the
existing answer, route-card, clarification and quick-reply action boundaries.
No event can gain or suppress those powers merely through chat text.

## Plan

1. Add backward-compatible request metadata for operator chat and
   stage-completion events: bounded source, event kind and reply policy.
2. Make the shared stage producer emit the fixed typed event instead of a
   generic request.
3. Make the wake formatter choose the no-reply reconciliation instruction only
   for validated stage-completion metadata.
4. Make delivery acknowledgement consume the system event without requiring an
   answer command, while retaining retry/idempotency when delivery is not
   confirmed.
5. Preserve FIFO and answer requirements for ordinary operator requests and
   preserve clarification holds.

## Boundaries

- Do not infer a system event from the `req-stage-job-` prefix, message text or
  pane output.
- Do not allow arbitrary project chat to set no-reply metadata.
- Do not mark an event delivered before submission to the intended agent
  session is confirmed.
- Do not make a no-reply event close or answer its originating operator
  request.
- Do not change stage authority, route-card approval or clarification paths.
- Do not restart the active forge or unrelated project runtimes for tests.

## Testing and evidence

- A typed stage event injects the reconciliation instruction, requires no
  answer, is consumed once, and allows the next operator message to be
  delivered when the agent is ready.
- Two ordinary operator messages retain FIFO behavior and each still requires
  its own answer/action.
- Duplicate, malformed, mixed-kind, forged and restart-recovery cases fail
  closed without losing or duplicating events.
- An open clarification still suppresses unrelated continuation nudges.
- Operator-visible reporting, if any, remains bounded; evidence and job state
  remain the completion authority.

## Verification

Request records now carry an allow-listed `event_source`, `event_kind` and
`reply_policy`. Legacy records without those fields remain ordinary operator
requests. App chat, phone promotion and role-health requests write the explicit
operator triple, while the shared stage producer has a dedicated
`create-stage-event` path that can write only the fixed stage-completion event.

The runner validates the stage event against its job record and wake id before
choosing the no-reply reconciliation instruction. Confirmed submission consumes
the event once; interrupted intent can be confirmed from the transcript,
submitted state resumes without repasting, and unconfirmed delivery is retried.
Malformed, mixed, forged and non-canonical typed events are retained but
refused. Ordinary operator requests retain FIFO order and their answer/action
requirements, and open clarifications still suppress continuation nudges.

The focused agent-runner suite passed 13 tests with 134 assertions. The complete
stage lifecycle suite passed 40 tests with 463 assertions, including the
detached lifecycle E2E at 1,494 ms before the full run. The full `bb test` gate
passed 555 tests with 4,651 assertions, all 20 dashboard browser tests, and the
detached lifecycle E2E at 1,515 ms. The `bb crap` clean gate passed 24 tests
with 132 assertions and wrote `target/coverage/lcov.info`. The documentation
contract passed 3 documents, 5 sections and 0 executable examples.

No active forge restart, teardown, composition or unrelated runtime operation
was performed.

## Operator acceptance

None.
