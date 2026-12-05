# recognize-approve-request-as-quick-reply

# recognize-approve-request-as-quick-reply

## Operator-observed problem

Innersource asked the operator to approve
`forge-request-sgo-innersource-forge-13`, but the app rendered the instruction
as ordinary prose without a quick-reply button.

## Desired outcome

The dashboard-answer helper recognizes an explicit instruction of the form
`approve request <forge-request-id>` and attaches one exact-text reply action.

- Detection is case-insensitive and bounded.
- Optional inline-code formatting around the instruction is accepted.
- The extracted reply text preserves the exact safe instruction, including the
  request id.
- The action label is derived from the existing reply-label rules.
- No action is attached for generic `approve`, `approve this`, discussion of
  approval, issue bodies or unsafe text.
- The quick reply has no execution authority; it returns operator words to the
  project, which still uses its correct approval gate.

## Ordered plan

1. Add a forge-request-id validator and an apparent approve-request regex.
2. Extract the exact safe instruction into the existing quick-reply challenge.
3. Preserve `--reply-with` / `--without-quick-reply` explicitness.
4. Add mixed-case, sentence, inline-code, surrounding-prose and multiline tests.
5. Add negative tests for bare approval, request descriptions and unsafe or
   malformed ids.
6. Verify one answer record stores the exact action text, label and status.

## Boundaries

- Change `forgelet-swarmforge`; do not alter app authority or the cross-forge
  approval contract.
- Do not infer approval from prose.
- Do not match arbitrary file paths, credentials, issue text or generic
  `approve` wording.

## Verification

- `bb test` passed in detached code stage
  `stage-job-code-1796500050373-da30ceb4`.
- `bb crap` passed with 24 tests and 132 assertions; the coverage gate recorded
  `target/coverage/lcov.info`.
- `scripts/check-documentation.sh` passed with 3 documents, 5 sections and 0
  executable examples.
- Focused quick-reply tests passed with 6 tests and 168 assertions.
- Mixed-case, sentence, inline-code and multiline approve-request instructions
  produce the normalized exact reply text; the answer record stores the reply
  action, exact text, `Reply:` label and pending status.
- Bare approval, discussion, request descriptions, file paths, credentials,
  malformed IDs and oversized IDs remain actionless. Existing reply-with,
  tell-me, confirm-when, say-quoted and explicit opt-out behavior remains
  covered.

## Operator acceptance

- owner: operator | environment: installed Innersource dashboard and project chat | checks: answer with approve request forge-request-sgo-innersource-forge-13 and confirm the reply button sends that exact text back to the project | status: pending
