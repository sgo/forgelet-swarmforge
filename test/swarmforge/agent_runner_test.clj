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

(defn control-peer-fixture []
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-tmux-control-peer."})
        script (fs/path root "control-peer.bb")
        mode-file (fs/path root "mode")
        launch-log (fs/path root "launches.log")
        command-log (fs/path root "commands.log")]
    (write-file mode-file "normal\n")
    (write-file
     script
     (str "#!/usr/bin/env bb\n"
          "(require '[clojure.string :as str])\n"
          "(let [mode-file (first *command-line-args*)\n"
          "      launch-log (second *command-line-args*)\n"
          "      command-log (nth *command-line-args* 2)]\n"
          "  (spit launch-log (str (.pid (java.lang.ProcessHandle/current)) \"\\n\") :append true)\n"
          "  (if (= \"missing\" (str/trim (slurp mode-file)))\n"
          "    (do\n"
          "      (binding [*out* *err*] (println \"can't find session: swarmforge-agent\"))\n"
          "      (flush)\n"
          "      (System/exit 1))\n"
          "    (do\n"
          "      (println \"%session-changed $0 swarmforge-agent\")\n"
          "      (flush)\n"
          "      (loop [number 100]\n"
          "        (when-let [line (read-line)]\n"
          "          (spit command-log (str line \"\\n\") :append true)\n"
          "          (println (str \"%begin 1 \" number \" 1\"))\n"
          "          (cond\n"
          "            (str/starts-with? line \"\\\"fail\\\"\")\n"
          "            (do\n"
          "              (println \"expected command error\")\n"
          "              (println (str \"%error 1 \" number \" 1\")))\n"
          "\n"
          "            (str/starts-with? line \"\\\"drop\\\"\")\n"
          "            (do\n"
          "              (println \"before-drop\")\n"
          "              (println (str \"%end 1 \" number \" 1\"))\n"
          "              (flush)\n"
          "              (println \"%exit fixture-drop\")\n"
          "              (flush)\n"
          "              (System/exit 0))\n"
          "\n"
          "            (str/starts-with? line \"\\\"async\\\"\")\n"
          "            (do\n"
          "              (println \"before\")\n"
          "              (println \"%output %0 async pane bytes\")\n"
          "              (println \"after\")\n"
          "              (println (str \"%end 1 \" number \" 1\"))\n"
          "              (flush)\n"
          "              (println \"%message asynchronous-note\")\n"
          "              (println \"%layout-change @0 bbbb 80x24 0\"))\n"
          "\n"
          "            (str/starts-with? line \"\\\"echo-one\\\"\")\n"
          "            (do (println \"one\") (println (str \"%end 1 \" number \" 1\")))\n"
          "            (str/starts-with? line \"\\\"echo-two\\\"\")\n"
          "            (do (println \"two\") (println (str \"%end 1 \" number \" 1\")))\n"
          "            (str/starts-with? line \"\\\"echo-three\\\"\")\n"
          "            (do (println \"three\") (println (str \"%end 1 \" number \" 1\")))\n"
          "            (str/starts-with? line \"\\\"echo-four\\\"\")\n"
          "            (do (println \"four\") (println (str \"%end 1 \" number \" 1\")))\n"
          "            :else (println (str \"%end 1 \" number \" 1\")))\n"
          "          (flush)\n"
          "          (recur (inc number))))))))\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    {:root root :script script :mode-file mode-file
     :launch-log launch-log :command-log command-log}))

(defn peer-launch-count [fixture]
  (let [file (:launch-log fixture)]
    (if (fs/regular-file? file)
      (count (remove str/blank? (str/split-lines (slurp (str file)))))
      0)))

(defn peer-client [root]
  (get @agent-runner/control-clients (str (fs/absolutize root))))

