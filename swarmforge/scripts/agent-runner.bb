#!/usr/bin/env bb

(ns agent-runner
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import [java.io FileNotFoundException]
           [java.io BufferedReader BufferedWriter InputStreamReader OutputStreamWriter]
           [java.nio.channels Channels FileChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption
            NoSuchFileException OpenOption StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes]
           [java.util ArrayList]
           [java.util.concurrent TimeUnit]))

(load-file (str (fs/path (fs/parent *file*) "stage_jobs.bb")))
(load-file (str (fs/path (fs/parent *file*) "pack_dashboard_request.bb")))

(def usage-text
  (str "Usage:\n"
       "  agent-runner.bb --root <project> [--agent-command CMD] [--once]\n"
       "                  [--no-serve] [--interval SECONDS]\n"
       "                  [--idle-nudge-seconds SECONDS]\n"
       "                  [--nudge-cooldown-seconds SECONDS]\n"
       "  agent-runner.bb --root <project> --stop\n"
       "  agent-runner.bb --root <project> --stop-agent\n\n"
       "--stop closes the relay and the agent session; --stop-agent closes only\n"
       "the agent session.\n\n"
       "The relay owns one persistent tmux session, swarmforge-agent. Operator\n"
       "conversations are pasted with an Answer with instruction; routed cards\n"
       "and stage events are no-reply system work messages. forge-attach opens\n"
       "the same session. The agent must end every turn with <<AGENT READY>>.\n\n"
       "A request is pasted once. If its agent goes idle without answering, the\n"
       "relay sends a short continuation nudge by request id after the idle\n"
       "interval, rather than repasting the original task."))

(defn usage []
  (println usage-text))

(defn exit! [status & messages]
  (doseq [message messages]
    (when message
      (binding [*out* *err*]
        (println message))))
  (System/exit status))

(defn parse-args [args]
  (loop [remaining args
         options {:interval 2
                  :idle-nudge-seconds 300
                  :nudge-cooldown-seconds 900}]
    (if (empty? remaining)
      options
      (let [argument (first remaining)]
        (cond
          (= argument "--root")
          (if-let [value (second remaining)]
            (recur (nnext remaining) (assoc options :root value))
            (exit! 1 "--root needs a value"))

          (= argument "--agent-command")
          (if-let [value (second remaining)]
            (recur (nnext remaining) (assoc options :agent-command value))
            (exit! 1 "--agent-command needs a value"))

          (= argument "--interval")
          (if-let [value (second remaining)]
            (recur (nnext remaining) (assoc options :interval (Long/parseLong value)))
            (exit! 1 "--interval needs a value"))

          (= argument "--idle-nudge-seconds")
          (if-let [value (second remaining)]
            (recur (nnext remaining)
                   (assoc options :idle-nudge-seconds (Long/parseLong value)))
            (exit! 1 "--idle-nudge-seconds needs a value"))

          (= argument "--nudge-cooldown-seconds")
          (if-let [value (second remaining)]
            (recur (nnext remaining)
                   (assoc options :nudge-cooldown-seconds (Long/parseLong value)))
            (exit! 1 "--nudge-cooldown-seconds needs a value"))

          (= argument "--once")
          (recur (next remaining) (assoc options :once true))

          (= argument "--no-serve")
          (recur (next remaining) (assoc options :no-serve true))

          (= argument "--stop")
          (recur (next remaining) (assoc options :stop true))

          (= argument "--stop-agent")
          (recur (next remaining) (assoc options :stop-agent true))

          (some #(= argument %) ["-h" "--help"])
          (assoc options :help true)

          :else
          (exit! 1 (str "Unknown argument: " argument)))))))

(defn root-dir [options]
  (let [root (fs/absolutize (or (:root options) "."))]
    (when-not (fs/directory? root)
      (exit! 1 (str "Project root not found: " root)))
    (when-not (fs/regular-file? (fs/path root ".swarmforge" "single-agent"))
      (exit! 1 (str "Not a single-agent project: " root)))
    root))

(defn pid-file [root]
  (fs/path root ".swarmforge" "agent-runner.pid"))

(defn agent-process-file [root]
  (fs/path root ".swarmforge" "agent-process.edn"))

(defn agent-exit-file [root]
  (fs/path root ".swarmforge" "agent-exit.edn"))

(defn agent-recovery-file [root]
  (fs/path root ".swarmforge" "agent-recovery.edn"))

(defn agent-ready-file [root]
  (fs/path root ".swarmforge" "agent-ready.edn"))

(defn supervision-stop-file [root]
  (fs/path root ".swarmforge" "agent-supervision.stop"))

(defn supervision-stopped? [root]
  (fs/exists? (supervision-stop-file root)))

(defn mark-supervision-stopped! [root]
  (let [file (supervision-stop-file root)]
    (fs/create-dirs (fs/parent file))
    (spit (str file) (str (System/currentTimeMillis) "\n"))))

(defn clear-supervision-stopped! [root]
  (fs/delete-if-exists (supervision-stop-file root)))

(defn clear-ready-marker! [root]
  (fs/delete-if-exists (agent-ready-file root)))

(defn clear-supervision-state! [root]
  (doseq [file [(agent-process-file root)
                (agent-exit-file root)
                (agent-recovery-file root)
                (agent-ready-file root)]]
    (fs/delete-if-exists file)))

(defn running-pid [root]
  (let [file (pid-file root)]
    (when (fs/regular-file? file)
      (not-empty (str/trim (slurp (str file)))))))

(defn runner-process? [root pid]
  (and (zero? (:exit (process/sh {:continue true} "kill" "-0" pid)))
       (let [command (:out (process/sh {:continue true}
                                       "ps" "-p" pid "-o" "command="))]
         (and (str/includes? command "agent-runner")
              (str/includes? command (str "--root " root))))))

(declare stop-agent! clear-login-required! process-state)

(defn wait-for-runner-stop! [root pid timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (not (runner-process? root pid)) true
        (>= (System/currentTimeMillis) deadline) false
        :else
        (do
          (Thread/sleep 100)
          (recur))))))

(defn stop! [root]
  ;; Close intent is durable before the supervisor is signalled. A recovery
  ;; already in progress must observe this marker instead of creating another
  ;; agent after tmux has been stopped.
  (mark-supervision-stopped! root)
  (when-let [pid (running-pid root)]
    (if (runner-process? root pid)
      (do
        (process/sh {:continue true} "kill" "-TERM" pid)
        (when-not (wait-for-runner-stop! root pid 5000)
          (process/sh {:continue true} "kill" "-KILL" pid)
          (wait-for-runner-stop! root pid 1000))
        (println (str "Stopped agent runner " pid)))
      (println (str "Ignored stale agent runner PID " pid)))
    (fs/delete-if-exists (pid-file root)))
  ;; Supervision has ended before the agent is stopped.
  (stop-agent! root)
  (clear-login-required! root)
  (clear-supervision-state! root))

(defn dashboard-url [root]
  (let [file (fs/path root ".swarmforge" "dashboard-url")]
    (when (fs/regular-file? file)
      (not-empty (str/trim (slurp (str file)))))))

(defn dashboard-up? [url]
  (try
    ;; This predicate runs inside Babashka's SCI, which does not permit the
    ;; HttpURLConnection response/timeout methods. Reading the project page is
    ;; the same liveness boundary the bridge uses, and a dead local address
    ;; fails without waiting.
    (slurp (str url "/"))
    true
    (catch Exception _ false)))

(defn start-dashboard! [root]
  (let [script (fs/path root "swarmforge" "scripts" "pack_web.bb")]
    (when-not (fs/regular-file? script)
      (exit! 1 (str "pack_web.bb not found in " root)))
    (let [dashboard (process/process
                     {:dir (str root) :out :inherit :err :inherit}
                     "bb" (str script) "--serve" (str root))]
      (loop [waited 0]
        (cond
          (dashboard-url root) dashboard
          (>= waited 100)
          (do
            (process/destroy-tree dashboard)
            (exit! 1 "pack_web did not write .swarmforge/dashboard-url"))
          :else
          (do
            (Thread/sleep 200)
            (recur (inc waited))))))))

(defn ensure-dashboard! [root options]
  (when-not (:no-serve options)
    (let [url (dashboard-url root)]
      (if (and url (dashboard-up? url))
        nil
        (start-dashboard! root)))))

