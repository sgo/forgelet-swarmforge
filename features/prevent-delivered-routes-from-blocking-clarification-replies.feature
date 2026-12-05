Feature: Keep delivered routed cards from starving operator replies

  Scenario: Prefer an undelivered routed card
    Given an undelivered routed-card request is pending
    And a later operator clarification response is pending
    When the runner selects delivery work
    Then the routed card is delivered before the clarification response
    And the routed request remains pending after delivery

  Scenario: Continue after confirmed routed delivery
    Given a routed-card request has confirmed delivery evidence
    And a later operator clarification response is pending
    When the runner selects delivery work and then runs again
    Then the clarification response is delivered exactly once
    And the confirmed routed request remains pending for card lifecycle cleanup

  Scenario: Retry an interrupted routed delivery
    Given a routed-card request has submission intent without confirmed delivery
    When the runner runs while the agent is ready
    Then the routed request is delivered and confirmed
    And it is not mistaken for an already delivered request

  Scenario: Preserve stage holds and request cleanup
    Given a pending stage hold blocks continuation work
    When the runner reconciles request lifecycles
    Then the hold remains visible without inappropriate delivery
    And card completion removes the matching routed request exactly once

  Scenario: Preserve delivery across restart
    Given a routed card and clarification response were each delivered once
    When the runner and project session restart
    Then neither delivered request is submitted again
    And the routed request remains pending until its card completes
