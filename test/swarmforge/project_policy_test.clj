(ns swarmforge.project-policy-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [swarmforge.hermetic :as hermetic]))

(def repo-root (fs/cwd))
(def composer (str (fs/path repo-root "get-agent-project")))
(def stage-script (fs/path repo-root "swarmforge" "scripts" "stage.bb"))
(def project-policy-script
  (fs/path repo-root "swarmforge" "scripts" "project_policy.bb"))

(def expected-policy
  "# Forgelet project specification policy.\n")

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn executable! [path text]
  (write-file path text)
  (fs/set-posix-file-permissions path "rwxr-xr-x"))

(defn delete-tree! [path]
  (try
    (fs/delete-tree path)
    (catch Exception _
      nil)))

(defn tmp-dir [prefix]
  (fs/create-temp-dir {:dir "/tmp" :prefix prefix}))

(defn isolated-env [scratch extra]
  (let [home (fs/path scratch "tmp" "test-home")
        config (fs/path home ".config")
        cache (fs/path home ".cache")
        data (fs/path home ".local" "share")
        state (fs/path home ".local" "state")
        codex (fs/path home ".codex")
        runtime (fs/path scratch "tmp" "stage-runtime.json")
        project-env (fs/path scratch "tmp" "project-runtime.env")]
    (doseq [dir [home config cache data state codex
                 (fs/path scratch "tmp" "tmpdir")]]
      (fs/create-dirs dir))
    (merge
     {"HOME" (str home)
      "XDG_CONFIG_HOME" (str config)
      "XDG_CACHE_HOME" (str cache)
      "XDG_DATA_HOME" (str data)
      "XDG_STATE_HOME" (str state)
      "CODEX_HOME" (str codex)
      "TMPDIR" (str (fs/path scratch "tmp" "tmpdir"))
      "GIT_CONFIG_GLOBAL" "/dev/null"
      "GIT_CONFIG_NOSYSTEM" "1"
      "FORGELET_STAGE_RUNTIME_CONFIG" (str runtime)
      "SWARMFORGE_PROJECT_RUNTIME_ENV" (str project-env)
      "SWARMFORGE_STAGE_HELPER" ""
      "SWARMFORGE_MANAGED_RUNTIME_SYNC" ""
      "SWARMFORGE_ROLE" "agent"
      "PATH" (System/getenv "PATH")}
     extra)))

(defn run-shell [scratch env args]
  (hermetic/guard! scratch args)
  (apply sh/sh
         (concat args
                 [:dir (str scratch)
                  :env (isolated-env scratch env)])))

(defn fixture-forge []
  (let [forge (tmp-dir "sf-project-policy.")]
    (fs/create-dirs (fs/path forge "projects"))
    (fs/copy-tree (fs/path repo-root "swarmforge" "scripts")
                  (fs/path forge "swarmforge" "scripts")
                  {:replace-existing true})
    (write-file
     (fs/path forge ".swarmforge" "roles.tsv")
     (format "lieutenant\tmaster\t%s\tswarmforge-lieutenant\tLieutenant\tgrok\ttask\n"
             forge))
    (write-file
     (fs/path forge "swarmforge" "constitution" "articles" "engineering.prompt")
     "engineering\n")
    forge))

(defn create-project! [forge name & args]
  (run-shell forge {}
             (concat [composer "--forge" (str forge)] args [name])))

(defn stage-config [project]
  (edn/read-string (slurp (str (fs/path project "stages.edn")))))

(defn policy-file [project]
  (fs/path project "swarmforge" "spec-policy.conf"))

(defn stage-for [config name]
  (some #(when (= name (:name %)) %) (:stages config)))

(defn git [project env & args]
  (run-shell project env
             (concat ["git" "-c" "user.name=Fixture"
                      "-c" "user.email=fixture@example.com"]
                     args)))

(defn run-stage [project env & args]
  (run-shell project env
             (concat ["bb" (str stage-script)] args ["--root" (str project)])))

(defn board-lane [project name]
  (some (fn [line]
          (let [[row-name lane] (str/split line #"\t" -1)]
            (when (= name row-name) lane)))
        (str/split-lines
         (slurp (str (fs/path project ".swarmforge" "board" "tasks.tsv"))))))

(defn state [project task]
  (edn/read-string
   (slurp (str (fs/path project ".swarmforge" "stages" (str task ".edn"))))))

(defn stage-job-id [result]
  (some-> (re-find #"stage job (stage-job-[A-Za-z0-9._-]+):"
                   (str (:out result) (:err result)))
          second))

(defn wait-for-path [path timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (fs/regular-file? path) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 25) (recur))))))

(defn git-out [project & args]
  (let [result (apply git project {} args)]
    (when-not (zero? (:exit result))
      (throw (ex-info "Fixture git command failed"
                      {:args args :result result})))
    (str/trim (:out result))))

