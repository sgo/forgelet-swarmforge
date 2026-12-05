Feature: Bind spec approval and launch to the current active card

  Scenario: Rebuild automatic approval for a new card
    Given a completed card has an approved spec whose files still hash current
    And the board has a different active card
    When the spec stage launches in automatic single-agent mode
    Then the active card receives a new approved spec transition
    And the completed card's proposal remains historical evidence

  Scenario: Repeated cards do not reuse an old approval
    Given one current card has completed its spec launch
    And another card becomes the only active card
    When the spec stage launches again after a fresh process
    Then the second card receives its own proposal and specification job

  Scenario: Operator approval is fail-closed for the current card
    Given an old approved spec exists for a completed card
    And a different card is active
    When spec approval or launch is attempted
    Then the old approval is not selected
    And the current card must be proposed and approved before launch

  Scenario: Preserve existing stage authority
    Given the current card's spec is approved
    When the spec stage launches
    Then fingerprinting, approval evidence and detached job identity use that card
    And non-spec stage behavior and dashboard protocols remain unchanged
