(ns swarmforge.agent-runner-test
  (:require [babashka.fs :as fs]
            [babashka.process :as bp]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(load-file (str (fs/path (fs/cwd) "swarmforge" "scripts" "agent-runner.bb")))
(load-file (str (fs/path (fs/cwd) "swarmforge" "scripts" "stage.bb")))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn write-stage-job!
  [root {:keys [id card-id heartbeat-age-ms pid process-start-identity
                consumed?]
         :or {heartbeat-age-ms 0
              consumed? false}}]
  (let [now (java.time.Instant/now)
        pid (or pid (.pid (java.lang.ProcessHandle/current)))
        start-identity (or process-start-identity
                           (stage-jobs/process-start-identity pid))
        job {:status "running"
             :role "agent"
             :project (str (fs/file-name root))
             :stage "code"
             :card card-id
             :card_name card-id
             :card_id card-id
             :requested_lane "spec"
             :pid pid
             :command_pid pid
             :process_start_identity start-identity
             :command_start_identity start-identity
             :command_fingerprint (str "fixture-" card-id)
             :created_at (str now)
             :heartbeat_at (str (.minusMillis now (long heartbeat-age-ms)))
             :progress "command 1/1 started"
             :timeout_seconds 60}]
    (write-file (stage-jobs/log-file root id) "[stage-job] command 1/1 started\n")
    (stage-jobs/atomic-write-edn!
     (stage-jobs/job-file root id)
     (cond-> (assoc job :id id)
       consumed? (assoc :consumed_at (str now))))
    (assoc job :id id)))

(defn write-delivered-request!
  [root request pane idle-ago-ms]
  (let [now (System/currentTimeMillis)]
    (agent-runner/write-delivery-state!
     root (:id request)
     {:delivered-at (- now idle-ago-ms)
      :last-activity-at (- now idle-ago-ms)
      :pane-digest (agent-runner/pane-digest pane)})))

(defn write-pending-request!
  [root id task-id]
  (let [path (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                      (str id ".request"))]
    (write-file path
                (str "id: " id "\n"
                     "status: pending\n\n"
                     "New routed card: fixture-card\n"
                     "Task ID: " task-id "\n\n"
                     "# Fixture card\n"))
    (agent-runner/parse-request path)))

(defn finish-stage-job!
  [root id status]
  (let [job (stage-jobs/load-job root id)
        now (str (java.time.Instant/now))]
    (stage-jobs/atomic-write-edn!
     (stage-jobs/exit-file root id)
     {:job_id id
      :command_fingerprint (:command_fingerprint job)
      :status status
      :exit (if (= "succeeded" status) 0 1)
      :finished_at now
      :reason (when-not (= "succeeded" status) (str "fixture " status))
      :evidence []
      :progress "command 1/1 completed"})))

(defn create-stage-wake! [root id]
  (let [queued? (stage/queue-stage-job-wake! root id "joined" [1 2])
        wake-id (when queued?
                  (:wake_request_id (stage-jobs/load-job root id)))]
    (when-not (= (str "req-" id) wake-id)
      (throw (ex-info "stage completion persisted the wrong request id"
                      {:job-id id :request-id wake-id})))
    wake-id))

(defn run-runner-tick! [root pane]
  (let [calls (atom [])]
    (with-redefs [agent-runner/start-agent-session! (constantly :ready)
                  agent-runner/ready? (fn [_ _] true)
                  agent-runner/visible-pane (constantly pane)
                  agent-runner/tmux
                  (fn [_ & args]
                    (swap! calls conj (vec args))
                    {:exit 0})]
      {:out (with-out-str
              (agent-runner/run-once!
               root "fixture-agent"
               {:interval 1
                :idle-nudge-seconds 300
                :nudge-cooldown-seconds 900}))
       :calls @calls})))

(defn sent-buffer [calls]
  (some (fn [args]
          (when (= "set-buffer" (first args))
            (last args)))
        calls))

(defn write-request-record!
  [root {:keys [id body event-source event-kind reply-policy]}]
  (let [path (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                      (str id ".request"))]
    (write-file
     path
     (str "id: " id "\n"
          "status: pending\n"
          "event_source: " event-source "\n"
          "event_kind: " event-kind "\n"
          "reply_policy: " reply-policy "\n"
          "created_at: 2026-11-29T00:00:00Z\n\n"
          body "\n"))
    (agent-runner/parse-request path)))

(defn run-delivered-handler!
  [root request pane]
  (let [calls (atom [])]
    (with-redefs [agent-runner/visible-pane (constantly pane)
                  agent-runner/tmux
                  (fn [_ & args]
                    (swap! calls conj (vec args))
                    {:exit 0})]
      (let [out (with-out-str
                  (agent-runner/handle-delivered-request!
                   root request
                   {:idle-nudge-seconds 1
                    :nudge-cooldown-seconds 0}))]
        {:calls @calls
         :out out
         :state (agent-runner/delivery-state root (:id request))}))))

(def current-trust-prompt
  (str " Quick safety check: Is this a project you created or one you trust? (Like your\n"
       " own code, a well-known open source project, or work from your team). If not,\n"
       " take a moment to review what's in this folder first.\n"
       "\n"
       " Claude Code'll be able to read, edit, and execute files here.\n"
       "\n"
       " Security guide\n"
       "\n"
       " ❯ No, exit\n"
       "   Yes, I trust this folder\n"
       "\n"
       " Enter to confirm · Esc to cancel\n"))

(def old-trust-prompt
  (str "Trust this folder?\n"
       "\n"
       "❯ 1. Yes\n"
       "  2. No\n"))

(def unrelated-prompt
  (str "Quick safety check: Is this a project you created or one you trust?\n"
       "\n"
       "❯ 1. Open settings\n"
       "  2. Exit\n"))

(def logged-out-pane
  (str "❯ Try \"create a util logging.py that…\"\n"
       "  ⏵⏵ bypass permissions on (shift+tab to cycle) · ← for agents\n"
       "  Not logged in · run /login\n"))

(defn settle-with-pane!
  ([initial-pane] (settle-with-pane! initial-pane "Ask Claude to do anything"))
  ([initial-pane ready-text]
   (let [pane (atom initial-pane)
         sent (atom [])]
     (binding [agent-runner/*settle-timeout-ms* 100
               agent-runner/*settle-iteration-ms* 10
               agent-runner/*settle-prompt-delay-ms* 10]
       (with-redefs [agent-runner/visible-pane (fn [_] @pane)
                     agent-runner/ready?
                     (fn [_ _] (str/includes? @pane ready-text))
                     agent-runner/pending-request (constantly nil)
                     agent-runner/tmux
                     (fn [_ & args]
                       (swap! sent conj (vec args))
                       (when (= "send-keys" (first args))
                         (reset! pane ready-text))
                       {:exit 0})]
         {:ready? (agent-runner/settle-agent-session! "/fixture")
          :sent @sent})))))

(deftest only-the-known-claude-folder-trust-prompts-are-selected
  (testing "the current two-line wording selects its visible affirmative action"
    (is (= ["Down" "C-m"]
           (agent-runner/folder-trust-choice current-trust-prompt)))
    (is (= {:ready? true
            :sent [["send-keys" "-t" "swarmforge-agent" "Down" "C-m"]]}
           (settle-with-pane! current-trust-prompt))))

  (testing "the retained legacy wording keeps selecting the affirmative action"
    (is (= ["1" "C-m"]
           (agent-runner/folder-trust-choice old-trust-prompt)))
    (is (= {:ready? true
            :sent [["send-keys" "-t" "swarmforge-agent" "1" "C-m"]]}
           (settle-with-pane! old-trust-prompt))))

  (testing "the current Claude composer placeholder is a ready marker"
    (is (= {:ready? true :sent []}
           (settle-with-pane! "❯ Try \"refactor <filepath>\""
                              "Try \"refactor <filepath>\"")))
    (is (= {:ready? true :sent []}
           (settle-with-pane! "❯ Try \"how do I log an error?\""
                              "Try \"how do I log an error?\"")))
    (is (= {:ready? true :sent []}
           (settle-with-pane! "❯ Try \"create a util logging.py that…"
                              "Try \"create a util logging.py that…")))
    (with-redefs [agent-runner/visible-pane
                  (constantly "❯ Try \"create a util logging.py that…\n")]
      (is (agent-runner/ready? "/fixture")))
    (with-redefs [agent-runner/visible-pane
                  (constantly "❯ Try \"fix lint errors\"\n")]
      (is (agent-runner/ready? "/fixture")))
    (with-redefs [agent-runner/visible-pane
                  (constantly "Ask Claude to do anything\n")]
      (is (agent-runner/ready? "/fixture")))
    (with-redefs [agent-runner/visible-pane
                  (constantly "Ask Codex to do anything\n")]
      (is (agent-runner/ready? "/fixture")))
    (with-redefs [agent-runner/visible-pane
                  (constantly "Try \"not a Claude prompt\"\n")]
      (is (not (agent-runner/ready? "/fixture")))))

  (testing "the exact logged-out banner fails immediately without keystrokes"
    (with-redefs [agent-runner/visible-pane (constantly logged-out-pane)]
      (is (not (agent-runner/ready? "/fixture")))
      (is (str/includes?
           (agent-runner/claude-login-required-diagnostic logged-out-pane)
           "Claude is not logged in")))
    (is (= {:ready? false :sent []}
           (settle-with-pane! logged-out-pane))))

  (testing "an unrelated safety prompt remains unsent and fails"
    (is (nil? (agent-runner/folder-trust-choice unrelated-prompt)))
    (is (= {:ready? false :sent []}
           (settle-with-pane! unrelated-prompt))))

  (testing "the current question without its affirmative action is not trusted"
    (let [prompt (str "Quick safety check: Is this a project you created or one you trust?\n"
                      "Claude Code'll be able to read, edit, and execute files here.\n"
                      "\n"
                      "❯ 1. Review files\n")]
      (is (nil? (agent-runner/folder-trust-choice prompt)))
      (is (= {:ready? false :sent []}
             (settle-with-pane! prompt))))))

(deftest logged-out-sessions-stay-attachable-and-do-not-deliver-work
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-login-required."})
        marker (agent-runner/login-required-file root)]
    (try
      (fs/create-dirs (fs/path root ".swarmforge"))
      (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
      (with-redefs [agent-runner/session? (constantly true)
                    agent-runner/name-agent-window! (fn [_] nil)
                    agent-runner/settle-agent-session-state!
                    (constantly :login-required)
                    agent-runner/visible-pane (constantly logged-out-pane)
                    agent-runner/stop-agent!
                    (fn [_] (throw (ex-info "must keep session" {})))]
        (is (= :login-required (agent-runner/start-agent-session! root "claude")))
        (is (fs/regular-file? marker)))

      (testing "pending work is held while login is required"
        (with-redefs [agent-runner/start-agent-session!
                      (constantly :login-required)
                      agent-runner/pending-request
                      (constantly {:id "held-request"})
                      agent-runner/deliver-request!
                      (fn [_ _] (throw (ex-info "must not deliver" {})))]
          (let [output (with-out-str
                         (agent-runner/run-once! root "claude" {}))]
            (is (str/includes? output
                               "work requests are held until Claude login completes")))))

      (testing "the same pane becomes ready after authentication"
        (let [pane (atom logged-out-pane)]
          (with-redefs [agent-runner/visible-pane (fn [_] @pane)
                        agent-runner/pending-request (constantly nil)
                        agent-runner/tmux
                        (fn [& _] (throw (ex-info "no keystrokes" {})))]
            (binding [agent-runner/*settle-timeout-ms* 100
                      agent-runner/*settle-iteration-ms* 10]
              (is (= :login-required
                     (agent-runner/settle-agent-session-state! root)))
              (reset! pane "❯ Try \"write a test for <filepath>\"\n")
              (is (= :ready
                     (agent-runner/settle-agent-session-state! root)))
              (agent-runner/clear-login-required! root)
              (is (not (fs/exists? marker)))))))

      (testing "unrelated prompts still take the generic failed path"
        (with-redefs [agent-runner/visible-pane (constantly unrelated-prompt)
                      agent-runner/pending-request (constantly nil)
                      agent-runner/tmux
                      (fn [& _] (throw (ex-info "no keystrokes" {})))]
          (binding [agent-runner/*settle-timeout-ms* 100
                    agent-runner/*settle-iteration-ms* 10]
            (is (= :failed
                   (agent-runner/settle-agent-session-state! root))))))
      (finally
        (fs/delete-tree root)))))

(deftest continuation-nudges-respect-canonical-stage-job-state
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-stage-job."})
        idle-pane "Ask Codex to do anything\n"]
    (try
      (testing "a fresh matching job suppresses the old idle-threshold nudge"
        (let [selected (write-stage-job!
                        root
                        {:id "stage-job-code-runner-active"
                         :card-id "card-active"})
              request-file
              (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                       "req-active.request")]
          (write-file request-file
                      (str "id: req-active\n"
                           "status: pending\n\n"
                           "New routed card: active-card\n"
                           "Task ID: card-active\n\n"
                           "# Active card\n"))
          (let [request (agent-runner/parse-request request-file)]
            (is (= "card-active" (:task_id request)))
            (write-delivered-request! root request idle-pane 1000)
            (let [{:keys [calls out state]} (run-delivered-handler!
                                              root request idle-pane)]
              (is (str/includes? out "waiting for stage job"))
              (is (str/includes? out "(heartbeat fresh)"))
              (is (empty? calls))
              (is (= "waiting"
                     (get-in state [:stage-job-hold :state])))
              (is (= (:id selected)
                     (get-in state [:stage-job-hold :job-id]))))

            (write-delivered-request! root request idle-pane 3600000)
            (let [{:keys [calls out]} (run-delivered-handler!
                                       root request idle-pane)]
              (is (empty? calls))
              (is (not (str/includes? out "nudging delivered request"))))

            (testing "the selected request becomes eligible after consumption"
              (stage-jobs/atomic-write-edn!
               (stage-jobs/job-file root (:id selected))
               (assoc (stage-jobs/load-job root (:id selected))
                      :consumed_at (str (java.time.Instant/now))))
              (run-delivered-handler! root request idle-pane)
              (write-delivered-request! root request idle-pane 3600000)
              (let [{:keys [calls out]} (run-delivered-handler!
                                         root request idle-pane)]
                (is (seq calls))
                (is (str/includes? out "nudging delivered request")))))))

      (testing "stale heartbeat blocks generic continuation"
        (let [request {:id "req-stale" :task_id "card-stale"}]
          (write-stage-job!
           root
           {:id "stage-job-code-runner-stale"
            :card-id "card-stale"
            :heartbeat-age-ms 60000})
          (write-delivered-request! root request idle-pane 1000)
          (let [{:keys [calls out state]} (run-delivered-handler!
                                            root request idle-pane)]
            (is (empty? calls))
            (is (str/includes? out "continuation nudges blocked"))
            (is (str/includes? out " is heartbeat-stale "))
            (is (not (str/includes? out "nudging delivered request")))
            (is (= "blocked"
                   (get-in state [:stage-job-hold :state])))
            (is (false? (get-in state [:stage-job-hold :heartbeat-fresh]))))))

      (testing "a reused process identity is not treated as the active job"
        (let [request {:id "req-reused" :task_id "card-reused"}]
          (write-stage-job!
           root
           {:id "stage-job-code-runner-reused"
            :card-id "card-reused"
            :process-start-identity "not-the-original-process"})
          (write-delivered-request! root request idle-pane 1000)
          (let [{:keys [calls out]} (run-delivered-handler!
                                     root request idle-pane)]
            (is (empty? calls))
            (is (str/includes? out "continuation nudges blocked"))
            (is (not (str/includes? out "nudging delivered request"))))))

      (testing "a missing process blocks generic continuation"
        (let [request {:id "req-missing" :task_id "card-missing"}]
          (write-stage-job!
           root
           {:id "stage-job-code-runner-missing"
            :card-id "card-missing"
            :pid 999999999
            :process-start-identity "missing-process"})
          (write-delivered-request! root request idle-pane 1000)
          (let [{:keys [calls out]} (run-delivered-handler!
                                     root request idle-pane)]
            (is (empty? calls))
            (is (str/includes? out "continuation nudges blocked"))
            (is (not (str/includes? out "nudging delivered request"))))))

      (testing "a matching-project job for another card does not suppress"
        (let [request {:id "req-other-card" :task_id "card-selected"}]
          (write-stage-job!
           root
           {:id "stage-job-code-runner-other-card"
            :card-id "card-other"})
          (write-delivered-request! root request idle-pane 1000)
          (let [{:keys [calls out]} (run-delivered-handler!
                                     root request idle-pane)]
            (is (seq calls))
            (is (str/includes? out "nudging delivered request")))))

      (testing "an open clarification still wins over stage-job state"
        (let [request {:id "req-clarification" :task_id "card-clarification"}
              clarification-id "clar-active"]
          (write-stage-job!
           root
           {:id "stage-job-code-runner-clarification"
            :card-id "card-clarification"
            :heartbeat-age-ms 60000})
          (write-file
           (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                    (str clarification-id ".request"))
           (str "id: " clarification-id "\n"
                "status: open\n"
                "author: project-agent\n"
                "direction: project-agent\n"
                "kind: clarification\n"
                "clarification_id: " clarification-id "\n"
                "attention_state: unseen\n\n"
                "Which option should be used?\n"))
          (write-delivered-request! root request idle-pane 1000)
          (let [{:keys [calls out]} (run-delivered-handler!
                                     root request idle-pane)]
            (is (empty? calls))
            (is (str/includes? out "waiting for clarification"))
            (is (not (str/includes? out "nudging delivered request"))))))
      (finally
        (fs/delete-tree root)))))

(deftest detached-stage-wake-parks-and-resumes-the-origin-request
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-wake."})
        pane "Ask Codex to do anything\n"
        job-id "stage-job-code-parked-origin"
        card-id "card-parked-origin"]
    (try
      (let [request (write-pending-request! root "req-origin" card-id)]
        (write-stage-job! root {:id job-id :card-id card-id})
        (write-delivered-request! root request pane 1000)

        (let [{:keys [out calls]} (run-runner-tick! root pane)]
          (is (empty? calls))
          (is (str/includes? out (str "while stage job " job-id)))
          (is (= "parked-awaiting-stage"
                 (:request-lifecycle
                  (agent-runner/delivery-state root "req-origin")))))

        (finish-stage-job! root job-id "succeeded")
        (let [wake-id (create-stage-wake! root job-id)]
          (dotimes [_ 3]
            (is (= "completed-unconsumed"
                   (:status (stage-jobs/view root job-id)))))
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                        (str wake-id ".request")))
              "status inspection must not consume the pending wake")
          (stage-jobs/update-job!
           root job-id #(assoc % :consumed_at
                                    (str (java.time.Instant/now))))
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                        (str wake-id ".request")))
              "bounded status reconciliation must not substitute for delivery")

          (let [{:keys [out calls]} (run-runner-tick! root pane)
                buffer (some (fn [args]
                               (when (= "set-buffer" (first args))
                                 (last args)))
                             calls)]
            (is (str/includes? out (str "consumed for original request "
                                        "req-origin")))
            (is (string? buffer))
            (is (str/includes? buffer (str "[system " wake-id "]")))
            (is (str/includes? buffer "no-reply system event"))
            (is (not (str/includes? buffer "answer req-origin")))
            (is (fs/regular-file?
                 (fs/path root ".swarmforge" "dashboard" "requests" "done"
                          (str wake-id ".request"))))
            (is (not (fs/exists?
                      (fs/path root ".swarmforge" "dashboard" "requests"
                               "pending" (str wake-id ".request")))))
            (is (= "active-work"
                   (:request-lifecycle
                    (agent-runner/delivery-state root "req-origin")))))

          (is (= wake-id (create-stage-wake! root job-id))
              "repeated terminal events resolve to the same wake")
          (let [{:keys [calls]} (run-runner-tick! root pane)]
            (is (not-any?
                 (fn [args]
                   (and (= "set-buffer" (first args))
                        (str/includes? (or (last args) "")
                                       (str "answer " wake-id))))
                 calls)))

          (let [answer (fs/path root "tmp" "answer.txt")
                response "Completed the original request after stage reconciliation.\n"]
            (write-file answer response)
            (pack-dashboard-request/answer-pending!
             root "req-origin" answer nil true nil true)
            (is (fs/regular-file?
                 (fs/path root ".swarmforge" "dashboard" "requests" "done"
                          "req-origin.request")))
            (is (= 1
                   (count
                    (filter #(str/ends-with? (fs/file-name %) "req-origin.request")
                            (fs/list-dir
                             (fs/path root ".swarmforge" "dashboard"
                                      "requests" "done"))))))
            (let [again (with-out-str
                          (pack-dashboard-request/answer-request!
                           root "req-origin" answer nil true nil true))]
              (is (str/includes? again "ANSWERED: req-origin"))))))
      (finally
        (fs/delete-tree root)))))

(deftest terminal-stage-wakes-remain-deliverable
  (doseq [terminal-status ["failed" "timed-out" "cancelled"]]
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-terminal."})
          pane "Ask Codex to do anything\n"
          card-id (str "card-" terminal-status)
          job-id (str "stage-job-code-" terminal-status)]
      (try
        (let [request (write-pending-request!
                       root (str "req-" terminal-status) card-id)]
          (write-stage-job! root {:id job-id :card-id card-id})
          (write-delivered-request! root request pane 1000)
          (run-runner-tick! root pane)
          (finish-stage-job! root job-id terminal-status)
          (let [wake-id (create-stage-wake! root job-id)]
            (run-runner-tick! root pane)
            (is (fs/regular-file?
                 (fs/path root ".swarmforge" "dashboard" "requests" "done"
                          (str wake-id ".request"))))
            (is (not (fs/exists?
                      (fs/path root ".swarmforge" "dashboard" "requests"
                               "pending" (str wake-id ".request")))))))
        (finally
          (fs/delete-tree root))))))

(deftest delivered-stage-wake-resumes-after-interruption
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-resume."})
        pane "Ask Codex to do anything\n"
        job-id "stage-job-code-resume-wake"
        card-id "card-resume-wake"]
    (try
      (let [request (write-pending-request! root "req-resume-origin" card-id)]
        (write-stage-job! root {:id job-id :card-id card-id})
        (write-delivered-request! root request pane 1000)
        (run-runner-tick! root pane)
        (finish-stage-job! root job-id "succeeded")
        (let [wake-id (create-stage-wake! root job-id)
              now (System/currentTimeMillis)]
          (agent-runner/reconcile-request-lifecycles! root)
          (agent-runner/write-delivery-state!
           root wake-id
           {:request-id wake-id
            :request-lifecycle "delivered"
            :delivery-submit-intent-at now
            :delivery-submitted-at now
            :stage-wake-job-id job-id
            :stage-wake-origin-id "req-resume-origin"})
          (agent-runner/resume-stage-wake-deliveries! root)
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "done"
                        (str wake-id ".request"))))
          (is (= "active-work"
                 (:request-lifecycle
                  (agent-runner/delivery-state root "req-resume-origin"))))))
      (finally
        (fs/delete-tree root)))))

(deftest typed-stage-events-are-no-reply-and-release-the-next-operator-request
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-typed."})
        pane "Ask Codex to do anything\n"
        job-id "stage-job-code-typed-event"]
    (try
      (write-stage-job! root {:id job-id :card-id "card-typed"})
      (finish-stage-job! root job-id "succeeded")
      (let [wake-id (create-stage-wake! root job-id)
            wake-request (agent-runner/pending-request root)
            operator-id "req-after-stage"]
        (is (= wake-id (:wake_request_id (stage-jobs/load-job root job-id))))
        (is (= :stage-completion
               (agent-runner/request-delivery-kind root wake-request)))
        (pack-dashboard-request/create-request!
         root "Ordinary operator follow-up" operator-id)
        (is (= wake-id (:id (agent-runner/pending-request root)))
            "valid system events take precedence without reordering operator FIFO")

        (let [{:keys [out calls]} (run-runner-tick! root pane)
              buffer (sent-buffer calls)]
          (is (string? buffer))
          (is (str/includes? buffer (str "[system " wake-id "]")))
          (is (str/includes? buffer "no-reply system event"))
          (is (not (str/includes? buffer "pack_dashboard_request.sh answer")))
          (is (str/includes? out (str "stage completion event " wake-id
                                      " consumed")))
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "done"
                        (str wake-id ".request")))))

        (let [{:keys [calls]} (run-runner-tick! root pane)
              buffer (sent-buffer calls)]
          (is (str/includes? buffer (str "[phone " operator-id "]")))
          (is (str/includes? buffer (str "answer " operator-id)))
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                        (str operator-id ".request")))))

        (let [{:keys [calls]} (run-runner-tick! root pane)]
          (is (not-any?
               (fn [args]
                 (and (= "set-buffer" (first args))
                      (str/includes? (or (last args) "") (str "[system "
                                                              wake-id "]"))))
               calls)
              "a consumed system event is not submitted twice"))
        (let [entry (pack-dashboard-request/request-entry
                     (fs/path root ".swarmforge" "dashboard" "requests" "done"
                              (str wake-id ".request")))]
          (is (= :stage-completion (:event-type entry)))
          (is (= "none" (:reply-policy entry)))))
      (finally
        (fs/delete-tree root)))))

(deftest routed-cards-deliver-as-system-work-and-release-the-next-card
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-routed."})
        first-id "req-promote-task-first"
        second-id "req-promote-task-second"]
    (try
      (pack-dashboard-request/create-routed-card!
       root first-id "first-card" "task-first" "First card body\n")
      (let [request (agent-runner/pending-request root)
            calls (atom [])]
        (is (= first-id (:id request)))
        (is (= :routed-card
               (agent-runner/request-delivery-kind root request)))
        (with-redefs [agent-runner/tmux
                      (fn [_ & args]
                        (swap! calls conj (vec args))
                        {:exit 0})]
          (agent-runner/send-request! root request))
        (let [buffer (sent-buffer @calls)]
          (is (string? buffer))
          (is (str/includes? buffer (str "[system " first-id "]")))
          (is (str/includes? buffer "First card body"))
          (is (str/includes? buffer "Task ID: task-first"))
          (is (not (str/includes? buffer "Answer with:")))
          (is (not (str/includes? buffer "answer ")))
          (is (not (str/includes? (agent-runner/continuation-text root request)
                                  "Answer with:")))))

      (let [completed
            (pack-dashboard-request/complete-routed-card-request!
             root "task-first")
            done (pack-dashboard-request/request-entry
                  (fs/path root ".swarmforge" "dashboard" "requests" "done"
                           (str first-id ".request")))]
        (is (= first-id (:id completed)))
        (is (= :routed-card (:kind completed)))
        (is (= "done" (:status done)))
        (is (<= (count (:response done)) 500))
        (is (str/includes? (:response done) "task-first completed")))

      (pack-dashboard-request/create-routed-card!
       root second-id "second-card" "task-second" "Second card body\n")
      (let [next-request (agent-runner/pending-request root)
            calls (atom [])]
        (is (= second-id (:id next-request)))
        (with-redefs [agent-runner/tmux
                      (fn [_ & args]
                        (swap! calls conj (vec args))
                        {:exit 0})]
          (agent-runner/send-request! root next-request))
        (is (str/includes? (sent-buffer @calls)
                           (str "[system " second-id "]"))))
      (finally
        (fs/delete-tree root)))))

(deftest confirmed-routed-delivery-does-not-block-clarification-replies
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-routed-reply."})
        pane "Ask Codex to do anything\n"
        routed-id "req-promote-task-routed-reply"
        reply-id "req-clarification-reply"
        clarification-id "clar-routed-reply"]
    (try
      (pack-dashboard-request/create-routed-card!
       root routed-id "routed-reply" "task-routed-reply" "Routed card body\n")
      (write-file
       (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                (str reply-id ".request"))
       (str "id: " reply-id "\n"
            "status: pending\n"
            "event_source: operator\n"
            "event_kind: operator-request\n"
            "reply_policy: required\n"
            "clarification_id: " clarification-id "\n"
            "created_at: 2026-12-05T15:30:00Z\n\n"
            "continue\n"))
      (let [routed-request (agent-runner/pending-request root)]
        (is (= routed-id (:id routed-request)))
        (write-delivered-request! root routed-request pane 1000))

      (is (= reply-id (:id (agent-runner/pending-request root)))
          "a confirmed routed delivery is retained but no longer selected")
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                    (str routed-id ".request")))
          "delivery eligibility is separate from pending-request retention")

      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (str/includes? (sent-buffer calls) (str "[phone " reply-id "]")))
        (is (not (str/includes? (sent-buffer calls)
                                (str "[system " routed-id "]")))))

      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (not-any? #(= "set-buffer" (first %)) calls)
            "repeated passes do not duplicate either delivery"))
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                    (str routed-id ".request")))
          "the routed request remains available for card lifecycle cleanup")
      (finally
        (fs/delete-tree root)))))

(deftest undelivered-routed-cards-precede-clarification-replies
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-routed-order."})
        pane "Ask Codex to do anything\n"
        routed-id "req-promote-task-routed-order"
        reply-id "req-clarification-after-routed"]
    (try
      (pack-dashboard-request/create-routed-card!
       root routed-id "routed-order" "task-routed-order" "Routed card body\n")
      (pack-dashboard-request/create-request!
       root "continue\n" reply-id)

      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (str/includes? (sent-buffer calls)
                           (str "[system " routed-id "]")))
        (is (not (str/includes? (sent-buffer calls)
                                (str "[phone " reply-id "]")))))

      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (str/includes? (sent-buffer calls)
                           (str "[phone " reply-id "]")))
        (is (not (str/includes? (sent-buffer calls)
                                (str "[system " routed-id "]")))))

      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (not-any? #(= "set-buffer" (first %)) calls)
            "neither confirmed delivery is submitted twice"))
      (is (agent-runner/delivery-confirmed?
           (agent-runner/delivery-state root routed-id)))
      (is (agent-runner/delivery-confirmed?
           (agent-runner/delivery-state root reply-id)))
      (finally
        (fs/delete-tree root)))))

(deftest interrupted-routed-card-delivery-remains-retryable
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-routed-retry."})
        pane "Ask Codex to do anything\n"
        routed-id "req-promote-task-routed-retry"]
    (try
      (pack-dashboard-request/create-routed-card!
       root routed-id "routed-retry" "task-routed-retry" "Routed card body\n")
      (agent-runner/write-delivery-state!
       root routed-id
       {:request-id routed-id
        :request-lifecycle "delivered"
        :delivery-submit-intent-at (System/currentTimeMillis)})
      (is (not (agent-runner/delivery-confirmed?
                (agent-runner/delivery-state root routed-id))))
      (is (= routed-id (:id (agent-runner/pending-request root))))

      (let [{:keys [calls out]} (run-runner-tick! root pane)]
        (is (str/includes? out "retrying unconfirmed routed delivery"))
        (is (str/includes? (sent-buffer calls)
                           (str "[system " routed-id "]")))
        (is (agent-runner/delivery-confirmed?
             (agent-runner/delivery-state root routed-id))))
      (finally
        (fs/delete-tree root)))))

(deftest routed-card-completion-matches-task-and-fails-closed
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-legacy."})]
    (try
      (write-file
       (fs/path root ".swarmforge/dashboard/requests/pending"
                "req-promote-task-legacy.request")
       (str "id: req-promote-task-legacy\n"
            "status: pending\n"
            "event_source: operator\n"
            "event_kind: operator-request\n"
            "reply_policy: required\n"
            "created_at: 2026-12-04T20:00:00Z\n\n"
            "New routed card: legacy-card\n"
            "Task ID: task-legacy\n\n"
            "Legacy routed body\n"))
      (pack-dashboard-request/create-request!
       root "Unrelated operator conversation" "req-unrelated")
      (let [legacy (agent-runner/parse-request
                    (fs/path root ".swarmforge/dashboard/requests/pending"
                             "req-promote-task-legacy.request"))]
        (is (= :routed-card
               (agent-runner/request-delivery-kind root legacy)))
        (is (= "task-legacy" (:task_id legacy)))
        (is (= :legacy-routed-card
               (:kind
                (pack-dashboard-request/complete-routed-card-request!
                 root "task-legacy")))))
      (is (fs/regular-file?
           (fs/path root ".swarmforge/dashboard/requests/done"
                    "req-promote-task-legacy.request")))
      (is (fs/regular-file?
           (fs/path root ".swarmforge/dashboard/requests/pending"
                    "req-unrelated.request")))

      (write-file
       (fs/path root ".swarmforge/dashboard/requests/pending"
                "req-promote-task-mixed.request")
       (str "id: req-promote-task-mixed\n"
            "status: pending\n"
            "event_source: stage-job\n"
            "event_kind: routed-card\n"
            "reply_policy: none\n"
            "task_id: task-mixed\n"
            "card_id: task-mixed\n"
            "created_at: 2026-12-04T20:00:00Z\n\n"
            "New routed card: mixed-card\n"
            "Task ID: task-mixed\n\n"
            "Mixed event body\n"))
      (let [mixed (agent-runner/parse-request
                   (fs/path root ".swarmforge/dashboard/requests/pending"
                            "req-promote-task-mixed.request"))]
        (is (= :invalid-event (:event-type mixed)))
        (is (= :invalid-event
               (agent-runner/request-delivery-kind root mixed)))
        (is (nil? (pack-dashboard-request/complete-routed-card-request!
                   root "task-mixed")))
        (is (fs/regular-file?
             (fs/path root ".swarmforge/dashboard/requests/pending"
                      "req-promote-task-mixed.request"))))
      (finally
        (fs/delete-tree root)))))

(deftest concurrent-routed-card-completion-does-not-close-another-card
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-concurrent."})]
    (try
      (pack-dashboard-request/create-routed-card!
       root "req-promote-task-a" "card-a" "task-a" "Card A\n")
      (pack-dashboard-request/create-routed-card!
       root "req-promote-task-b" "card-b" "task-b" "Card B\n")
      (let [results (mapv deref
                          [(future
                             (pack-dashboard-request/complete-routed-card-request!
                              root "task-a"))
                           (future
                             (pack-dashboard-request/complete-routed-card-request!
                              root "task-a"))])]
        (is (every? #(= "req-promote-task-a" (:id %)) results)))
      (is (fs/regular-file?
           (fs/path root ".swarmforge/dashboard/requests/done"
                    "req-promote-task-a.request")))
      (is (fs/regular-file?
           (fs/path root ".swarmforge/dashboard/requests/pending"
                    "req-promote-task-b.request")))
      (is (= "req-promote-task-b"
             (:id (agent-runner/pending-request root))))
      (finally
        (fs/delete-tree root)))))

(deftest ordinary-operator-requests-remain-typed-and-require-separate-answers
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-operator."})
        pane "Ask Codex to do anything\n"
        answer (fs/path root "tmp" "answer.txt")]
    (try
      (pack-dashboard-request/create-request! root "First request" "req-first")
      (pack-dashboard-request/create-request! root "Second request" "req-second")
      (is (= ["req-first" "req-second"]
             (mapv :id (map #(agent-runner/parse-request %)
                            (agent-runner/request-files root)))))
      (is (every? #(and (= :operator-request (:event-type %))
                        (= "required" (:reply-policy %)))
                  (map agent-runner/parse-request
                       (agent-runner/request-files root))))
      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (str/includes? (sent-buffer calls) "[phone req-first]"))
        (is (str/includes? (sent-buffer calls) "answer req-first")))
      (write-file answer "First done.\n")
      (pack-dashboard-request/answer-pending!
       root "req-first" answer nil true nil true)
      (let [{:keys [calls]} (run-runner-tick! root pane)]
        (is (str/includes? (sent-buffer calls) "[phone req-second]"))
        (is (str/includes? (sent-buffer calls) "answer req-second")))
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                    "req-second.request")))
      (write-file answer "Second done.\n")
      (pack-dashboard-request/answer-pending!
       root "req-second" answer nil true nil true)
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "done"
                    "req-second.request")))
      (finally
        (fs/delete-tree root)))))

(deftest invalid-typed-events-fail-closed-without-delivery
  (doseq [[case-name id request]
          [["malformed"
            "req-malformed"
            {:event-source "stage-job"
             :event-kind "stage-completion"
             :reply-policy ""}]
           ["mixed"
            "req-mixed"
            {:event-source "stage-job"
             :event-kind "operator-request"
             :reply-policy "required"}]
           ["forged"
            "req-stage-job-code-forged"
            {:event-source "stage-job"
             :event-kind "stage-completion"
             :reply-policy "none"}]]]
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-invalid-event."})
          pane "Ask Codex to do anything\n"]
      (try
        (write-request-record!
         root
         {:id id
          :body (if (= case-name "forged")
                  "Work complete for stage job stage-job-code-forged"
                  "Untrusted event-like chat")
          :event-source (:event-source request)
          :event-kind (:event-kind request)
          :reply-policy (:reply-policy request)})
        (let [{:keys [out calls]} (run-runner-tick! root pane)]
          (is (empty? calls))
          (is (str/includes? out "refusing invalid typed request event"))
          (is (fs/regular-file?
               (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                        (str id ".request")))
              "the refused event is retained for diagnosis"))
        (finally
          (fs/delete-tree root))))))

(deftest duplicate-stage-events-are-idempotent
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-duplicate-event."})
        job-id "stage-job-code-duplicate-event"]
    (try
      (write-stage-job! root {:id job-id :card-id "card-duplicate"})
      (finish-stage-job! root job-id "succeeded")
      (let [first-id (create-stage-wake! root job-id)
            second-id (create-stage-wake! root job-id)]
        (is (= first-id second-id))
        (is (= 1
               (count
                (filter #(str/ends-with? (fs/file-name %) ".request")
                        (fs/list-dir
                         (fs/path root ".swarmforge" "dashboard"
                                  "requests" "pending")))))))
      (finally
        (fs/delete-tree root)))))

(deftest interrupted-stage-event-intent-is-confirmed-from-the-transcript
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-intent."})
        job-id "stage-job-code-intent-event"]
    (try
      (write-stage-job! root {:id job-id :card-id "card-intent"})
      (finish-stage-job! root job-id "succeeded")
      (let [wake-id (create-stage-wake! root job-id)
            pane (str "[system " wake-id "] Work complete for stage job "
                      job-id ".\n")
            _ (agent-runner/write-delivery-state!
               root wake-id
               {:request-id wake-id
                :request-lifecycle "delivered"
                :delivery-submit-intent-at (System/currentTimeMillis)})
            {:keys [out calls]} (run-runner-tick! root pane)]
        (is (not (sent-buffer calls))
            "visible transcript text confirms delivery without repasting")
        (is (str/includes? out "confirmed interrupted stage event delivery"))
        (is (fs/regular-file?
             (fs/path root ".swarmforge" "dashboard" "requests" "done"
                      (str wake-id ".request")))))
      (finally
        (fs/delete-tree root)))))

(deftest invalid-stage-state-does-not-park-indefinitely
  (doseq [[case-name job-options]
          [["reused"
            {:process-start-identity "not-the-original-process"}]
           ["stale"
            {:heartbeat-age-ms 60000}]
           ["missing"
            {:pid 999999999
             :process-start-identity "missing-process"}]]]
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-invalid."})
          pane "Ask Codex to do anything\n"
          job-id (str "stage-job-code-invalid-" case-name)
          request-id (str "req-invalid-" case-name)
          card-id (str "card-invalid-" case-name)]
      (try
        (let [request (write-pending-request! root request-id card-id)]
          (write-stage-job!
           root
           (merge {:id job-id :card-id card-id} job-options))
          (write-delivered-request! root request pane 1000)
          (let [{:keys [out calls]} (run-runner-tick! root pane)]
            (is (empty? calls))
            (is (str/includes? out "continuation nudges blocked"))
            (is (= "blocked-stage"
                   (:request-lifecycle
                    (agent-runner/delivery-state root request-id))))
            (is (= request-id
                   (:id (agent-runner/pending-request root))))
            (is (not (fs/exists?
                      (agent-runner/stage-request-association-file
                       root job-id))))))
        (finally
          (fs/delete-tree root))))))

(deftest request-scans-tolerate-pending-to-done-moves
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-scan-move."})
        pane "Ask Codex to do anything\n"
        pending-dir (fs/path root ".swarmforge" "dashboard" "requests" "pending")
        done-dir (fs/path root ".swarmforge" "dashboard" "requests" "done")
        old-id "req-promote-task-before-move"
        next-id "req-promote-task-after-move"]
    (try
      (pack-dashboard-request/create-routed-card!
       root old-id "before-move" "task-before-move" "Old card\n")
      (let [snapshot (agent-runner/request-files root)
            pending (fs/path pending-dir (str old-id ".request"))
            done (fs/path done-dir (str old-id ".request"))]
        (fs/create-dirs done-dir)
        (fs/move pending done)
        (with-redefs [agent-runner/request-files (constantly snapshot)]
          (is (= [] (agent-runner/all-pending-requests root)))
          (is (nil? (agent-runner/pending-request root)))
          (let [{:keys [calls]} (run-runner-tick! root pane)]
            (is (empty? calls)
                "a moved request is not delivered from the stale pending path")))
        (let [records (keep agent-runner/parse-request
                            (agent-runner/request-record-files root))]
          (is (= 1 (count (filter #(= old-id (:id %)) records)))
              "the next scan reads the request once from done"))

        (pack-dashboard-request/create-routed-card!
         root next-id "after-move" "task-after-move" "Next card\n")
        (let [{:keys [calls]} (run-runner-tick! root pane)]
          (is (str/includes? (sent-buffer calls)
                             (str "[system " next-id "]")))
          (is (not (str/includes? (sent-buffer calls)
                                  (str "[system " old-id "]"))))))
      (finally
        (fs/delete-tree root)))))

(deftest request-scans-skip-removed-files-and-keep-malformed-files-visible
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-scan-remove."})
        pending-dir (fs/path root ".swarmforge" "dashboard" "requests" "pending")]
    (try
      (pack-dashboard-request/create-routed-card!
       root "req-promote-task-removed" "removed" "task-removed" "Removed\n")
      (let [snapshot (agent-runner/request-files root)]
        (fs/delete (first snapshot))
        (with-redefs [agent-runner/request-files (constantly snapshot)]
          (is (= [] (agent-runner/all-pending-requests root))
              "a file removed after enumeration is skipped")))

      (let [malformed (fs/path pending-dir "req-malformed-persistent.request")]
        (write-file malformed
                    (str "id: req-malformed-persistent\n"
                         "status: pending\n"
                         "event_source: operator\n"
                         "event_kind: routed-card\n"
                         "reply_policy: required\n\n"
                         "Malformed mixed event.\n"))
        (let [request (first (agent-runner/all-pending-requests root))]
          (is (= "req-malformed-persistent" (:id request)))
          (is (= :invalid-event (:event-type request)))
          (is (= :invalid-event
                 (agent-runner/request-delivery-kind root request))
              "the malformed record remains visible instead of becoming a move")))
      (finally
        (fs/delete-tree root)))))

(deftest clarification-state-survives-a-mid-scan-directory-move
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-clar-move."})
        pending-dir (fs/path root ".swarmforge" "dashboard" "requests" "pending")
        done-dir (fs/path root ".swarmforge" "dashboard" "requests" "done")
        id "clar-moved-during-scan"
        pending (fs/path pending-dir (str id ".request"))
        done (fs/path done-dir (str id ".request"))
        original agent-runner/request-files-in]
    (try
      (write-file
       pending
       (str "id: " id "\n"
            "status: open\n"
            "author: project-agent\n"
            "direction: project-agent\n"
            "kind: clarification\n"
            "clarification_id: " id "\n"
            "attention_state: unseen\n\n"
            "May I continue?\n"))
      (fs/create-dirs done-dir)
      (with-redefs
        [agent-runner/request-files-in
         (fn [dir]
           (let [paths (original dir)]
             (when (= (str dir) (str pending-dir))
               (fs/move pending done))
             paths))]
        (is (= {:lifecycle :open :ids [id]}
               (agent-runner/clarification-state root))
            "the done copy is read and the stale pending path is skipped"))
      (finally
        (fs/delete-tree root)))))

(deftest unsafe-and-unreadable-request-records-still-fail-closed
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-scan-unsafe."})
        pending-dir (fs/path root ".swarmforge" "dashboard" "requests" "pending")
        target (fs/path root "outside.request")]
    (try
      (write-file target "id: symlink-request\nstatus: pending\n\nBad\n")
      (fs/create-dirs pending-dir)
      (fs/create-sym-link (fs/path pending-dir "req-symlink.request") target)
      (let [error (try
                    (agent-runner/all-pending-requests root)
                    nil
                    (catch clojure.lang.ExceptionInfo error error))]
        (is (some? error))
        (is (= :unsafe-request-record (:reason (ex-data error))))
        (is (= {:lifecycle :invalid :reason "unsafe-record"}
               (agent-runner/clarification-state root))))
      (fs/delete (fs/path pending-dir "req-symlink.request"))

      (fs/create-dirs (fs/path pending-dir "req-directory.request"))
      (is (thrown? clojure.lang.ExceptionInfo
                   (agent-runner/all-pending-requests root)))
      (fs/delete (fs/path pending-dir "req-directory.request"))

      (let [unreadable (fs/path pending-dir "req-unreadable.request")]
        (write-file unreadable
                    "id: req-unreadable\nstatus: pending\n\nUnreadable\n")
        (fs/set-posix-file-permissions unreadable "---------")
        (try
          (let [error (try
                        (agent-runner/all-pending-requests root)
                        nil
                        (catch Exception error error))]
            (is (some? error)
                "non-move I/O failures remain visible")
            (is (not= :unsafe-request-record
                      (:reason (ex-data error)))))
          (finally
            (fs/set-posix-file-permissions unreadable "rw-------"))))
      (finally
        (fs/delete-tree root)))))

(deftest card-completion-promotion-race-does-not-stop-the-next-delivery
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-promote-race."})
        pane "Ask Codex to do anything\n"
        old-id "req-promote-task-completing"
        next-id "req-promote-task-promoted"]
    (try
      (pack-dashboard-request/create-routed-card!
       root old-id "completing" "task-completing" "Completing card\n")
      (let [snapshot (agent-runner/request-files root)]
        (is (= old-id (:id (pack-dashboard-request/complete-routed-card-request!
                            root "task-completing"))))
        (pack-dashboard-request/create-routed-card!
         root next-id "promoted" "task-promoted" "Promoted card\n")
        (with-redefs [agent-runner/request-files (constantly snapshot)]
          (let [{:keys [calls]} (run-runner-tick! root pane)]
            (is (empty? calls)
                "the scan observes completion without crashing or repasting")))
        (let [{:keys [calls]} (run-runner-tick! root pane)]
          (is (str/includes? (sent-buffer calls)
                             (str "[system " next-id "]")))))
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "done"
                    (str old-id ".request"))))
      (is (fs/regular-file?
           (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                    (str next-id ".request"))))
      (finally
        (fs/delete-tree root)))))

(deftest ordinary-pending-requests-keep-fifo-order
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-runner-fifo."})]
    (try
      (write-pending-request! root "req-a" "card-a")
      (write-pending-request! root "req-b" "card-b")
      (is (= ["req-a" "req-b"]
             (mapv :id (agent-runner/pending-requests root))))
      (is (= "req-a" (:id (agent-runner/pending-request root))))
      (finally
        (fs/delete-tree root)))))

(def repo-root (fs/cwd))

(defn recovery-project []
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-agent-recovery."})
        project (fs/path forge "projects" "agent")]
    (write-file (fs/path project ".swarmforge" "single-agent") "agent\n")
    {:forge forge :project project}))

(defn fake-agent-script! [project body]
  (let [script (fs/path project ".swarmforge" "fake-agent.sh")]
    (write-file script (str "#!/bin/sh\nset -u\n" body))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    script))

(defn recovery-run-once! [project script extra-env]
  (let [config
        {:max-restarts
         (parse-long (get extra-env "SWARMFORGE_AGENT_RECOVERY_LIMIT" "5"))
         :base-backoff-ms
         (parse-long (get extra-env "SWARMFORGE_AGENT_RECOVERY_BASE_MS" "20"))
         :max-backoff-ms
         (parse-long (get extra-env "SWARMFORGE_AGENT_RECOVERY_MAX_MS" "40"))
         :stable-ms
         (parse-long (get extra-env "SWARMFORGE_AGENT_RECOVERY_STABLE_MS"
                          "300000"))
         :poll-ms
         (parse-long (get extra-env "SWARMFORGE_AGENT_RECOVERY_POLL_MS" "10"))}
        output
        (binding [*file* (str (fs/path repo-root "swarmforge" "scripts"
                                          "agent-runner.bb"))
                  agent-runner/*recovery-config* config]
          (with-out-str
            (agent-runner/run-once!
             project (str "bash " script)
             {:interval 1
              :idle-nudge-seconds 300
              :nudge-cooldown-seconds 900})))]
    {:exit 0 :out output :err ""}))

(defn wait-until [predicate timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (predicate) true
        (>= (System/currentTimeMillis) deadline) false
        :else
        (do
          (Thread/sleep 25)
          (recur))))))

(defn read-recovery-state [project]
  (let [file (fs/path project ".swarmforge" "agent-recovery.edn")]
    (when (fs/regular-file? file)
      (edn/read-string (slurp (str file))))))

(defn launch-pids [project]
  (let [file (fs/path project ".swarmforge" "launches.log")]
    (if (fs/regular-file? file)
      (->> (str/split-lines (slurp (str file)))
           (remove str/blank?)
           (mapv parse-long))
      [])))

(defn kill-agent-process! [project]
  (let [pid (last (launch-pids project))]
    (is (some? pid))
    (is (zero? (:exit (sh/sh "kill" "-TERM" (str pid))))))
  (is (wait-until
       #(fs/regular-file? (fs/path project ".swarmforge" "agent-exit.edn"))
       3000)))

(defn stop-recovery-project! [project]
  (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts" "agent-runner.bb"))
         "--root" (str project) "--stop")
  (sh/sh "tmux" "-S" (str (fs/path project ".swarmforge" "agent-tmux.sock"))
         "kill-server"))

(def read-and-loop-agent
  (str "mkdir -p .swarmforge\n"
       "printf '%s\\n' \"$$\" >> .swarmforge/launches.log\n"
       "printf '<<AGENT READY>>\\n'\n"
       "while IFS= read -r line; do\n"
       "  printf '%s\\n' \"$line\" >> .swarmforge/agent-input.log\n"
       "  printf '<<AGENT READY>>\\n'\n"
       "done\n"))

(deftest recovery-preserves-pending-and-in-flight-deliveries
  (let [{:keys [forge project]} (recovery-project)
        script (fake-agent-script! project read-and-loop-agent)
        sentinel (fs/path project "project-state.txt")
        input-log (fs/path project ".swarmforge" "agent-input.log")
        in-flight "req-promote-task-recovery-inflight"
        queued "req-promote-task-recovery-queued"]
    (try
      (write-file sentinel "same project state\n")
      (pack-dashboard-request/create-routed-card!
       project in-flight "recovery-inflight" "task-recovery-inflight"
       "In-flight recovery fixture\n")
      (let [first-run (recovery-run-once! project script {})]
        (is (zero? (:exit first-run)) (:err first-run))
        (is (wait-until
             #(and (fs/regular-file? input-log)
                   (str/includes? (slurp (str input-log))
                                  (str "[system " in-flight "]")))
             3000)))
      (is (agent-runner/delivery-confirmed?
           (agent-runner/delivery-state project in-flight)))
      (is (= 1 (count (launch-pids project))))
      (let [initial-pid (last (launch-pids project))]
        (pack-dashboard-request/create-routed-card!
         project queued "recovery-queued" "task-recovery-queued"
         "Queued recovery fixture\n")
        (kill-agent-process! project)
        (let [recovered (recovery-run-once! project script {})]
          (is (zero? (:exit recovered)) (:err recovered)))
        (is (wait-until
             #(and (fs/regular-file? input-log)
                   (str/includes? (slurp (str input-log))
                                  (str "[system " queued "]")))
             3000))
        (is (= 2 (count (launch-pids project))))
        (is (not= initial-pid (last (launch-pids project))))
        (is (= "same project state\n" (slurp (str sentinel))))
        (is (= :supervising (:state (read-recovery-state project))))
        (is (= in-flight (:id (first
                               (filter #(= in-flight (:id %))
                                       (map agent-runner/parse-request
                                            (agent-runner/request-files project)))))))
        (is (agent-runner/delivery-confirmed?
             (agent-runner/delivery-state project queued)))
        (is (agent-runner/session? project))
        (is (agent-runner/ready? project))
        (is (:delivery-submitted-at
             (agent-runner/delivery-state project in-flight))
            "the in-flight delivery state survives recovery"))
      (let [before (slurp (str input-log))
            repeated (recovery-run-once! project script {})]
        (is (zero? (:exit repeated)) (:err repeated))
        (is (= before (slurp (str input-log)))
            "recovery and later passes do not redeliver either request")
        (testing "each request identity appears exactly once in the agent input"
          (is (= 1 (count (re-seq
                           (re-pattern (str "(?m)^\\[system "
                                            (java.util.regex.Pattern/quote in-flight)
                                            "\\]"))
                           (slurp (str input-log))))))
          (is (= 1 (count (re-seq
                           (re-pattern (str "(?m)^\\[system "
                                            (java.util.regex.Pattern/quote queued)
                                            "\\]"))
                           (slurp (str input-log))))))))
      (finally
        (stop-recovery-project! project)
        (fs/delete-tree forge)))))

(deftest recovery-backoff-is-capped-and-exhaustion-is-machine-readable
  (let [{:keys [forge project]} (recovery-project)
        secret "AGENT_TRANSCRIPT_SECRET_DO_NOT_COPY"
        script (fake-agent-script! project
                                   (str "printf '%s\\n' " secret "\n"
                                        "printf '%s\\n' \"$$\" >> .swarmforge/launches.log\n"
                                        "printf '<<AGENT READY>>\\n'\n"
                                        "while :; do sleep 1; done\n"))
        open-file (fs/path forge ".swarmforge" "open-projects")
        fake-dashboard-script
        (fs/path forge "swarmforge" "scripts" "pack_web.bb")
        _ (write-file fake-dashboard-script
                      "#!/usr/bin/env bb\n(Thread/sleep 60000)\n")
        dashboard (bp/process {:out :string :err :string}
                              "bb" (str fake-dashboard-script)
                              "--serve" (str project))]
    (write-file open-file "other\nagent\n")
    (write-file (fs/path project ".swarmforge/pack_web.pid")
                (str (.pid (:proc dashboard)) "\n"))
    (write-file (fs/path project ".swarmforge/dashboard-url")
                "http://127.0.0.1:1\n")
    (try
      (is (zero? (:exit (recovery-run-once!
                         project script
                         {"SWARMFORGE_AGENT_RECOVERY_LIMIT" "2"}))))
      (kill-agent-process! project)
      (is (zero? (:exit (recovery-run-once!
                         project script
                         {"SWARMFORGE_AGENT_RECOVERY_LIMIT" "2"}))))
      (is (= 1 (:attempts (read-recovery-state project))))
      (is (= 20 (:backoff-ms (read-recovery-state project))))
      (kill-agent-process! project)
      (is (zero? (:exit (recovery-run-once!
                         project script
                         {"SWARMFORGE_AGENT_RECOVERY_LIMIT" "2"}))))
      (is (= 2 (:attempts (read-recovery-state project))))
      (is (= 40 (:backoff-ms (read-recovery-state project))))
      (kill-agent-process! project)
      (let [exhausted (recovery-run-once!
                       project script
                       {"SWARMFORGE_AGENT_RECOVERY_LIMIT" "2"})
            state (read-recovery-state project)]
        (is (zero? (:exit exhausted)) (:err exhausted))
        (is (= :exhausted (:state state)))
        (is (= :restart-limit (:reason state)))
        (is (= 2 (:attempts state)))
        (is (= 2 (:max-restarts state)))
        (is (= :nonzero-exit (get-in state [:last-exit :cause])))
        (is (integer? (get-in state [:last-exit :exit-status])))
        (is (integer? (get-in state [:last-exit :process-pid])))
        (is (= ["other"] (str/split-lines (slurp (str open-file)))))
        (is (not (agent-runner/session? project)))
        (is (not (fs/exists?
                  (fs/path project ".swarmforge" "agent-ready.edn"))))
        (is (wait-until #(not (.isAlive (:proc dashboard))) 3000))
        (doseq [file ["agent-recovery.edn"
                      "agent-exit.edn"
                      "agent-process.edn"]]
          (let [path (fs/path project ".swarmforge" file)]
            (is (fs/regular-file? path))
            (is (not (str/includes? (slurp (str path)) secret))
                (str file " copied agent transcript text"))))
        (is (not (str/includes? (str (:out exhausted) (:err exhausted))
                                secret))))
      (finally
        (when (.isAlive (:proc dashboard))
          (.destroyForcibly (:proc dashboard)))
        (stop-recovery-project! project)
        (fs/delete-tree forge)))))

(deftest close-during-recovery-backoff-never-respawns-the-agent
  (let [{:keys [forge project]} (recovery-project)
        script (fake-agent-script! project
                                   (str "printf '%s\\n' \"$$\" >> .swarmforge/launches.log\n"
                                        "printf '<<AGENT READY>>\\n'\n"
                                        "while :; do sleep 1; done\n"))
        runner (bp/process
                {:dir (str project) :out :string :err :string}
                "env"
                "SWARMFORGE_AGENT_RECOVERY_BASE_MS=3000"
                "SWARMFORGE_AGENT_RECOVERY_MAX_MS=3000"
                "SWARMFORGE_AGENT_RECOVERY_POLL_MS=20"
                "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                    "agent-runner.bb"))
                "--root" (str project)
                "--no-serve" "--interval" "1"
                "--agent-command" (str "bash " script))]
    (try
      (is (wait-until
           #(and (= 1 (count (launch-pids project)))
                 (= :supervising (:state (read-recovery-state project)))
                 (fs/regular-file?
                  (fs/path project ".swarmforge" "agent-ready.edn")))
           5000))
      (kill-agent-process! project)
      (is (wait-until
           #(= :backoff (:state (read-recovery-state project)))
           5000))
      (let [stopped
            (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                      "agent-runner.bb"))
                   "--root" (str project) "--stop")]
        (is (zero? (:exit stopped)) (:err stopped)))
      (is (wait-until #(not (.isAlive (:proc runner))) 3000))
      (Thread/sleep 3300)
      (is (= 1 (count (launch-pids project)))
          "the supervisor was stopped before its scheduled restart")
      (is (not (agent-runner/session? project)))
      (is (fs/regular-file?
           (fs/path project ".swarmforge" "agent-supervision.stop")))
      (finally
        (when (.isAlive (:proc runner))
          (.destroyForcibly (:proc runner)))
        (stop-recovery-project! project)
        (fs/delete-tree forge)))))

(deftest login-required-is-held-after-the-agent-process-exits
  (let [{:keys [forge project]} (recovery-project)
        script (fake-agent-script! project
                                   (str "printf '%s\\n' \"$$\" >> .swarmforge/launches.log\n"
                                        "printf '❯ Try \"fix the test\"\\n'\n"
                                        "printf '  Not logged in · run /login\\n'\n"
                                        "while :; do sleep 1; done\n"))]
    (try
      (let [first-run (recovery-run-once! project script {})]
        (is (zero? (:exit first-run)) (:err first-run))
        (is (= :held-login-required
               (:state (read-recovery-state project))))
        (is (fs/regular-file? (agent-runner/login-required-file project)))
        (is (= 1 (count (launch-pids project))))
        (kill-agent-process! project)
        (let [held (recovery-run-once! project script {})
              state (read-recovery-state project)]
          (is (zero? (:exit held)) (:err held))
          (is (str/includes? (:out held)
                             "work requests are held until Claude login completes"))
          (is (= :held-login-required (:state state)))
          (is (nil? (:backoff-ms state)))
          (is (= 1 (count (launch-pids project)))
              "exit while logged out does not enter the crash/restart loop")))
      (finally
        (stop-recovery-project! project)
        (fs/delete-tree forge)))))

(deftest foreground-launcher-inherits-the-tmux-terminal-and-keeps-the-pane
  ;; The pre-fix launcher ran the child in the background with stdin reopened
  ;; from /dev/tty. `tty` reports that special path in the old shape and the
  ;; probe exits 101, matching Codex's crossterm failure. An inherited
  ;; foreground terminal reports its concrete pty instead.
  (let [{:keys [forge project]} (recovery-project)
        state-dir (fs/path project ".swarmforge")
        socket (fs/path state-dir "foreground-probe.sock")
        env-loader (fs/path state-dir "foreground-env-loader.sh")
        launcher (fs/path repo-root "swarmforge" "scripts"
                          "agent-session-launcher.sh")
        script (fake-agent-script!
                project
                (str "terminal=\"$(tty)\"\n"
                     "printf '%s\\n' \"$terminal\" > .swarmforge/probe-terminal\n"
                     "printf '%s\\n' \"$$\" > .swarmforge/probe-pid\n"
                     "if [ \"$terminal\" = \"/dev/tty\" ]; then\n"
                     "  printf 'crossterm reader source not set\\n' >&2\n"
                     "  exit 101\n"
                     "fi\n"
                     "printf '<<AGENT READY>>\\n'\n"
                     "while IFS= read -r line; do\n"
                     "  printf '<<AGENT READY>>\\n'\n"
                     "done\n"))
        generation "foreground-generation"
        terminal-file (fs/path state-dir "probe-terminal")
        child-pid-file (fs/path state-dir "probe-pid")
        process-file (fs/path state-dir "agent-process.edn")
        exit-file (fs/path state-dir "agent-exit.edn")
        _ (write-file env-loader
                      (str "#!/usr/bin/env bash\n"
                           "set -euo pipefail\n"
                           "exec bash -c \"$1\"\n"))
        start-command
        (str "export TERM=xterm-256color; exec bash "
             (agent-runner/sq (str launcher)) " "
             (agent-runner/sq (str env-loader)) " "
             (agent-runner/sq (str "bash " script)) " "
             (agent-runner/sq generation) " "
             (agent-runner/sq (str state-dir)))
        started (sh/sh "tmux" "-S" (str socket)
                       "new-session" "-d" "-s" "foreground-probe"
                       "-c" (str project) start-command)]
    (try
      (is (zero? (:exit started)) (:err started))
      (is (wait-until
           #(every? fs/regular-file?
                    [terminal-file child-pid-file process-file])
           3000))
      (let [terminal (str/trim (slurp (str terminal-file)))
            child-pid (parse-long (str/trim (slurp (str child-pid-file))))
            process (edn/read-string (slurp (str process-file)))]
        (is (str/starts-with? terminal "/dev/"))
        (is (not= "/dev/tty" terminal)
            "the child received the pane's inherited terminal file")
        (is (= agent-runner/process-schema (:schema process)))
        (is (= generation (:generation process)))
        (is (= child-pid (:pid process)))
        (is (= (stage-jobs/process-start-identity child-pid)
               (:start_identity process)))
        (is (= :running (:state process)))
        (is (str/includes?
             (:out (sh/sh "tmux" "-S" (str socket)
                          "capture-pane" "-p" "-t" "foreground-probe:0.0"))
             "<<AGENT READY>>"))
        (is (zero? (:exit (sh/sh "kill" "-TERM" (str child-pid)))))
        (is (wait-until #(fs/regular-file? exit-file) 3000))
        (let [exit (edn/read-string (slurp (str exit-file)))]
          (is (= agent-runner/exit-schema (:schema exit)))
          (is (= generation (:generation exit)))
          (is (= child-pid (:pid exit)))
          (is (integer? (:exit_status exit)))
          (is (not (zero? (:exit_status exit)))))
        (is (zero? (:exit
                    (sh/sh "tmux" "-S" (str socket)
                           "has-session" "-t" "foreground-probe")))
            "the persistent pane remains after the TUI child exits")
        (is (fs/regular-file? process-file)))
      (finally
        (sh/sh "tmux" "-S" (str socket) "kill-server")
        (fs/delete-tree forge)))))