(defn commit-index-without-hook! [project message]
  (let [added (git project {} "add" "-A")
        _ (when-not (zero? (:exit added))
            (throw (ex-info "Fixture index add failed" added)))
        tree (git-out project "write-tree")
        head (git-out project "rev-parse" "HEAD")
        commit (git-out project "commit-tree" tree "-p" head "-m" message)
        updated (git project {} "update-ref" "HEAD" commit head)]
    (when-not (zero? (:exit updated))
      (throw (ex-info "Fixture ref update failed" updated)))
    commit))

(defn migrate! [forge project & extra]
  (run-shell forge {}
             (concat [composer "--migrate-spec-policy" "family"
                      (str project) "--forge" (str forge)]
                     extra)))

(defn migration-record-file [project]
  (fs/path project ".swarmforge" "spec-policy-migration.conf"))

(defn key-value-file [file]
  (into {}
        (for [line (str/split-lines (slurp (str file)))
              :when (not (str/blank? line))]
          (let [[key value] (str/split line #"=" 2)]
            [key value]))))

(defn staged-paths [project]
  (->> (git-out project "diff" "--cached" "--name-only")
       str/split-lines
       (remove str/blank?)
       sort
       vec))

(defn snapshot-paths [project paths]
  (into {}
        (for [path paths]
          (let [file (fs/path project path)]
            [path (when (fs/exists? file)
                    (slurp (str file)))]))))

(defn refusing-helper [forge]
  (let [file (fs/path forge "tmp" "rejecting-migration-helper.sh")]
    (executable! file "#!/bin/sh\nexit 99\n")
    file))

(defn write-valid-manual-contract! [project]
  (write-file
   (fs/path project "docs" "manual.md")
   "# Fixture manual\n\nThis disposable project declares its documentation.\n")
  (write-file
   (fs/path project "docs" "manual-contract.edn")
   (with-out-str
     (binding [pprint/*print-right-margin* 100]
       (pprint/pprint
        {:documents {:readme "README.md"
                     :manual "docs/manual.md"
                     :architecture "ARCHITECTURE.md"}
         :sections
         [{:id "readme"
           :document "README.md"
           :heading "# Single-agent project"
           :apis []
           :conceptual true
           :reason "The fixture tests project creation, not a product API."}
          {:id "manual"
           :document "docs/manual.md"
           :heading "# Fixture manual"
           :apis []
           :conceptual true
           :reason "The fixture does not publish a product API."}
          {:id "architecture"
           :document "ARCHITECTURE.md"
           :heading "# Architecture decision"
           :apis []
           :conceptual true
           :reason "The fixture preserves the selected profile boundary."}]
         :examples []})))))

(defn fake-language-tools! [project]
  (let [bin (fs/path project "tmp" "fake-bin")
        mvn-log (fs/path project "tmp" "mvn-calls.log")
        real-bb (str (fs/which "bb"))]
    (executable!
     (fs/path bin "mvn")
     (str "#!/bin/sh\n"
          "printf '%s\\n' \"$*\" >> \"$MVN_CALL_LOG\"\n"
          "case \" $* \" in\n"
          "  *\" -DforceStdout help:evaluate \"*)\n"
          "    printf '%s\\n' '1.0-SNAPSHOT'\n"
          "    ;;\n"
          "  *\" -Pwith-unit-tests \"*|*\" -Pwith-property-tests \"*)\n"
          "    mkdir -p target/surefire-reports\n"
          "    printf '<testsuite/>\\n' > target/surefire-reports/TEST-fixture.xml\n"
          "    ;;\n"
          "  *\" -Pwith-mutation-tests \"*)\n"
          "    mkdir -p target/pit-reports\n"
          "    printf '<mutations/>\\n' > target/pit-reports/mutations.xml\n"
          "    ;;\n"
          "esac\n"
          "exit 0\n"))
    (doseq [name ["crap4java" "dry4java"]]
      (executable! (fs/path bin name) "#!/bin/sh\nexit 0\n"))
    (fs/create-sym-link (fs/path bin "bb") real-bb)
    {"PATH" (str bin ":/usr/bin:/bin:/usr/sbin:/sbin")
     "MVN_CALL_LOG" (str mvn-log)
     "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"
     "fixture::default::http://127.0.0.1:1"}))

(deftest creation-persists-one-validated-policy-and-family-shape
  (let [forge (fixture-forge)]
    (try
      (doseq [template ["generic" "java-maven"]
              profile ["standard" "library"]]
        (let [name (str template "-" profile)
              project (fs/path forge "projects" name)
              result
              (create-project! forge name
                               "--template" template
                               "--profile" profile
                               "--spec-policy" "family")
              config (stage-config project)
              names (mapv :name (:stages config))
              harden (stage-for config "harden")]
          (is (zero? (:exit result)) (str (:err result) (:out result)))
          (is (= (str expected-policy "spec_policy=family\n")
                 (slurp (str (policy-file project)))))
          (is (not (contains? (set names) "spec")))
          (is (contains? (set names) "harden"))
          (is (contains? (set names)
                         (if (= profile "standard") "qa" "verify")))
          (is (not (some #(str/includes? (pr-str (:runs %))
                                        "gherkin-mutation")
                         (:stages config))))
          (is (not (some #(some #{:features "features"} (:stamp %))
                         (:stages config))))
          (is (not (fs/exists? (fs/path project "features"))))
          (when (= template "generic")
            (is (not (fs/exists?
                      (fs/path project "swarmforge" "language.conf")))
                "The generic composer never infers a language"))
          (when (= template "java-maven")
            (is (= [["mvn" "-Pwith-mutation-tests"
                     "-DoutputFormats=XML,HTML" "verify"]]
                   (:runs harden)))
            (is (= ["target/pit-reports/mutations.xml"]
                   (:evidence harden)))
            (is (not (fs/exists? (fs/path project "acceptance"))))
            (is (not (fs/exists?
                      (fs/path project "scripts"
                               "run-acceptance-tests.sh"))))
            (doseq [stage-name ["qa" "verify"]]
              (when-let [stage (stage-for config stage-name)]
                (is (not (str/includes?
                          (pr-str (:runs stage))
                          "run-acceptance-tests"))))))))

      (let [bare-name "bare-policy"
            project (fs/path forge "projects" bare-name)
            created (create-project! forge bare-name
                                     "--template" "generic"
                                     "spec_policy=project")]
        (is (zero? (:exit created)) (str (:err created) (:out created)))
        (is (= (str expected-policy "spec_policy=project\n")
               (slurp (str (policy-file project)))))
        (is (some #(= "spec" (:name %)) (:stages (stage-config project)))))

      (let [invalid (create-project! forge "invalid-policy"
                                     "--spec-policy" "custom")]
        (is (not (zero? (:exit invalid))))
        (is (not (fs/exists? (fs/path forge "projects" "invalid-policy")))))

      (let [project (fs/path forge "projects" "generic-library")
            policy-before (slurp (str (policy-file project)))
            stages-before (slurp (str (fs/path project "stages.edn")))
            upgraded (run-shell forge {}
                                [composer "--forge" (str forge)
                                 "--upgrade" (str project)])]
        (is (zero? (:exit upgraded)) (str (:err upgraded) (:out upgraded)))
        (is (= policy-before (slurp (str (policy-file project)))))
        (is (= stages-before (slurp (str (fs/path project "stages.edn"))))))
      (finally
        (delete-tree! forge)))))

(deftest missing-policy-keeps-project-spec-approval-and-gherkin-mutation
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "legacy-project")]
    (try
      (is (zero? (:exit
                  (create-project! forge "legacy-project"
                                   "--template" "java-maven"
                                   "--profile" "library"))))
      (let [config (stage-config project)
            harden (stage-for config "harden")]
        (is (= "spec_policy=project"
               (second (str/split-lines
                        (slurp (str (policy-file project)))))))
        (is (some #(= "spec" (:name %)) (:stages config)))
        (is (str/includes? (pr-str (:runs harden))
                           "gherkin-mutation:check"))
        (is (str/includes? (pr-str (:evidence harden))
                           "target/gherkin-mutation")))

      ;; Model an existing checkout created before the explicit policy file.
      (fs/delete (policy-file project))
      (write-file (fs/path project "features" "legacy.feature")
                  "Feature: legacy\n")
      (let [routed
            (run-shell
             project {}
             ["bb" (str (fs/path project "swarmforge" "scripts"
                                "pack_board.bb"))
              "route" "--name" "legacy" "--task-id" "legacy-task"
              "--text" "Compatibility.\n" "--root" (str project)])]
        (is (zero? (:exit routed)) (str (:err routed) (:out routed))))
      (is (zero? (:exit (git project {} "add" "features/legacy.feature"
                             "tasks/legacy.md" "swarmforge/spec-policy.conf"))))
      (let [env {"SWARMFORGE_STAGE_HELPER" (str stage-script)
                 "spec_policy" "family"}
            refused (git project env "commit" "-m" "unapproved legacy work")]
        (is (not (zero? (:exit refused))))
        (is (str/includes? (str (:err refused) (:out refused))
                           "current spec bundle is not approved")))

      (let [env {"SWARMFORGE_STAGE_HELPER" (str stage-script)}
            proposed (run-stage project env "propose" "spec"
                                "features/legacy.feature" "tasks/legacy.md")]
        (is (zero? (:exit proposed)) (str (:err proposed) (:out proposed))))
      (let [committed (git project
                           {"SWARMFORGE_STAGE_HELPER" (str stage-script)}
                           "commit" "-m" "approved legacy work")
            stages-before (slurp (str (fs/path project "stages.edn")))
            upgraded (run-shell forge {}
                                [composer "--forge" (str forge)
                                 "--upgrade" (str project)])]
        (is (zero? (:exit committed)) (str (:err committed) (:out committed)))
        (is (zero? (:exit upgraded)) (str (:err upgraded) (:out upgraded)))
        (is (not (fs/exists? (policy-file project))))
        (is (= stages-before (slurp (str (fs/path project "stages.edn"))))))
      (finally
        (delete-tree! forge)))))

(deftest malformed-policy-fails-closed-even-with-an-approving-helper
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "bad-policy")
        approving-helper (fs/path forge "tmp" "approving-helper")]
    (try
      (is (zero? (:exit
                  (create-project! forge "bad-policy"
                                   "--template" "generic"))))
      (executable! approving-helper "#!/bin/sh\nprintf '%s\\n' approved\nexit 0\n")
      (write-file (policy-file project) "spec_policy=family\n")
      (write-file (fs/path project "README.md") "changed\n")
      (is (zero? (:exit (git project {} "add" "README.md"
                             "swarmforge/spec-policy.conf"))))
      (let [refused
            (git project
                 {"SWARMFORGE_STAGE_HELPER" (str approving-helper)
                  "spec_policy" "project"}
                 "commit" "-m" "must not bootstrap family")]
        (is (not (zero? (:exit refused))))
        (is (str/includes? (str (:err refused) (:out refused))
                           "Family-spec policy is not recorded at HEAD")))

      (write-file (policy-file project)
                  "spec_policy=automatic-but-not-supported\n")
      (is (zero? (:exit (git project {} "add"
                             "swarmforge/spec-policy.conf"))))
      (let [refused
            (git project
                 {"SWARMFORGE_STAGE_HELPER" (str approving-helper)
                  "spec_policy" "family"}
                 "commit" "-m" "must fail closed")]
        (is (not (zero? (:exit refused))))
        (is (str/includes? (str (:err refused) (:out refused))
                           "spec-policy.conf is malformed or unsupported")))

      (let [config (stage-config project)
            _ (write-file (fs/path project "stages.edn")
                          (pr-str (assoc config :task "bad-policy")))]
        (let [listed (run-stage project {} "list")]
          (is (not (zero? (:exit listed))))
          (is (str/includes? (str (:err listed) (:out listed))
                             "Invalid spec-policy"))))
      (let [upgraded (run-shell forge {}
                                [composer "--forge" (str forge)
                                 "--upgrade" (str project)])]
        (is (not (zero? (:exit upgraded))))
        (is (str/includes? (str (:err upgraded) (:out upgraded))
                           "Invalid spec-policy")))
      (finally
        (delete-tree! forge)))))

(deftest family-lifecycle-routes-commits-runs-language-mutation-and-completes
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "family-app")
        task-name "family-card"
        task-file (fs/path project "tasks" (str task-name ".md"))]
    (try
      (is (zero? (:exit
                  (create-project! forge "family-app"
                                   "--template" "java-maven"
                                   "--profile" "library"
                                   "--spec-policy" "family"))))
      (let [policy-before (slurp (str (policy-file project)))
            stages-before (slurp (str (fs/path project "stages.edn")))
            route-card (fs/path repo-root "swarmforge" "scripts" "route_card.bb")
            note (fs/path forge "tmp" "family-note.md")
            _ (write-file note "Implement the Family-owned behavior.\n")
            proposed (run-shell forge {}
                                ["bb" (str route-card)
                                 "propose" (str project) task-name (str note)
                                 "--forge-root" (str forge)])
            proposal-id
            (some-> (re-find #"PROPOSED: (\S+)" (:out proposed)) second)]
        (is (zero? (:exit proposed)) (str (:err proposed) (:out proposed)))
        (is (string? proposal-id))
        (let [routed
              (run-shell forge {}
                         ["bb" (str route-card)
                          "commit" proposal-id
                          "--operator-said" (str "approve " proposal-id)
                          "--forge-root" (str forge)])]
          (is (zero? (:exit routed)) (str (:err routed) (:out routed)))
          (is (str/includes? (:out routed) "in lane code")))
        (is (= "code" (board-lane project task-name)))
        (let [second-name "queued-family-card"
              second-note (fs/path forge "tmp" "queued-family-note.md")
              _ (write-file second-note "Wait behind the active Family card.\n")
              proposed (run-shell
                        forge {}
                        ["bb" (str route-card)
                         "propose" (str project) second-name (str second-note)
                         "--forge-root" (str forge)])
              proposal-id
              (some-> (re-find #"PROPOSED: (\S+)" (:out proposed)) second)
              routed (when proposal-id
                       (run-shell
                        forge {}
                        ["bb" (str route-card)
                         "commit" proposal-id
                         "--operator-said" (str "approve " proposal-id)
                         "--forge-root" (str forge)]))]
          (is (zero? (:exit proposed))
              (str (:err proposed) (:out proposed)))
          (is (string? proposal-id))
          (is (zero? (:exit routed)) (str (:err routed) (:out routed)))
          (is (str/includes? (:out routed) "in lane queued"))
          (is (= "queued" (board-lane project second-name)))
          (is (not (fs/exists?
                    (fs/path project "tasks" (str second-name ".md"))))))
        (let [approval (run-stage project {} "approval-status")
              proposed (run-stage project {} "propose" "spec"
                                  (str task-file))]
          (is (zero? (:exit approval)) (str (:err approval) (:out approval)))
          (is (str/includes? (:out approval) "not-required"))
          (is (not (zero? (:exit proposed))))
          (is (str/includes? (str (:err proposed) (:out proposed))
                             "Family-spec projects do not have a project spec stage")))
        (is (not (fs/exists?
                  (fs/path project ".swarmforge" "handoffs"
                           "pending_approval"))))
        (is (= policy-before (slurp (str (policy-file project)))))
        (is (= stages-before (slurp (str (fs/path project "stages.edn")))))

        (write-file
         task-file
         (str (slurp (str task-file))
              "\n## Verification\n\n"
              "Disposable fixture exercises the Family lifecycle.\n\n"
              "## Operator acceptance\n\nNone.\n"))
        (write-valid-manual-contract! project)
        (let [committed (git project {} "add" "-A")
              _ (is (zero? (:exit committed)))
              rejecting-helper
              (fs/path forge "tmp" "rejecting-stage-helper.sh")
              _ (executable! rejecting-helper "#!/bin/sh\nexit 99\n")
              committed (git project
                             {"SWARMFORGE_STAGE_HELPER" (str rejecting-helper)
                              "spec_policy" "project"}
                             "commit" "-m"
                             "Implement Family routed card")]
          (is (zero? (:exit committed))
              (str (:err committed) (:out committed))))

        (let [env (fake-language-tools! project)
              mvn-log (fs/path project "tmp" "mvn-calls.log")
              config (stage-config project)
              required (->> (:stages config)
                            (remove :optional)
                            (mapv :name))]
          (doseq [stage-name required]
            (let [checked (run-stage project env "check" stage-name)]
              (is (zero? (:exit checked))
                  (str stage-name ": " (:err checked) (:out checked)))
              (when (= "harden" stage-name)
                (let [id (stage-job-id checked)
                      exit-file (when id
                                  (fs/path project ".swarmforge" "stage-jobs"
                                           (str id ".exit.edn")))]
                  (is (string? id))
                  (is (wait-for-path exit-file 10000)
                      "the fake language mutation job completed")
                  (let [reconciled
                        (run-stage project env "status" "--json")]
                    (is (zero? (:exit reconciled))
                        (str (:err reconciled) (:out reconciled)))
                    (let [status
                          (json/parse-string (:out reconciled) true)]
                      (is (= "family" (:spec_policy status)))
                      (is (false? (:spec_required status)))
                      (is (false? (:spec_approved status)))
                      (is (not-any?
                           #(= "spec" (:name %))
                           (:stages status)))))))))

          (let [calls (str/split-lines (slurp (str mvn-log)))]
            (is (some #(str/includes? % "-Pwith-mutation-tests") calls))
            (is (not (some #(str/includes? % "gherkin-mutation") calls))))

          (let [completed (run-stage project env "complete")
                completed-state (state project "family-app")]
            (is (zero? (:exit completed))
                (str (:err completed) (:out completed)))
            (is (= "done" (board-lane project task-name)))
            (is (= "code" (board-lane project "queued-family-card")))
            (is (fs/regular-file?
                 (fs/path project "tasks" "queued-family-card.md")))
            (is (not (contains? (:stages completed-state) "spec")))
            (is (not-any?
                 #(= "spec" %)
                 (get-in completed-state
                         [:complete :completion-policy :required-stages])))))
        (let [upgraded (run-shell forge {}
                                 [composer "--forge" (str forge)
                                  "--upgrade" (str project)])]
          (is (zero? (:exit upgraded))
              (str (:err upgraded) (:out upgraded)))
          (is (= policy-before (slurp (str (policy-file project)))))
          (is (= stages-before
                 (slurp (str (fs/path project "stages.edn")))))))
      (finally
        (delete-tree! forge)))))

(deftest migration-from-missing-policy-preserves-a-generic-project
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "acceptance-legacy")]
    (try
      (is (zero? (:exit
                  (create-project! forge "acceptance-legacy"
                                   "--template" "generic"
                                   "--profile" "library"))))
      (write-file (fs/path project "mission.md")
                  "# Acceptance mission\n\nKeep this mission byte-identical.\n")
      (write-file (fs/path project "src" "acceptance.py") "print('acceptance')\n")
      (write-file (fs/path project "tasks" "historical.md")
                  "# Historical task\n\nKeep this history.\n")
      (write-file (fs/path project "features" "historical.feature")
                  "Feature: historical\n\n  Scenario: retained\n")
      (write-file (fs/path project "unrelated.conf") "operator-setting=keep\n")
      (write-file (fs/path project ".swarmforge" "board" "tasks.tsv")
                  (str "historical-card\tdone\t2026-12-01T00:00:00Z\t"
                       "2026-12-01T01:00:00Z\thistorical-task\t0\n"))
      (fs/delete (policy-file project))
      (let [hook (fs/path project ".git" "hooks" "pre-commit")]
        (executable! hook "#!/bin/sh\necho legacy guard refusal >&2\nexit 97\n"))
      (let [source-commit (commit-index-without-hook! project "Legacy clean head")
            source-tree (git-out project "rev-parse" "HEAD^{tree}")
            preserved-paths
            ["AGENTS.md" "STAGES.md" "README.md" "ARCHITECTURE.md"
             "mission.md" "src/acceptance.py" "tasks/historical.md"
             "features/historical.feature" "unrelated.conf"
             "swarmforge/language.conf"]
            preserved-before (snapshot-paths project preserved-paths)
            stages-before (slurp (str (fs/path project "stages.edn")))
            board-before
            (slurp (str (fs/path project ".swarmforge" "board" "tasks.tsv")))
            migrated (migrate! forge project)
            config (stage-config project)
            harden (stage-for config "harden")]
        (is (zero? (:exit migrated))
            (str (:err migrated) (:out migrated)))
        (is (str/includes? (:out migrated) "MIGRATED: absent -> family"))
        (is (= (str expected-policy "spec_policy=family\n")
               (slurp (str (policy-file project)))))
        (is (= "acceptance-legacy" (:task config)))
        (is (= ["code" "clean" "architect" "harden" "clean-final"
                "verify" "docs" "deploy" "release"]
               (mapv :name (:stages config))))
        (is (not (some #(= "spec" (:name %)) (:stages config))))
        (is (= [["scripts/stage-placeholder.sh" "harden"]]
               (:runs harden)))
        (is (= [:sources] (:stamp harden)))
        (is (not (some #(some #{:features "features"} (:stamp %))
                       (:stages config))))
        (is (not (some #(str/includes? (pr-str (:runs %))
                                      "gherkin-mutation")
                       (:stages config))))
        (is (= preserved-before (snapshot-paths project preserved-paths)))
        (is (= board-before
               (slurp (str (fs/path project ".swarmforge" "board"
                                    "tasks.tsv")))))
        (is (not= stages-before
                  (slurp (str (fs/path project "stages.edn")))))
        (is (= ["stages.edn" "swarmforge/spec-policy.conf"]
               (staged-paths project)))
        (let [record-file (migration-record-file project)
              record (key-value-file record-file)]
          (is (= "rw-------"
                 (fs/posix->str
                  (fs/posix-file-permissions record-file))))
          (is (= "forgelet.spec-policy-migration/v1"
                 (get record "schema")))
          (is (= "absent" (get record "source_policy")))
          (is (= "family" (get record "target_policy")))
          (is (= source-commit (get record "source_commit")))
          (is (= source-tree (get record "source_tree")))
          (is (= "absent" (get record "source_policy_blob")))
          (is (= "generic" (get record "template_state")))
          (is (= "absent" (get record "language")))
          (is (= (git-out project "rev-parse"
                          ":swarmforge/spec-policy.conf")
                 (get record "target_policy_blob")))
          (is (= (git-out project "rev-parse" ":stages.edn")
                 (get record "target_stages_blob"))))
        (is (= (slurp (str (fs/path repo-root "swarmforge" "scripts"
                                     "agent-pre-commit.sh")))
               (slurp (str (fs/path project ".git" "hooks" "pre-commit")))))
        (let [committed
              (git project
                   {"SWARMFORGE_STAGE_HELPER" (str (refusing-helper forge))
                    "spec_policy" "project"}
                   "commit" "-m" "Migrate project to Family-spec policy")]
          (is (zero? (:exit committed))
              (str (:err committed) (:out committed))))
        (is (str/blank? (:out (git project {} "status" "--porcelain"))))
        (let [family-policy (slurp (str (policy-file project)))
              family-stages (slurp (str (fs/path project "stages.edn")))
              upgraded (run-shell forge {}
                                  [composer "--forge" (str forge)
                                   "--upgrade" (str project)])]
          (is (zero? (:exit upgraded))
              (str (:err upgraded) (:out upgraded)))
          (is (= family-policy (slurp (str (policy-file project)))))
          (is (= family-stages
                 (slurp (str (fs/path project "stages.edn")))))))
      (finally
        (delete-tree! forge)))))

(deftest migration-preserves-java-maven-and-removes-project-gherkin
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "acceptance-java")]
    (try
      (is (zero? (:exit
                  (create-project! forge "acceptance-java"
                                   "--template" "java-maven"
                                   "--profile" "standard"))))
      (write-file (fs/path project "mission.md")
                  "# Java acceptance mission\n")
      (write-file (fs/path project "src" "main" "java" "Keep.java")
                  "final class Keep {}\n")
      (write-file (fs/path project "tasks" "historical.md")
                  "# Historical Java task\n")
      (write-file (fs/path project "features" "historical.feature")
                  "Feature: historical Java\n")
      (write-file (fs/path project "unrelated.conf") "keep=java\n")
      (commit-index-without-hook! project "Reviewed explicit project policy head")
      (let [preserved-paths
            ["AGENTS.md" "STAGES.md" "README.md" "ARCHITECTURE.md"
             "mission.md" "pom.xml" "swarmforge/language.conf"
             "acceptance/runner-worker.sh" "scripts/run-acceptance-tests.sh"
             "src/main/java/Keep.java" "tasks/historical.md"
             "features/historical.feature" "unrelated.conf"]
            preserved-before (snapshot-paths project preserved-paths)
            source-commit (git-out project "rev-parse" "HEAD")
            migrated (migrate! forge "acceptance-java")
            config (stage-config project)
            names (mapv :name (:stages config))
            harden (stage-for config "harden")
            qa (stage-for config "qa")
            record (key-value-file (migration-record-file project))]
        (is (zero? (:exit migrated))
            (str (:err migrated) (:out migrated)))
        (is (= ["code" "clean" "architect" "harden" "clean-final"
                "qa" "e2e" "docs" "deploy" "release"]
               names))
        (is (= [["mvn" "-Pwith-mutation-tests"
                 "-DoutputFormats=XML,HTML" "verify"]]
               (:runs harden)))
        (is (= ["target/pit-reports/mutations.xml"]
               (:evidence harden)))
        (is (= [:sources "pom.xml"] (:stamp harden)))
        (is (= [["mvn" "-q" "-Pwith-property-tests" "verify"]]
               (:runs qa)))
        (is (= ["target/surefire-reports/*.xml"] (:evidence qa)))
        (is (= [:sources] (:stamp qa)))
        (is (not (some #(str/includes? (pr-str (:runs %))
                                      "gherkin-mutation")
                       (:stages config))))
        (is (not (some #(str/includes? (pr-str (:runs %))
                                      "run-acceptance-tests")
                       (:stages config))))
        (is (= preserved-before (snapshot-paths project preserved-paths)))
        (is (= "project" (get record "source_policy")))
        (is (= source-commit (get record "source_commit")))
        (is (= "java-maven" (get record "template_state")))
        (is (= "Java" (get record "language")))
        (let [committed
              (git project
                   {"SWARMFORGE_STAGE_HELPER" (str (refusing-helper forge))}
                   "commit" "-m" "Migrate Java project to Family-spec policy")]
          (is (zero? (:exit committed))
              (str (:err committed) (:out committed)))))
      (finally
        (delete-tree! forge)))))

(deftest migration-refusals-fail-closed-without-writing
  (let [forge (fixture-forge)]
    (try
      (let [project (fs/path forge "projects" "dirty-project")
            policy-before (atom nil)
            stages-before (atom nil)]
        (is (zero? (:exit
                    (create-project! forge "dirty-project"
                                     "--template" "generic"))))
        (reset! policy-before (slurp (str (policy-file project))))
        (reset! stages-before (slurp (str (fs/path project "stages.edn"))))
        (write-file (fs/path project "dirty.txt") "not committed\n")
        (let [refused (migrate! forge project)]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "clean working tree")))
        (is (= @policy-before (slurp (str (policy-file project)))))
        (is (= @stages-before (slurp (str (fs/path project "stages.edn")))))
        (is (not (fs/exists? (migration-record-file project)))))

      (let [project (fs/path forge "projects" "card-project")]
        (is (zero? (:exit
                    (create-project! forge "card-project"
                                     "--template" "generic"))))
        (let [board (fs/path project ".swarmforge" "board" "tasks.tsv")
              stages-before (slurp (str (fs/path project "stages.edn")))]
          (write-file board
                      (str "active-card\tcode\t2026-12-20T00:00:00Z\t"
                           "2026-12-20T00:00:00Z\tactive-id\t0\n"))
          (let [active (migrate! forge project)]
            (is (not (zero? (:exit active))))
            (is (str/includes? (str (:err active) (:out active))
                               "active or queued cards")))
          (write-file board
                      (str "queued-card\tqueued\t2026-12-20T00:00:00Z\t"
                           "2026-12-20T00:00:00Z\tqueued-id\t0\n"))
          (let [queued (migrate! forge project)]
            (is (not (zero? (:exit queued))))
            (is (str/includes? (str (:err queued) (:out queued))
                               "active or queued cards")))
          (is (= stages-before
                 (slurp (str (fs/path project "stages.edn")))))
          (is (not (fs/exists? (migration-record-file project))))))

      (let [project (fs/path forge "projects" "malformed-policy")]
        (is (zero? (:exit
                    (create-project! forge "malformed-policy"
                                     "--template" "generic"))))
        (write-file (policy-file project) "spec_policy=unknown\n")
        (commit-index-without-hook! project "Malformed reviewed policy")
        (let [refused (migrate! forge project)]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "Invalid spec-policy")))
        (is (not (fs/exists? (migration-record-file project)))))

      (doseq [[label mutate expected]
              [["missing-spec"
                #(update % :stages
                         (fn [stages]
                           (vec (remove (fn [stage]
                                          (= "spec" (:name stage)))
                                        stages))))
                "exactly one spec"]
               ["duplicate-spec"
                #(update % :stages
                         (fn [stages]
                           (conj (vec stages)
                                 (first (filter (fn [stage]
                                                  (= "spec" (:name stage)))
                                                stages)))))
                "unique"]
               ["duplicate-stage"
                #(update % :stages
                         (fn [stages]
                           (conj (vec stages)
                                 (first (filter (fn [stage]
                                                  (= "code" (:name stage)))
                                                stages)))))
                "unique"]
               ["missing-harden"
                #(update % :stages
                         (fn [stages]
                           (vec (remove (fn [stage]
                                          (= "harden" (:name stage)))
                                        stages))))
                "exactly one harden"]]]
        (let [project (fs/path forge "projects" label)]
          (is (zero? (:exit
                      (create-project! forge label "--template" "generic"))))
          (write-file (fs/path project "stages.edn")
                      (pr-str (mutate (stage-config project))))
          (commit-index-without-hook! project (str "Invalid fixture " label))
          (let [refused (migrate! forge project)]
            (is (not (zero? (:exit refused))) label)
            (is (str/includes? (str (:err refused) (:out refused)) expected)
                label))
          (is (not (fs/exists? (migration-record-file project))) label)))

      (let [project (fs/path forge "projects" "ambiguous-template")]
        (is (zero? (:exit
                    (create-project! forge "ambiguous-template"
                                     "--template" "generic"))))
        (write-file
         (fs/path project "stages.edn")
         (pr-str
          (update (stage-config project) :stages
                  (fn [stages]
                    (mapv (fn [stage]
                            (assoc stage :runs [["sh" "-c" "true"]]))
                          stages)))))
        (write-file (fs/path project "swarmforge" "language.conf") "Python\n")
        (write-file (fs/path project "pom.xml") "<project/>\n")
        (commit-index-without-hook! project "Ambiguous reviewed template")
        (let [refused (migrate! forge project)]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "template evidence conflict"))))

      (let [project (fs/path forge "projects" "unsupported-target")]
        (is (zero? (:exit
                    (create-project! forge "unsupported-target"
                                     "--template" "generic"))))
        (let [refused
              (run-shell forge {}
                         [composer "--migrate-spec-policy" "project"
                          (str project) "--forge" (str forge)])]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "only family is supported")))
        (let [refused
              (migrate! forge project "--template" "generic")]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "--template is not accepted"))))
      (finally
        (delete-tree! forge)))))

(deftest guarded-commits-require-the-canonical-complete-migration
  (let [forge (fixture-forge)
        approving-helper (fs/path forge "tmp" "approving-helper.sh")]
    (try
      (executable!
       approving-helper
       "#!/bin/sh\nprintf '%s\\n' approved\nexit 0\n")

      (testing "a manual equivalent without migration provenance is refused"
        (let [project (fs/path forge "projects" "manual-family")]
          (is (zero? (:exit
                      (create-project! forge "manual-family"
                                       "--template" "generic"))))
          (let [configured
                (run-shell
                 forge {}
                 ["bb" (str project-policy-script)
                  "configure" "--root" (str project)
                  "--spec-policy" "family"
                  "--template-kind" "generic"])]
            (is (zero? (:exit configured))
                (str (:err configured) (:out configured))))
          (is (zero? (:exit
                      (git project {} "add" "stages.edn"
                           "swarmforge/spec-policy.conf"))))
          (let [refused
                (git project
                     {"SWARMFORGE_STAGE_HELPER" (str approving-helper)
                      "spec_policy" "family"}
                     "commit" "-m" "Manual Family conversion")]
            (is (not (zero? (:exit refused))))
            (is (str/includes? (str (:err refused) (:out refused))
                               "Family-spec policy is not recorded at HEAD")))))

      (testing "a mismatched staged tree cannot use the prepared record"
        (let [project (fs/path forge "projects" "partial-family")]
          (is (zero? (:exit
                      (create-project! forge "partial-family"
                                       "--template" "generic"))))
          (is (zero? (:exit (migrate! forge project))))
          (write-file (fs/path project "stages.edn")
                      (str (slurp (str (fs/path project "stages.edn"))) "\n"))
          (is (zero? (:exit (git project {} "add" "stages.edn"))))
          (let [refused
                (git project
                     {"SWARMFORGE_STAGE_HELPER" (str approving-helper)}
                     "commit" "-m" "Partial migration")]
            (is (not (zero? (:exit refused))))
            (is (str/includes? (str (:err refused) (:out refused))
                               "Family-spec policy is not recorded at HEAD")))))

      (testing "an extra staged file invalidates the exact migration tree"
        (let [project (fs/path forge "projects" "extra-file-family")]
          (is (zero? (:exit
                      (create-project! forge "extra-file-family"
                                       "--template" "generic"))))
          (is (zero? (:exit (migrate! forge project))))
          (write-file (fs/path project "extra.txt") "extra\n")
          (is (zero? (:exit (git project {} "add" "extra.txt"))))
          (let [refused
                (git project
                     {"SWARMFORGE_STAGE_HELPER" (str approving-helper)}
                     "commit" "-m" "Migration with extra file")]
            (is (not (zero? (:exit refused)))))))

      (testing "a stale source commit in the record is refused"
        (let [project (fs/path forge "projects" "stale-record-family")]
          (is (zero? (:exit
                      (create-project! forge "stale-record-family"
                                       "--template" "generic"))))
          (is (zero? (:exit (migrate! forge project))))
          (let [record-file (migration-record-file project)
                staged (slurp (str record-file))
                stale (str/replace
                       staged
                       #"(?m)^source_commit=[0-9a-f]+$"
                       "source_commit=0000000000000000000000000000000000000000")]
            (write-file record-file stale))
          (let [refused
                (git project
                     {"SWARMFORGE_STAGE_HELPER" (str approving-helper)}
                     "commit" "-m" "Stale migration record")]
            (is (not (zero? (:exit refused)))))))
      (finally
        (delete-tree! forge)))))
