Feature: Offer a quick reply for an explicit forge request approval instruction

  Scenario: Recognize a bounded approve-request instruction
    Given an answer explicitly says approve request followed by a valid forge-request id
    When the answer has no quick-reply metadata
    Then the helper challenges for explicit reply text
    And the challenge preserves the exact safe instruction

  Scenario: Accept supported formatting and surrounding prose
    Given the instruction uses mixed case, inline code, a sentence or multiple lines
    When the operator selects the reply action
    Then the stored action contains the normalized exact instruction
    And its label uses the existing Reply prefix

  Scenario: Reject generic discussion and unsafe text
    Given an answer contains bare approval, approval discussion, a request description, a path, a token or a malformed id
    When the answer is recorded without explicit quick-reply metadata
    Then no reply action is attached

  Scenario: Preserve explicit operator control
    Given an apparent approve-request instruction
    When the answer supplies reply-with or without-quick-reply
    Then the explicit choice is honored
    And the quick reply grants no execution authority
