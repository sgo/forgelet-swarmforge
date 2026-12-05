(ns swarmforge.stage-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [swarmforge.hermetic :as hermetic]))

(def repo-root (fs/cwd))
(def stage-script (fs/path repo-root "swarmforge" "scripts" "stage.bb"))
(def pack-web-test (fs/path repo-root "test" "swarmforge" "pack_web_test.bb"))

(load-file (str stage-script))

(def stage-operation-cache-var
  (get (ns-publics 'stage) '*operation-cache*))

(defn stage-call [name & args]
  (apply (deref (ns-resolve 'stage (symbol name))) args))

(defn with-stage-cache [f]
  (with-bindings {stage-operation-cache-var (atom {})}
    (f)))

(def stage-config
  {:task "fixture"
   :stages
   [{:name "spec"
     :approval :operator
     :spec ["spec.md" "features/extra.feature"]
     :stamp ["spec.md" "features"]}
    {:name "code"
     :runs [["sh" "-c" "mkdir -p target && echo code > target/code.txt"]]
     :evidence ["target/code.txt"]
     :stamp [:sources]}
    {:name "clean"
     :runs [["sh" "-c" "echo clean > target/clean.txt"]]
     :evidence ["target/clean.txt"]
     :stamp [:sources]}
    {:name "architect"
     :runs [["sh" "-c" "echo architect > target/architect.txt"]]
     :evidence ["target/architect.txt"]
     :stamp [:sources]}
    {:name "harden"
     :runs [["sh" "-c" "echo harden > target/harden.txt"]]
     :evidence ["target/harden.txt"]
     :stamp [:sources]}
    {:name "qa"
     :runs [["sh" "-c" "echo qa > target/qa.txt"]]
     :evidence ["target/qa.txt"]
     :stamp [:sources]}
    {:name "release"
     :optional true
     :runs [["sh" "-c" "echo release > target/release.txt"]]
     :evidence ["target/release.txt"]
     :stamp ["pom.xml"]}]})

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn delete-tree-best-effort [path]
  (try
    (fs/delete-tree path)
    (catch Exception _
      ;; A process-owned temporary object can disappear between listing and
      ;; visiting it. Test teardown must not turn that race into a gate failure.
      nil)))

(defn run-script [script root & args]
  (hermetic/guard! root (into [(str script)] args))
  (apply sh/sh
         (concat ["bb" (str script)]
                 args
                 [:dir (str root)])))

(defn run-stage [root & args]
  (apply run-script stage-script root args))

(defn run-stage-env [root env & args]
  (hermetic/guard! root (into [(str stage-script)] args))
  (apply sh/sh
         (concat ["bb" (str stage-script)]
                 args
                 [:dir (str root)
                  :env (merge {"PATH" (System/getenv "PATH")} env)])))

(defn run-pack-web-test [root & args]
  (apply run-script pack-web-test root args))

(defn state [root]
  (edn/read-string
   (slurp (str (fs/path root ".swarmforge" "stages" "fixture.edn")))))

(defn latest-proposal-id [root]
  (last (sort (keys (:proposals (state root))))))

(defn board-lane [root name]
  (let [file (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (some (fn [line]
            (let [[row-name lane] (str/split line #"\t" -1)]
              (when (= row-name name) lane)))
          (str/split-lines (slurp (str file))))))

(defn wait-until [predicate timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (predicate) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 25) (recur))))))

(defn stage-job-id-from-output [result]
  (some-> (re-find #"stage job (stage-job-[A-Za-z0-9._-]+):"
                   (str (:out result) (:err result)))
          second))

(defn stage-job-file [root id]
  (fs/path root ".swarmforge" "stage-jobs" (str id ".edn")))

(defn stage-job-exit-file [root id]
  (fs/path root ".swarmforge" "stage-jobs" (str id ".exit.edn")))

(defn stage-job [root id]
  (edn/read-string (slurp (str (stage-job-file root id)))))

(defn stage-job-exit [root id]
  (edn/read-string (slurp (str (stage-job-exit-file root id)))))

(declare fixture fixture-at commit-change! seed-single-agent-card!)

(defn short-job-env []
  {"STAGE_JOB_HEARTBEAT_MS" "50"
   "STAGE_JOB_POLL_MS" "20"
   "STAGE_JOB_HEARTBEAT_STALE_MS" "500"
   "STAGE_JOB_LAUNCH_GRACE_MS" "1000"})

(defn detached-fixture
  ([root command] (detached-fixture root command {}))
  ([root command stage-options]
   (fs/create-dirs root)
   (fixture-at root)
   (write-file
    (fs/path root "stages.edn")
    (pr-str {:task "fixture"
             :stages
             [(merge {:name "work"
                      :detached true
                      :runs [command]
                      :evidence ["target/result.txt"]
                      :stamp ["source.txt"]}
                     stage-options)]}))
   (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
   (write-file (fs/path root ".swarmforge" "board" "tasks.tsv")
               "fixture-card\twork\t2026-11-07T00:00:00Z\t2026-11-07T00:00:00Z\tfixture-task\t0\n")
   (write-file (fs/path root "source.txt") "source\n")
   (commit-change! root "detached stage fixture")
   root))

(defn detached-spec-config []
  (update stage-config :stages
          (fn [stages]
            (mapv (fn [stage]
                    (if (= "spec" (:name stage))
                      (assoc stage
                             :detached true
                             :runs []
                             :evidence [])
                      stage))
                  stages))))

(defn detached-spec-fixture []
  (let [root (fixture)]
    (write-file (fs/path root "stages.edn")
                (pr-str (detached-spec-config)))
    (seed-single-agent-card! root)
    (commit-change! root "detached spec stage")
    root))

(defn operator-detached-spec-fixture []
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-spec-forge."})
        root (fs/path forge "projects" "fixture")]
    (fs/create-dirs root)
    (fixture-at root)
    (write-file (fs/path root "stages.edn")
                (pr-str (detached-spec-config)))
    (seed-single-agent-card! root)
    (write-file (fs/path forge "swarmforge" "local-spec-approval.conf")
                "spec=operator\n")
    (commit-change! root "operator detached spec stage")
    {:forge forge :root root}))

(defn spec-job-files [root]
  (->> (fs/glob root ".swarmforge/stage-jobs/stage-job-spec-*.edn")
       (remove #(str/ends-with? (str %) ".exit.edn"))
       vec))

(defn reconcile-spec-job! [root id]
  (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 5000))
  (let [status (run-stage-env root (short-job-env) "status" "--json")]
    (is (zero? (:exit status)) (:err status))
    (json/parse-string (:out status) true)))

(defn seed-prior-approved-spec!
  [root old-card]
  (let [files ["spec.md" "features/extra.feature"]
        hash (stage-call "spec-hash" root files)]
    (write-file
     (fs/path root ".swarmforge" "stages" "fixture.edn")
     (pr-str
      {:task "fixture"
       :card old-card
       :complete {:tree "completed-tree" :card old-card}
       :proposals
       {"spec-prior"
        {:id "spec-prior"
         :card old-card
         :patterns ["spec.md" "features/extra.feature"]
         :files files
         :file "spec.md"
         :hash hash
         :at "2026-12-05T15:00:00Z"
         :status :approved
         :approved-at "2026-12-05T15:00:00Z"
         :approval-policy "prior approved spec"
         :words "approve"}}
       :stages
       {"spec" {:tree "completed-tree"
                :at "2026-12-05T15:00:00Z"
                :input_hash hash
                :evidence [{:proposal "spec-prior"
                            :hash hash
                            :files files}]
                :inputs files
                :job_id "stage-job-spec-prior"}}}))
    hash))

(defn remove-recorded-spec-stage! [root]
  (let [current (state root)
        updated (update current :stages dissoc "spec")]
    (write-file (fs/path root ".swarmforge" "stages" "fixture.edn")
                (pr-str updated))
    updated))

(defn handshake-job!
  [root id]
  (let [pid (.pid (java.lang.ProcessHandle/current))
        identity (stage-jobs/process-start-identity pid)
        job {:id id
             :project "fixture"
             :stage "work"
             :card "fixture-card"
             :card_name "fixture-card"
             :card_id "fixture-task"
             :tree "handshake-tree"
             :input_hash "handshake-input"
             :command_fingerprint "handshake-command"
             :status "succeeded"
             :pid pid
             :process_start_identity identity
             :timeout_seconds 60
             :created_at (stage-jobs/now)
             :heartbeat_at (stage-jobs/now)
             :progress "command completed"}]
    (stage-jobs/atomic-write-edn! (stage-jobs/job-file root id) job)
    (stage-jobs/atomic-write-edn!
     (stage-jobs/exit-file root id)
     {:job_id id
      :command_fingerprint "handshake-command"
      :status "succeeded"
      :exit 0
      :finished_at (stage-jobs/now)
      :evidence []})
    job))

(defn active-job!
  [root id overrides]
  (let [pid (.pid (java.lang.ProcessHandle/current))
        identity (stage-jobs/process-start-identity pid)
        now (stage-jobs/now)
        job (merge {:id id
                    :status "running"
                    :stage "harden"
                    :card "harden-card"
                    :card_name "harden-card"
                    :card_id "harden-task"
                    :requested_lane "harden"
                    :role "agent"
                    :created_at now
                    :started_at now
                    :heartbeat_at now
                    :pid pid
                    :process_start_identity identity
                    :command_pid pid
                    :command_start_identity identity
                    :command_fingerprint "matrix-command"
                    :timeout_seconds 3600
                    :progress "command 1/1 started"}
                   overrides)]
    (write-file (stage-jobs/log-file root id)
                "[stage-job] command 1/1 started\n")
    (stage-jobs/atomic-write-edn! (stage-jobs/job-file root id) job)
    job))

(defn handshake-event! [job event]
  {:event event
   :job_id (:id job)
   :project (:project job)
   :stage (:stage job)
   :card_id (:card_id job)
   :tree (:tree job)
   :input_hash (:input_hash job)
   :command_fingerprint (:command_fingerprint job)
   :supervisor_pid (:pid job)
   :supervisor_start_identity (:process_start_identity job)
   :exit_status "succeeded"
   :exit 0})

(defn fixture-at [root]
  (sh/sh "git" "init" "-q" :dir (str root))
  (sh/sh "git" "config" "user.email" "test@example.com" :dir (str root))
  (sh/sh "git" "config" "user.name" "Test User" :dir (str root))
  (write-file (fs/path root ".gitignore") "target/\n.swarmforge/\n")
  (write-file (fs/path root "pom.xml")
              "<project><modules><module>core</module></modules></project>\n")
  (write-file (fs/path root "core" "pom.xml") "<project/>\n")
  (write-file (fs/path root "core" "src" "main" "Main.java") "class Main {}\n")
  (write-file (fs/path root "core" "src" "test" "MainTest.java")
              "class MainTest {}\n")
  (write-file (fs/path root "spec.md") "# Fixture spec\n\nA fixture.\n")
  (write-file (fs/path root "features" "extra.feature")
              "Feature: extra\n\n  Scenario: extra\n    Given a fixture\n")
  (write-file (fs/path root ".swarmforge" "roles.tsv")
              (format "agent\tmaster\t%s\tfixture-agent\tAgent\tcodex\ttask\n" root))
  (write-file (fs/path root "stages.edn") (pr-str stage-config))
  (sh/sh "git" "add" "-A" :dir (str root))
  (sh/sh "git" "commit" "-q" "-m" "fixture" :dir (str root))
  root)

(defn fixture []
  (fixture-at (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage."})))

(defn commit-change! [root message]
  (let [add (sh/sh "git" "add" "-A" :dir (str root))
        commit (sh/sh "git" "commit" "-q" "-m" message :dir (str root))]
    (when-not (and (zero? (:exit add)) (zero? (:exit commit)))
      (throw (ex-info "fixture commit failed"
                      {:add add :commit commit})))))

(defn scoped-stage-config []
  {:task "fixture"
   :stages
   [{:name "spec"
     :approval :operator
     :spec ["spec.md" "features/extra.feature"]
     :stamp ["spec.md" "features/extra.feature"]}
    {:name "code"
     :runs [["sh" "-c" "mkdir -p target && echo code > target/code.txt"]]
     :evidence ["target/code.txt"]
     :stamp [:sources]}
    {:name "clean"
     :runs [["sh" "-c" "echo clean > target/clean.txt"]]
     :evidence ["target/clean.txt"]
     :stamp ["core/src/main"]}
    {:name "architect"
     :runs [["sh" "-c" "echo architect > target/architect.txt"]]
     :evidence ["target/architect.txt"]
     :stamp ["scripts/harness.sh"]}
    {:name "harden"
     :runs [["sh" "-c" "echo harden > target/harden.txt"]]
     :evidence ["target/harden.txt"]
     :stamp ["build.edn"]}
    {:name "qa"
     :runs [["sh" "-c" "echo qa > target/qa.txt"]]
     :evidence ["target/qa.txt"]
     :stamp [:features]}
    {:name "docs"
     :runs [["sh" "-c" "echo docs > target/docs.txt"]]
     :evidence ["target/docs.txt"]
     :stamp ["README.md" "spec.md"]}
    {:name "deploy"
     :runs [["sh" "-c" "echo deploy > target/deploy.txt"]]
     :evidence ["target/deploy.txt"]
     :stamp ["core/pom.xml"]}]})

(defn scoped-fixture []
  (let [root (fixture)]
    (write-file (fs/path root "scripts" "harness.sh") "#!/bin/sh\nexit 0\n")
    (write-file (fs/path root "build.edn") "{:build :fixture}\n")
    (write-file (fs/path root "README.md") "# Fixture\n")
    (write-file (fs/path root "stages.edn") (pr-str (scoped-stage-config)))
    (commit-change! root "scoped stage fixture")
    root))

(defn legacy-input-files [root pattern]
  (let [glob? (boolean (re-find #"[*?\[\]]" pattern))]
    (cond
      (= pattern ".") (->> (fs/glob root "**")
                           (filter fs/regular-file?)
                           (sort))
      glob? (->> (fs/glob root pattern)
                 (filter fs/regular-file?)
                 (sort))
      (fs/directory? (fs/path root pattern))
      (->> (fs/glob root (str pattern "/**"))
           (filter fs/regular-file?)
           (sort))
      (fs/regular-file? (fs/path root pattern)) [(fs/path root pattern)]
      :else [])))

(declare parse-stage-outcome result-outcome)

(def outcome-code-fixtures
  [["No stages.edn in project" "STAGE_CONFIG_MISSING"]
   ["No :stages in file" "STAGE_CONFIG_INVALID"]
   ["Unknown stage: code" "STAGE_UNKNOWN"]
   ["Stage code is blocked by: spec" "STAGE_BLOCKED"]
   ["More than one active card: a, b" "STAGE_ACTIVE_CARD_AMBIGUOUS"]
   ["Could not select the routed board card" "STAGE_ACTIVE_CARD_MISSING"]
   ["Cannot advance spec approval: active card a is not on the board"
    "STAGE_CARD_INVALID"]
   ["No current approved proposal for the active spec bundle" "STAGE_SPEC_MISSING"]
   ["Spec proposal(s) already pending: spec-1" "STAGE_SPEC_PENDING"]
   ["The spec changed since it was proposed; propose it again" "STAGE_SPEC_CHANGED"]
   ["Proposal spec-1 is already approved; approval is single-use"
    "STAGE_APPROVAL_INVALID"]
   ["Stage cannot start while orphaned stage job old is unknown"
    "STAGE_JOB_ORPHANED"]
   ["stage job old is failed; inspect it and retry explicitly" "STAGE_JOB_FAILED"]
   ["stage job old is timed-out; inspect it and retry explicitly"
    "STAGE_JOB_TIMED_OUT"]
   ["stage job old is cancelled; inspect it and retry explicitly"
    "STAGE_JOB_CANCELLED"]
   ["stage job old is unknown; inspect it and retry explicitly" "STAGE_JOB_UNKNOWN"]
   ["Unknown stage job: old" "STAGE_JOB_NOT_FOUND"]
   ["Stage job old is not running" "STAGE_CANCEL_NOT_ALLOWED"]
   ["Only a failed, timed-out, cancelled, interrupted or unknown stage job can be retried"
    "STAGE_RETRY_NOT_ALLOWED"]
   ["Evidence missing: target/report.json" "STAGE_EVIDENCE_MISSING"]
   ["The working tree is not committed:" "STAGE_TREE_DIRTY"]
   ["No HEAD commit; commit the project first" "STAGE_HEAD_MISSING"]
   ["Stages not current: code, clean" "STAGE_NOT_CURRENT"]
   ["Task report must include both sections" "STAGE_REPORT_INVALID"]
   ["Unknown option: --bad" "STAGE_INPUT_INVALID"]
   ["Stage command failed: command" "STAGE_COMMAND_FAILED"]
   ["unclassified helper problem" "STAGE_HELPER_FAILED"]])

(deftest stage-outcomes-are-stable-bounded-and-transport-neutral
  (let [root (fixture)]
    (try
      (let [success (run-stage root "status" "--json")
            unknown (run-stage root "check" "not-a-stage")
            success-outcome (result-outcome success)
            unknown-outcome (result-outcome unknown)]
        (is (zero? (:exit success)) (:err success))
        (is (= "success" (:status success-outcome)))
        (is (= "STAGE_OK" (:code success-outcome)))
        (is (not (zero? (:exit unknown))))
        (is (= "STAGE_UNKNOWN" (:code unknown-outcome)))
        (is (= 1 (:exit_code unknown-outcome)))
        (is (str/includes? (:err unknown) "Unknown stage: not-a-stage"))
        (is (seq (:remediation unknown-outcome))))

      (doseq [[message expected] outcome-code-fixtures]
        (is (= expected (stage-call "classify-stage-outcome" message))
            message))

      (let [envelope
            (stage-call
             "stage-outcome-envelope"
             nil
             "STAGE_EVIDENCE_MISSING"
             (str "/Users/private/project token ghp_1234567890abcdefghijkl "
                  (apply str (repeat 1000 "x")))
             nil
             1)]
        (is (= "forgelet.stage.outcome/v1" (:version envelope)))
        (is (<= (count (:reason envelope)) 600))
        (is (not (str/includes? (:reason envelope) "/Users/private")))
        (is (not (str/includes? (:reason envelope) "ghp_"))))

      (is (nil? (parse-stage-outcome
                 "STAGE_OUTCOME_JSON: {\"version\":\"wrong\"}")))
      (is (nil? (parse-stage-outcome "STAGE_OUTCOME_JSON: not-json")))
      (finally
        (fs/delete-tree root)))))

(deftest rooted-input-expansion-preserves-declared-path-semantics
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-inputs."})]
    (try
      (doseq [[path content]
              [["src/root.txt" "root\n"]
               ["src/main/Main.java" "class Main {}\n"]
               ["src/main/nested/Helper.java" "class Helper {}\n"]
               ["src/test/MainTest.java" "class MainTest {}\n"]
               ["modules/a/build.gradle.kts" "plugins {}\n"]
               ["modules/b/build.gradle.kts" "plugins {}\n"]
               ["modules/a/nested/ignored.txt" "not a module build\n"]]]
        (write-file (fs/path root path) content))
      (with-stage-cache
        (fn []
          (doseq [pattern ["."
                           "src/root.txt"
                           "src/main"
                           "src/*.txt"
                           "**/*.txt"
                           "modules/*/build.gradle.kts"
                           "missing/**"]]
            (is (= (mapv str (legacy-input-files root pattern))
                   (mapv str (stage-call "input-files" root pattern)))
                pattern))))
      (finally
        (fs/delete-tree root)))))

(deftest input-expansion-cache-is-scoped-to-one-stage-command
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-cache."})]
    (try
      (write-file (fs/path root "src" "main" "Main.java") "class Main {}\n")
      (with-stage-cache
        (fn []
          (let [before (mapv str (stage-call "input-files" root "src/main"))]
            (write-file (fs/path root "src" "main" "Later.java")
                        "class Later {}\n")
            (is (= before
                   (mapv str (stage-call "input-files" root "src/main")))))))
      (is (some #(str/ends-with? % "Later.java")
                (mapv str (stage-call "input-files" root "src/main"))))
      (finally
        (fs/delete-tree root)))))

(def evidence-task-requirement
  (str "# evidence-card\n\n"
       "## Requirement\n\n"
       "Keep the real requirement stable.\n\n"))

(def evidence-task-report
  (str "## Verification\n\n"
       "Focused gates will run.\n\n"
       "## Operator acceptance\n\n"
       "None.\n"))

(defn evidence-only-fixture []
  (let [root (fixture)
        config {:task "fixture"
                :stages
                [{:name "spec"
                  :approval :operator
                  :spec ["tasks/evidence-card.md" "features"]
                  :stamp ["tasks/evidence-card.md" "features"]}
                 {:name "code"
                  :runs [["true"]]
                  :evidence []
                  :stamp ["source.txt" "bb.edn"]}
                 {:name "clean"
                  :runs [["sh" "-c" "mkdir -p target && echo clean > target/clean.txt"]]
                  :evidence ["target/clean.txt"]
                  :stamp ["test.txt" "bb.edn"]}
                 {:name "deploy"
                  :runs [["true"]]
                  :evidence []
                  :stamp ["source.txt"]}]}]
    (write-file (fs/path root "stages.edn") (pr-str config))
    (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
    (write-file (fs/path root ".swarmforge" "board" "tasks.tsv")
                "evidence-card\tspec\t2026-11-07T00:00:00Z\t2026-11-07T00:00:00Z\tevidence-task\t0\n")
    (write-file (fs/path root "tasks" "evidence-card.md")
                (str evidence-task-requirement evidence-task-report))
    (write-file (fs/path root "features" "requirement.feature")
                "Feature: stable requirement\n")
    (write-file (fs/path root "source.txt") "source\n")
    (write-file (fs/path root "test.txt") "test\n")
    (write-file (fs/path root "bb.edn") "{}\n")
    (write-file (fs/path root "README.md") "# Evidence fixture\n")
    (write-file (fs/path root "docs" "manual.md") "# Manual\n")
    (commit-change! root "evidence-only fixture")
    root))

(defn run-evidence-stages! [root]
  (run-stage root "propose" "spec"
             "tasks/evidence-card.md" "features/requirement.feature")
  (doseq [stage ["code" "clean" "deploy"]]
    (let [result (run-stage root "check" stage)]
      (when-not (zero? (:exit result))
        (throw (ex-info (str stage " stage failed") result))))))

(defn stage-statuses [root]
  (let [status (-> (run-stage root "status" "--json")
                   :out
                   (json/parse-string true))]
    (into {} (map (juxt :name :status)) (:stages status))))

(def outcome-prefix "STAGE_OUTCOME_JSON:")

(defn parse-stage-outcome [text]
  (when-let [line (some #(when (str/starts-with? % outcome-prefix) %)
                        (str/split-lines (or text "")))]
    (try
      (let [value (json/parse-string
                   (str/trim (subs line (count outcome-prefix)))
                   true)]
        (when (and (= "forgelet.stage.outcome/v1" (:version value))
                   (string? (:status value))
                   (string? (:code value))
                   (string? (:reason value))
                   (string? (:remediation value))
                   (integer? (:exit_code value)))
          value))
      (catch Exception _ nil))))

(defn result-outcome [result]
  (parse-stage-outcome (str (:out result) "\n" (:err result))))

(defn run-scoped-stages! [root]
  (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
  (run-stage root "approve" (latest-proposal-id root) "--words" "approve")
  (doseq [stage ["code" "clean" "architect" "harden" "qa" "docs" "deploy"]]
    (let [result (run-stage root "check" stage)]
      (when-not (zero? (:exit result))
        (throw (ex-info (str stage " stage failed") result))))))

(declare seed-single-agent-card!)

(defn task-report
  [acceptance]
  (str "# fixture-card\n\n"
       "## Verification\n\n"
       "Automated gates: 418 tests, 2,662 assertions. Source pushed.\n\n"
       "## Operator acceptance\n\n"
       acceptance "\n"))

(defn operator-acceptance-fixture
  [acceptance]
  (let [root (scoped-fixture)]
    (write-file (fs/path root "tasks" "fixture-card.md")
                (task-report acceptance))
    (commit-change! root "add fixture-card task report")
    (seed-single-agent-card! root)
    (run-scoped-stages! root)
    root))

(defn write-stage-completion-hook! [root body]
  (let [hook (fs/path root "swarmforge" "hooks" "card-complete.sh")]
    (write-file hook (str "#!/bin/sh\n" body))
    (fs/set-posix-file-permissions hook "rwxr-xr-x")
    hook))

(deftest stage-complete-runs-the-completion-hook-once-after-done
  (let [root (operator-acceptance-fixture "None.")
        origin (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-origin."})
        hook-log (fs/path root ".swarmforge" "hook-runs")
        hook-env (fs/path root ".swarmforge" "hook-env")]
    (try
      (is (zero? (:exit (sh/sh "git" "init" "--bare" "-q" (str origin)))))
      (is (zero? (:exit (sh/sh "git" "-C" (str root)
                               "remote" "add" "origin" (str origin)))))
      (write-stage-completion-hook!
       root
       (str "board_lane=$(awk -F '\\t' '$1 == ENVIRON[\"SWARMFORGE_TASK\"] { print $2 }' "
            "\"$SWARMFORGE_PROJECT/.swarmforge/board/tasks.tsv\")\n"
            "printf 'ran %s %s\\n' \"$SWARMFORGE_TASK\" \"$board_lane\" >> .swarmforge/hook-runs\n"
            "env | sort > .swarmforge/hook-env\n"
            "branch=$(git rev-parse --abbrev-ref HEAD)\n"
            "git push origin \"$branch\"\n"))
      (commit-change! root "add stage completion hook")
      (let [head (str/trim (:out (sh/sh "git" "-C" (str root)
                                         "rev-parse" "HEAD")))
            branch (str/trim
                    (:out (sh/sh "git" "-C" (str root)
                                 "rev-parse" "--abbrev-ref" "HEAD")))
            completions
            (mapv deref
                  [(future
                     (run-stage-env root
                                    {"UNRELATED_CALLER_SECRET" "must-not-reach-hook"}
                                    "complete"))
                   (future
                     (run-stage-env root
                                    {"UNRELATED_CALLER_SECRET" "must-not-reach-hook"}
                                    "complete"))])
            replay (run-stage root "complete")
            environment (slurp (str hook-env))
            canonical-root (str (fs/canonicalize root))]
        (doseq [result completions]
          (is (zero? (:exit result)) (str (:err result) (:out result))))
        (is (zero? (:exit replay)) (:err replay))
        (is (= (str "ran fixture-card done\n")
               (slurp (str hook-log))))
        (is (= 1 (count (str/split-lines (slurp (str hook-log))))))
        (is (= "done" (board-lane root "fixture-card")))
        (is (= head
               (str/trim
                (:out (sh/sh "git" "--git-dir" (str origin)
                             "rev-parse" (str "refs/heads/" branch))))))
        (is (str/includes? environment "SWARMFORGE_EVENT=card-complete\n"))
        (is (str/includes?
             environment
             (str "SWARMFORGE_PROJECT=" canonical-root "\n")))
        (is (str/includes? environment "SWARMFORGE_TASK=fixture-card\n"))
        (is (str/includes? environment (str "SWARMFORGE_BRANCH=" branch "\n")))
        (is (str/includes? environment (str "SWARMFORGE_COMMIT=" head "\n")))
        (is (str/includes? environment "SWARMFORGE_FROM=stage\n"))
        (is (str/includes? environment "SWARMFORGE_ROLE=agent\n"))
        (is (not (str/includes? environment "UNRELATED_CALLER_SECRET")))
        (is (= "completed" (get-in (state root) [:complete :hook :status])))
        (is (not (str/includes? (:out replay) "--- hook card-complete")))
        (is (not (fs/exists? (fs/path root "swarmforge/scripts/stage.sh"))))
        (is (not (fs/exists? (fs/path root "swarmforge/scripts/stage.bb")))))
      (finally
        (fs/delete-tree root)
        (fs/delete-tree origin)))))

(deftest stage-complete-reports-a-failed-push-without-replaying-it
  (let [root (operator-acceptance-fixture "None.")
        hook-log (fs/path root ".swarmforge" "hook-runs")]
    (try
      (is (zero? (:exit (sh/sh "git" "-C" (str root)
                               "remote" "add" "origin"
                               (str (fs/path root "missing-origin.git"))))))
      (write-stage-completion-hook!
       root
       (str "echo ran >> .swarmforge/hook-runs\n"
            "branch=$(git rev-parse --abbrev-ref HEAD)\n"
            "git push origin \"$branch\"\n"))
      (commit-change! root "add failing stage completion hook")
      (let [completed-at (str/trim
                          (:out (sh/sh "git" "-C" (str root)
                                       "rev-parse" "HEAD")))
            failed (run-stage root "complete")
            replay (run-stage root "complete")]
        (is (zero? (:exit failed)) (:err failed))
        (is (str/includes? (:out failed) "HOOK_FAILED card-complete fixture-card"))
        (is (= "done" (board-lane root "fixture-card")))
        (is (= "failed" (get-in (state root) [:complete :hook :status])))
        (is (= (get-in (state root) [:complete :tree])
               (:tree (json/parse-string
                       (:out (run-stage root "status" "--json")) true))))
        (is (= "ran\n" (slurp (str hook-log))))
        (is (zero? (:exit replay)) (:err replay))
        (is (not (str/includes? (:out replay) "--- hook card-complete")))
        (is (= "ran\n" (slurp (str hook-log))))
        (is (= completed-at
               (str/trim
                (:out (sh/sh "git" "-C" (str root) "rev-parse" "HEAD"))))))
      (finally
        (fs/delete-tree root)))))

(defn seed-single-agent-card!
  ([root] (seed-single-agent-card! root "fixture-card"))
  ([root name]
   (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
   (write-file (fs/path root ".swarmforge" "board" "tasks.tsv")
               (str name "\tspec\t2026-11-07T00:00:00Z\t"
                    "2026-11-07T00:00:00Z\tfixture-task\t0\n"))))

(deftest a-fixture-walks-every-stage
  (let [root (fixture)]
    (try
      (testing "the spec is proposed and approved"
        (let [propose (run-stage root "propose" "spec"
                                 "spec.md" "features/extra.feature")]
          (is (zero? (:exit propose)) (:err propose))
          (is (str/includes? (:out propose) "spec proposal"))
          (is (not (contains? (get-in (state root)
                                      [:proposals (latest-proposal-id root)])
                              :body))
              "proposal bodies are transient, not stage state"))
        (let [approve (run-stage root "approve" (latest-proposal-id root)
                                 "--words" "approve")]
          (is (zero? (:exit approve)) (:err approve))
          (is (= "spec" (board-lane root "fixture")))))

      (testing "the ordered stages run"
        (doseq [stage ["code" "clean" "architect" "harden" "qa"]]
          (let [result (run-stage root "check" stage)]
            (is (zero? (:exit result))
                (str stage " failed: " (:err result)))))
        (is (empty? (stage-jobs/jobs root))
            "short stages stay in the foreground and create no detached job"))

      (testing "list names the discovered reactor inputs"
        (let [result (run-stage root "list")]
          (is (zero? (:exit result)) (:err result))
          (is (str/includes? (:out result) "core/src/main"))
          (is (re-find #"release\s+n/a" (:out result)))))

      (testing "the committed tree completes"
        (let [complete (run-stage root "complete")]
          (is (zero? (:exit complete)) (:err complete))
          (is (str/includes? (:out complete) "complete: fixture"))))

      (testing "status --json reports the same state"
        (let [result (run-stage root "status" "--json")
              parsed (json/parse-string (:out result) true)]
          (is (zero? (:exit result)) (:err result))
          (is (= "fixture" (:task parsed)))
          (is (every? #(= "done" (:status %))
                      (remove #(= "release" (:name %)) (:stages parsed))))
          (is (some? (:complete parsed)))
          (is (= "fully complete" (:completion_status parsed)))
          (is (= "not-recorded"
                 (get-in parsed [:operator_acceptance :status])))))
      (finally
        (fs/delete-tree root)))))

(deftest detached-stage-job-reconciles-once-after-client-disconnect
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-job-forge."})
        root (fs/path forge "projects" "fixture")
        command ["sh" "-c"
                 (str "mkdir -p target; "
                      "printf 'run\\n' >> target/count.txt; "
                      "sleep 1; "
                      "printf 'passed\\n' > target/result.txt")]
        started (System/nanoTime)]
    (try
      (detached-fixture root command)
      (write-file (fs/path forge ".swarmforge" "open-projects") "fixture\n")

      (let [launch (run-stage-env root (short-job-env) "check" "work")
            launch-ms (/ (- (System/nanoTime) started) 1000000.0)
            id (stage-job-id-from-output launch)]
        (is (zero? (:exit launch)) (:err launch))
        (is (string? id))
        (is (< launch-ms 3000.0)
            (format "detached launch blocked for %.0f ms" launch-ms))
        (is (wait-until
             #(let [job (stage-job root id)]
                (and (:pid job) (:process_start_identity job)
                     (fs/regular-file? (stage-jobs/log-file root id))))
             2000))
        (let [job-output (run-stage-env root (short-job-env) "job" id "--json")
              jobs-output (run-stage-env root (short-job-env) "jobs" "--json")]
          (is (zero? (:exit job-output)) (:err job-output))
          (is (zero? (:exit jobs-output)) (:err jobs-output))
          (is (= id (:id (json/parse-string (:out job-output) true))))
          (is (some #(= id (:id %))
                    (json/parse-string (:out jobs-output) true))))

        (let [running (stage-jobs/view root id)
              running-job (:job running)
              snapshot (-> (run-pack-web-test root "--test-state" (str root))
                           :out
                           (json/parse-string true))]
          (is (= "waiting-for-job" (:status running)))
          (is (string? (:process_start_identity running-job)))
          (is (string? (:heartbeat_at running-job)))
          (is (string? (:command_fingerprint running-job)))
          (is (= 86400 (:timeout_seconds running-job)))
          (is (= "work" (:requested_lane running-job)))
          (is (fs/regular-file? (stage-jobs/log-file root id)))
          (is (false? (:idle snapshot)))
          (is (= "waiting-for-job"
                 (get-in snapshot [:work_in_flight 0 :state])))
          (is (= id (get-in snapshot [:work_in_flight 0 :stage_job :id])))
          (is (= "fixture-card"
                 (get-in snapshot [:work_in_flight 0 :stage_job :card])))
          (is (string?
               (get-in snapshot [:work_in_flight 0 :stage_job :progress])))
          (is (integer?
               (get-in snapshot [:work_in_flight 0 :stage_job
                                 :elapsed_seconds])))
          (is (= id (get-in snapshot [:stage_jobs 0 :id])))
          (is (str/starts-with?
               (get-in snapshot [:tasks 0 :status])
               (str "Waiting for " id)))
          (is (false?
               (:idle ((requiring-resolve
                        'forge-runtime-upgrade/idle-state)
                       forge))))
          (is (= "waiting-for-job"
                 (:status (stage-jobs/view root id)))))

        (spit (str (fs/path root ".swarmforge" "board" "tasks.tsv"))
              "next-card\tqueued\t2026-11-07T00:00:00Z\t2026-11-07T00:00:00Z\tnext-task\t0\n"
              :append true)
        (let [promotion (run-script
                         (fs/path repo-root "swarmforge" "scripts" "pack_board.bb")
                         root "complete-promote"
                         "--name" "fixture-card" "--root" (str root))]
          (is (zero? (:exit promotion)) (:err promotion))
          (is (str/includes? (:out promotion) "WAITING_STAGE_JOB"))
          (is (= "queued" (board-lane root "next-card"))))

        (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 5000))
        (let [exit-record (stage-job-exit root id)
              before-count (slurp (str (fs/path root "target" "count.txt")))
              reconciled (run-stage-env root (short-job-env) "status" "--json")
              parsed (json/parse-string (:out reconciled) true)
              stage-statuses (into {} (map (juxt :name :status)
                                           (:stages parsed)))
              after-count (slurp (str (fs/path root "target" "count.txt")))
              pending-dir (fs/path root ".swarmforge" "dashboard"
                                   "requests" "pending")
              request-file (fs/path pending-dir (str "req-" id ".request"))]
          (is (= "succeeded" (:status exit-record)))
          (is (zero? (:exit reconciled)) (:err reconciled))
          (is (= "done" (get stage-statuses "work")))
          (is (= before-count after-count))
          (is (= "run\n" after-count))
          (is (fs/regular-file? request-file))
          (let [request (slurp (str request-file))]
            (is (str/includes? request
                               (str "Work complete for stage job " id)))
            (is (str/includes? request "event_source: stage-job\n"))
            (is (str/includes? request "event_kind: stage-completion\n"))
            (is (str/includes? request "reply_policy: none\n")))
          (is (= 1
                 (count
                  (filter #(str/includes?
                            (slurp (str %))
                            (str "Work complete for stage job " id))
                          (fs/list-dir pending-dir)))))
          (is (= #{"yield-ready" "terminal"}
                 (set (map :event (stage-jobs/events root id)))))
          (is (= "joined" (:handshake_status (stage-job root id))))
          (is (= "completed" (get-in parsed [:job :state]))))
          (let [job (stage-job root id)]
            (is (= (str "req-" id) (:wake_request_id job)))
            (is (not (stage-jobs/process-live? (:pid job))))
            (is (not (stage-jobs/process-live? (:command_pid job)))))

        (let [check (run-stage-env root (short-job-env) "check" "work")
              count-after-check (slurp (str (fs/path root "target" "count.txt")))]
          (is (zero? (:exit check)) (:err check))
          (is (= "run\n" count-after-check))
          (is (str/includes? (:out check) "done from consumed stage job")))

        (let [again (run-stage-env root (short-job-env) "status" "--json")
              jobs (stage-jobs/jobs root)]
          (is (zero? (:exit again)) (:err again))
          (is (= "completed"
                 (get-in (json/parse-string (:out again) true)
                         [:job :state])))
          (is (= 1 (count (filter #(= id (:id %)) jobs))))
          (is (empty? (stage-jobs/blocking-views root))))

        (let [elapsed-ms (/ (- (System/nanoTime) started) 1000000.0)]
          (is (< elapsed-ms 120000.0)
              (format "short detached lifecycle took %.0f ms" elapsed-ms))
          (println (format "detached lifecycle E2E duration: %.0f ms"
                           elapsed-ms))))
      (finally
        (delete-tree-best-effort forge)))))

(deftest automatic-detached-spec-launch-records-and-reuses-current-approval
  (let [root (detached-spec-fixture)]
    (try
      (let [launch (run-stage-env root (short-job-env) "check" "spec")
            id (stage-job-id-from-output launch)
            job (stage-job root id)
            current (state root)
            proposals (:proposals current)
            proposal-id (->> proposals vals (sort-by :at) last :id)]
        (is (zero? (:exit launch)) (:err launch))
        (is id)
        (is (string? (:input_hash job)))
        (is (= (:input_hash job)
               (get-in current [:stages "spec" :input_hash])))
        (is (= "forge policy: automatic spec approval"
               (get-in proposals [proposal-id :approval-policy])))
        (is (= :approved (get-in proposals [proposal-id :status])))
        (is (= "code" (board-lane root "fixture-card")))
        (is (= 1 (count proposals)))
        (is (= 1
               (count (fs/list-dir
                       (fs/path root ".swarmforge" "approvals" "resolved")))))
        (let [parsed (reconcile-spec-job! root id)]
          (is (= "done"
                 (some #(when (= "spec" (:name %)) (:status %))
                       (:stages parsed))))
          (is (= (:input_hash job)
                 (get-in (state root) [:stages "spec" :input_hash]))))

        ;; A second launch of the same approved bundle reuses the proposal and
        ;; resolution. Remove only the prior stage record so the launch is not
        ;; short-circuited by already-consumed evidence.
        (remove-recorded-spec-stage! root)
        (let [before (state root)
              second-launch (run-stage-env root (short-job-env)
                                            "check" "spec")
              second-id (stage-job-id-from-output second-launch)
              second-job (stage-job root second-id)]
          (is (zero? (:exit second-launch)) (:err second-launch))
          (is (= (:hash (get-in before [:proposals proposal-id]))
                 (:input_hash second-job)))
          (is (= 1 (count (:proposals (state root)))))
          (is (= 1
                 (count (fs/list-dir
                         (fs/path root ".swarmforge" "approvals" "resolved")))))
          (is (= "done"
                 (some #(when (= "spec" (:name %)) (:status %))
                       (:stages (reconcile-spec-job! root second-id))))))

        (write-file (fs/path root "spec.md")
                    "# Fixture spec\n\nA changed automatic spec bundle.\n")
        (commit-change! root "change detached spec")
        (remove-recorded-spec-stage! root)
        (let [changed-launch (run-stage-env root (short-job-env)
                                             "check" "spec")
              changed-id (stage-job-id-from-output changed-launch)
              changed-job (stage-job root changed-id)
              changed (state root)]
          (is (zero? (:exit changed-launch)) (:err changed-launch))
          (is (not= (:input_hash job) (:input_hash changed-job)))
          (is (= 2 (count (:proposals changed))))
          (is (= (:input_hash changed-job)
                 (get-in changed [:stages "spec" :input_hash])))
          (is (= "code" (board-lane root "fixture-card")))
          (reconcile-spec-job! root changed-id)))
      (finally
        (fs/delete-tree root)))))

(deftest sequential-automatic-spec-launches-bind-current-board-cards
  (let [root (detached-spec-fixture)
        old-card {:name "strict-card"
                  :id "strict-task"
                  :display "strict-card"
                  :lane "done"}
        board (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (try
      (seed-prior-approved-spec! root old-card)
      (write-file
       board
       (str "strict-card\tdone\t2026-12-05T14:59:00Z"
            "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"
            "player-controller-card\tspec\t2026-12-05T16:00:00Z"
            "\t2026-12-05T16:00:00Z\tplayer-controller-task\t0\n"))
      (is (stage-call "proposal-current?"
                      root
                      (get-in (state root) [:proposals "spec-prior"]))
          "the old approval still looks current by file hash alone")

      (let [launch (run-stage-env root (short-job-env) "check" "spec")
            id (stage-job-id-from-output launch)
            job (stage-job root id)
            current (state root)
            new-proposal
            (->> (:proposals current)
                 vals
                 (remove #(= "spec-prior" (:id %)))
                 (sort-by :at)
                 last)]
        (is (zero? (:exit launch)) (:err launch))
        (is (= "player-controller-task" (:card_id job)))
        (is (= "player-controller-card" (:card_name job)))
        (is (= "player-controller-task" (get-in current [:card :id])))
        (is (= "player-controller-task" (get-in new-proposal [:card :id])))
        (is (= (set (get-in current [:proposals "spec-prior" :files]))
               (set (:files new-proposal))))
        (is (= (stage-call "spec-hash" root (:files new-proposal))
               (:hash new-proposal)))
        (is (= :approved (get-in current [:proposals "spec-prior" :status])))
        (is (= :approved (:status new-proposal)))
        (is (= old-card (get-in current [:complete :card])))
        (is (= "done" (board-lane root "strict-card")))
        (is (= "code" (board-lane root "player-controller-card")))
        (reconcile-spec-job! root id)

        ;; A fresh process and a second current card must repeat the same
        ;; transition rather than reusing either prior card's approval.
        (write-file
         board
         (str "strict-card\tdone\t2026-12-05T14:59:00Z"
              "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"
              "player-controller-card\tdone\t2026-12-05T16:00:00Z"
              "\t2026-12-05T16:05:00Z\tplayer-controller-task\t0\n"
              "second-player-card\tspec\t2026-12-05T16:06:00Z"
              "\t2026-12-05T16:06:00Z\tsecond-player-task\t0\n"))
        (let [restarted (run-stage-env root (short-job-env)
                                       "check" "spec")
              second-id (stage-job-id-from-output restarted)
              second-job (stage-job root second-id)
              after-second (state root)
              latest
              (->> (:proposals after-second)
                   vals
                   (sort-by :at)
                   last)]
          (is (zero? (:exit restarted)) (:err restarted))
          (is (= "second-player-task" (:card_id second-job)))
          (is (= "second-player-card" (:card_name second-job)))
          (is (= "second-player-task" (get-in after-second [:card :id])))
          (is (= "second-player-task" (get-in latest [:card :id])))
          (is (= 3 (count (:proposals after-second))))
          (is (= "done" (board-lane root "strict-card")))
          (is (= "done" (board-lane root "player-controller-card")))
          (is (= "code" (board-lane root "second-player-card")))
          (reconcile-spec-job! root second-id)))
      (finally
        (fs/delete-tree root)))))

(deftest detached-spec-launch-honors-operator-approval
  (let [{:keys [forge root]} (operator-detached-spec-fixture)]
    (try
      (let [refused (run-stage-env root (short-job-env) "check" "spec")
            outcome (result-outcome refused)]
        (is (not (zero? (:exit refused))))
        (is (= "STAGE_SPEC_MISSING" (:code outcome)))
        (is (empty? (spec-job-files root)))
        (is (= "spec" (board-lane root "fixture-card")))
        (is (not (fs/exists? (fs/path root ".swarmforge" "stages" "fixture.edn")))))

      (let [proposal (run-stage root "propose" "spec"
                                "spec.md" "features/extra.feature")
            id (latest-proposal-id root)]
        (is (zero? (:exit proposal)) (:err proposal))
        (let [pending-launch (run-stage-env root (short-job-env)
                                             "check" "spec")
              outcome (result-outcome pending-launch)]
          (is (not (zero? (:exit pending-launch))))
          (is (= "STAGE_SPEC_PENDING" (:code outcome)))
          (is (empty? (spec-job-files root)))
          (is (= "spec" (board-lane root "fixture-card"))))
        (let [approved (run-stage root "approve" id "--words" "approve")]
        (is (zero? (:exit approved)) (:err approved))
        (is (= "code" (board-lane root "fixture-card")))
        (remove-recorded-spec-stage! root)
        (let [launch (run-stage-env root (short-job-env) "check" "spec")
              job-id (stage-job-id-from-output launch)
              job (stage-job root job-id)
              parsed (reconcile-spec-job! root job-id)]
          (is (zero? (:exit launch)) (:err launch))
          (is (= (get-in (state root) [:proposals id :hash])
                 (:input_hash job)))
          (is (= "done"
                 (some #(when (= "spec" (:name %)) (:status %))
                       (:stages parsed))))
          (is (= 1 (count (spec-job-files root))))
          (is (= 1 (count (:proposals (state root))))))))
      (finally
        (fs/delete-tree forge)))))

(deftest operator-spec-approval-never-reuses-a-completed-card
  (let [{:keys [forge root]} (operator-detached-spec-fixture)
        old-card {:name "strict-card"
                  :id "strict-task"
                  :display "strict-card"
                  :lane "done"}]
    (try
      (seed-prior-approved-spec! root old-card)
      (write-file
       (fs/path root ".swarmforge" "board" "tasks.tsv")
       (str "strict-card\tdone\t2026-12-05T14:59:00Z"
            "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"
            "player-controller-card\tspec\t2026-12-05T16:00:00Z"
            "\t2026-12-05T16:00:00Z\tplayer-controller-task\t0\n"))

      (let [refused (run-stage-env root (short-job-env) "check" "spec")
            outcome (result-outcome refused)]
        (is (not (zero? (:exit refused))))
        (is (= "STAGE_SPEC_MISSING" (:code outcome)))
        (is (empty? (spec-job-files root)))
        (is (= "spec" (board-lane root "player-controller-card")))
        (is (= :approved
               (get-in (state root) [:proposals "spec-prior" :status]))
            "the completed card's approval is left as historical evidence"))

      (let [proposal (run-stage root "propose" "spec"
                                "spec.md" "features/extra.feature")
            id (->> (:proposals (state root))
                    vals
                    (filter #(= "player-controller-task"
                                (get-in % [:card :id])))
                    (sort-by :at)
                    last
                    :id)]
        (is (zero? (:exit proposal)) (:err proposal))
        (is (= "player-controller-task"
               (get-in (state root) [:proposals id :card :id]))
            (pr-str (:proposals (state root))))
        (is (= :pending (get-in (state root) [:proposals id :status])))
        (let [pending (run-stage-env root (short-job-env) "check" "spec")]
          (is (not (zero? (:exit pending))))
          (is (= "STAGE_SPEC_PENDING" (:code (result-outcome pending))))
          (is (empty? (spec-job-files root))))
        (let [approved (run-stage root "approve" id "--words" "approve")
              launch (run-stage-env root (short-job-env) "check" "spec")
              job-id (stage-job-id-from-output launch)
              job (stage-job root job-id)
              current (state root)]
          (is (zero? (:exit approved)) (:err approved))
          (is (zero? (:exit launch)) (:err launch))
          (is (= "player-controller-task" (:card_id job)))
          (is (= "player-controller-card" (:card_name job)))
          (is (= "player-controller-task" (get-in current [:card :id])))
          (is (= :approved
                 (get-in current [:proposals "spec-prior" :status])))
          (is (= :approved (get-in current [:proposals id :status])))
          (is (= "done" (board-lane root "strict-card")))
          (is (= "code" (board-lane root "player-controller-card")))
          (reconcile-spec-job! root job-id)))
      (finally
        (fs/delete-tree forge)))))

(deftest detached-spec-launch-cannot-create-a-job-without-an-active-board-card
  (let [root (fixture)]
    (try
      (write-file (fs/path root "stages.edn")
                  (pr-str (detached-spec-config)))
      (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
      (commit-change! root "detached spec without board card")
      (let [launch (run-stage-env root (short-job-env) "check" "spec")]
        (is (not (zero? (:exit launch))))
        (is (empty? (spec-job-files root))))
      (finally
        (fs/delete-tree root)))))

(deftest detached-spec-launch-creates-no-job-when-approval-cannot-persist
  (let [root (detached-spec-fixture)
        config (stage-call "load-config" root)
        initial (stage-call "load-state" root (:task config))
        state (stage-call "hydrate-state-card" root config initial)
        save-state-var (ns-resolve 'stage 'save-state)]
    (try
      (is (thrown? Exception
                   (with-redefs-fn
                     {save-state-var
                      (fn [& _]
                        (throw (ex-info "simulated approval persistence failure" {})))}
                     #(stage-call "check!" root config state "spec"
                                  {:detach true}))))
      (is (empty? (spec-job-files root)))
      (is (= "spec" (board-lane root "fixture-card")))
      (is (not (fs/exists? (fs/path root ".swarmforge" "stages" "fixture.edn"))))
      (finally
        (fs/delete-tree root)))))

(deftest non-spec-stages-bind-the-current-board-card
  (testing "a foreground stage replaces a stale completed state card"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-current-foreground."})]
      (try
        (detached-fixture
         root
         ["sh" "-c" "mkdir -p target; echo ok > target/result.txt"]
         {:detached false})
        (let [board (fs/path root ".swarmforge" "board" "tasks.tsv")
              old-card {:name "old-card"
                        :id "old-task"
                        :display "old-card"
                        :lane "done"}]
          (write-file
           board
           (str "old-card\tdone\t2026-12-05T14:00:00Z"
                "\t2026-12-05T14:00:00Z\told-task\t0\n"
                "fixture-card\tspec\t2026-12-05T14:46:48Z"
                "\t2026-12-05T14:46:48Z\tfixture-task\t0\n"))
          (write-file
           (fs/path root ".swarmforge" "stages" "fixture.edn")
           (pr-str {:task "fixture"
                    :card old-card
                    :complete {:tree "old-tree" :card old-card}
                    :proposals {}
                    :stages {}}))
          (let [result (run-stage root "check" "work")]
            (is (zero? (:exit result)) (:err result)))
          (is (= "done" (board-lane root "old-card")))
          (is (= "work" (board-lane root "fixture-card")))
          (is (= {:name "fixture-card"
                  :id "fixture-task"
                  :created "2026-12-05T14:46:48Z"
                  :updated "2026-12-05T14:46:48Z"
                  :audit "0"
                  :lane "spec"
                  :display "fixture-card"}
                 (:card (state root))))
          (is (empty? (stage-jobs/jobs root))
              "foreground stages create no detached job"))
        (finally
          (delete-tree-best-effort root)))))

  (testing "a detached stage records and emits the current card identity"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-current-detached."})]
      (try
        (detached-fixture
         root
         ["sh" "-c" "mkdir -p target; echo ok > target/result.txt"])
        (let [board (fs/path root ".swarmforge" "board" "tasks.tsv")
              old-card {:name "old-card"
                        :id "old-task"
                        :display "old-card"
                        :lane "done"}]
          (write-file
           board
           (str "old-card\tdone\t2026-12-05T14:00:00Z"
                "\t2026-12-05T14:00:00Z\told-task\t0\n"
                "fixture-card\tspec\t2026-12-05T14:46:48Z"
                "\t2026-12-05T14:46:48Z\tfixture-task\t0\n"))
          (write-file
           (fs/path root ".swarmforge" "stages" "fixture.edn")
           (pr-str {:task "fixture"
                    :card old-card
                    :complete {:tree "old-tree" :card old-card}
                    :proposals {}
                    :stages {}}))
          (let [launch (run-stage-env root (short-job-env) "check" "work")
                id (stage-job-id-from-output launch)
                job (stage-job root id)]
            (is (zero? (:exit launch)) (:err launch))
            (is (= "fixture-card" (:card job)))
            (is (= "fixture-card" (:card_name job)))
            (is (= "fixture-task" (:card_id job)))
            (is (= "spec" (:requested_lane job)))
            (is (= "fixture-card" (get-in (state root) [:card :name])))
            (is (= "fixture-task" (get-in (state root) [:card :id])))
            (is (= "spec" (get-in (state root) [:card :lane])))
            (is (= "done" (board-lane root "old-card")))
            (is (= "work" (board-lane root "fixture-card")))
            (is (some #(and (= "yield-ready" (:event %))
                            (= "fixture-task" (:card_id %)))
                      (stage-jobs/events root id)))
            (is (wait-until
                 #(fs/regular-file? (stage-job-exit-file root id))
                 4000))
            (let [status (run-stage-env root (short-job-env) "status" "--json")
                  parsed (json/parse-string (:out status) true)]
              (is (zero? (:exit status)) (:err status))
              (is (= "done"
                     (get (into {} (map (juxt :name :status) (:stages parsed)))
                          "work")))
              (is (= "fixture-task" (get-in parsed [:card :id])))
              (is (= "done" (board-lane root "old-card")))
              (is (= "work" (board-lane root "fixture-card"))))))
        (finally
          (delete-tree-best-effort root))))))

(deftest non-spec-launch-fails-closed-without-one-active-card
  (doseq [[case-name board-text expected-code expected-message]
          [["zero"
            (str "fixture\tspec\t2026-12-05T14:00:00Z"
                 "\t2026-12-05T14:00:00Z\tfixture\t0\n"
                 "queued-card\tqueued\t2026-12-05T14:01:00Z"
                 "\t2026-12-05T14:01:00Z\tqueued-task\t0\n"
                 "done-card\tdone\t2026-12-05T14:02:00Z"
                 "\t2026-12-05T14:02:00Z\tdone-task\t0\n")
            "STAGE_ACTIVE_CARD_MISSING"
            "Could not select the routed board card"]
           ["ambiguous"
            (str "fixture-card\twork\t2026-12-05T14:00:00Z"
                 "\t2026-12-05T14:00:00Z\tfixture-task\t0\n"
                 "second-card\tspec\t2026-12-05T14:01:00Z"
                 "\t2026-12-05T14:01:00Z\tsecond-task\t0\n")
            "STAGE_ACTIVE_CARD_AMBIGUOUS"
            "More than one active card: fixture-card, second-card"]]]
    (let [root (fs/create-temp-dir
                {:dir "/tmp" :prefix (str "sf-stage-current-" case-name ".")})]
      (try
        (detached-fixture
         root
         ["sh" "-c" "mkdir -p target; echo ok > target/result.txt"])
        (let [board (fs/path root ".swarmforge" "board" "tasks.tsv")
              state-file (fs/path root ".swarmforge" "stages" "fixture.edn")]
          (write-file board board-text)
          (let [before (slurp (str board))
                launch (run-stage-env root (short-job-env) "check" "work")
                outcome (result-outcome launch)]
            (is (not (zero? (:exit launch))))
            (is (= expected-code (:code outcome)))
            (is (str/includes? (str (:err launch) (:out launch))
                               expected-message))
            (is (= before (slurp (str board)))
                "failed resolution does not mutate any board row")
            (is (empty? (stage-jobs/jobs root))
                "failed resolution creates no stage job")
            (is (not (fs/exists? state-file))
                "failed resolution does not persist a chosen card")))
        (finally
          (delete-tree-best-effort root))))))

(deftest stage-completion-creation-returns-the-persisted-request-id
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-completion-id."})
        job-id "stage-job-work-completion-identity"
        request-id (str "req-" job-id)
        script (fs/path repo-root "swarmforge" "scripts"
                        "pack_dashboard_request.bb")]
    (try
      (let [created (pack-dashboard-request/create-stage-completion! root job-id)
            replayed (pack-dashboard-request/create-stage-completion! root job-id)]
        (is (= request-id (:id created)))
        (is (= created replayed))
        (is (= request-id (:request-file-id created)))
        (is (pack-dashboard-request/stage-completion-record? created)))
      (let [created (run-script script root "create-stage-event"
                                "--root" (str root) "--job-id" job-id)
            replayed (run-script script root "create-stage-event"
                                 "--root" (str root) "--job-id" job-id)]
        (is (zero? (:exit created)) (:err created))
        (is (zero? (:exit replayed)) (:err replayed))
        (is (= request-id (str/trim (:out created))))
        (is (= request-id (str/trim (:out replayed)))))
      (finally
        (delete-tree-best-effort root)))))

(deftest stage-wake-handshake-rejects-untrusted-helper-identities
  (doseq [[case-name output]
          [["blank" ""]
           ["literal-nil" "nil\n"]
           ["other-job" "req-stage-job-work-handshake-other\n"]]]
    (let [root (fs/create-temp-dir
                {:dir "/tmp" :prefix (str "sf-wake-id-" case-name ".")})
          id "stage-job-work-handshake-identity"
          _job (handshake-job! root id)
          result
          (with-redefs-fn
            {(ns-resolve 'clojure.java.shell 'sh)
             (fn [& _]
               {:exit 0 :out output :err ""})}
            #(stage-call "queue-stage-job-wake!" root id "joined" [1 2]))]
      (try
        (is (false? result) case-name)
        (let [stored (stage-job root id)]
          (is (= "failed" (:handshake_status stored)) case-name)
          (is (not (contains? stored :wake_request_id)) case-name)
          (is (string? (:handshake_error stored)) case-name)
          (is (<= (count (:handshake_error stored)) 160) case-name)
          (is (string? (:wake_error stored)) case-name)
          (is (<= (count (:wake_error stored)) 160) case-name))
        (is (not (fs/exists?
                  (fs/path root ".swarmforge" "dashboard" "requests"
                           "pending" (str "req-" id ".request"))))
            case-name)
        (finally
          (delete-tree-best-effort root))))))

(deftest completion-handshake-joins-in-either-order-with-a-bounded-fallback
  (let [wait-var (get (ns-publics 'stage) 'handshake-wait-ms)
        with-short-wait #(with-redefs-fn {wait-var (constantly 500)} %)]
    (testing "terminal before yield joins through the filesystem watch"
      (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-handshake-terminal."})
            id "stage-job-work-handshake-terminal"
            job (handshake-job! root id)
            terminal (stage-jobs/append-event! root id (handshake-event! job "terminal"))
            appender (future
                       (Thread/sleep 50)
                       (stage-jobs/append-event! root id
                                                 (handshake-event! job "yield-ready")))]
        (try
          (with-short-wait
            #(is (= true
                    (stage-call "coordinate-stage-job-wake!" root id terminal))))
          @appender
          (let [events (stage-jobs/events root id)
                stored (stage-job root id)]
            (is (= ["terminal" "yield-ready"] (mapv :event events)))
            (is (= [1 2] (mapv :seq events)))
            (is (< (:offset (first events)) (:offset (second events))))
            (is (= "joined" (:handshake_status stored)))
            (is (= (str "req-" id) (:wake_request_id stored))))
          (finally
            (future-cancel appender)
            (delete-tree-best-effort root)))))

    (testing "yield before completion joins immediately"
      (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-handshake-yield."})
            id "stage-job-work-handshake-yield"
            job (handshake-job! root id)
            _yield (stage-jobs/append-event! root id
                                             (handshake-event! job "yield-ready"))
            terminal (stage-jobs/append-event! root id
                                               (handshake-event! job "terminal"))]
        (try
          (with-short-wait
            #(is (= true
                    (stage-call "coordinate-stage-job-wake!" root id terminal))))
          (let [stored (stage-job root id)]
            (is (= "joined" (:handshake_status stored)))
            (is (= (str "req-" id) (:wake_request_id stored))))
          (finally
            (delete-tree-best-effort root)))))

    (testing "terminal-only fallback still queues one wake"
      (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-handshake-fallback."})
            id "stage-job-work-handshake-fallback"
            job (handshake-job! root id)
            terminal (stage-jobs/append-event! root id
                                               (handshake-event! job "terminal"))]
        (try
          (with-redefs-fn {wait-var (constantly 50)}
            #(is (= true
                    (stage-call "coordinate-stage-job-wake!" root id terminal))))
          (let [stored (stage-job root id)]
            (is (= "fallback-terminal-only"
                   (:handshake_status stored)))
            (is (= (str "req-" id) (:wake_request_id stored))))
          (is (= 1
                 (count
                  (filter #(fs/regular-file? %)
                          [(fs/path root ".swarmforge" "dashboard"
                                    "requests" "pending"
                                    (str "req-" id ".request"))]))))
          (finally
            (delete-tree-best-effort root)))))

    (testing "scope mismatch fails closed without a wake"
      (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-handshake-scope."})
            id "stage-job-work-handshake-scope"
            job (handshake-job! root id)
            terminal (stage-jobs/append-event!
                      root id
                      (assoc (handshake-event! job "terminal")
                             :card_id "another-card"))]
        (try
          (with-short-wait
            #(is (string?
                  (stage-call "coordinate-stage-job-wake!" root id terminal))))
          (is (= "failed" (:handshake_status (stage-job root id))))
          (is (not (fs/exists?
                    (fs/path root ".swarmforge" "dashboard"
                             "requests" "pending"
                             (str "req-" id ".request")))))
          (finally
            (delete-tree-best-effort root)))))))

(deftest detached-supervisor-heartbeats-while-the-child-runs
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-heartbeat."})]
    (try
      (detached-fixture
       root
       ["sh" "-c" "mkdir -p target; sleep 2; echo ok > target/result.txt"])
      (let [launch (run-stage-env root (short-job-env) "check" "work"
                                  "--timeout-seconds" "10")
            id (stage-job-id-from-output launch)
            _ (is (zero? (:exit launch)) (:err launch))
            _ (is (wait-until
                   #(some? (:heartbeat_at (stage-job root id))) 1000))
            initial (:heartbeat_at (stage-job root id))]
        (is (wait-until
             #(not= initial (:heartbeat_at (stage-job root id)))
             1500))
        (let [cancel (run-stage-env root (short-job-env) "cancel" id)]
          (is (zero? (:exit cancel)) (:err cancel))
          (is (wait-until
               #(and (fs/regular-file? (stage-job-exit-file root id))
                     (= "cancelled" (:status (stage-job-exit root id))))
               3000))))
      (finally
        (delete-tree-best-effort root)))))

(deftest detached-failures-require-explicit-retry-and-cancel-cleans-child
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-failure."})]
    (try
      (detached-fixture
       root
       ["sh" "-c"
        (str "mkdir -p target; sleep 2; "
             "printf 'should-not-exist\\n' > target/cancelled-hit.txt")])
      (let [launch (run-stage-env root (short-job-env) "check" "work"
                                  "--timeout-seconds" "1")
            id (stage-job-id-from-output launch)]
        (is (zero? (:exit launch)) (:err launch))
        (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 4000))
        (let [exit-record (stage-job-exit root id)
              status (run-stage-env root (short-job-env) "status" "--json")
              parsed (json/parse-string (:out status) true)]
          (is (= "timed-out" (:status exit-record)))
          (is (zero? (:exit status)) (str (:out status) (:err status)))
          (is (= "timed-out"
                 (get (into {} (map (juxt :name :status) (:stages parsed)))
                      "work"))
              (pr-str parsed))
          (is (= "timed-out" (get-in parsed [:job :state]))))
        (let [without-retry (run-stage-env root (short-job-env) "check" "work")]
          (is (not (zero? (:exit without-retry))))
          (is (str/includes? (str (:out without-retry) (:err without-retry))
                             "retry explicitly")))
        (let [retry (run-stage-env root (short-job-env) "retry" id)
              retry-id (stage-job-id-from-output retry)]
          (is (zero? (:exit retry)) (:err retry))
          (is (string? retry-id))
          (is (wait-until #(some? (:pid (stage-job root retry-id))) 2000))
          (let [cancel (run-stage-env root (short-job-env) "cancel" retry-id)]
            (is (zero? (:exit cancel)) (:err cancel))
            (is (wait-until
                 #(and (fs/regular-file? (stage-job-exit-file root retry-id))
                       (= "cancelled"
                          (:status (stage-job-exit root retry-id))))
                 4000))
            (is (not (fs/exists?
                      (fs/path root "target" "cancelled-hit.txt"))))
            (let [job (stage-job root retry-id)]
              (is (not (stage-jobs/process-live? (:command_pid job))))))))
      (finally
        (delete-tree-best-effort root)))))

(deftest detached-job-fails-closed-on-changed-stamps-and-invalid-identity
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-invalid."})]
    (try
      (detached-fixture
       root
       ["sh" "-c" "mkdir -p target; sleep 2; printf 'ok\\n' > target/result.txt"])
      (let [launch (run-stage-env root (short-job-env) "check" "work")
            id (stage-job-id-from-output launch)
            _ (is (zero? (:exit launch)) (:err launch))
            _ (is (wait-until #(some? (:pid (stage-job root id))) 2000))
            future-time (str (.plusSeconds (java.time.Instant/now) 40))]
        (is (= "waiting-for-job"
               (:status (stage-jobs/view root id))))
        (is (= "heartbeat-stale"
               (:status (stage-jobs/view root id future-time))))
        (fs/delete (stage-jobs/log-file root id))
        (is (= "unknown" (:status (stage-jobs/view root id))))
        (write-file (stage-jobs/log-file root id) "")
        (is (= "waiting-for-job" (:status (stage-jobs/view root id))))
        (let [unrelated-pid (.pid (java.lang.ProcessHandle/current))]
          (is (false? (stage-jobs/process-matches?
                       unrelated-pid "not-the-original-process")))
          (is (true? (stage-jobs/process-live? unrelated-pid))
              "identity mismatch must not make an unrelated live PID cancellable"))
        (write-file (fs/path root "source.txt") "changed during job\n")
        (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 4000))
        (let [status (run-stage-env root (short-job-env) "status" "--json")
              parsed (json/parse-string (:out status) true)
              statuses (into {} (map (juxt :name :status) (:stages parsed)))]
          (is (= "failed" (get statuses "work")))
          (is (= "failed" (get-in parsed [:job :state])))
          (is (false? (:idle (-> (run-pack-web-test root "--test-state" (str root))
                                 :out
                                 (#(json/parse-string % true)))))))
        (let [job (stage-job root id)]
          (if (stage-jobs/process-matches? (:pid job) (:process_start_identity job))
            (run-stage-env root (short-job-env) "cancel" id)
            nil)))
      (finally
        (delete-tree-best-effort root)))))

(deftest detached-terminal-failures-never-become-success
  (testing "a nonzero command fails without automatic retry"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-exit."})]
      (try
        (detached-fixture root ["sh" "-c" "exit 7"])
        (let [launch (run-stage-env root (short-job-env) "check" "work")
              id (stage-job-id-from-output launch)]
          (is (zero? (:exit launch)) (:err launch))
          (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 3000))
          (is (= 7 (:exit (stage-job-exit root id))))
          (is (= "failed" (:status (stage-job-exit root id))))
          (let [check (run-stage-env root (short-job-env) "check" "work")]
            (is (not (zero? (:exit check))))
            (is (str/includes? (str (:out check) (:err check))
                               "retry explicitly"))))
        (finally
          (delete-tree-best-effort root)))))

  (testing "missing evidence is a failed gate"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-evidence."})]
      (try
        (detached-fixture root ["true"])
        (let [launch (run-stage-env root (short-job-env) "check" "work")
              id (stage-job-id-from-output launch)]
          (is (zero? (:exit launch)) (:err launch))
          (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 3000))
          (is (= "failed" (:status (stage-job-exit root id))))
          (is (str/includes? (:reason (stage-job-exit root id))
                             "Evidence missing")))
        (finally
          (delete-tree-best-effort root)))))

  (testing "evidence changed after exit is refused"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-evidence-change."})]
      (try
        (detached-fixture root ["sh" "-c" "mkdir -p target; echo ok > target/result.txt"])
        (let [launch (run-stage-env root (short-job-env) "check" "work")
              id (stage-job-id-from-output launch)]
          (is (zero? (:exit launch)) (:err launch))
          (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 3000))
          (write-file (fs/path root "target" "result.txt") "changed\n")
          (let [status (run-stage-env root (short-job-env) "status" "--json")
                parsed (json/parse-string (:out status) true)]
            (is (zero? (:exit status)) (:err status))
            (is (= "failed"
                   (get (into {} (map (juxt :name :status) (:stages parsed)))
                        "work")))
            (is (= "failed" (get-in parsed [:job :state])))))
        (finally
          (delete-tree-best-effort root)))))

  (testing "a malformed exit record is unknown, not successful"
    (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-malformed."})]
      (try
        (detached-fixture root ["sh" "-c" "mkdir -p target; echo ok > target/result.txt"])
        (let [launch (run-stage-env root (short-job-env) "check" "work")
              id (stage-job-id-from-output launch)]
          (is (zero? (:exit launch)) (:err launch))
          (is (wait-until #(fs/regular-file? (stage-job-exit-file root id)) 3000))
          (is (wait-until
               #(not= "waiting-for-job"
                      (:status (stage-jobs/view root id)))
               2000))
          (write-file (stage-job-exit-file root id) "{broken\n")
          (let [status (run-stage-env root (short-job-env) "status" "--json")
                parsed (json/parse-string (:out status) true)]
            (is (zero? (:exit status)) (:err status))
            (is (contains?
                 #{"failed" "unknown"}
                 (get (into {} (map (juxt :name :status) (:stages parsed)))
                      "work")))
            (is (contains? #{"failed" "unknown"}
                           (get-in parsed [:job :state])))))
        (finally
          (delete-tree-best-effort root)))))

  (testing "a stale identity keeps an otherwise idle project non-idle"
    (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-stale-forge."})
          root (fs/path forge "projects" "fixture")
          id "stage-job-work-stale-fixture"
          current-pid (.pid (java.lang.ProcessHandle/current))]
      (try
        (detached-fixture root ["true"])
        (write-file (fs/path root ".swarmforge" "board" "tasks.tsv")
                    "")
        (write-file (fs/path forge ".swarmforge" "open-projects") "fixture\n")
        (stage-jobs/atomic-write-edn!
         (stage-jobs/job-file root id)
         {:id id
          :status "running"
          :stage "work"
          :card "fixture-card"
          :card_name "fixture-card"
          :card_id "fixture-task"
          :role "agent"
          :requested_lane "work"
          :created_at "2026-11-22T00:00:00Z"
          :started_at "2026-11-22T00:00:00Z"
          :heartbeat_at "2026-11-22T00:00:00Z"
          :pid current-pid
          :process_start_identity "not-this-process"
          :command_fingerprint "stale"
          :timeout_seconds 60})
        (let [snapshot (-> (run-pack-web-test root "--test-state" (str root))
                           :out
                           (json/parse-string true))]
          (is (= "heartbeat-stale"
                 (get-in snapshot [:stage_jobs 0 :status])))
          (is (false? (:idle snapshot)))
          (is (false?
               (:idle ((requiring-resolve
                        'forge-runtime-upgrade/idle-state)
                       forge)))))
        (finally
          (delete-tree-best-effort forge))))))

(deftest stage-job-projection-is-total-over-process-and-heartbeat-evidence
  (let [root (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-matrix."})
        pid (.pid (java.lang.ProcessHandle/current))
        identity (stage-jobs/process-start-identity pid)
        stale-at (str (.minusSeconds (java.time.Instant/now) 60))
        at (stage-jobs/now)
        cases
        [["verified" {:pid pid :process_start_identity identity}
          "waiting-for-job" "verified" "fresh"]
         ["unverified" {:pid pid :process_start_identity "not-this-process"}
          "identity-unverified" "unverified" "fresh"]
         ["stale" {:pid pid :process_start_identity identity
                   :heartbeat_at stale-at}
          "heartbeat-stale" "verified" "stale"]
         ["missing-process" {:pid 999999999
                             :process_start_identity "missing-process"}
          "process-missing" "missing" "fresh"]
         ["missing-heartbeat" {:pid pid :process_start_identity identity
                               :heartbeat_at nil}
          "heartbeat-stale" "verified" "missing"]]]
    (try
      (doseq [[name overrides expected-status expected-process expected-heartbeat]
              cases]
        (let [id (str "stage-job-harden-" name)
              _ (active-job! root id overrides)
              view (stage-jobs/view root id at)
              public (stage-jobs/public-view view at)]
          (is (= expected-status (:status view)) name)
          (is (= expected-process (:process_state view)) name)
          (is (= expected-heartbeat (:heartbeat_state view)) name)
          (is (stage-jobs/blocking-view? view) name)
          (is (= id (:id public)))
          (is (not (contains? public :pid)))
          (is (not (contains? public :process_start_identity)))
          (is (not (contains? public :command)))
          (when (= "identity-unverified" expected-status)
            (is (not (str/blank? (:diagnostic public)))))))

      ;; The projection is total over every process-identity/heartbeat
      ;; combination, including combinations that are not safe to act on yet.
      (doseq [[pid-mode identity-mode heartbeat-mode]
              (for [pid-mode [:current :missing]
                    identity-mode [:current :wrong :missing]
                    heartbeat-mode [:fresh :stale :missing]]
                [pid-mode identity-mode heartbeat-mode])]
        (let [id (str "stage-job-harden-matrix-"
                      (name pid-mode) "-" (name identity-mode) "-"
                      (name heartbeat-mode))
              _ (active-job!
                 root id
                 {:pid (if (= :current pid-mode) pid 999999999)
                  :process_start_identity
                  (case identity-mode
                    :current identity
                    :wrong "not-this-process"
                    :missing nil)
                  :heartbeat_at
                  (case heartbeat-mode
                    :fresh (stage-jobs/now)
                    :stale stale-at
                    :missing nil)})
              view (stage-jobs/view root id at)
              public (stage-jobs/public-view view at)]
          (is (contains? stage-jobs/blocking-statuses (:status view)))
          (is (map? public))
          (is (string? (:status public)))
          (is (not (contains? public :pid)))))

      (write-file (stage-jobs/job-file root "stage-job-harden-malformed")
                  "42\n")
      (let [view (stage-jobs/view root "stage-job-harden-malformed" at)
            public (stage-jobs/public-view view at)]
        (is (= "unknown" (:status view)))
        (is (stage-jobs/blocking-view? view))
        (is (= "unknown" (:status public)))
        (is (str/includes? (:diagnostic public) "malformed")))
      (finally
        (delete-tree-best-effort root)))))

(deftest pending-environment-bound-operator-acceptance-completes-and-persists
  (let [root (operator-acceptance-fixture
              (str "- owner: operator | environment: physical signed iPhone | "
                   "checks: Install the build and verify save/restore | "
                   "status: pending"))]
    (try
      (let [before (-> (run-stage root "status" "--json")
                       :out
                       (json/parse-string true))
            listed (run-stage root "list")]
        (is (= "automation complete; operator acceptance pending"
               (:completion_status before)))
        (is (= "pending" (get-in before [:operator_acceptance :status])))
        (is (= 1 (count (get-in before [:operator_acceptance :entries]))))
        (is (str/includes? (:out listed)
                           "automation complete; operator acceptance pending"))
        (is (str/includes? (:out listed) "operator acceptance: pending"))
        (is (str/includes? (:out listed) "physical signed iPhone")))
      (let [complete (run-stage root "complete")
            status (-> (run-stage root "status" "--json")
                       :out
                       (json/parse-string true))
            stored (state root)]
        (is (zero? (:exit complete)) (:err complete))
        (is (str/includes? (:out complete) "operator acceptance: pending"))
        (is (str/includes? (:out complete) "physical signed iPhone"))
        (is (= "done" (board-lane root "fixture-card")))
        (is (= :pending
               (get-in stored [:complete :operator_acceptance :status])))
        (is (= "physical signed iPhone"
               (get-in stored
                       [:complete :operator_acceptance :entries 0 :environment])))
        (is (= "automation complete; operator acceptance pending"
               (:completion_status status)))
        (is (= "pending" (get-in status [:operator_acceptance :status]))))
      (finally
        (fs/delete-tree root)))))

(deftest no-operator-acceptance-residual-completes-as-none
  (let [root (operator-acceptance-fixture "None.")]
    (try
      (let [complete (run-stage root "complete")
            status (-> (run-stage root "status" "--json")
                       :out
                       (json/parse-string true))]
        (is (zero? (:exit complete)) (:err complete))
        (is (str/includes? (:out complete) "operator acceptance: none"))
        (is (= "fully complete" (:completion_status status)))
        (is (= "none" (get-in status [:operator_acceptance :status])))
        (is (= [] (get-in status [:operator_acceptance :entries]))))
      (finally
        (fs/delete-tree root)))))

(deftest malformed-or-unsafe-operator-acceptance-is-refused
  (doseq [acceptance
          [(str "- owner: operator | environment: iPhone | checks: verify | "
                "status: maybe")
           (str "- owner: agent | environment: iPhone | checks: verify | "
                "status: pending")
           (str "- owner: operator | environment: /Users/operator/private | "
                "checks: verify | status: pending")
           (str "- owner: operator | environment: token "
                "ghp_1234567890abcdefghijklmnopqrstuvwxyz | "
                "checks: verify | status: pending")]]
    (let [root (operator-acceptance-fixture acceptance)]
      (try
        (let [complete (run-stage root "complete")]
          (is (not (zero? (:exit complete))))
          (is (re-find #"Operator acceptance" (str (:err complete) (:out complete))))
          (is (not= "done" (board-lane root "fixture-card")))
          (is (nil? (:complete (state root)))))
        (finally
          (fs/delete-tree root))))))

(deftest pending-acceptance-cannot-bypass-a-required-release-gate
  (let [root (scoped-fixture)
        config (scoped-stage-config)
        config (update config :stages conj
                       {:name "release"
                        :runs [["sh" "-c" "echo release-approved > target/release.txt"]]
                        :evidence ["target/release.txt"]
                        :stamp ["README.md"]})]
    (try
      (write-file (fs/path root "stages.edn") (pr-str config))
      (write-file (fs/path root "tasks" "fixture-card.md")
                  (task-report
                   (str "- owner: operator | environment: iPhone | "
                        "checks: sign and install | status: pending")))
      (commit-change! root "add required release gate and acceptance")
      (seed-single-agent-card! root)
      (run-scoped-stages! root)
      (let [complete (run-stage root "complete")]
        (is (not (zero? (:exit complete))))
        (is (str/includes? (str (:err complete) (:out complete))
                           "Stages not current: release"))
        (is (not= "done" (board-lane root "fixture-card"))))
      (finally
        (fs/delete-tree root)))))

(deftest evidence-only-commits-preserve-technical-stage-freshness
  (let [root (evidence-only-fixture)]
    (try
      (run-evidence-stages! root)
      (let [all-current {"spec" "done" "code" "done" "clean" "done"
                         "deploy" "done"}]
        (is (= all-current (stage-statuses root)))

        (write-file (fs/path root "README.md") "# Updated evidence fixture\n")
        (write-file (fs/path root "docs" "manual.md")
                    "# Updated manual\n\nNo runtime input changed.\n")
        (commit-change! root "documentation only")
        (is (= all-current (stage-statuses root)))

        (write-file
         (fs/path root "tasks" "evidence-card.md")
         (str evidence-task-requirement
              "## Verification\n\n"
              "Tests and clean completed.\n\n"
              "## Operator acceptance\n\n"
              "- owner: operator | environment: physical device | "
              "checks: verify the visible result | status: pending\n"))
        (commit-change! root "finalize task report")
        (is (= all-current (stage-statuses root)))
        (let [complete (run-stage root "complete")]
          (is (zero? (:exit complete)) (:err complete))
          (is (str/includes? (:out complete) "operator acceptance: pending"))
          (is (= :pending
                 (get-in (state root)
                         [:complete :operator_acceptance :status]))))

        (write-file
         (fs/path root "tasks" "evidence-card.md")
         (str evidence-task-requirement
              "## Verification\n\n"
              "Final report exists.\n\n"
              "## Operator acceptance\n\n"
              "- owner: operator | environment: iPhone | "
              "checks: verify | status: maybe\n"))
        (commit-change! root "malformed final report")
        (let [refused (run-stage root "complete")]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "Operator acceptance status"))))
      (finally
        (fs/delete-tree root)))))

(deftest genuine-source-test-and-configuration-changes-invalidate-stages
  (let [root (evidence-only-fixture)]
    (try
      (run-evidence-stages! root)
      (let [current {"spec" "done" "code" "done" "clean" "done"
                     "deploy" "done"}]
        (write-file (fs/path root "tasks" "evidence-card.md")
                    (str evidence-task-requirement
                         "Changed requirement.\n\n"
                         evidence-task-report))
        (commit-change! root "change task requirement")
        (is (= (assoc current "spec" "stale") (stage-statuses root)))
        (write-file (fs/path root "tasks" "evidence-card.md")
                    (str evidence-task-requirement evidence-task-report))
        (commit-change! root "restore task requirement")
        (is (= current (stage-statuses root)))

        (write-file (fs/path root "features" "requirement.feature")
                    "Feature: changed requirement\n")
        (commit-change! root "change feature")
        (is (= (assoc current "spec" "stale") (stage-statuses root)))
        (write-file (fs/path root "features" "requirement.feature")
                    "Feature: stable requirement\n")
        (commit-change! root "restore feature")

        (write-file (fs/path root "source.txt") "changed source\n")
        (commit-change! root "change source")
        (is (= (assoc current "code" "stale" "deploy" "stale")
               (stage-statuses root)))
        (write-file (fs/path root "source.txt") "source\n")
        (commit-change! root "restore source")

        (write-file (fs/path root "test.txt") "changed test\n")
        (commit-change! root "change test")
        (is (= (assoc current "clean" "stale") (stage-statuses root)))
        (write-file (fs/path root "test.txt") "test\n")
        (commit-change! root "restore test")

        (write-file (fs/path root "bb.edn") "{:changed true}\n")
        (commit-change! root "change bb configuration")
        (is (= (assoc current "code" "stale" "clean" "stale")
               (stage-statuses root)))
        (write-file (fs/path root "bb.edn") "{}\n")
        (commit-change! root "restore bb configuration")

        (fs/delete (fs/path root "test.txt"))
        (commit-change! root "delete test input")
        (is (= (assoc current "clean" "stale") (stage-statuses root)))
        (write-file (fs/path root "test.txt") "test\n")
        (commit-change! root "restore test input")
        (is (= current (stage-statuses root))))
      (finally
        (fs/delete-tree root)))))

(deftest queued-task-notes-do-not-stale-scoped-stage-evidence
  (let [root (scoped-fixture)]
    (try
      (run-scoped-stages! root)
      (let [all-done (zipmap ["spec" "code" "clean" "architect" "harden"
                              "qa" "docs" "deploy"]
                             (repeat "done"))
            before-tree (:tree (json/parse-string
                                (:out (run-stage root "status" "--json"))
                                true))]
        (is (= all-done (stage-statuses root)))
        (write-file (fs/path root "tasks" "queued-next-card.md")
                    "# queued-next-card\n\nWaiting behind the active card.\n")
        (commit-change! root "queue unrelated card")
        (let [status (-> (run-stage root "status" "--json")
                         :out
                         (json/parse-string true))]
          (is (not= before-tree (:tree status)))
          (is (= (:tree status) (:head-tree status)))
          (is (= all-done (into {} (map (juxt :name :status)) (:stages status)))))
        (let [complete (run-stage root "complete")]
          (is (zero? (:exit complete)) (:err complete))))
      (finally
        (fs/delete-tree root)))))

(deftest large-generated-trees-stay-out-of-status-fingerprints
  (let [root (scoped-fixture)]
    (try
      (run-scoped-stages! root)
      (doseq [index (range 1000)]
        (write-file
         (fs/path root "generated" (str "module-" (mod index 20))
                  (str "artifact-" index ".txt"))
         (str "generated " index "\n")))
      (doseq [index (range 200)]
        (write-file
         (fs/path root "target" "generated" (str "ignored-" index ".txt"))
         (str "ignored " index "\n")))
      (commit-change! root "add large generated tree")
      (let [started (System/nanoTime)
            status (-> (run-stage root "status" "--json")
                       :out
                       (json/parse-string true))
            elapsed-ms (/ (- (System/nanoTime) started) 1000000.0)
            inputs (set (mapcat :inputs (:stages status)))]
        (is (= {"spec" "done" "code" "done" "clean" "done"
                "architect" "done" "harden" "done" "qa" "done"
                "docs" "done" "deploy" "done"}
               (into {} (map (juxt :name :status)) (:stages status))))
        (is (not-any? #(or (= "generated" %)
                           (str/starts-with? % "generated/")
                           (str/starts-with? % "target/"))
                      inputs))
        (is (< elapsed-ms 10000.0)
            (format "status took %.0f ms with an unrelated generated tree"
                    elapsed-ms)))
      (finally
        (delete-tree-best-effort root)))))

(deftest stage-freshness-follows-exact-stamped-inputs-and-deletions
  (let [root (scoped-fixture)
        all-done (zipmap ["spec" "code" "clean" "architect" "harden"
                          "qa" "docs" "deploy"]
                         (repeat "done"))
        assert-statuses! (fn [expected]
                           (is (= expected (stage-statuses root))))
        status-json (fn []
                      (-> (run-stage root "status" "--json")
                          :out
                          (json/parse-string true)))]
    (try
      (run-scoped-stages! root)
      (assert-statuses! all-done)

      (testing "a dirty and then committed main-source edit stales code and clean"
        (write-file (fs/path root "core" "src" "main" "Main.java")
                    "class Main { int changed; }\n")
        (is (false? (:clean (status-json))))
        (assert-statuses! (assoc all-done "code" "stale" "clean" "stale"))
        (commit-change! root "change main source")
        (is (true? (:clean (status-json))))
        (assert-statuses! (assoc all-done "code" "stale" "clean" "stale"))
        (write-file (fs/path root "core" "src" "main" "Main.java")
                    "class Main {}\n")
        (commit-change! root "restore main source")
        (assert-statuses! all-done))

      (testing "a test-source edit stales only the source-consuming stages"
        (write-file (fs/path root "core" "src" "test" "MainTest.java")
                    "class MainTest { int changed; }\n")
        (commit-change! root "change test source")
        (assert-statuses! (assoc all-done "code" "stale"))
        (write-file (fs/path root "core" "src" "test" "MainTest.java")
                    "class MainTest {}\n")
        (commit-change! root "restore test source"))

      (testing "a pom edit stales source and deploy inputs"
        (write-file (fs/path root "core" "pom.xml")
                    "<project><name>changed</name></project>\n")
        (commit-change! root "change module pom")
        (assert-statuses! (assoc all-done "code" "stale" "deploy" "stale"))
        (write-file (fs/path root "core" "pom.xml") "<project/>\n")
        (commit-change! root "restore module pom"))

      (testing "a harness edit stales only architect"
        (write-file (fs/path root "scripts" "harness.sh")
                    "#!/bin/sh\nexit 1\n")
        (commit-change! root "change harness")
        (assert-statuses! (assoc all-done "architect" "stale"))
        (write-file (fs/path root "scripts" "harness.sh")
                    "#!/bin/sh\nexit 0\n")
        (commit-change! root "restore harness"))

      (testing "deleting a stamped build input stales harden"
        (fs/delete (fs/path root "build.edn"))
        (commit-change! root "delete build input")
        (assert-statuses! (assoc all-done "harden" "stale"))
        (write-file (fs/path root "build.edn") "{:build :fixture}\n")
        (commit-change! root "restore build input"))

      (testing "a feature edit stales spec and the feature-consuming stage"
        (write-file (fs/path root "features" "extra.feature")
                    "Feature: extra\n\n  Scenario: changed\n    Given a change\n")
        (commit-change! root "change feature")
        (assert-statuses! (assoc all-done "spec" "stale" "qa" "stale"))
        (write-file (fs/path root "features" "extra.feature")
                    "Feature: extra\n\n  Scenario: extra\n    Given a fixture\n")
        (commit-change! root "restore feature")
        (assert-statuses! all-done))

      (testing "a task-note edit stales spec and its note-consuming stage"
        (write-file (fs/path root "spec.md")
                    "# Fixture spec\n\nChanged contract.\n")
        (commit-change! root "change task note")
        (assert-statuses! (assoc all-done "spec" "stale" "docs" "stale"))
        (let [complete (run-stage root "complete")]
          (is (not (zero? (:exit complete))))
          (is (str/includes? (:err complete) "spec"))
          (is (str/includes? (:err complete) "docs"))))
        (write-file (fs/path root "spec.md") "# Fixture spec\n\nA fixture.\n")
        (commit-change! root "restore task note")
        (assert-statuses! all-done)
        (let [complete (run-stage root "complete")]
          (is (zero? (:exit complete)) (:err complete)))
      (finally
        (fs/delete-tree root)))))

(deftest unknown-stamp-inputs-widen-to-the-whole-tree-with-a-warning
  (let [root (scoped-fixture)
        config (update (scoped-stage-config) :stages
                       (fn [stages]
                         (mapv #(if (= "harden" (:name %))
                                  (assoc % :stamp [:not-a-known-input])
                                  %)
                               stages)))]
    (try
      (write-file (fs/path root "stages.edn") (pr-str config))
      (commit-change! root "widen harden stamp")
      (run-scoped-stages! root)
      (let [listing (run-stage root "list")]
        (is (str/includes? (:err listing) "unknown stamp input"))
        (is (str/includes? (:err listing) "widened to the whole tree")))
      (is (= "done" (get (stage-statuses root) "harden")))
      (write-file (fs/path root "tasks" "queued-next-card.md")
                  "# Queued card\n")
      (commit-change! root "queue card after widened harden")
      (is (= "stale" (get (stage-statuses root) "harden")))
      (let [complete (run-stage root "complete")]
        (is (not (zero? (:exit complete))))
        (is (str/includes? (:err complete) "harden")))
      (finally
        (fs/delete-tree root)))))

(deftest legacy-stage-records-without-input-hashes-are-stale
  (let [root (scoped-fixture)
        state-file (fs/path root ".swarmforge" "stages" "fixture.edn")]
    (try
      (run-scoped-stages! root)
      (let [legacy (update-in (state root) [:stages "harden"] dissoc :input_hash)]
        (write-file state-file (pr-str legacy)))
      (is (= "stale" (get (stage-statuses root) "harden")))
      (let [complete (run-stage root "complete")]
        (is (not (zero? (:exit complete))))
        (is (str/includes? (:err complete) "Stages not current: harden")))
      (is (nil? (get-in (state root) [:stages "harden" :input_hash])))
      (finally
        (fs/delete-tree root)))))

(deftest approved-spec-is-scoped-to-the-active-card
  (let [root (scoped-fixture)
        state-file (fs/path root ".swarmforge" "stages" "fixture.edn")]
    (try
      (run-scoped-stages! root)
      (let [next-state (assoc-in (state root) [:card :id] "next-card")]
        (write-file state-file (pr-str next-state)))
      (let [status (-> (run-stage root "status" "--json")
                       :out
                       (json/parse-string true))]
        (is (false? (:spec_approved status)))
        (is (= "stale" (get (into {} (map (juxt :name :status)) (:stages status))
                             "spec"))))
      (finally
        (fs/delete-tree root)))))

(deftest a-stage-refuses-out-of-order
  (let [root (fixture)]
    (try
      (let [result (run-stage root "check" "code")]
        (is (not (zero? (:exit result))))
        (is (str/includes? (:err result) "blocked by: spec")))
      (let [result (run-stage root "complete")]
        (is (not (zero? (:exit result))))
        (is (str/includes? (:err result) "Stages not current: spec")))
      (finally
        (fs/delete-tree root)))))

(deftest a-single-agent-maven-project-requires-a-required-local-install-stage
  (let [root (fixture)
        stages-file (fs/path root "stages.edn")]
    (try
      (seed-single-agent-card! root)
      (let [missing (run-stage root "complete")]
        (is (not (zero? (:exit missing))))
        (is (str/includes? (:err missing) "required deploy stage")))

      (write-file stages-file
                  (pr-str (update stage-config :stages conj
                                  {:name "deploy"
                                   :optional true
                                   :runs [["scripts/install-snapshot.sh"]]
                                   :stamp [:sources]})))
      (let [optional (run-stage root "complete")]
        (is (not (zero? (:exit optional))))
        (is (str/includes? (:err optional) "must not be optional")))

      (write-file stages-file
                  (pr-str (update stage-config :stages conj
                                  {:name "deploy"
                                   :runs [["scripts/install-snapshot.sh"]]
                                   :stamp [:sources]})))
      (let [required (run-stage root "complete")]
        (is (not (zero? (:exit required))))
        (is (not (str/includes? (:err required) "deploy stage")))
        (is (str/includes? (:err required) "working tree is not committed")))
      (finally
        (fs/delete-tree root)))))

(deftest approval-is-single-use-and-tied-to-the-spec
  (let [root (fixture)]
    (try
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [id (latest-proposal-id root)]
        (is (zero? (:exit (run-stage root "approve" id "--words" "approve"))))
        (let [again (run-stage root "approve" id "--words" "approve")]
          (is (not (zero? (:exit again))))
          (is (str/includes? (:err again) "single-use"))))

      (testing "editing the spec makes the approval stale"
        (write-file (fs/path root "spec.md") "# Changed spec\n")
        (let [result (run-stage root "list")]
          (is (re-find #"spec\s+stale" (:out result))))
        (let [result (run-stage root "complete")]
          (is (not (zero? (:exit result))))
          (is (str/includes? (:err result) "spec"))))

      (testing "a changed spec cannot be approved from the old proposal"
        (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
        (let [pending (latest-proposal-id root)]
          (write-file (fs/path root "spec.md") "# Changed again\n")
          (let [result (run-stage root "approve" pending "--words" "approve")]
            (is (not (zero? (:exit result))))
            (is (str/includes? (:err result) "changed")))))
      (finally
        (fs/delete-tree root)))))

(deftest a-single-agent-auto-approves-specs-by-default
  (let [root (fixture)
        approval-file (fn [id]
                        (fs/path root ".swarmforge" "handoffs"
                                 "pending_approval" (str id ".handoff")))]
    (try
      (seed-single-agent-card! root)
      (let [automatic (run-stage root "propose" "spec"
                                 "spec.md" "features/extra.feature")]
        (is (zero? (:exit automatic)) (:err automatic)))
      (let [first-id (latest-proposal-id root)]
        (is (= :approved (get-in (state root) [:proposals first-id :status])))
        (is (= "forge policy: automatic spec approval"
               (get-in (state root) [:proposals first-id :approval-policy])))
        (is (= "code" (board-lane root "fixture-card")))
        (is (= first-id (get-in (state root) [:stages "spec" :evidence 0 :proposal])))
        (is (nil? (get-in (state root) [:stages "code"])))
        (is (not (fs/exists? (fs/path root "target" "code.txt"))))
        (let [parsed (-> (run-stage root "status" "--json")
                         :out
                         (json/parse-string true))
              code-stage (some #(when (= "code" (:name %)) %) (:stages parsed))]
          (is (= "todo" (:status code-stage))))
        (is (not (fs/exists? (approval-file first-id))))
        (is (str/includes? (:out (run-stage root "list"))
                           "(automatic approval)"))
        (is (= "automatic"
               (-> (run-stage root "status" "--json")
                   :out
                   (json/parse-string true)
                   :spec_approval_mode)))

        (write-file (fs/path root "spec.md")
                    "# Fixture spec\n\nA correction found during implementation.\n")
        (let [correction (run-stage root "propose" "spec"
                                    "spec.md" "features/extra.feature")
              correction-id (latest-proposal-id root)]
          (is (zero? (:exit correction)) (:err correction))
          (is (str/includes? (:out correction) "Auto-approved"))
          (is (= :approved (get-in (state root) [:proposals correction-id :status])))
          (is (= "forge policy: automatic spec approval"
                 (get-in (state root) [:proposals correction-id :approval-policy])))
          (is (= "code" (board-lane root "fixture-card")))
          (is (nil? (get-in (state root) [:stages "code"])))
          (is (not (fs/exists? (approval-file correction-id)))))

        (let [current (state root)
              completed (assoc current :complete
                               {:tree "completed-tree"
                                :at (str (System/currentTimeMillis))
                                :card (:card current)})]
          (write-file (fs/path root ".swarmforge" "stages" "fixture.edn")
                      (pr-str completed)))
        (write-file (fs/path root "spec.md")
                    "# Fixture spec\n\nA new card changes the contract again.\n")
        (let [next-card (run-stage root "propose" "spec"
                                   "spec.md" "features/extra.feature")
              next-id (latest-proposal-id root)]
          (is (zero? (:exit next-card)) (:err next-card))
          (is (= :approved (get-in (state root) [:proposals next-id :status])))
          (is (not (fs/exists? (approval-file next-id))))))
      (finally
        (fs/delete-tree root)))))

(deftest a-forge-can-opt-a-single-agent-back-into-spec-approval
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-forge."})
        root (fs/path forge "projects" "fixture")]
    (try
      (fs/create-dirs root)
      (fixture-at root)
      (seed-single-agent-card! root)
      (write-file (fs/path forge "swarmforge" "local-spec-approval.conf")
                  "# Restore the explicit operator gate.\nspec=operator\n")
      (let [proposal (run-stage root "propose" "spec"
                                "spec.md" "features/extra.feature")
            id (latest-proposal-id root)
            approval (fs/path root ".swarmforge" "handoffs"
                             "pending_approval" (str id ".handoff"))]
        (is (zero? (:exit proposal)) (:err proposal))
        (is (= :pending (get-in (state root) [:proposals id :status])))
        (is (fs/regular-file? approval))
        (is (str/includes? (:out (run-stage root "list"))
                           "(operator approval)"))
        (is (= "operator"
               (-> (run-stage root "status" "--json")
                   :out
                   (json/parse-string true)
                   :spec_approval_mode)))
        (let [approved (run-stage root "approve" id "--words" "approve")]
          (is (zero? (:exit approved)) (:err approved))
          (is (= "code" (board-lane root "fixture-card")))
          (is (= id (get-in (state root) [:stages "spec" :evidence 0 :proposal])))
          (is (nil? (get-in (state root) [:stages "code"])))
          (is (not (fs/exists? (fs/path root "target" "code.txt"))))))
      (finally
        (fs/delete-tree forge)))))

(deftest spec-approval-refuses-a-missing-active-card
  (let [root (fixture)]
    (try
      (write-file (fs/path root ".swarmforge" "single-agent") "agent\n")
      (write-file (fs/path root ".swarmforge" "board" "tasks.tsv")
                  "unrelated\tqueued\t2026-11-07T00:00:00Z\t2026-11-07T00:00:00Z\tother\t0\n")
      (let [proposal (run-stage root "propose" "spec"
                                "spec.md" "features/extra.feature")]
        (is (not (zero? (:exit proposal))))
        (is (str/includes? (:err proposal) "active card fixture"))
        (is (= "queued" (board-lane root "unrelated"))))
      (finally
        (fs/delete-tree root)))))

(deftest correction-approval-does-not-demote-a-later-gate-lane
  (let [root (fixture)]
    (try
      (seed-single-agent-card! root)
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [board (fs/path root ".swarmforge" "board" "tasks.tsv")]
        (write-file board
                    (str/replace (slurp (str board)) "\tcode\t" "\tclean\t")))
      (write-file (fs/path root "spec.md")
                  "# Fixture spec\n\nA correction after the code gate.\n")
      (let [correction (run-stage root "propose" "spec"
                                  "spec.md" "features/extra.feature")]
        (is (zero? (:exit correction)) (:err correction))
        (is (= "clean" (board-lane root "fixture-card")))
        (is (nil? (get-in (state root) [:stages "code"]))))
      (finally
        (fs/delete-tree root)))))

(deftest a-pack-project-ignores-the-single-agent-approval-policy
  (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-stage-pack-forge."})
        root (fs/path forge "projects" "fixture")]
    (try
      (fs/create-dirs root)
      (fixture-at root)
      (write-file (fs/path forge "swarmforge" "local-spec-approval.conf")
                  "spec=automatic\n")
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [id (latest-proposal-id root)]
        (is (= :pending (get-in (state root) [:proposals id :status])))
        (is (str/includes? (:out (run-stage root "list"))
                           "(operator approval)")))
      (finally
        (fs/delete-tree forge)))))

(deftest an-old-proposal-body-is-compacted-when-state-is-loaded
  (let [root (fixture)
        state-file (fs/path root ".swarmforge" "stages" "fixture.edn")]
    (try
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [id (latest-proposal-id root)
            current (state root)
            legacy (assoc-in current [:proposals id :body]
                             (apply str (repeat 100000 "old proposal text\n")))]
        (write-file state-file (pr-str legacy))
        (is (> (fs/size state-file) 100000))
        (let [listing (run-stage root "list")]
          (is (zero? (:exit listing)) (:err listing)))
        (is (not (contains? (get-in (state root) [:proposals id]) :body)))
        (is (< (fs/size state-file) 20000)))
      (finally
        (fs/delete-tree root)))))

(deftest a-spec-proposal-reaches-the-dashboard-and-the-board
  (let [root (fixture)
        approval-file (fn [id]
                        (fs/path root ".swarmforge" "handoffs"
                                 "pending_approval" (str id ".handoff")))
        board-file (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (try
      (testing "proposing writes one stage approval and a spec card"
        (let [propose (run-stage root "propose" "spec"
                                 "spec.md" "features/extra.feature")
              id (latest-proposal-id root)]
          (is (zero? (:exit propose)) (:err propose))
          (is (str/includes? (:out propose) "phone's approvals room"))
          (is (fs/regular-file? (approval-file id)))
          (let [approval (slurp (str (approval-file id)))]
            (is (str/includes? approval "kind: stage-spec"))
            (is (str/includes? approval "to: operator"))
            (is (str/includes? approval "features/extra.feature"))
            (is (str/includes? approval "Fixture spec")))
          (is (re-find #"(?m)^fixture\tspec\t" (slurp (str board-file))))
          (is (str/includes?
               (slurp (str (fs/path root ".swarmforge" "board" "lanes.tsv")))
               "code"))
          (let [dashboard (json/parse-string
                           (:out (run-pack-web-test root "--test-state" (str root)))
                           true)
                approval (first (:approvals dashboard))]
            (is (= "stage-spec" (:kind approval)))
            (is (= "spec → operator" (:gate approval)))
            (is (= "Fixture spec" (:task approval))))))

      (testing "a new proposal replaces the old approval, and approving clears it"
        (let [old-id (latest-proposal-id root)]
          (run-stage root "propose" "spec" "spec.md" "features/extra.feature" "--replace")
          (let [new-id (latest-proposal-id root)]
            (is (not= old-id new-id))
            (is (not (fs/exists? (approval-file old-id))))
            (is (fs/regular-file? (approval-file new-id)))
            (is (zero? (:exit (run-stage root "approve" new-id "--words" "approve"))))
            (is (not (fs/exists? (approval-file new-id)))))))

      (testing "a stage check moves the card, and completion finishes it"
        (doseq [stage ["code" "clean" "architect" "harden" "qa"]]
          (is (zero? (:exit (run-stage root "check" stage)))))
        (is (re-find #"(?m)^fixture\tqa\t" (slurp (str board-file))))
        (is (zero? (:exit (run-stage root "complete"))))
        (is (re-find #"(?m)^fixture\tdone\t" (slurp (str board-file)))))
      (finally
        (fs/delete-tree root)))))

(deftest a-routed-card-is-carried-through-the-stage-tool
  (let [root (fixture)
        board-file (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (try
      (write-file board-file
                  (str "routed-card\tspec\t2026-10-24T08:00:00Z\t"
                       "2026-10-24T08:00:00Z\troute-123\t0\n"
                       "fixture\tspec\t2026-10-24T08:01:00Z\t"
                       "2026-10-24T08:01:00Z\tfixture\t0\n"))
      (let [propose (run-stage root "propose" "spec"
                               "spec.md" "features/extra.feature")
            id (latest-proposal-id root)
            approval (slurp (str (fs/path root ".swarmforge" "handoffs"
                                          "pending_approval" (str id ".handoff"))))
            board (slurp (str board-file))]
        (is (zero? (:exit propose)) (:err propose))
        (is (str/includes? approval "task: routed-card"))
        (is (str/includes? approval "task_id: route-123"))
        (is (re-find #"(?m)^routed-card\tspec\t.*\troute-123\t0$" board))
        (is (not (re-find #"(?m)^fixture\tspec\t" board)))
        (is (zero? (:exit (run-stage root "approve" id "--words" "approve")))))

      (doseq [stage ["code" "clean" "architect" "harden" "qa"]]
        (is (zero? (:exit (run-stage root "check" stage)))))
      (is (zero? (:exit (run-stage root "complete"))))
      (let [board (slurp (str board-file))]
        (is (re-find #"(?m)^routed-card\tdone\t.*\troute-123\t0$" board))
        (is (not (re-find #"(?m)^fixture\t" board))))
      (finally
        (fs/delete-tree root)))))

(deftest a-sent-back-spec-is-not-an-approval
  (let [root (fixture)]
    (try
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [id (latest-proposal-id root)]
        (let [reject (run-stage root "reject" id "--words" "split the scenario")]
          (is (zero? (:exit reject)) (:err reject))
          (is (str/includes? (:out reject) "sent back"))
          (is (= :sent_back (get-in (state root) [:proposals id :status])))
          (is (not (fs/exists?
                    (fs/path root ".swarmforge" "handoffs"
                             "pending_approval" (str id ".handoff")))))
          (let [check (run-stage root "check" "spec")]
            (is (not (zero? (:exit check))))
            (is (str/includes? (:err check) "No current approved proposal")))))
      (finally
        (fs/delete-tree root)))))

(deftest a-pending-spec-must-be-decided-or-explicitly-replaced
  (let [root (fixture)
        approval-file (fn [id]
                        (fs/path root ".swarmforge" "handoffs"
                                 "pending_approval" (str id ".handoff")))
        resolved-file (fn [id]
                        (fs/path root ".swarmforge" "approvals"
                                 "resolved" (str id ".edn")))]
    (try
      (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
      (let [first-id (latest-proposal-id root)]
        (let [blocked (run-stage root "propose" "spec"
                                 "spec.md" "features/extra.feature")]
          (is (not (zero? (:exit blocked))))
          (is (str/includes? (:err blocked) "already pending"))
          (is (str/includes? (:err blocked) first-id))
          (is (fs/regular-file? (approval-file first-id))))
        (let [replaced (run-stage root "propose" "spec"
                                  "spec.md" "features/extra.feature" "--replace")
              second-id (latest-proposal-id root)]
          (is (zero? (:exit replaced)) (:err replaced))
          (is (not= first-id second-id))
          (is (= :superseded (get-in (state root) [:proposals first-id :status])))
          (is (fs/regular-file? (resolved-file first-id)))
          (is (str/includes? (slurp (str (resolved-file first-id))) "superseded"))
          (is (not (fs/exists? (approval-file first-id))))
          (is (fs/regular-file? (approval-file second-id)))))
      (finally
        (fs/delete-tree root)))))

(deftest the-dashboard-decides-a-stage-spec-through-the-stage-tool
  (let [root (fixture)
        approval-file (fn [id]
                        (fs/path root ".swarmforge" "handoffs"
                                 "pending_approval" (str id ".handoff")))]
    (try
      (testing "accepting approves the proposal and clears the approval"
        (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
        (let [id (latest-proposal-id root)
              result (run-pack-web-test root "--test-approve" (str root) id)]
          (is (zero? (:exit result)) (:err result))
          (is (= :approved (get-in (state root) [:proposals id :status])))
          (is (not (fs/exists? (approval-file id))))))

      (testing "sending back records the operator's words and wakes the agent"
        (run-stage root "propose" "spec" "spec.md" "features/extra.feature")
        (let [id (latest-proposal-id root)
              result (run-pack-web-test root "--test-retry-task"
                                        (str root) id "split the scenario")]
          (is (zero? (:exit result)) (:err result))
          (is (= :sent_back (get-in (state root) [:proposals id :status])))
          (is (not (fs/exists? (approval-file id))))
          (let [pending (fs/path root ".swarmforge" "dashboard" "requests" "pending")
                bodies (when (fs/directory? pending)
                         (mapv #(slurp (str %)) (fs/list-dir pending)))]
            (is (some #(str/includes? % "split the scenario") bodies)))))
      (finally
        (fs/delete-tree root)))))