(defn request-files-in [dir]
  (if (fs/directory? dir)
    (->> (fs/list-dir dir)
         (filter #(str/ends-with? (fs/file-name %) ".request"))
         (sort-by str)
         vec)
    []))

(defn request-files [root]
  (request-files-in (fs/path root ".swarmforge" "dashboard" "requests" "pending")))

(defn request-record-files [root]
  (vec
   (concat
    (request-files-in (fs/path root ".swarmforge" "dashboard" "requests" "pending"))
    (request-files-in (fs/path root ".swarmforge" "dashboard" "requests" "done")))))

(defn unsafe-request-record! []
  (throw (ex-info "Unsafe request record"
                  {:reason :unsafe-request-record})))

(defn read-request-text [file]
  (let [path (fs/path file)
        nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        attrs (try
                (Files/readAttributes path BasicFileAttributes nofollow)
                (catch NoSuchFileException _ nil)
                (catch FileNotFoundException _ nil))]
    (cond
      (nil? attrs)
      nil

      (.isSymbolicLink attrs)
      (unsafe-request-record!)

      (not (.isRegularFile attrs))
      (unsafe-request-record!)

      :else
      (try
        (with-open [channel
                    (FileChannel/open
                     path
                     (into-array OpenOption
                                 [StandardOpenOption/READ
                                  LinkOption/NOFOLLOW_LINKS]))]
          (slurp (Channels/newInputStream channel)))
        (catch NoSuchFileException _ nil)
        (catch FileNotFoundException _ nil)
        (catch Exception error
          (if (Files/isSymbolicLink path)
            (unsafe-request-record!)
            (throw error)))))))

(defn parse-request-text [file text]
  (let [[headers body] (str/split text #"\n\n" 2)
        entries (into {}
                      (for [line (str/split-lines headers)
                            :let [[key value] (str/split line #":\s*" 2)]
                            :when (and key value)]
                        [key value]))
        file-id (str/replace (fs/file-name file) #"\.request$" "")
        event (pack-dashboard-request/request-event-classification entries)
        routed-identity
        (pack-dashboard-request/routed-body-identity (or body ""))
        task-id (or (pack-dashboard-request/safe-task-id
                     (get entries "task_id"))
                    (pack-dashboard-request/safe-task-id
                     (:task-id routed-identity)))
        card-id (or (pack-dashboard-request/safe-task-id
                     (get entries "card_id"))
                    task-id)
        task-name (or (pack-dashboard-request/safe-task-name
                       (get entries "task_name"))
                      (pack-dashboard-request/safe-task-name
                       (:task-name routed-identity)))]
    (cond-> {:id (or (get entries "id") file-id)
             :header-id (get entries "id")
             :request-file-id file-id
             :status (get entries "status")
             :body (or body "")
             :task_id task-id
             :card_id card-id
             :task_name task-name
             :event-type (:type event)
             :event-source (:event-source event)
             :event-kind (:event-kind event)
             :reply-policy (:reply-policy event)}
      (:error event)
      (assoc :event-error (:error event))

      (contains? entries "source")
      (assoc :source (get entries "source"))

      (contains? entries "author")
      (assoc :author (get entries "author"))

      (contains? entries "direction")
      (assoc :direction (get entries "direction"))

      (contains? entries "kind")
      (assoc :kind (get entries "kind"))

      (contains? entries "clarification_id")
      (assoc :clarification_id (get entries "clarification_id"))

      (contains? entries "attention_state")
      (assoc :attention (get entries "attention_state")))))

(defn parse-request [file]
  (when-let [text (read-request-text file)]
    (parse-request-text file text)))

(def clarification-id-pattern
  #"clar-[A-Za-z0-9][A-Za-z0-9._~:-]{0,139}")
(def clarification-lifecycles #{"open" "answered" "withdrawn"})
(def clarification-attention-states #{"unseen" "seen"})

(defn clarification-candidate? [request]
  (or (= "clarification" (:kind request))
      (contains? request :attention)
      (and (= "project-agent" (:author request))
           (= "project-agent" (:direction request))
           (:clarification_id request))))

(defn valid-clarification-record? [request]
  (let [id (:clarification_id request)]
    (and (= "project-agent" (:author request))
         (= "project-agent" (:direction request))
         (= "clarification" (:kind request))
         (string? id)
         (re-matches clarification-id-pattern id)
         (= id (:header-id request))
         (= id (:request-file-id request))
         (contains? clarification-lifecycles (:status request))
         (contains? clarification-attention-states (:attention request)))))

(defn clarification-state [root]
  (try
    (let [records (keep parse-request (request-record-files root))
          candidates (filter clarification-candidate? records)]
      (cond
        (some (complement valid-clarification-record?) candidates)
        {:lifecycle :invalid :reason "malformed-clarification"}

        (some (fn [[_ matches]] (> (count matches) 1))
              (group-by :clarification_id candidates))
        {:lifecycle :invalid :reason "ambiguous-clarification-id"}

        :else
        (let [ids (->> candidates
                       (filter #(= "open" (:status %)))
                       (map :clarification_id)
                       distinct
                       sort
                       vec)]
          (if (seq ids)
            {:lifecycle :open :ids ids}
            {:lifecycle :clear}))))
    (catch clojure.lang.ExceptionInfo error
      (if (= :unsafe-request-record (:reason (ex-data error)))
        {:lifecycle :invalid :reason "unsafe-record"}
        {:lifecycle :invalid :reason "unreadable-clarification-state"}))
    (catch Exception _
      {:lifecycle :invalid :reason "unreadable-clarification-state"})))

(defn clarification-hold [state]
  (case (:lifecycle state)
    :open {:state "open"
           :clarification-id (first (:ids state))
           :open-count (count (:ids state))}
    :invalid {:state "invalid"
              :reason (:reason state)}
    :clear nil))

(declare delivery-state write-delivery-state!)

(defn update-clarification-hold! [root id state clarification now]
  (let [hold (clarification-hold clarification)
        previous (:clarification-hold state)]
    (cond
      (= hold previous)
      state

      hold
      (let [updated (assoc state :clarification-hold hold)]
        (write-delivery-state! root id updated)
        (if (= "open" (:state hold))
          (println "continuation nudges hold: waiting for clarification"
                   (:clarification-id hold)
                   (str "(open=" (:open-count hold) ")"))
          (println "continuation nudges hold: clarification state is invalid"
                   (str "(" (:reason hold) ")")))
        updated)

      previous
      (let [updated (-> state
                        (dissoc :clarification-hold)
                        (assoc :last-activity-at now))]
        (write-delivery-state! root id updated)
        (println "continuation nudge hold cleared:"
                 (or (:clarification-id previous) (:reason previous)))
        updated)

      :else
      state)))

(defn stage-job-matches-card? [job task-id]
  (boolean
   (and (string? task-id)
        (or (= task-id (:card_id job))
            (= task-id (:card job))
            (= task-id (:card_name job))))))

(defn matching-stage-job-view [root request]
  (when-let [task-id (:task_id request)]
    (->> (stage-jobs/jobs root)
         (filter #(stage-job-matches-card? % task-id))
         (map #(stage-jobs/view root (:id %)))
         (filter stage-jobs/blocking-view?)
         (sort-by #(str (get-in % [:job :created_at])))
         last)))

(defn stage-job-hold [view]
  (when view
    (let [{:keys [id status live heartbeat_stale]} view
          job (:job view)
          base {:job-id id
                :stage (:stage job)
                :card-id (or (:card_id job) (:card job))
                :status status
                :process-verified (boolean live)
                :heartbeat-fresh (not heartbeat_stale)}]
      (cond
        (and (= "waiting-for-job" status)
             live
             (not heartbeat_stale))
        (assoc base :state "waiting")

        (= "completed-unconsumed" status)
        (assoc base :state "completion-pending")

        :else
        (assoc base :state "blocked")))))

(defn update-stage-job-hold! [root id state hold now]
  (let [previous (:stage-job-hold state)]
    (cond
      (= hold previous)
      state

      hold
      (let [updated (assoc state :stage-job-hold hold)]
        (write-delivery-state! root id updated)
        (case (:state hold)
          "waiting"
          (println "continuation nudges hold: waiting for stage job"
                   (:job-id hold) "(heartbeat fresh)")

          "completion-pending"
          (println "continuation nudges hold: stage job"
                   (:job-id hold) "completion awaits reconciliation")

          (println "continuation nudges blocked: stage job"
                   (:job-id hold) "is" (:status hold)
                   "- reconcile stage state before continuing"))
        updated)

      previous
      (let [updated (-> state
                        (dissoc :stage-job-hold)
                        (assoc :last-activity-at now))]
        (write-delivery-state! root id updated)
        (println "continuation nudge hold cleared: stage job"
                 (:job-id previous))
        updated)

      :else
      state)))

(defn stage-request-association-dir [root]
  (fs/path root ".swarmforge" "agent-runner" "stage-requests"))

(defn stage-request-association-file [root job-id]
  (fs/path (stage-request-association-dir root) (str job-id ".edn")))

(defn stage-request-association [root job-id]
  (when (stage-jobs/valid-job-id? job-id)
    (stage-jobs/read-edn-file
     (stage-request-association-file root job-id))))

(defn write-stage-request-association! [root job-id association]
  (when (stage-jobs/valid-job-id? job-id)
    (stage-jobs/atomic-write-edn!
     (stage-request-association-file root job-id)
     association)))

(defn delete-stage-request-association! [root job-id]
  (when (stage-jobs/valid-job-id? job-id)
    (fs/delete-if-exists (stage-request-association-file root job-id))))

(defn parkable-stage-view? [view]
  (let [status (:status view)]
    (or (and (= "waiting-for-job" status)
             (:live view)
             (not (:heartbeat_stale view)))
        (contains? #{"completed-unconsumed" "failed" "timed-out"
                     "cancelled" "interrupted"}
                   status))))

(defn request-stage-view [root request state]
  (if-let [job-id (:stage-job-id state)]
    (stage-jobs/view root job-id)
    (matching-stage-job-view root request)))

(defn pending-request-status [root id]
  (cond
    (and id (fs/regular-file?
             (fs/path root ".swarmforge" "dashboard" "requests" "pending"
                      (str id ".request"))))
    "pending"

    (and id (fs/regular-file?
             (fs/path root ".swarmforge" "dashboard" "requests" "done"
                      (str id ".request"))))
    "done"

    :else nil))

(defn park-request-awaiting-stage! [root request state view now]
  (let [job (:job view)
        job-id (:id view)
        wake-id (:wake_request_id job)
        current (:request-lifecycle state)
        parked (assoc state
                      :request-id (:id request)
                      :request-lifecycle "parked-awaiting-stage"
                      :stage-job-id job-id
                      :stage-job-status (:status view)
                      :stage-wake-request-id wake-id)
        changed (or (not= "parked-awaiting-stage" current)
                    (not= job-id (:stage-job-id state))
                    (not= wake-id (:stage-wake-request-id state))
                    (nil? (stage-request-association root job-id)))]
    (when changed
      (write-stage-request-association!
       root job-id
       {:request-id (:id request)
        :stage-job-id job-id
        :stage-wake-request-id wake-id
        :parked-at (str (java.time.Instant/now))})
      (write-delivery-state! root (:id request) parked)
      (println "parking request" (:id request)
               "while stage job" job-id "is" (:status view)))
    parked))

(defn unpark-request! [root request state lifecycle now]
  (let [changed? (not= lifecycle (:request-lifecycle state))
        updated (assoc state
                       :request-id (:id request)
                       :request-lifecycle lifecycle
                       :last-activity-at now)]
    (when-let [job-id (:stage-job-id state)]
      (delete-stage-request-association! root job-id))
    (when changed?
      (write-delivery-state! root (:id request) updated)
      (when (= "parked-awaiting-stage" (:request-lifecycle state))
        (println "unparking request" (:id request)
                 "after stage job" (:stage-job-id state) "became" lifecycle)))
    updated))

(defn update-request-lifecycle! [root request state view now]
  (let [status (:status view)
        lifecycle (:request-lifecycle state)]
    (cond
      (parkable-stage-view? view)
      (park-request-awaiting-stage! root request state view now)

      (contains? #{"unknown" "identity-unverified" "heartbeat-stale"
                   "process-missing"}
                 status)
      (unpark-request! root request state "blocked-stage" now)

      (and (= "parked-awaiting-stage" lifecycle)
           (nil? view))
      (let [wake-id (:stage-wake-request-id state)
            wake-status (pending-request-status root wake-id)]
        (if (= "pending" wake-status)
          state
          (unpark-request! root request state
                           (if wake-status "active-work" "blocked-stage")
                           now)))

      (and (= "parked-awaiting-stage" lifecycle)
           (contains? #{"completed" "retired"} status))
      (let [wake-id (or (:stage-wake-request-id state)
                        (get-in view [:job :wake_request_id]))
            wake-status (pending-request-status root wake-id)]
        (if (= "pending" wake-status)
          (if (= wake-id (:stage-wake-request-id state))
            state
            (let [updated (assoc state :stage-wake-request-id wake-id)]
              (write-delivery-state! root (:id request) updated)
              (write-stage-request-association!
               root (:stage-job-id state)
               {:request-id (:id request)
                :stage-job-id (:stage-job-id state)
                :stage-wake-request-id wake-id
                :parked-at (str (java.time.Instant/now))})
              updated))
          (unpark-request! root request state "active-work" now)))

      :else
      state)))

(defn all-pending-requests [root]
  (->> (request-files root)
       (keep parse-request)
       (filter #(= "pending" (:status %)))
       vec))

(defn parked-request? [root request]
  (= "parked-awaiting-stage"
     (:request-lifecycle (delivery-state root (:id request)))))

(defn reconcile-request-lifecycles! [root]
  (let [now (System/currentTimeMillis)]
    (doseq [request (all-pending-requests root)
            :let [state (delivery-state root (:id request))]
            :when state]
      (update-request-lifecycle!
       root request state (request-stage-view root request state) now))))

(defn pending-requests [root]
  (vec (remove #(parked-request? root %) (all-pending-requests root))))

(defn delivery-confirmed? [state]
  (and (map? state)
       (or (some? (:delivery-submitted-at state))
           (some? (:delivered-at state)))))

(defn valid-stage-completion-request? [root request]
  (and (pack-dashboard-request/stage-completion-record? request)
       (let [job-id (pack-dashboard-request/stage-wake-job-id request)
             job (when job-id (stage-jobs/load-job root job-id))]
         (and job
              (= job-id (:id job))
              (= (:id request) (:wake_request_id job))))))

(defn request-delivery-kind [root request]
  (case (:event-type request)
    :operator-request
    (if (pack-dashboard-request/legacy-routed-card-record? request)
      :routed-card
      :operator-request)
    :routed-card
    (if (pack-dashboard-request/routed-card-record? request)
      :routed-card
      :invalid-event)
    :stage-completion
    (if (valid-stage-completion-request? root request)
      :stage-completion
      :invalid-event)
    :invalid-event))

(defn request-delivery-eligible? [root request]
  (not (and (= :routed-card (request-delivery-kind root request))
            (delivery-confirmed?
             (delivery-state root (:id request))))))

(defn delivery-eligible-requests [root]
  (filterv #(request-delivery-eligible? root %)
           (pending-requests root)))

(defn pending-request [root]
  (let [requests (delivery-eligible-requests root)
        by-kind (group-by #(request-delivery-kind root %) requests)]
    (or (first (:invalid-event by-kind))
        (first (:stage-completion by-kind))
        (first (:routed-card by-kind))
        (first (:operator-request by-kind))
        (first requests))))

(def session-name "swarmforge-agent")
(def ready-marker "<<AGENT READY>>")

(defn sq [value]
  (str "'" (str/replace (str value) "'" "'\"'\"'") "'"))

(def terminal-value-re #"[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")

(defn usable-terminal? [value]
  (and (string? value)
       (re-matches terminal-value-re value)
       (not= "dumb" (str/lower-case value))))

(defn normalized-terminal []
  (or (some #(when (usable-terminal? %) %)
            [(System/getenv "SWARMFORGE_TMUX_TERM")
             (System/getenv "TERM")])
      "tmux-256color"))

(defn agent-socket [root]
  (fs/path root ".swarmforge" "agent-tmux.sock"))

(defn socket-file [root]
  (fs/path root ".swarmforge" "tmux-socket"))

(defn delete-socket-file! [root]
  (let [file (socket-file root)]
    (when (fs/exists? file)
      (if (fs/regular-file? file)
        (fs/delete-if-exists file)
        (sh/sh "unlink" (str file))))))

(def control-schema "forgelet.agent-controller/v1")
(def control-event-limit 64)
(def control-diagnostic-limit 16)

(def control-notification-kinds
  #{"client-detached" "client-session-changed" "config-error"
    "continue" "exit" "extended-output" "layout-change" "message"
    "output" "pane-mode-changed" "paste-buffer-changed"
    "paste-buffer-deleted" "pause" "session-changed" "session-renamed"
    "session-window-changed" "sessions-changed" "subscription-changed"
    "unlinked-window-add" "unlinked-window-close" "unlinked-window-renamed"
    "window-add" "window-close" "window-pane-changed" "window-renamed"})

(def ^:dynamic *tmux-control-command* nil)
(def ^:dynamic *tmux-control-connect-timeout-ms* 5000)
(def ^:dynamic *tmux-control-command-timeout-ms* 5000)
(def ^:dynamic *tmux-control-reconnect-base-ms* 1000)
(def ^:dynamic *tmux-control-reconnect-max-ms* 30000)

(def control-clients (atom {}))
(def control-clients-lock (Object.))

(defn control-state-file [root]
  (fs/path root ".swarmforge" "agent-controller.edn"))

(defn tmux-quote [value]
  ;; Control mode sends commands as newline-delimited tmux command language.
  ;; Octal escapes keep embedded newlines, quotes, '$' and backslashes from
  ;; changing either the protocol frame or tmux's own argument expansion.
  (let [escaped (-> (str value)
                    (str/replace "\\" "\\134")
                    (str/replace "\"" "\\042")
                    (str/replace "$" "\\044")
                    (str/replace "\n" "\\012")
                    (str/replace "\r" "\\015")
                    (str/replace "\t" "\\011"))]
    (str "\"" escaped "\"")))

(defn control-command-line [args]
  (str/join " " (map tmux-quote args)))

(defn control-notification-kind [line]
  (second (re-find #"^%([a-z][a-z0-9-]*)(?:\s|$)" line)))

(defn control-notification? [line]
  (contains? control-notification-kinds
             (control-notification-kind line)))

(defn control-output [lines]
  (if (empty? lines)
    ""
    (str (str/join "\n" lines) "\n")))

(defn process-alive? [^java.lang.Process process]
  (boolean
   (and process
        (try
          (.isAlive process)
          (catch Throwable _ false)))))

(defn bounded-text [value limit]
  (let [text (str (or value ""))]
    (if (<= (count text) limit)
      text
      (str (subs text 0 limit) "..."))))

(defn write-control-state! [client]
  (when client
    (try
      (fs/create-dirs (fs/parent (control-state-file (:root client))))
      (stage-jobs/atomic-write-edn!
       (control-state-file (:root client))
       (cond-> {:schema control-schema
                :state @(:status client)
                :socket (:socket client)
                :connection_id (:connection-id client)
                :tmux_pid (:pid client)
                :reconnect_attempts @(:reconnect-attempts client)
                :observed_at (System/currentTimeMillis)}
         (not= 0 @(:next-reconnect-at client))
         (assoc :next_reconnect_at @(:next-reconnect-at client))
         @(:last-error client)
         (assoc :last_error @(:last-error client))))
      (catch Throwable _ nil))))

(defn record-control-event! [client line]
  (let [event {:kind (or (control-notification-kind line) "protocol")
               :line line
               :observed_at (System/currentTimeMillis)}]
    (swap! (:events client)
           (fn [events]
             (vec (take-last control-event-limit (conj events event)))))))

(defn record-control-diagnostic! [client line]
  (swap! (:diagnostics client)
         (fn [lines]
           (vec (take-last control-diagnostic-limit (conj lines line))))))

(defn mark-control-connected! [client]
  (when (nil? @(:close-intent client))
    (reset! (:status client) :connected)
    (reset! (:last-error client) nil)
    (reset! (:reconnect-attempts client) 0)
    (reset! (:next-reconnect-at client) 0)
    (write-control-state! client)))

(defn mark-control-degraded! [client reason detail]
  (when (nil? @(:close-intent client))
    (let [already? (= :degraded @(:status client))
          attempts (if already?
                     (max 1 @(:reconnect-attempts client))
                     (inc (long @(:reconnect-attempts client))))
          base (max 1 (long (:reconnect-base-ms client)))
          maximum (max base (long (:reconnect-max-ms client)))
          delay (min maximum
                     (* base (bit-shift-left 1 (min 16 (dec attempts)))))
          detail (bounded-text
                  (or (not-empty detail)
                      (last @(:diagnostics client))
                      reason)
                  400)]
      (reset! (:status client) :degraded)
      (reset! (:last-error client) detail)
      (reset! (:reconnect-attempts client) attempts)
      (reset! (:next-reconnect-at client)
              (+ (System/currentTimeMillis) delay))
      (write-control-state! client))))

(defn protocol-error! [client detail]
  (when (nil? @(:close-intent client))
    (reset! (:last-error client)
            (str "tmux control protocol error: " (bounded-text detail 240)))
    (reset! (:status client) :degraded)
    (write-control-state! client)))

(defn begin-control-command! [client line]
  ;; The command number is parsed separately below so a malformed frame cannot
  ;; accidentally acquire the wrong delimiter.
  (if-let [[_ number flags]
           (re-matches #"^%begin\s+\d+\s+(\d+)\s+(-?\d+)\s*$" line)]
    (let [number (Long/parseLong number)
          flags (Long/parseLong flags)
          active @(:active client)]
      (cond
        (and active (nil? (:result active)))
        (protocol-error! client
                         (str "new command block " number
                              " began before command " (:number active)
                              " ended"))

        :else
        (do
          (reset! (:active client)
                  {:number number :flags flags :lines [] :result nil})
          (when (= :connecting @(:status client))
            (mark-control-connected! client)))))
    (protocol-error! client
                     (str "malformed command delimiter: " line))))

(defn end-control-command! [client line]
  (if-let [[_ status number]
           (re-matches #"^%(end|error)\s+\d+\s+(\d+)\s+-?\d+\s*$" line)]
    (let [number (Long/parseLong number)
          active @(:active client)]
      (cond
        (nil? active)
        (protocol-error! client
                         (str "%" status " " number
                              " arrived without a matching %begin"))

        (not= number (:number active))
        (protocol-error! client
                         (str "%" status " " number
                              " did not match command " (:number active)))

        :else
        (let [output (control-output (:lines active))
              result {:ok? (= "end" status)
                      :number number
                      :flags (:flags active)
                      :out (if (= "end" status) output "")
                      :err (if (= "error" status) output "")}]
          (swap! (:active client) assoc :result result))))
    (protocol-error! client
                     (str "malformed command result delimiter: " line))))

(defn connection-ended! [client]
  (if (nil? @(:close-intent client))
    (let [detail (or @(:last-error client)
                     (last @(:diagnostics client))
                     "tmux control connection closed")]
      (mark-control-degraded! client :connection-lost detail))
    (when-not (= :closed @(:status client))
      (reset! (:status client) :closing))))

(defn handle-control-line! [client line]
  (cond
    (str/starts-with? line "%begin ")
    (begin-control-command! client line)

    (or (str/starts-with? line "%end ")
        (str/starts-with? line "%error "))
    (end-control-command! client line)

    (= line "%session-changed")
    (do
      (record-control-event! client line)
      (mark-control-connected! client))

    (str/starts-with? line "%session-changed ")
    (do
      (record-control-event! client line)
      (mark-control-connected! client))

    (and (control-notification? line)
         (not (str/starts-with? line "%exit")))
    (record-control-event! client line)

    (str/starts-with? line "%exit")
    (do
      (record-control-event! client line)
      (if (nil? @(:close-intent client))
        (mark-control-degraded!
         client :server-exit
         (or (not-empty (str/trim (subs line 5)))
             "tmux control connection exited"))
        (reset! (:status client) :closing)))

    :else
    (let [active @(:active client)]
      (cond
        (and active (nil? (:result active)))
        (swap! (:active client) update :lines conj line)

        :else
        (record-control-diagnostic! client line)))))

(defn wait-for-process! [^java.lang.Process process timeout-ms]
  (when process
    (try
      (.waitFor process (max 0 (long timeout-ms)) TimeUnit/MILLISECONDS)
      (catch InterruptedException _
        (.interrupt (Thread/currentThread))
        false)
      (catch Throwable _ false))))

(defn stop-control-client!
  ([client]
   (stop-control-client! client :closed))
  ([client final-status]
   (when client
     (reset! (:close-intent client) final-status)
     (try
       (.close ^BufferedWriter (:writer client))
       (catch Throwable _ nil))
     (let [process (:process client)]
       (when (and (process-alive? process)
                  (not (wait-for-process! process 300)))
         (try
           (.destroy process)
           (catch Throwable _ nil))
         (when (and (process-alive? process)
                    (not (wait-for-process! process 1000)))
           (try
             (.destroyForcibly process)
             (catch Throwable _ nil))
           (wait-for-process! process 1000)))
       (try
         (.close ^BufferedReader (:reader client))
         (catch Throwable _ nil)))
     (reset! (:status client) final-status)
     (when (= :degraded final-status)
       (write-control-state! client))
     client)))

(defn control-client-connected? [client]
  (and client
       (= :connected @(:status client))
       (process-alive? (:process client))))

(defn control-process-command [root]
  (let [override *tmux-control-command*]
    (cond
      (fn? override) (mapv str (override root))
      (sequential? override) (mapv str override)
      (string? override) [override]
      :else ["tmux" "-S" (str (agent-socket root))
             "-C" "attach-session" "-t" session-name])))

(defn start-control-client! [root reconnect-attempts]
  (let [root (fs/absolutize root)
        command (control-process-command root)
        key (str root)]
    (try
      (let [builder (doto (ProcessBuilder. (ArrayList. command))
                      (.redirectErrorStream true))
            process (.start builder)
            reader (BufferedReader.
                    (InputStreamReader.
                     (.getInputStream process)
                     StandardCharsets/UTF_8))
            writer (BufferedWriter.
                    (OutputStreamWriter.
                     (.getOutputStream process)
                     StandardCharsets/UTF_8))
            client
            {:root key
             :socket (str (agent-socket root))
             :connection-id (str (java.util.UUID/randomUUID))
             :process process
             :pid (.pid process)
             :reader reader
             :writer writer
             :status (atom :connecting)
             :close-intent (atom nil)
             :last-error (atom nil)
             :reconnect-attempts (atom (long reconnect-attempts))
             :next-reconnect-at (atom 0)
             :active (atom nil)
             :events (atom [])
             :diagnostics (atom [])
             :connect-timeout-ms (long *tmux-control-connect-timeout-ms*)
             :command-timeout-ms (long *tmux-control-command-timeout-ms*)
             :reconnect-base-ms (long *tmux-control-reconnect-base-ms*)
             :reconnect-max-ms (long *tmux-control-reconnect-max-ms*)
             :command-lock (Object.)}
            reader-thread
            (doto (Thread.
                   (fn []
                     (try
                       (loop []
                         (when-let [line (.readLine reader)]
                           (handle-control-line! client line)
                           (recur)))
                       (catch java.io.IOException _ nil)
                       (catch Throwable error
                         (when (nil? @(:close-intent client))
                           (mark-control-degraded!
                            client :reader-failure (or (ex-message error)
                                                       (str error)))))
                       (finally
                         (connection-ended! client)))))
              (.setDaemon true)
              (.setName (str "tmux-control-" (fs/file-name root)))
              (.start))]
        (swap! control-clients assoc key client)
        (write-control-state! client)
        client)
      (catch Throwable error
        (let [client
              {:root key
               :socket (str (agent-socket root))
               :connection-id (str (java.util.UUID/randomUUID))
               :process nil
               :pid nil
               :reader nil
               :writer nil
               :status (atom :degraded)
               :close-intent (atom nil)
               :last-error (atom (or (ex-message error) (str error)))
               :reconnect-attempts (atom (inc (long reconnect-attempts)))
               :next-reconnect-at
               (atom (+ (System/currentTimeMillis)
                        (max 1 (long *tmux-control-reconnect-base-ms*))))
               :active (atom nil)
               :events (atom [])
               :diagnostics (atom [])
               :connect-timeout-ms
               (long *tmux-control-connect-timeout-ms*)
               :command-timeout-ms
               (long *tmux-control-command-timeout-ms*)
               :reconnect-base-ms
               (long *tmux-control-reconnect-base-ms*)
               :reconnect-max-ms
               (long *tmux-control-reconnect-max-ms*)
               :command-lock (Object.)}]
          (swap! control-clients assoc key client)
          (write-control-state! client)
          client)))))

(defn wait-for-control-client! [client]
  (if-not client
    nil
    (let [deadline (+ (System/currentTimeMillis)
                      (max 0 (long (:connect-timeout-ms client))))]
      (loop []
        (cond
          (control-client-connected? client)
          client

          (> (System/currentTimeMillis) deadline)
          (do
            (mark-control-degraded! client :connect-timeout
                                    "tmux control connection did not attach")
            (stop-control-client! client :degraded)
            nil)

          (= :connecting @(:status client))
          (if (process-alive? (:process client))
            (do
              (Thread/sleep 10)
              (recur))
            (do
              (mark-control-degraded! client :connection-lost
                                      (or @(:last-error client)
                                          (last @(:diagnostics client))))
              nil))

          :else
          nil)))))

(defn connect-control-connection!
  ([root]
   (connect-control-connection! root false))
  ([root force?]
   (let [root (fs/absolutize root)
         key (str root)
         selected
         (locking control-clients-lock
           (let [existing (get @control-clients key)
                 previous-attempts
                 (if existing
                   (long @(:reconnect-attempts existing))
                   0)
                 now (System/currentTimeMillis)]
             (cond
               (and (not force?)
                    (control-client-connected? existing))
               existing

               (and existing
                    (not force?)
                    (= :connecting @(:status existing))
                    (process-alive? (:process existing)))
               existing

               (and existing
                    (not force?)
                    (= :degraded @(:status existing))
                    (< now (long (or @(:next-reconnect-at existing) 0))))
               nil

               :else
               (do
                 (when existing
                   (stop-control-client!
                    existing
                    (if (control-client-connected? existing)
                      :reconnecting
                      :closed)))
                 (start-control-client! root
                                        (if (and existing
                                                 (= :degraded
                                                    @(:status existing)))
                                          previous-attempts
                                          (if force? previous-attempts 0)))))))]
     (if (control-client-connected? selected)
       selected
       (wait-for-control-client! selected)))))

(defn control-degraded-error [root]
  (let [client (get @control-clients (str (fs/absolutize root)))]
    (or (some-> client :last-error deref)
        "tmux control connection is degraded")))

(defn control-command! [client args]
  (locking (:command-lock client)
    (cond
      (not (control-client-connected? client))
      {:exit 1 :out "" :err (or @(:last-error client)
                                "tmux control connection is not connected")}

      :else
      (do
        (reset! (:active client) nil)
        (try
          (.write ^BufferedWriter (:writer client)
                  (str (control-command-line args) "\n"))
          (.flush ^BufferedWriter (:writer client))
          (let [deadline (+ (System/currentTimeMillis)
                            (max 1
                                 (long (:command-timeout-ms client))))]
            (loop []
              (let [active @(:active client)
                    result (:result active)]
                (cond
                  result
                  (if (:ok? result)
                    {:exit 0
                     :out (:out result)
                     :err ""
                     :command-number (:number result)
                     :flags (:flags result)}
                    {:exit 1
                     :out ""
                     :err (or (not-empty (:err result))
                              "tmux command failed")
                     :command-number (:number result)
                     :flags (:flags result)})

                  (not (control-client-connected? client))
                  {:exit 1
                   :out ""
                   :err (or @(:last-error client)
                            "tmux control connection was lost")}

                  (> (System/currentTimeMillis) deadline)
                  (do
                    (mark-control-degraded!
                     client :command-timeout
                     (str "tmux command timed out: " (first args)))
                    {:exit 1
                     :out ""
                     :err "tmux command timed out"})

                  :else
                  (do
                    (Thread/sleep 10)
                    (recur))))))
          (catch Throwable error
            (mark-control-degraded!
             client :write-failure (or (ex-message error) (str error)))
            {:exit 1
             :out ""
             :err (or (ex-message error) "could not write to tmux control")}))))))

(defn tmux [root & args]
  (let [client (connect-control-connection! root)]
    (if client
      (control-command! client args)
      {:exit 1
       :out ""
       :err (control-degraded-error root)})))

(defn start-tmux-session! [root & args]
  ;; Starting the server/session is an explicit lifecycle transition. All
  ;; steady-state queries use the control connection above.
  (apply sh/sh "tmux" "-S" (str (agent-socket root)) args))

(defn session? [root]
  (and (fs/exists? (agent-socket root))
       (zero? (:exit (tmux root "has-session" "-t" session-name)))))

(defn visible-pane [root]
  (let [result (tmux root "capture-pane" "-p" "-J" "-t" session-name)]
    (when (zero? (:exit result))
      (:out result))))

(defn busy? [text]
  (let [text (str/lower-case (or text ""))]
    (or (str/includes? text "esc to interrupt")
        (str/includes? text "waiting for background terminal"))))

(def claude-composer-re
  #"(?m)^\s*❯[\s\u00A0]+Try[\s\u00A0]+\"")

(def claude-login-required-re
  #"Not logged in\s*·\s*run /login")

(defn claude-login-required? [text]
  (boolean (re-find claude-login-required-re (or text ""))))

(defn claude-login-required-diagnostic [text]
  (when (claude-login-required? text)
    "Claude is not logged in. Run /login in the project agent terminal, then reopen the project."))

(defn login-required-file [root]
  (fs/path root ".swarmforge" "agent-login-required"))

(defn record-login-required! [root]
  (let [file (login-required-file root)
        diagnostic (str "Claude is not logged in. Run /login in the attached "
                        "project agent terminal.")]
    (when-not (fs/regular-file? file)
      (fs/create-dirs (fs/parent file))
      (spit (str file) (str diagnostic "\n"))
      (println diagnostic))
    diagnostic))

(defn clear-login-required! [root]
  (fs/delete-if-exists (login-required-file root)))

(declare request-in-composer?)

(defn ready?
  ([root] (ready? root nil))
  ([root request-id]
  ;; Scrollback is not readiness. Once a previous turn left its ready marker
  ;; above the visible screen, that old marker says nothing about this moment;
  ;; Codex's current pane says it is busy explicitly while a turn runs. A
  ;; request already in the idle composer replaces the placeholder that would
  ;; otherwise say "Ask Codex to do anything", so that request is readiness too.
  (let [text (or (visible-pane root) "")]
    (and (not (claude-login-required? text))
         (not (busy? text))
         (or (str/includes? text ready-marker)
             (str/includes? text "Ask Codex to do anything")
             (str/includes? text "Ask Claude to do anything")
             (re-find claude-composer-re text)
             (and request-id
                  (request-in-composer? root request-id)))))))

(defn default-agent-command [root]
  (let [roles-file (fs/path root ".swarmforge" "roles.tsv")
        agents-file (or (some #(when (fs/regular-file? %)
                                 (fs/path % "agents.conf"))
                              [(fs/path (fs/parent *file*))])
                        (fs/path root "swarmforge" "scripts" "agents.conf"))
        supported (when (fs/regular-file? agents-file)
                    (->> (str/split-lines (slurp (str agents-file)))
                         (remove str/blank?)
                         set))
        row (when (fs/regular-file? roles-file)
              (some->> (str/split-lines (slurp (str roles-file)))
                       (remove str/blank?)
                       first
                       (#(str/split % #"\t"))))
        agent (nth row 5 nil)]
    (when-not row
      (exit! 1 (str "Single-agent project has no agent role: " root)))
    (when-not (contains? supported agent)
      (exit! 1 (str "Unsupported or missing agent '" agent "' in " roles-file)))
    (case agent
      "codex" (str "codex -C " (sq (str root))
                   " --no-alt-screen --dangerously-bypass-approvals-and-sandbox")
      "claude" "env CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN=1 claude --permission-mode bypassPermissions -n 'SwarmForge Agent'"
      "copilot" (str "copilot -C " (sq (str root))
                     " --no-alt-screen --name 'SwarmForge Agent' --yolo")
      "grok" (str "grok --cwd " (sq (str root))
                  " --permission-mode bypassPermissions --minimal"))))

(defn name-agent-window! [root]
  (let [window (str session-name ":0")
        project (str (fs/file-name root))
        results
        [(tmux root "set-window-option" "-t" window
               "automatic-rename" "off")
         (tmux root "set-window-option" "-t" window
               "allow-rename" "off")
         (tmux root "rename-window" "-t" window project)]]
    ;; The project is a stable label in the attached status line. Without
    ;; automatic-rename off, tmux replaces it with whatever process is active
    ;; in the pane - normally "codex", which says nothing about the project.
    (when-let [failed (some #(when-not (zero? (:exit %)) %) results)]
      (throw (ex-info "Could not configure the persistent agent window"
                      {:reason :window-configuration-failed
                       :exit (:exit failed)
                       :detail (bounded-text (:err failed) 400)})))
    project))

(def ^:dynamic *settle-timeout-ms* 30000)
(def ^:dynamic *settle-iteration-ms* 250)
(def ^:dynamic *settle-prompt-delay-ms* 500)

(def current-claude-trust-prompt-re
  #"(?m)^\s*(?:❯\s*)?No, exit\s*$\n\s*Yes, I trust this folder\s*$\n\s*Enter to confirm · Esc to cancel\s*$")

(defn folder-trust-choice [text]
  (cond
    (and (str/includes? (or text "")
                       "Quick safety check: Is this a project you created or one you trust?")
         (str/includes? (or text "")
                        "Claude Code'll be able to read, edit, and execute files here.")
         (re-find current-claude-trust-prompt-re (or text "")))
    ["Down" "C-m"]

    (str/includes? (or text "") "Trust this folder?")
    ["1" "C-m"]))

(defn settle-agent-session-state! [root]
  (loop [waited 0]
    (let [text (or (visible-pane root) "")]
      (cond
        (fs/regular-file? (agent-exit-file root))
        :exited

        (claude-login-required? text) :login-required

        (ready? root (some-> (pending-request root) :id)) :ready

        (str/includes? text "load-project-runtime-env:")
        :failed

        (folder-trust-choice text)
        (do
          (apply tmux root "send-keys" "-t" session-name
                 (folder-trust-choice text))
          (Thread/sleep *settle-prompt-delay-ms*)
          (recur (+ waited *settle-prompt-delay-ms*)))

        (and (str/includes? text "Update available")
             (str/includes? text "1. Update now"))
        (do
          (tmux root "send-keys" "-t" session-name "3" "C-m")
          (Thread/sleep *settle-prompt-delay-ms*)
          (recur (+ waited *settle-prompt-delay-ms*)))

        (>= waited *settle-timeout-ms*)
        (if (busy? text) :busy :failed)

        :else
        (do
          (Thread/sleep *settle-iteration-ms*)
          (recur (+ waited *settle-iteration-ms*)))))))

(defn settle-agent-session! [root]
  (= :ready (settle-agent-session-state! root)))

(defn forget-control-client! [root client]
  (let [key (str (fs/absolutize root))]
    (swap! control-clients
           (fn [clients]
             (if (identical? client (get clients key))
               (dissoc clients key)
               clients)))))

(defn shutdown-control-connection! [root]
  (let [key (str (fs/absolutize root))
        client (get @control-clients key)]
    (when client
      (stop-control-client! client :closed)
      (forget-control-client! root client))))

(defn close-all-control-connections! []
  (doseq [[_ client] @control-clients]
    (stop-control-client! client :closed))
  (reset! control-clients {}))

(def control-shutdown-hook
  (Thread.
   (fn []
     (try
       (close-all-control-connections!)
       (catch Throwable _ nil)))))

(.addShutdownHook (Runtime/getRuntime) control-shutdown-hook)

(defn positive-pid [value]
  (let [pid (try
              (Long/parseLong (str/trim (str value)))
              (catch Throwable _ nil))]
    (when (and pid (> pid 1))
      pid)))

(defn process-table []
  (try
    (let [result (process/sh {:continue true} "ps" "-axo" "pid=,ppid=")]
      (if (zero? (:exit result))
        (keep
         (fn [line]
           (let [[pid parent] (mapv positive-pid
                                    (take 2
                                          (str/split
                                           (str/trim line)
                                           #"\s+")))]
             (when (and pid parent)
               [pid parent])))
         (str/split-lines (:out result)))
        []))
    (catch Throwable _ [])))

(defn descendant-pids [root-pids]
  (let [roots (set (keep positive-pid root-pids))
        table (vec (process-table))]
    (loop [seen roots
           changed? true]
      (if-not changed?
        seen
        (let [expanded (into seen
                             (keep (fn [[pid parent]]
                                     (when (contains? seen parent) pid))
                                   table))]
          (recur expanded (not= (count expanded) (count seen))))))))

(defn process-identity [pid]
  (when-let [pid (positive-pid pid)]
    (let [identity (stage-jobs/process-start-identity pid)]
      (when-not (str/blank? (str identity))
        {:pid pid
         :start_identity (str identity)}))))

(defn identity-live? [{:keys [pid start_identity]}]
  (or (and (not (str/blank? (str start_identity)))
           (stage-jobs/process-matches? pid start_identity))
      (and (str/blank? (str start_identity))
           (stage-jobs/process-live? pid))))

(defn resource-identities [root root-pids]
  (let [recorded
        (try
          (let [state (edn/read-string
                       (slurp (str (agent-process-file root))))]
            (when (and (= "forgelet.agent-process/v1" (:schema state))
                       (integer? (:pid state)))
              {:pid (:pid state)
               :start_identity (str (:start_identity state))}))
          (catch Throwable _ nil))
        tree (descendant-pids
              (cond-> (set (keep positive-pid root-pids))
                recorded (conj (:pid recorded))))
        live (keep process-identity tree)]
    (cond-> (vec live)
      (and recorded
           (identity-live? recorded)
           (not-any? #(= (:pid %) (:pid recorded)) live))
      (conj recorded))))

(defn control-resource-pids [client]
  (let [server-result
        (control-command! client ["display-message" "-p"
                                  "-t" session-name "#{pid}"])
        panes-result
        (control-command! client ["list-panes" "-t" session-name
                                  "-F" "#{pane_pid}"])]
    (cond-> []
      (zero? (:exit server-result))
      (conj (positive-pid (:out server-result)))

      (zero? (:exit panes-result))
      (into (keep positive-pid (str/split-lines (:out panes-result)))))))

(defn wait-for-identities-gone! [identities timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) (max 0 (long timeout-ms)))]
    (loop []
      (cond
        (not-any? identity-live? identities) true
        (>= (System/currentTimeMillis) deadline) false
        :else
        (do
          (Thread/sleep 50)
          (recur))))))

(defn signal-identities! [identities signal]
  (doseq [{:keys [pid] :as identity} identities
          :when (identity-live? identity)]
    (process/sh {:continue true} "kill" signal (str pid))))

(defn ensure-resource-identities-gone! [identities]
  (when-not (wait-for-identities-gone! identities 5000)
    (signal-identities! identities "-TERM")
    (when-not (wait-for-identities-gone! identities 1500)
      (signal-identities! identities "-KILL")
      (when-not (wait-for-identities-gone! identities 1000)
        (throw (ex-info "Project tmux resources did not stop"
                        {:reason :tmux-stop-failed
                         :live-pids
                         (vec (keep #(when (identity-live? %) (:pid %))
                                    identities))})))))
  true)

(defn stop-agent! [root]
  (let [root (fs/absolutize root)
        socket (agent-socket root)
        client
        (when (fs/exists? socket)
          (or (let [existing
                    (get @control-clients (str root))]
                (when (control-client-connected? existing)
                  existing))
              (connect-control-connection! root true)))
        running?
        (and client
             (zero? (:exit
                     (control-command! client
                                       ["has-session"
                                        "-t" session-name]))))
        resource-identities
        (if running?
          (resource-identities
           root
           (control-resource-pids client))
          (resource-identities root []))]
    (try
      (cond
        running?
        (do
          ;; This connection is already attached to the project-owned session,
          ;; so shutting down its socket does not create another tmux client.
          (reset! (:close-intent client) :stopping)
          (control-command! client ["kill-server"])
          (println "Stopped agent session" session-name))

        (and client
             (fs/exists? socket))
        (do
          ;; A stale control connection can still identify a server whose
          ;; session disappeared. Close that project-owned server explicitly.
          (reset! (:close-intent client) :stopping)
          (control-command! client ["kill-server"]))

        (and (not client)
             (fs/exists? socket))
        (do
          ;; Shutdown-only fallback when no control client can attach. This is
          ;; never used by supervision queries.
          (start-tmux-session! root "kill-server")
          (println "Stopped agent tmux server"))

        :else
        (println "Agent session is not running"))
      (finally
        (when client
          (stop-control-client! client :closed)
          (forget-control-client! root client))
        (ensure-resource-identities-gone! resource-identities)
        (when (fs/exists? socket)
          (try
            (fs/delete-if-exists socket)
            (catch Throwable _
              (sh/sh "unlink" (str socket)))))
        (delete-socket-file! root)
        (clear-ready-marker! root)
        (fs/delete-if-exists (control-state-file root))))))

(def process-schema "forgelet.agent-process/v1")
(def exit-schema "forgelet.agent-exit/v1")
(def ready-schema "forgelet.agent-ready/v1")
(def recovery-schema "forgelet.agent-recovery/v1")

(def ^:dynamic *recovery-config* nil)

(defn env-long [name fallback]
  (try
    (max 0 (Long/parseLong (or (System/getenv name) (str fallback))))
    (catch Exception _
      fallback)))

(defn recovery-config []
  (or *recovery-config*
      {:max-restarts (env-long "SWARMFORGE_AGENT_RECOVERY_LIMIT" 5)
       :base-backoff-ms (env-long "SWARMFORGE_AGENT_RECOVERY_BASE_MS" 1000)
       :max-backoff-ms (env-long "SWARMFORGE_AGENT_RECOVERY_MAX_MS" 30000)
       :stable-ms (env-long "SWARMFORGE_AGENT_RECOVERY_STABLE_MS" 300000)
       :poll-ms (max 10 (env-long "SWARMFORGE_AGENT_RECOVERY_POLL_MS" 50))}))

(defn read-edn-state [file]
  (when (fs/regular-file? file)
    (try
      (let [state (edn/read-string (slurp (str file)))]
        (when (map? state) state))
      (catch Exception _ nil))))

(defn write-edn-state! [file state]
  (fs/create-dirs (fs/parent file))
  (stage-jobs/atomic-write-edn! file state))

(defn recovery-state [root]
  (let [state (read-edn-state (agent-recovery-file root))]
    (when (= recovery-schema (:schema state))
      state)))

(defn write-recovery-state! [root state]
  (write-edn-state! (agent-recovery-file root)
                    (assoc state :schema recovery-schema)))

(defn current-process-id []
  (.pid (java.lang.ProcessHandle/current)))

(defn initial-recovery-state []
  {:schema recovery-schema
   :supervisor_pid (current-process-id)
   :attempts 0
   :max-restarts (:max-restarts (recovery-config))})

(defn process-state [root]
  (let [state (read-edn-state (agent-process-file root))]
    (when (= process-schema (:schema state))
      state)))

(defn exit-state [root]
  (let [state (read-edn-state (agent-exit-file root))]
    (when (= exit-schema (:schema state))
      state)))

(defn process-live? [process]
  (when process
    (let [pid (:pid process)
          start-identity (:start_identity process)]
      (and pid
           (or (and (not (str/blank? (str start-identity)))
                    (stage-jobs/process-matches? pid start-identity))
               (and (str/blank? (str start-identity))
                    (stage-jobs/process-live? pid)))))))

(defn matching-process [root state]
  (let [process (process-state root)]
    (when (and process
               (:generation state)
               (= (:generation state) (:generation process)))
      process)))

(defn matching-exit [root state]
  (let [exit (exit-state root)]
    (when (and exit
               (:generation state)
               (= (:generation state) (:generation exit)))
      exit)))

(defn bounded-exit-facts
  ([exit]
   (when exit
     (cond-> {:cause (cond
                       (= 0 (:exit_status exit)) :exited
                       (some? (:exit_status exit)) :nonzero-exit
                       :else :process-missing)}
       (:pid exit) (assoc :process-pid (:pid exit))
       (some? (:exit_status exit)) (assoc :exit-status (:exit_status exit)))))
  ([cause process]
   (cond-> {:cause cause}
     (:pid process) (assoc :process-pid (:pid process)))))

(defn exit-for-state [root state]
  (bounded-exit-facts (matching-exit root state)))

(defn process-exit-for-state [root state]
  (let [process (matching-process root state)]
    (when (and (:managed state)
               (:generation state)
               process
               (not (process-live? process)))
      ;; The pane writes its exit record immediately after wait returns. Give
      ;; that atomic move a short chance before recording a missing process.
      (loop [waited 0]
        (if-let [facts (exit-for-state root state)]
          facts
          (if (>= waited 500)
            (bounded-exit-facts :process-missing process)
            (do
              (Thread/sleep 25)
              (recur (+ waited 25)))))))))

(defn observed-exit [root state]
  (or (exit-for-state root state)
      (process-exit-for-state root state)
      (when-not (session? root)
        (bounded-exit-facts :session-missing
                            (matching-process root state)))))

(defn pane-pid [root]
  (let [result (tmux root "display-message" "-p"
                     "-t" session-name "#{pane_pid}")]
    (when (zero? (:exit result))
      (not-empty (str/trim (:out result))))))

(defn ready-process-facts [root state]
  (let [process (or (matching-process root state) (process-state root))
        unmanaged-pid (when-not (:managed state) (pane-pid root))]
    (cond
      process
      {:generation (:generation process)
       :pid (:pid process)
       :start_identity (:start_identity process)
       :managed true}

      unmanaged-pid
      {:pid unmanaged-pid
       :start_identity (stage-jobs/process-start-identity unmanaged-pid)
       :managed false}

      :else
      {:managed (boolean (:managed state))})))

(defn stable-period-complete? [root state now config]
  (let [ready-since (:ready-since state)
        stable-ms (long (:stable-ms config))]
    (and (:recovered state)
         ready-since
         (>= (- now (long ready-since)) stable-ms))))

(defn record-ready-state! [root state now config]
  (clear-login-required! root)
  (let [facts (ready-process-facts root state)
        reset? (stable-period-complete? root state now config)
        previous-state (:state state)
        ready-since (if (contains? #{:starting :backoff} previous-state)
                      now
                      (or (:ready-since state) now))
        updated (cond-> (assoc state
                               :state :supervising
                               :ever-ready true
                               :managed (:managed facts)
                               :generation (or (:generation facts)
                                               (:generation state))
                               :ready-since ready-since
                               :recovered (if reset? false (:recovered state)))
                  reset? (assoc :attempts 0
                                :recovered false))]
    (write-edn-state! (agent-ready-file root)
                      (cond-> (assoc facts
                                     :schema ready-schema
                                     :state :ready
                                     :ready_at now)
                        (:generation updated)
                        (assoc :generation (:generation updated))))
    (write-recovery-state! root updated)
    updated))

(defn record-login-state! [root state exit now]
  (clear-ready-marker! root)
  (record-login-required! root)
  (let [updated (assoc state
                       :state :held-login-required
                       :held_at now
                       :last-exit (or exit (:last-exit state)))]
    (write-recovery-state! root updated)
    updated))

(defn backoff-delay-ms [attempt base maximum]
  (loop [delay (max 0 (long base))
         remaining (max 0 (dec (long attempt)))
         cap (max 0 (long maximum))]
    (if (or (zero? remaining) (>= delay cap))
      (min delay cap)
      (recur (min cap (* delay 2)) (dec remaining) cap))))

(defn recovery-limit [state config]
  (long (or (:max-restarts state) (:max-restarts config))))

(defn wait-for-restart! [root next-at config]
  (loop []
    (cond
      (supervision-stopped? root) :stopped
      (>= (System/currentTimeMillis) (long next-at)) :due
      :else
      (let [remaining (- (long next-at) (System/currentTimeMillis))]
        (Thread/sleep (max 1 (min (long (:poll-ms config)) remaining)))
        (recur)))))

(defn stop-project-dashboard! [root]
  (let [pid-file (fs/path root ".swarmforge" "pack_web.pid")
        url-file (fs/path root ".swarmforge" "dashboard-url")
        pid (when (fs/regular-file? pid-file)
              (not-empty (str/trim (slurp (str pid-file)))))]
    (when pid
      (let [command (:out (process/sh {:continue true}
                                      "ps" "-p" pid "-o" "command="))]
        (when (and (str/includes? command "pack_web")
                   (str/includes? command (str "--serve " root)))
          (process/sh {:continue true} "kill" "-TERM" pid)
          (let [deadline (+ (System/currentTimeMillis) 3000)]
            (loop []
              (when (and (zero? (:exit (process/sh {:continue true}
                                                     "kill" "-0" pid)))
                         (< (System/currentTimeMillis) deadline))
                (Thread/sleep 100)
                (recur))))
          (when (zero? (:exit (process/sh {:continue true}
                                          "kill" "-0" pid)))
            (process/sh {:continue true} "kill" "-KILL" pid)
            (Thread/sleep 100)))))
    (fs/delete-if-exists pid-file)
    (fs/delete-if-exists url-file)))

(defn reconcile-open-marker! [root]
  (let [project (fs/absolutize root)
        projects-dir (fs/parent project)
        forge-dir (when projects-dir (fs/parent projects-dir))
        name (some-> project fs/file-name str)]
    (when (and name
               projects-dir
               (= "projects" (some-> projects-dir fs/file-name str)))
      (let [file (fs/path forge-dir ".swarmforge" "open-projects")]
        (when (fs/regular-file? file)
          (let [names (->> (str/split-lines (slurp (str file)))
                           (map str/trim)
                           (remove str/blank?)
                           vec)
                remaining (vec (remove #{name} names))]
            (when (not= names remaining)
              (let [temporary (fs/path (fs/parent file)
                                       (str (fs/file-name file)
                                            ".recovery."
                                            (current-process-id)
                                            ".tmp"))]
                (spit (str temporary)
                      (apply str (map #(str % "\n") remaining)))
                (fs/move temporary file {:replace-existing true})))))))))

(defn exhaust-recovery! [root state exit now config]
  (clear-ready-marker! root)
  (let [updated (assoc state
                       :state :exhausted
                       :reason :restart-limit
                       :attempts (long (:attempts state))
                       :max-restarts (recovery-limit state config)
                       :last-exit exit
                       :exhausted_at now)]
    (write-recovery-state! root updated)
    (println "agent recovery exhausted after"
             (:attempts updated) "restart attempts")
    (stop-agent! root)
    (stop-project-dashboard! root)
    (reconcile-open-marker! root)
    updated))

(defn login-required-at-exit? [root]
  (or (fs/regular-file? (login-required-file root))
      (claude-login-required? (visible-pane root))))

(defn schedule-recovery! [root state exit config]
  (clear-ready-marker! root)
  (let [now (System/currentTimeMillis)]
    (if (login-required-at-exit? root)
      {:outcome :login-required
       :state (record-login-state! root state exit now)}
      (let [next-attempt (inc (long (or (:attempts state) 0)))
            limit (recovery-limit state config)]
        (if (>= (long (or (:attempts state) 0)) limit)
          {:outcome :exhausted
           :state (exhaust-recovery! root state exit now config)}
          (let [delay (backoff-delay-ms next-attempt
                                        (:base-backoff-ms config)
                                        (:max-backoff-ms config))
                next-at (+ now delay)
                updated (assoc state
                               :state :backoff
                               :attempts next-attempt
                               :max-restarts limit
                               :backoff-ms delay
                               :next_restart_at next-at
                               :last-exit exit)]
            (write-recovery-state! root updated)
            (println "agent process exited; restart"
                     next-attempt "of" limit "in" delay "ms"
                     (pr-str exit))
            {:outcome :backoff
             :state updated
             :next-restart-at next-at}))))))

(defn launch-new-agent-session! [root command previous-state]
  (try
    (when-not (session? root)
      (fs/create-dirs (fs/path root ".swarmforge"))
      (when (and (fs/exists? (socket-file root))
                 (not (fs/regular-file? (socket-file root))))
        (delete-socket-file! root))
      (spit (str (socket-file root)) (str (agent-socket root) "\n"))
      (let [env-loader (fs/path (fs/parent *file*)
                                "load-project-runtime-env.sh")
            launcher (fs/path (fs/parent *file*)
                              "agent-session-launcher.sh")
            _ (when-not (fs/regular-file? env-loader)
                (throw (ex-info "Project runtime environment loader not found"
                                {:reason :env-loader-missing})))
            _ (when-not (fs/regular-file? launcher)
                (throw (ex-info "Agent session launcher not found"
                                {:reason :launcher-missing})))
            validation (process/sh {:continue true}
                                   "bash" (str env-loader) "--check")
            _ (when-not (zero? (:exit validation))
                (let [detail (str/trim
                              (str (:err validation) (:out validation)))
                      detail (subs detail 0 (min 500 (count detail)))]
                  (throw (ex-info (if (str/blank? detail)
                                    "Project runtime environment validation failed"
                                    (str "Project runtime environment validation failed: "
                                         detail))
                                  {:reason :invalid-runtime-environment
                                   :exit (:exit validation)}))))
            generation (str (java.util.UUID/randomUUID))
            now (System/currentTimeMillis)
            base (if previous-state
                   (assoc previous-state
                          :supervisor_pid (current-process-id))
                   (initial-recovery-state))
            launching (assoc base
                             :state :starting
                             :managed true
                             :generation generation
                             :launched_at now
                             :recovered (pos? (long (or (:attempts base) 0))))
            _ (write-recovery-state! root launching)
            _ (fs/delete-if-exists (agent-process-file root))
            _ (fs/delete-if-exists (agent-exit-file root))
            _ (clear-ready-marker! root)
            terminal (normalized-terminal)
            result
            (start-tmux-session!
             root "new-session" "-d" "-s" session-name
             "-c" (str root)
             (str "export PATH="
                  (sq (str (fs/path root ".swarmforge" "bin")
                           ":"
                           (fs/path root "swarmforge" "scripts")
                           ":"
                           (or (System/getenv "PATH") "")))
                  "; export TERM=" (sq terminal)
                  "; export SWARMFORGE_TMUX_TERM=" (sq terminal)
                  "; unset NO_COLOR"
                  "; exec bash " (sq (str launcher)) " "
                  (sq (str env-loader)) " "
                  (sq command) " "
                  (sq generation) " "
                  (sq (str (fs/path root ".swarmforge")))))]
        (when-not (zero? (:exit result))
          (throw (ex-info "Could not start the persistent agent session"
                          {:reason :session-start-failed
                           :exit (:exit result)})))
        (let [client (connect-control-connection! root true)]
          (when-not client
            (throw (ex-info "Could not attach the tmux control connection"
                            {:reason :control-attach-failed
                             :detail (control-degraded-error root)}))))))
    (name-agent-window! root)
    (when (supervision-stopped? root)
      (stop-agent! root))
    (recovery-state root)
    (catch Throwable error
      (try
        (stop-agent! root)
        (catch Throwable _ nil))
      (clear-supervision-state! root)
      (throw error))))

(defn quick-session-state! [root]
  (let [text (or (visible-pane root) "")]
    (cond
      (fs/regular-file? (agent-exit-file root)) :exited
      (claude-login-required? text) :login-required
      (ready? root (some-> (pending-request root) :id)) :ready
      (busy? text) :busy
      :else (settle-agent-session-state! root))))

(defn settle-new-session! [root state]
  (let [settlement (if (supervision-stopped? root)
                     :stopped
                     (quick-session-state! root))
        now (System/currentTimeMillis)]
    (cond
      (= :stopped settlement)
      (do
        (stop-agent! root)
        (let [stopped (assoc state :state :stopped :stopped_at now)]
          (write-recovery-state! root stopped)
          {:outcome :stopped :state stopped}))

      (= :ready settlement)
      {:outcome :ready
       :state (record-ready-state! root state now (recovery-config))}

      (= :login-required settlement)
      {:outcome :login-required
       :state (record-login-state! root state nil now)}

      (= :busy settlement)
      (let [busy (assoc state :state :supervising :last_activity_at now)]
        (write-recovery-state! root busy)
        {:outcome :busy :state busy})

      :else
      (let [_ (stop-agent! root)
            exit (or (exit-for-state root state)
                     {:cause (if (= :exited settlement)
                               :exited
                               :startup-unready)
                      :process-pid (:pid (matching-process root state))})]
        {:outcome :exited :state state :exit exit}))))

(defn start-agent-session! [root command]
  (try
    (let [client (when (fs/exists? (agent-socket root))
                   (connect-control-connection! root))
          existing? (session? root)]
      (if-not existing?
        (let [launched
              (try
                (launch-new-agent-session! root command nil)
                (catch clojure.lang.ExceptionInfo error
                  (exit! 1 (ex-message error))))]
          (if (= :stopped (:state launched))
            :stopped
            (let [settled (settle-new-session! root launched)
                  state (:state settled)]
              (if (#{:ready :login-required :busy} (:outcome settled))
                (:outcome settled)
                (do
                  (clear-supervision-state! root)
                  (exit! 1 "Agent session did not become ready"
                          (when-let [exit (:exit settled)]
                            (pr-str exit))))))))
        (let [_ (name-agent-window! root)
              state (assoc (initial-recovery-state) :managed false)
              settled (settle-new-session! root state)]
          (if (#{:ready :login-required :busy} (:outcome settled))
            (:outcome settled)
            (do
              (clear-supervision-state! root)
              (exit! 1 "Agent session did not become ready"
                      (when-let [exit (:exit settled)]
                        (pr-str exit))))))))
    (catch Throwable error
      (try
        (stop-agent! root)
        (catch Throwable _ nil))
      (clear-supervision-state! root)
      (throw error))))

(defn supervised? [root]
  (let [state (recovery-state root)]
    (and state
         (= (current-process-id) (:supervisor_pid state))
         (not= :exhausted (:state state))
         (not= :stopped (:state state)))))

(defn launch-recovered-session! [root command state]
  (when (session? root)
    ;; The persistent launcher deliberately outlives the child. Replace that
    ;; shell only after the backoff delay has elapsed.
    (stop-agent! root))
  (let [launched
        (try
          (launch-new-agent-session! root command state)
          (catch clojure.lang.ExceptionInfo error
            (write-recovery-state!
             root
             (assoc state
                    :state :supervising
                    :last-exit (cond-> {:cause (:reason (ex-data error))}
                                 (:exit (ex-data error))
                                 (assoc :exit-status (:exit (ex-data error))))))
            nil))]
    (cond
      (nil? launched)
      {:outcome :exited
       :state (or (recovery-state root) state)
       :exit (or (:last-exit (recovery-state root))
                 {:cause :session-start-failed})}

      (= :stopped (:state launched))
      {:outcome :stopped :state launched}

      :else
      (settle-new-session! root launched))))

(defn recover-agent! [root command state exit config]
  (loop [current-state state
         current-exit exit]
    (let [scheduled (schedule-recovery! root current-state current-exit config)]
      (case (:outcome scheduled)
        :login-required scheduled
        :exhausted scheduled
        :backoff
        (case (wait-for-restart! root (:next-restart-at scheduled) config)
          :stopped
          (let [stopped (assoc (:state scheduled)
                               :state :stopped
                               :stopped_at (System/currentTimeMillis))]
            (write-recovery-state! root stopped)
            {:outcome :stopped :state stopped})

          :due
          (let [launched (launch-recovered-session! root command
                                                    (:state scheduled))]
            (if (= :exited (:outcome launched))
              (recur (:state launched) (:exit launched))
              launched)))))))

(defn supervise-agent! [root command]
  (let [state (recovery-state root)]
    (cond
      (supervision-stopped? root)
      (let [stopped (assoc state
                           :state :stopped
                           :stopped_at (System/currentTimeMillis))]
        (write-recovery-state! root stopped)
        {:outcome :stopped :state stopped})

      :else
      (if-let [exit (observed-exit root state)]
        (recover-agent! root command state exit (recovery-config))
        (let [settled (settle-new-session! root state)]
          (if (= :exited (:outcome settled))
            (recover-agent! root command (:state settled) (:exit settled)
                            (recovery-config))
            settled))))))

(defn wait-until-ready! [root timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (ready? root) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 250) (recur))))))

(defn stage-wake-job-id [request]
  (pack-dashboard-request/stage-wake-job-id request))

(defn stage-wake-origin [root request]
  (when-let [job-id (and (valid-stage-completion-request? root request)
                         (stage-wake-job-id request))]
    (when-let [association (stage-request-association root job-id)]
      (let [origin-id (:request-id association)
            origin-state (delivery-state root origin-id)]
        (when (and origin-state
                   (contains? #{"pending" "done"}
                              (pending-request-status root origin-id)))
          {:job-id job-id
           :origin-id origin-id
           :origin-state origin-state})))))

(defn complete-stage-wake-delivery! [root request]
  (when (valid-stage-completion-request? root request)
    (let [job-id (stage-wake-job-id request)
          origin (stage-wake-origin root request)
          origin-id (:origin-id origin)
          origin-state (:origin-state origin)]
      (when (pack-dashboard-request/complete-stage-wake!
             root (:id request) origin-id)
        (let [now (System/currentTimeMillis)]
          (when (and origin-id origin-state)
            (write-delivery-state!
             root origin-id
             (assoc origin-state
                    :request-lifecycle "active-work"
                    :stage-job-id job-id
                    :stage-wake-request-id (:id request)
                    :stage-wake-delivered-at now
                    :last-activity-at now)))
          (write-delivery-state!
           root (:id request)
           (cond-> (assoc (or (delivery-state root (:id request)) {})
                          :request-id (:id request)
                          :request-lifecycle "delivered"
                          :stage-wake-job-id job-id
                          :stage-wake-completed-at now)
             origin-id
             (assoc :stage-wake-origin-id origin-id)))
          (delete-stage-request-association! root job-id)
          (println "stage completion event" (:id request) "consumed"
                   (if origin-id
                     (str "for original request " origin-id)
                     "without an operator reply"))
          true)))))

(defn stage-completion-message [request]
  (str "[system " (:id request) "] Work complete for stage job "
       (stage-wake-job-id request) ".\n\n"
       "Reconcile the stage evidence and job state, then continue the "
       "remaining work. This is a no-reply system event; no operator response "
       "or answer-file is expected."))

(defn send-request! [root request]
  (let [id (:id request)
        kind (request-delivery-kind root request)
        _ (when (= :invalid-event kind)
            (throw (ex-info "Invalid typed request event"
                            {:request-id id
                             :event-error (:event-error request)})))
        text (case kind
               :stage-completion
               (stage-completion-message request)

               :routed-card
               (str "[system " id "] " (:body request))

               (str "[phone " id "] " (:body request) "\n\n"
                    "Answer with: "
                    (fs/path root "swarmforge" "scripts" "pack_dashboard_request.sh")
                    " answer " id " ./tmp/answer.txt\n"
                    "Write only the operator-facing answer to ./tmp/answer.txt. "
                    "Your terminal output is not sent to the phone."))]
    (tmux root "set-buffer" "-b" "agent-request" text)
    (tmux root "paste-buffer" "-d" "-p" "-b" "agent-request"
          "-t" session-name)
    ;; Give the terminal UI time to consume the bracketed paste before sending
    ;; Enter. Sending both back-to-back lets the paste handler swallow Enter and
    ;; leaves the request silently waiting in the composer.
    (Thread/sleep 200)
    (tmux root "send-keys" "-t" session-name "C-m")
    id))

(defn composer-tail [root]
  (let [lines (vec (str/split-lines (or (visible-pane root) "")))
        prompt-index (last
                      (keep-indexed
                       (fn [index line]
                         (when (str/starts-with? (str/triml line) "›")
                           index))
                       lines))]
    (if (some? prompt-index)
      (str/join "\n" (subvec lines prompt-index))
      "")))

(def collapsed-paste-pattern #"\[Pasted Content \d+ chars?\]")

(defn collapsed-paste? [text]
  (boolean (re-find collapsed-paste-pattern (or text ""))))

(defn sole-pending-request? [root id]
  (= [id] (mapv :id (delivery-eligible-requests root))))

(defn request-in-composer? [root id]
  (let [tail (composer-tail root)]
    (or (str/includes? tail (str "[phone " id "]"))
        (str/includes? tail (str "[system " id "]"))
        (and (collapsed-paste? tail)
             (sole-pending-request? root id)))))

(defn delivery-state-dir [root]
  (fs/path root ".swarmforge" "agent-runner" "requests"))

(defn delivery-state-file [root id]
  (fs/path (delivery-state-dir root)
           (str (str/replace (str id) #"[^0-9A-Za-z._-]" "_") ".edn")))

(defn delivery-state [root id]
  (let [file (delivery-state-file root id)]
    (when (fs/regular-file? file)
      (try
        (edn/read-string (slurp (str file)))
        (catch Exception _ nil)))))

(defn write-delivery-state! [root id state]
  (let [file (delivery-state-file root id)
        temporary (fs/path (fs/parent file)
                           (str (fs/file-name file) ".tmp"))]
    (fs/create-dirs (fs/parent file))
    (spit (str temporary) (str (pr-str state) "\n"))
    (fs/move temporary file {:replace-existing true})))

(defn pane-digest [text]
  (let [bytes (.digest (java.security.MessageDigest/getInstance "SHA-256")
                       (.getBytes (or text "") "UTF-8"))]
    (apply str (map #(format "%02x" %) bytes))))

(defn note-activity! [root id state text]
  (let [now (System/currentTimeMillis)
        digest (pane-digest text)
        busy (busy? text)
        changed (not= digest (:pane-digest state))
        last-activity (long (or (:last-activity-at state) 0))]
    (if (or (and busy (>= now (+ last-activity 30000)))
            (and (not busy) changed))
      (let [updated (assoc state
                           :pane-digest digest
                           :last-activity-at now)]
        (write-delivery-state! root id updated)
        updated)
      state)))

(defn record-submission-intent! [root request]
  (let [id (:id request)
        now (System/currentTimeMillis)
        state (or (delivery-state root id) {})
        origin (stage-wake-origin root request)]
    (write-delivery-state!
     root id
     (cond-> (assoc state
                    :request-id id
                    :request-lifecycle (or (:request-lifecycle state)
                                           "delivered")
                    :delivery-submit-intent-at now)
       origin
       (assoc :stage-wake-job-id (:job-id origin)
              :stage-wake-origin-id (:origin-id origin))))
    (delivery-state root id)))

(defn mark-delivered! [root request text]
  (let [now (System/currentTimeMillis)
        existing (or (delivery-state root (:id request)) {})
        state (assoc existing
                     :request-id (:id request)
                     :request-lifecycle (or (:request-lifecycle existing)
                                            "delivered")
                     :delivery-submitted-at now
                     :delivered-at now
                     :last-activity-at now
                     :pane-digest (pane-digest text))]
    (write-delivery-state! root (:id request) state)
    state))

(defn request-visible? [root id]
  (let [text (or (visible-pane root) "")]
    (or (str/includes? text (str "[phone " id "]"))
        (str/includes? text (str "[system " id "]")))))

(defn wait-until-submitted! [root id timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (not (request-in-composer? root id)) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do
                (Thread/sleep 200)
                (recur))))))

(defn deliver-request! [root request]
  (let [id (:id request)]
    (if (request-in-composer? root id)
      ;; The earlier paste reached the composer but its Enter did not submit it.
      ;; Submitting the text already there is safer than pasting a second copy.
      (tmux root "send-keys" "-t" session-name "C-m")
      (send-request! root request))
    (wait-until-submitted! root id 5000)))

(defn request-done? [root id]
  (fs/regular-file?
   (fs/path root ".swarmforge" "dashboard" "requests" "done"
            (str id ".request"))))

(defn continuation-text [root request]
  (let [id (:id request)
        routed? (= :routed-card (request-delivery-kind root request))
        prefix (if routed? "[system " "[phone ")
        guidance
        (str " Continue from the current card, task note and stage state; do "
             "not restart completed work. If blocked, use the typed "
             "project-chat clarification command: "
             (fs/path root "swarmforge" "scripts" "pack_dashboard_request.sh")
             " clarify-chat <clarification-id> <question-file>.")]
    (str prefix id "] Continuation nudge. The routed card is still open."
         guidance
         (when-not routed?
           (str " When finished, answer with: "
                (fs/path root "swarmforge" "scripts"
                         "pack_dashboard_request.sh")
                " answer " id " ./tmp/answer.txt. Write only the "
                "operator-facing answer to ./tmp/answer.txt.")))))

(defn send-continuation! [root request]
  (let [id (:id request)
        text (continuation-text root request)]
    (tmux root "set-buffer" "-b" "agent-nudge" text)
    (tmux root "paste-buffer" "-d" "-p" "-b" "agent-nudge"
          "-t" session-name)
    (Thread/sleep 200)
    (tmux root "send-keys" "-t" session-name "C-m")
    (wait-until-submitted! root id 5000)))

(defn handle-delivered-request! [root request options]
  (let [id (:id request)
        text (or (visible-pane root) "")
        state (note-activity! root id (delivery-state root id) text)
        now (System/currentTimeMillis)
        clarification (clarification-state root)
        state (update-clarification-hold! root id state clarification now)
        stage-job (matching-stage-job-view root request)
        state (update-stage-job-hold! root id state
                                      (stage-job-hold stage-job) now)
        last-activity (long (or (:last-activity-at state) now))
        last-nudge (long (or (:last-nudge-at state) 0))
        idle-ms (* 1000 (long (:idle-nudge-seconds options)))
        cooldown-ms (* 1000 (long (:nudge-cooldown-seconds options)))]
    (cond
      (:clarification-hold state)
      nil

      (:stage-job-hold state)
      nil

      (and (not (busy? text))
           (>= (- now last-activity) idle-ms)
           (>= (- now last-nudge) cooldown-ms))
      (do
        (println "nudging delivered request after inactivity:" id)
            (send-continuation! root request)
        (write-delivery-state! root id
                               (assoc state
                                      :last-activity-at (System/currentTimeMillis)
                                      :last-nudge-at now)))

      :else
      (println "request" id "already delivered; monitoring the agent"))))

(defn finish-stage-wake-delivery! [root request]
  (when (= :stage-completion (request-delivery-kind root request))
    (complete-stage-wake-delivery! root request)))

(defn resume-stage-wake-deliveries! [root]
  (doseq [request (all-pending-requests root)
          :let [state (delivery-state root (:id request))]
          :when (and (= :stage-completion
                        (request-delivery-kind root request))
                     (:delivery-submitted-at state))]
    (when (complete-stage-wake-delivery! root request)
      (println "resumed stage completion event delivery for"
               (or (:stage-wake-origin-id state) (:id request))))))

(defn run-once! [root agent-command options]
  (reconcile-request-lifecycles! root)
  (let [supervision
        (if (supervised? root)
          (supervise-agent! root agent-command)
          {:outcome (start-agent-session! root agent-command)})
        outcome (:outcome supervision)]
    (cond
      (= :login-required outcome)
      (do
        (println "work requests are held until Claude login completes")
        :login-required)

      (= :stopped outcome)
      :stopped

      (= :exhausted outcome)
      :exhausted

      :else
      (do
        (resume-stage-wake-deliveries! root)
        (if-let [request (pending-request root)]
        (let [id (:id request)
              state (delivery-state root id)
              kind (request-delivery-kind root request)]
          (cond
            (= :invalid-event kind)
            (println "refusing invalid typed request event" id
                     (or (:event-error request)
                         "metadata does not match its trusted producer"))

            (and (contains? #{:routed-card :stage-completion} kind)
                 state
                 (:delivery-submit-intent-at state)
                 (not (delivery-confirmed? state))
                 (request-visible? root id))
            (do
              (mark-delivered! root request (or (visible-pane root) ""))
              (finish-stage-wake-delivery! root request)
              (println (if (= :stage-completion kind)
                         "confirmed interrupted stage event delivery:"
                         "confirmed interrupted routed delivery:")
                       id))

            (not (ready? root id))
            (do
              (when state
                (note-activity! root id state (or (visible-pane root) "")))
              (println "request" id "waits: the agent is still in a turn"))

            (and (= :stage-completion kind)
                 state
                 (:delivery-submit-intent-at state)
                 (not (:delivery-submitted-at state)))
            (do
              (println "retrying unconfirmed stage event delivery:" id)
              (if (deliver-request! root request)
                (do
                  (mark-delivered! root request (or (visible-pane root) ""))
                  (finish-stage-wake-delivery! root request)
                  (println "delivered" id))
                (println "paste did not submit; the next pass will submit it:"
                         id)))

            (and state
                 (= :routed-card kind)
                 (not (delivery-confirmed? state)))
            (do
              (println "retrying unconfirmed routed delivery:" id)
              (record-submission-intent! root request)
              (if (deliver-request! root request)
                (do
                  (mark-delivered! root request (or (visible-pane root) ""))
                  (println "delivered" id))
                (println "paste did not submit; the next pass will submit it:"
                         id)))

            (request-in-composer? root id)
            (do
              (println "submitting request already in the composer:" id)
              (record-submission-intent! root request)
              (when (deliver-request! root request)
                (mark-delivered! root request (or (visible-pane root) ""))
                (finish-stage-wake-delivery! root request)))

            state
            (handle-delivered-request! root request options)

            (request-visible? root id)
            (do
              (println "request already visible in the transcript:" id)
              (mark-delivered! root request (or (visible-pane root) ""))
              (finish-stage-wake-delivery! root request))

            :else
            (do
              (println "request" id)
              (record-submission-intent! root request)
              (if (deliver-request! root request)
                (do
                  (mark-delivered! root request (or (visible-pane root) ""))
                  (finish-stage-wake-delivery! root request)
                  (println "delivered" id))
                (println "paste did not submit; the next pass will submit it:"
                         id)))))
          (println "no pending requests"))
        (or outcome :ready)))))

(defn -main [& args]
  (let [options (parse-args args)]
    (cond
      (:help options) (usage)
      :else
      (let [root (root-dir options)]
        (if (:stop options)
          (stop! root)
          (if (:stop-agent options)
            (do
              (mark-supervision-stopped! root)
              (stop-agent! root)
              (clear-login-required! root))
          (let [agent-command (or (:agent-command options)
                                  (not-empty (System/getenv "SWARMFORGE_AGENT_COMMAND"))
                                  (default-agent-command root))]
            (fs/create-dirs (fs/path root ".swarmforge"))
            (clear-supervision-stopped! root)
            (spit (str (pid-file root))
                  (str (.pid (java.lang.ProcessHandle/current)) "\n"))
            (let [runner-pid (str (.pid (java.lang.ProcessHandle/current)))
                  dashboard (ensure-dashboard! root options)]
              (.addShutdownHook
               (Runtime/getRuntime)
               (Thread.
                (fn []
                  (when dashboard
                    (process/destroy-tree dashboard)
                    (fs/delete-if-exists
                     (fs/path root ".swarmforge" "pack_web.pid")))
                  (when (= runner-pid (running-pid root))
                    (fs/delete-if-exists (pid-file root))))))
              (if (:once options)
                (run-once! root agent-command options)
                (loop []
                  (when-not (= :exhausted
                               (run-once! root agent-command options))
                    (Thread/sleep (* 1000 (:interval options)))
                    (recur))))))))))))

(when (= (str *file*) (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
