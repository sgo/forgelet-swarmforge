# prevent-delivered-routes-from-blocking-clarification-replies

# prevent-delivered-routes-from-blocking-clarification-replies

## Operator-observed problem

An operator clarification reply is accepted and recorded, but the project agent
does not receive it. A routed-card work event delivered earlier remains in the
pending request set and wins every runner selection pass. The runner repeatedly
reports that the routed event was already delivered and continues monitoring it,
never selecting the later operator clarification response.

## Desired outcome

A confirmed routed-card delivery must remain durable and visible for card
lifecycle purposes but must not starve later operator requests.

- An undelivered routed-card event remains ahead of ordinary follow-ups.
- Once delivery is confirmed for the current routed-card request, later operator
  clarification responses can be selected and delivered.
- The routed request remains pending until its existing card-completion cleanup;
  do not mark the card done, rewrite the board or delete its evidence.
- Restart, timeout, no-session and failed-delivery states retain their current
  fail-visible behavior.
- A routed event that has no confirmed delivery remains eligible for retry.

## Ordered plan

1. Separate routed-card request retention from request-delivery eligibility.
2. Change runner selection so an already-delivered routed event is skipped for
   delivery while still participating in lifecycle reconciliation.
3. Keep an undelivered routed event higher priority than ordinary follow-ups.
4. Preserve stage-job holds, clarification authority, deterministic request ids
   and exact-once delivery.
5. Keep routed-card completion cleanup and no-reply semantics unchanged.
6. Add restart and persistence coverage so a delivered routed event cannot
   become blocking again after a runner or project restart.

## Testing and evidence

- Delivered routed-card event plus pending clarification answer: clarification is
  delivered exactly once and the routed event remains pending.
- Undelivered routed-card event plus clarification answer: routed card is
  delivered first, then the clarification.
- Lost/interrupted routed delivery remains retryable and is not incorrectly
  treated as confirmed.
- Pending stage hold still prevents inappropriate delivery.
- Routed request cleanup at card completion removes the correct request once.
- Repeated runner passes and restart do not duplicate either delivery.

## Boundaries

- Change `forgelet-swarmforge`; do not patch `game-components` around the bug.
- Do not alter the app or dashboard wire protocol.
- Do not treat prose as approval or clarification consent.
- Do not drop routed-card request evidence or weaken clarification answer
  authority.

## Verification

- `bb test` passed in detached code stage
  `stage-job-code-1796484411935-354985f5`.
- `bb crap` passed with 24 tests and 132 assertions; the coverage gate recorded
  `target/coverage/lcov.info`.
- `scripts/check-documentation.sh` passed with 3 documents, 5 sections and 0
  executable examples.
- Focused runner tests prove undelivered routed cards precede clarification
  replies, confirmed routed deliveries yield to them exactly once, and
  interrupted routed delivery remains retryable.
- A composed-project restart test proves the routed event and clarification
  response are not redelivered after runner and project-session restart, while
  the routed request remains pending and the board is unchanged.
- The reviewed layer was pushed to `origin/forgelet`, composed into
  Innersource with bridge files preserved, and only the `game-components`
  project runtime was restarted.
- The live restarted runner skipped the confirmed
  `strict-kmp-mutation-gate` routed event, delivered the pending
  `req-project-clarification-db294...` response once, and left the routed
  request pending while the agent resumed work.

## Operator acceptance

- owner: operator | environment: active Forgelet forge after composition and project restart | checks: the already-recorded continue response for game-components reaches the project agent without being resent, while the active routed card and its request remain intact | status: pending
