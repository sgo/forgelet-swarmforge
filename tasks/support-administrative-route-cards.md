# support-administrative-route-cards

# support-administrative-route-cards

An explicitly operator-waived administrative route card can become active
without being bound into stage state. That happened to Innersource
`object-store`:

- `java-maven-setup` completed and remained in
  `.swarmforge/stages/object-store.edn` as both `:card` and `:complete`;
- `publish-object-store-to-private-github` became the active board card with a
  prose waiver of all product stages;
- no product stage ran, so `bind-active-card!` was never reached;
- MCP completion correctly refused to replay the previous card, and had no
  safe basis for binding the new one.

Setting only the new card name would still fail canonical completion because
the new card has no current product stages. The missing concept is an
operator-approved, machine-readable administrative pipeline, not a generic
bind or force operation.

## Required behaviour

1. A route-card proposal may declare an administrative policy with an explicit
   reason and the waived product stages. The declaration is structured data,
   not inferred from prose in the note.
2. The operator approves that exact proposal through the existing route-card
   gate. Agents cannot choose or change the policy at binding, promotion or
   completion time.
3. When a queued card is promoted, the shared lifecycle binds the new current
   card under the same serialization used for stage work. Binding archives or
   otherwise preserves prior-card completion history and cannot make an old
   `:complete` record satisfy the new card.
4. Canonical completion honors an approved administrative policy without
   requiring or manufacturing product stage records. It requires:
   - the board's single active card and task id match the bound card;
   - the worktree is clean and `HEAD` is the exact completion commit;
   - the card's declared administrative verification or completion hook runs
     and succeeds;
   - the recorded completion policy identifies the approved waiver and reason
     rather than pretending a product stage passed.
5. Successful administrative completion still runs the project completion
   hook, promotes exactly one next queued card, records the routed request and
   preserves the previous card's completion evidence.
6. An existing active card created before this feature needs an explicit,
   operator-authoritative adoption path. It must identify one exact active
   board card and its already-approved route proposal, record the structured
   waiver and reason, and never be callable by an agent or MCP caller to grant
   itself a waiver. Recover the preserved `object-store` card through this
   path after release.
7. MCP completion consumes the recorded policy through the canonical helper.
   Do not add MCP inputs for bind, force, arbitrary stages or waiver choice.
8. Normal cards continue to require every non-optional product stage. Missing,
   malformed, contradictory, revoked or unapproved waivers fail closed.

## Boundaries

Work in `forgelet-swarmforge` on the `forgelet` branch. Do not edit the
object-store project, its stage state or its pushed work while implementing
this fix. Do not run product gates to create evidence for an administrative
card, and do not add a generic bind operation to MCP.

## Verification

Use disposable project and Family roots only. Regressions must prove:

- promotion binds the new card instead of leaving the previous completion;
- an approved administrative card completes without fake product stages;
- dirty work, wrong commit, failed administrative hook and mismatched board
  identity fail without completing or promoting;
- hook success promotes the next card and reconciles exactly one routed
  request;
- prior-card completion evidence remains recoverable;
- a normal card still requires every product stage;
- unapproved, agent-selected, MCP-selected or contradictory waivers fail;
- the explicit operator adoption path handles one preserved pre-feature card
  and refuses every other card.

Verification evidence:

- The replacement official detached code stage
  `stage-job-code-1797631740365-c6d63cc4` passed `bb test`: 608 Babashka tests
  and 5,548 assertions, 20 Playwright tests, and the bounded-projection E2E.
- The official clean stage passed `bb crap`: 39 helper namespaces instrumented,
  24 coverage tests and 132 assertions, with `target/coverage/lcov.info`
  recorded.
- The official documentation stage passed `scripts/check-documentation.sh` with
  3 documents, 5 sections and 0 executable examples.
- Five disposable administrative-card integration tests passed with 146
  assertions. They proved approved policy binding on promotion, administrative
  completion through verification and completion hooks without product-stage
  records, one successor promotion and routed request, preserved completion
  history, and continued normal-card stage enforcement.
- The same fixtures proved dirty work, a hook that changes the completion tree,
  a failed hook, a mismatched active task id, an unapproved policy, a revoked
  policy, a changed stage contract, an agent-supplied policy argument, and a
  directly invented state policy all fail without completion or promotion.
- The operator adoption fixture recovered one exact pre-feature active card
  through an answered operator request containing the policy digest, preserved
  the old completion under `:completion-history`, refused a different card and
  free-form approval, and then completed the adopted administrative card.

## Operator acceptance

- owner: operator | environment: released Innersource object-store project | checks: adopt and complete the preserved publish-object-store-to-private-github card without product stage records, verify its pushed hook commit remains intact, and verify key-addressed-object-store is promoted | status: pending
