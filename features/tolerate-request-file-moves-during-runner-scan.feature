Feature: Tolerate request files moving during runner scans

  Scenario: Skip a pending request that moves to done
    Given a runner scan lists a pending request
    When that request moves to done before its contents are read
    Then the stale path is skipped for that scan
    And no prompt is delivered from it

  Scenario: Observe the moved request on the next scan
    Given a request moved from pending to done during an earlier scan
    When the next scan reads the request directories
    Then the moved record is read once from done
    And a newly promoted request is delivered on that tick

  Scenario: Keep clarification projection valid
    Given a clarification moves from pending to done during the same scan
    When clarification state is projected
    Then the stale pending path is skipped
    And the done record yields one valid clarification state

  Scenario: Continue to fail closed for persistent defects
    Given a request record is malformed, unreadable for a non-move reason, a symlink or an unsafe type
    When the runner scans it
    Then it is not treated as a moved file
    And delivery remains blocked with a bounded diagnostic

  Scenario: Complete and promote while the runner is active
    Given a routed request reaches completion
    And the completion promotes the next routed request
    When the stale scan encounters the completion
    Then the runner does not terminate
    And the next scan delivers the promoted card