(deftest persistent-control-mode-frames-commands-and-recovers-from-loss
  (let [{:keys [root script mode-file command-log] :as fixture}
        (control-peer-fixture)
        command (constantly
                 [script mode-file (:launch-log fixture) command-log])]
    (try
      (is (= "\"echo\" \"two words\\012\\044HOME \\042q\\042 \\134\""
             (agent-runner/control-command-line
              ["echo" "two words\n$HOME \"q\" \\"])))
      (binding [agent-runner/*tmux-control-command* command
                agent-runner/*tmux-control-connect-timeout-ms* 500
                agent-runner/*tmux-control-command-timeout-ms* 500
                agent-runner/*tmux-control-reconnect-base-ms* 20
                agent-runner/*tmux-control-reconnect-max-ms* 80]
        (let [client (agent-runner/connect-control-connection! root true)]
          (is client)
          (is (= :connected
                 (:state
                  (edn/read-string
                   (slurp (str (agent-runner/control-state-file root)))))))
          (testing "commands are serialized and asynchronous events are separate"
            (let [results
                  (mapv deref
                        [(future (agent-runner/control-command! client
                                                                ["echo-four"]))
                         (future (agent-runner/control-command! client
                                                                ["echo-three"]))
                         (future (agent-runner/control-command! client
                                                                ["echo-two"]))
                         (future (agent-runner/control-command! client
                                                                ["echo-one"]))])]
              (is (every? #(zero? (:exit %)) results))
              (is (= #{"one\n" "two\n" "three\n" "four\n"}
                     (set (map :out results)))))
            (let [result (agent-runner/control-command! client ["async"])]
              (is (zero? (:exit result)))
              (is (= "before\nafter\n" (:out result)))
              (is (wait-until
                   #(let [kinds (set (map :kind @(:events client)))]
                      (and (contains? kinds "output")
                           (contains? kinds "message")
                           (contains? kinds "layout-change")))
                   1000))))
          (testing "server command failures stay on the existing connection"
            (let [result (agent-runner/control-command! client ["fail"])]
              (is (= 1 (:exit result)))
              (is (= "expected command error\n" (:err result)))))
          (testing "connection loss is explicit and causes a new control client"
            (let [first-process (:process client)
                  dropped (agent-runner/control-command! client ["drop"])]
              (is (zero? (:exit dropped)))
              (is (wait-until
                   #(= :degraded @(:status (peer-client root))) 1000))
              (is (= :degraded
                     (:state
                      (edn/read-string
                       (slurp
                        (str (agent-runner/control-state-file root)))))))
              (is (wait-until #(not (.isAlive first-process)) 1000))
              (Thread/sleep 30)
              (let [reconnected (agent-runner/connect-control-connection! root)]
                (is reconnected)
                (is (not (identical? client reconnected)))
                (is (= 2 (peer-launch-count fixture))))))
          (testing "session replacement degrades until the replacement attaches"
            (write-file mode-file "missing\n")
            (let [missing (agent-runner/connect-control-connection! root true)]
              (is (nil? missing))
              (is (= :degraded
                     (:state
                      (edn/read-string
                       (slurp
                        (str (agent-runner/control-state-file root)))))))
              (is (= 3 (peer-launch-count fixture))))
            (write-file mode-file "normal\n")
            (let [replacement
                  (agent-runner/connect-control-connection! root true)]
              (is replacement)
              (is (= :connected @(:status replacement)))
              (is (zero? (:exit
                          (agent-runner/control-command!
                           replacement ["has-session" "-t" "swarmforge-agent"]))))
              (is (= 4 (peer-launch-count fixture)))))
          (testing "shutdown closes and reaps the tmux client"
            (let [client (peer-client root)
                  process (:process client)]
              (agent-runner/shutdown-control-connection! root)
              (is (not (.isAlive process)))
              (is (nil? (peer-client root)))))))
      (finally
        (agent-runner/shutdown-control-connection! root)
        (fs/delete-tree root)))))

(defn idle-tmux-fixture []
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-tmux-idle."})
        project (fs/path forge "projects" "agent")
        state-dir (fs/path project ".swarmforge")
        socket (fs/path state-dir "agent-tmux.sock")
        fake (fs/path state-dir "fake-shell-agent.sh")
        input-log (fs/path state-dir "fake-agent-input.log")
        child-pid-file (fs/path state-dir "fake-agent.pid")
        wrapper-dir (fs/path forge "bin")
        wrapper (fs/path wrapper-dir "tmux")
        launch-log (fs/path forge "tmux-launches.log")
        real-tmux (str (fs/which "tmux"))]
    (write-file (fs/path state-dir "single-agent") "agent\n")
    (write-file
     fake
     (str "#!/bin/sh\n"
          "printf '%s\\n' \"$$\" > "
          (agent-runner/sq (str child-pid-file)) "\n"
          "printf '<<AGENT READY>>\\n'\n"
          "while IFS= read -r line; do\n"
          "  printf '%s\\n' \"$line\" >> "
          (agent-runner/sq (str input-log)) "\n"
          "  case \"$line\" in\n"
          "    *req-promote-idle-response*)\n"
          "      mkdir -p .swarmforge/dashboard/requests/done\n"
          "      mv .swarmforge/dashboard/requests/pending/req-promote-idle-response.request "
          ".swarmforge/dashboard/requests/done/req-promote-idle-response.request\n"
          "      ;;\n"
          "  esac\n"
          "  printf '<<AGENT READY>>\\n'\n"
          "done\n"))
    (fs/set-posix-file-permissions fake "rwxr-xr-x")
    (write-file
     wrapper
     (str "#!/bin/sh\n"
          "printf '%s\\n' \"$$ $*\" >> " (agent-runner/sq (str launch-log)) "\n"
          "exec " (agent-runner/sq real-tmux) " \"$@\"\n"))
    (fs/set-posix-file-permissions wrapper "rwxr-xr-x")
    (fs/create-dirs state-dir)
    (is (zero? (:exit
                (sh/sh "tmux" "-S" (str socket)
                       "new-session" "-d" "-s" "swarmforge-agent"
                       "-x" "120" "-y" "40" "-c" (str project)
                       (str "bash " (agent-runner/sq (str fake)))))))
    {:forge forge :project project :socket socket :input-log input-log
     :child-pid-file child-pid-file :wrapper-dir wrapper-dir
     :launch-log launch-log :fake fake}))

(defn launch-count [file]
  (if (fs/regular-file? file)
    (count (remove str/blank? (str/split-lines (slurp (str file)))))
    0))

(defn start-fixture-runner [fixture & [agent-command]]
  (let [path (str (:wrapper-dir fixture) ":" (System/getenv "PATH"))]
    (bp/process
     {:dir (str (:project fixture))
      :out :string
      :err :string
      :env (assoc (into {} (System/getenv)) "PATH" path)}
     "bb" (str (fs/path repo-root "swarmforge" "scripts"
                       "agent-runner.bb"))
     "--root" (str (:project fixture))
     "--no-serve"
     "--interval" "1"
     "--idle-nudge-seconds" "1"
     "--nudge-cooldown-seconds" "60"
     "--agent-command" (or agent-command "unused"))))

(defn stop-fixture-runner! [fixture runner]
  (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                            "agent-runner.bb"))
         "--root" (str (:project fixture)) "--stop")
  (wait-until #(not (.isAlive (:proc runner))) 5000))

(defn fixture-controller-state [project]
  (let [file (fs/path project ".swarmforge" "agent-controller.edn")]
    (when (fs/regular-file? file)
      (try
        (edn/read-string (slurp (str file)))
        (catch Throwable _ nil)))))

(defn fixture-session? [fixture]
  (let [socket (str (:socket fixture))]
    (and (fs/exists? socket)
         (zero? (:exit (sh/sh "tmux" "-S" socket
                              "has-session" "-t" "swarmforge-agent"))))))

(defn fixture-resource-identities [fixture]
  (let [project (:project fixture)
        state (fixture-controller-state project)
        server-pid
        (when (fixture-session? fixture)
          (parse-long
           (str/trim
            (:out (sh/sh "tmux" "-S" (str (:socket fixture))
                         "display-message" "-p"
                         "-t" "swarmforge-agent" "#{pid}")))))
        pane-pid
        (when (fixture-session? fixture)
          (first
           (keep
            parse-long
            (str/split-lines
             (:out (sh/sh "tmux" "-S" (str (:socket fixture))
                          "list-panes" "-t" "swarmforge-agent"
                          "-F" "#{pane_pid}"))))))
        child-pid
        (when (fs/regular-file? (:child-pid-file fixture))
          (try
            (parse-long
             (str/trim (slurp (str (:child-pid-file fixture)))))
            (catch Throwable _ nil)))]
    (->> [(:tmux_pid state) server-pid pane-pid child-pid]
         (keep agent-runner/process-identity)
         (group-by :pid)
         (vals)
         (map first)
         (vec))))

(defn fixture-resources-absent? [fixture identities]
  (let [project (:project fixture)]
    (and (not (fixture-session? fixture))
         (not (fs/exists? (:socket fixture)))
         (not (fs/exists? (fs/path project ".swarmforge" "tmux-socket")))
         (not (fs/exists? (fs/path project ".swarmforge"
                                  "agent-controller.edn")))
         (not-any? agent-runner/identity-live? identities))))

(deftest real-tmux-idle-supervision-uses-one-control-client
  (let [{:keys [forge project socket input-log child-pid-file launch-log]
         :as fixture} (idle-tmux-fixture)
        runner (start-fixture-runner fixture)]
    (try
      (is (wait-until
           #(and (fs/regular-file?
                  (fs/path project ".swarmforge" "agent-controller.edn"))
                 (= :connected
                    (:state
                     (edn/read-string
                      (slurp (str (fs/path project ".swarmforge"
                                          "agent-controller.edn")))))))
           5000))
      (let [initial-launches (launch-count launch-log)]
        (is (= 1 initial-launches)
            "adopting a live session starts one long-lived control client")
        (Thread/sleep 2500)
        (is (= initial-launches (launch-count launch-log))
            "idle polling starts no additional tmux clients")
        (pack-dashboard-request/create-routed-card!
         project "req-promote-idle-response" "idle-response"
         "idle-response" "Complete the harmless response fixture.")
        (is (wait-until
             #(and (fs/regular-file?
                    (fs/path project ".swarmforge" "dashboard" "requests"
                             "done" "req-promote-idle-response.request"))
                   (fs/regular-file? input-log)
                   (str/includes? (slurp (str input-log))
                                  "req-promote-idle-response"))
             5000))
        ;; Confirm the fixture through an ordinary request: confirmed routed
        ;; cards are intentionally removed from continuation eligibility.
        (pack-dashboard-request/create-request!
         project "Exercise the harmless continuation fixture."
         "req-idle-continuation")
        (is (wait-until
             #(and (fs/regular-file? input-log)
                   (>= (count
                        (re-seq
                         #"\[phone req-idle-continuation\]"
                         (slurp (str input-log))))
                       2))
             6000))
        (is (= initial-launches (launch-count launch-log))
            "request delivery and continuation use the existing control client")
        (let [state (edn/read-string
                     (slurp (str (fs/path project ".swarmforge"
                                         "agent-controller.edn"))))
              control-pid (:tmux_pid state)
              control-identity
              (stage-jobs/process-start-identity control-pid)
              child-pid
              (parse-long (str/trim (slurp (str child-pid-file))))
              child-identity
              (stage-jobs/process-start-identity child-pid)
              server-pid
              (parse-long
               (str/trim
                (:out (sh/sh "tmux" "-S" (str socket)
                             "display-message" "-p"
                             "-t" "swarmforge-agent" "#{pid}"))))
              server-identity
              (stage-jobs/process-start-identity server-pid)]
          (is (true? (stop-fixture-runner! fixture runner)))
          (is (not (fs/exists? (fs/path project ".swarmforge"
                                         "agent-tmux.sock"))))
          (is (not (fs/exists? (fs/path project ".swarmforge"
                                         "agent-controller.edn"))))
          (is (not (fs/exists? (fs/path project ".swarmforge"
                                         "tmux-socket"))))
          (is (not (stage-jobs/process-matches? control-pid control-identity)))
          (is (not (stage-jobs/process-matches? child-pid child-identity)))
          (is (not (stage-jobs/process-matches? server-pid server-identity)))))
      (let [before-restart (launch-count launch-log)
            restarted (start-fixture-runner fixture)]
        (try
          (is (wait-until
               #(let [state-file
                      (fs/path project ".swarmforge" "agent-controller.edn")]
                  (and (fs/regular-file? state-file)
                       (= :connected
                          (:state
                           (edn/read-string (slurp (str state-file)))))
                       (fs/regular-file? child-pid-file)))
               5000))
          (let [restarted-launches (launch-count launch-log)]
            (is (> restarted-launches before-restart)
                "restart starts a replacement session and control client")
            (Thread/sleep 2200)
            (is (= restarted-launches (launch-count launch-log))
                "the replacement controller remains steady while idle"))
          (finally
            (stop-fixture-runner! fixture restarted)
            (when (.isAlive (:proc restarted))
              (bp/destroy-tree restarted)))))
      (finally
        (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                  "agent-runner.bb"))
               "--root" (str project) "--stop")
        (when (.isAlive (:proc runner))
          (bp/destroy-tree runner))
        (sh/sh "tmux" "-S" (str socket) "kill-server")
        (fs/delete-tree forge)))))

(deftest project-open-close-is-a-fully-owned-tmux-lifecycle
  (let [first (idle-tmux-fixture)
        second (idle-tmux-fixture)
        first-runner (start-fixture-runner first)
        second-runner (start-fixture-runner second)]
    (try
      (is (wait-until
           #(and (= :connected
                    (:state (fixture-controller-state (:project first))))
                 (= :connected
                    (:state (fixture-controller-state (:project second)))))
           5000))
      (let [first-identities (fixture-resource-identities first)
            second-identities (fixture-resource-identities second)
            second-state (fixture-controller-state (:project second))]
        (is (seq first-identities))
        (is (seq second-identities))
        (testing "stop-agent removes every resource for one project"
          (let [stopped
                (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                          "agent-runner.bb"))
                       "--root" (str (:project first)) "--stop-agent")]
            (is (zero? (:exit stopped)) (:err stopped)))
          (is (wait-until
               #(fixture-resources-absent? first first-identities)
               5000))
          (is (.isAlive (:proc first-runner))
              "the project relay remains available after stopping its agent")
          (is (= :connected
                 (:state (fixture-controller-state (:project second)))))
          (is (= (:connection_id second-state)
                 (:connection_id
                  (fixture-controller-state (:project second)))))
          (is (every? agent-runner/identity-live? second-identities))
          (is (fixture-session? second)))
        (is (true? (stop-fixture-runner! first first-runner)))
        (is (not (.isAlive (:proc first-runner))))
        (testing "restart creates fresh resources and leaves no prior process"
          (doseq [_ [1 2]]
            (let [runner (start-fixture-runner
                          first
                          (str "bash " (agent-runner/sq
                                       (str (:fake first)))))
                  identities (atom [])]
              (try
                (is (wait-until
                     #(and (= :connected
                              (:state
                               (fixture-controller-state (:project first))))
                           (fixture-session? first))
                     5000))
                (reset! identities (fixture-resource-identities first))
                (is (seq @identities))
                (finally
                  (stop-fixture-runner! first runner)
                  (when (.isAlive (:proc runner))
                    (bp/destroy-tree runner))))
             (is (wait-until
                  #(fixture-resources-absent? first @identities)
                  5000)))))
         (testing "the other project remains intact until its own close"
           (is (= :connected
                  (:state (fixture-controller-state (:project second)))))
           (is (every? agent-runner/identity-live? second-identities))
           (is (fixture-session? second))
           (is (true? (stop-fixture-runner! second second-runner)))
           (is (wait-until
                #(fixture-resources-absent? second second-identities)
                5000))))
      (finally
        (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                  "agent-runner.bb"))
               "--root" (str (:project first)) "--stop")
        (sh/sh "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                  "agent-runner.bb"))
               "--root" (str (:project second)) "--stop")
        (doseq [runner [first-runner second-runner]]
          (when (.isAlive (:proc runner))
            (bp/destroy-tree runner)))
        (sh/sh "tmux" "-S" (str (:socket first)) "kill-server")
        (sh/sh "tmux" "-S" (str (:socket second)) "kill-server")
        (fs/delete-tree (:forge first))
        (fs/delete-tree (:forge second))))))

(deftest failed-start-runs-the-owning-cleanup
  (let [{:keys [forge project socket fake child-pid-file wrapper-dir]
         :as fixture} (idle-tmux-fixture)
        failing (fs/path project ".swarmforge" "failing-agent.sh")]
    (try
      (sh/sh "tmux" "-S" (str socket) "kill-server")
      (write-file
       failing
       (str "#!/bin/sh\n"
            "printf '%s\\n' \"$$\" > "
            (agent-runner/sq (str child-pid-file)) "\n"
            "sleep 3\n"
            "exit 23\n"))
      (fs/set-posix-file-permissions failing "rwxr-xr-x")
      (let [path (str wrapper-dir ":" (System/getenv "PATH"))
            runner
            (bp/process
             {:dir (str project)
              :out :string
              :err :string
              :env (assoc (into {} (System/getenv)) "PATH" path)}
             "bb" (str (fs/path repo-root "swarmforge" "scripts"
                               "agent-runner.bb"))
             "--root" (str project)
             "--once" "--no-serve"
             "--agent-command"
             (str "bash " (agent-runner/sq (str failing))))
            captured (atom [])]
        (try
          (is (wait-until
               #(and (= :connected
                        (:state (fixture-controller-state project)))
                     (fixture-session? fixture)
                     (fs/regular-file? child-pid-file))
               4000))
          (reset! captured (fixture-resource-identities fixture))
          (is (seq @captured))
          (is (wait-until #(not (.isAlive (:proc runner))) 6000))
          (is (not (zero? (:exit @runner))))
          (is (wait-until
               #(fixture-resources-absent? fixture @captured)
               5000))
        (finally
          (when (.isAlive (:proc runner))
            (bp/destroy-tree runner)))))
    (finally
      (sh/sh "tmux" "-S" (str socket) "kill-server")
      (fs/delete-tree forge)))))
