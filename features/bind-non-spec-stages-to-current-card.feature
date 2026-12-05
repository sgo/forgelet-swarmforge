Feature: Bind every stage launch to the current active card

  Scenario: Replace a stale completed card before a non-spec launch
    Given stage state names a completed card
    And the board has exactly one different active card
    When a non-spec stage starts
    Then the active board card is persisted as the state card
    And the completed card row remains done

  Scenario: Reject no active card before launch
    Given the board has no non-project card outside done or queued
    When any stage attempts to launch
    Then the launch fails with STAGE_ACTIVE_CARD_MISSING
    And no job is created
    And no board row is changed

  Scenario: Reject ambiguous active cards before launch
    Given the board has more than one active non-project card
    When any stage attempts to launch
    Then the launch fails with STAGE_ACTIVE_CARD_AMBIGUOUS
    And the failure names the active cards
    And no job is created
    And no board row is changed

  Scenario: Carry the selected card through detached execution
    Given a detached non-spec stage starts for the active card
    When its job and events are recorded
    Then they carry the active card name, task id and requested lane
    And completion reconciliation records the stage for that same card

  Scenario: Preserve spec approval and foreground execution
    Given the active card has a current spec
    When the spec is approved and a foreground stage starts
    Then the existing approval and stage ordering remain in force
    And the selected active card receives the lane transition
