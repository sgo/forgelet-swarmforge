(ns swarmforge.agent-project-test
  (:require [babashka.fs :as fs]
            [forge :as forge]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [swarmforge.hermetic :as hermetic]))

(def repo-root (fs/cwd))
(def composer (str (fs/path repo-root "get-agent-project")))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn seed-active-board-card! [project]
  (write-file
   (fs/path project ".swarmforge" "board" "tasks.tsv")
   "active-card\tspec\t2026-11-07T00:00:00Z\t2026-11-07T00:00:00Z\tactive-task\t0\n"))

(defn delete-tree! [path]
  (loop [attempt 0]
    (let [retry?
          (try
            (fs/delete-tree path)
            false
            (catch java.nio.file.NoSuchFileException _
              false)
            (catch java.nio.file.DirectoryNotEmptyException _
              true))]
      (when (and retry? (< attempt 20))
        (Thread/sleep 50)
        (recur (inc attempt))))))

(defn run
  [dir & args]
  (let [args
        (if (and (seq args)
                 (= composer (first args))
                 (not (some #{"--template" "--upgrade" "--convert"} args)))
          (concat [(first args) "--template" "java-maven"] (rest args))
          args)]
    (hermetic/guard! dir args)
    (hermetic/with-isolated-codex-home
      dir {}
      (fn [env]
        (apply sh/sh (concat args
                             [:dir (str dir)
                              :env (merge {"PATH" (System/getenv "PATH")}
                                          env)]))))))

(defn run-env
  [dir env & args]
  (hermetic/guard! dir args)
  (hermetic/with-isolated-codex-home
    dir env
    (fn [env]
      (apply sh/sh
             (concat args
                     [:dir (str dir)
                      :env (merge {"PATH" (System/getenv "PATH")} env)])))))

(defn tmp-dir []
  (fs/create-temp-dir {:dir "/tmp" :prefix "sf-agent-project."}))

(defn fixture-forge []
  (let [forge (tmp-dir)]
    (fs/create-dirs (fs/path forge "projects"))
    (fs/create-dirs (fs/path forge "swarmforge"))
    (fs/copy-tree (fs/path repo-root "swarmforge" "scripts")
                  (fs/path forge "swarmforge" "scripts")
                  {:replace-existing true})
    (write-file (fs/path forge "swarmforge" "constitution" "articles"
                          "engineering.prompt")
                "engineering\n")
    forge))

(defn state [project]
  (let [task (:task
              (edn/read-string
               (slurp (str (fs/path project "stages.edn")))))]
    (edn/read-string
     (slurp (str (fs/path project ".swarmforge" "stages"
                          (str task ".edn")))))))

(defn run-stage [project & args]
  (let [local (fs/path project "swarmforge" "scripts" "stage.bb")
        stage (if (fs/regular-file? local)
                local
                (fs/path repo-root "swarmforge" "scripts" "stage.bb"))]
    (apply run project
         "bb" (str stage)
         (concat args ["--root" (str project)]))))

(defn seed-local-stage-helpers! [forge project]
  (doseq [name ["stage.sh" "stage.bb"]]
    (let [source (fs/path forge "swarmforge" "scripts" name)
          target (fs/path project "swarmforge" "scripts" name)]
      (fs/copy source target {:replace-existing true})
      (fs/set-posix-file-permissions
       target (fs/posix-file-permissions source)))))

(defn git [project & args]
  (apply sh/sh "git" "-C" (str project) args))

(defn git-out [project & args]
  (str/trim (:out (apply git project args))))

(defn open-without-start! [forge-root name]
  (let [started (atom false)]
    (with-redefs [forge/skip-start? (constantly true)
                  forge/start-project-runtime!
                  (fn [_ _]
                    (reset! started true)
                    {:name name :started true :reused false})]
      (let [result (forge/open-project! (str forge-root) name)]
        {:result result :started @started}))))

(defn stop-agent-session! [project]
  (sh/sh "tmux" "-S" (str (fs/path project ".swarmforge" "agent-tmux.sock"))
         "kill-server"))

(defn wait-for-path [path timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (fs/exists? path) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 50) (recur))))))

(defn delivery-state-path [project id]
  (fs/path project ".swarmforge" "agent-runner" "requests" (str id ".edn")))

(defn seed-delivered-request! [project id]
  (write-file
   (delivery-state-path project id)
   (str (pr-str {:delivered-at 0
                 :last-activity-at 0
                 :pane-digest ""})
        "\n")))

(defn age-delivery-state! [project id]
  (let [file (delivery-state-path project id)
        state (edn/read-string (slurp (str file)))]
    (write-file file
                (str (pr-str (assoc state
                                    :last-activity-at
                                    (- (System/currentTimeMillis) 86400000)))
                     "\n"))))

(defn start-fake-idle-agent! [project input-log]
  (let [sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))
        script (fs/path project ".swarmforge" "fake-idle-agent.sh")
        escaped-log (str/replace (str input-log) "'" "'\"'\"'")]
    (write-file
     script
     (str "#!/bin/sh\n"
          "printf '<<AGENT READY>>\\n'\n"
          "while IFS= read -r line; do\n"
          "  printf '%s\\n' \"$line\" >> '" escaped-log "'\n"
          "done\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    (fs/create-dirs (fs/parent sock))
    (sh/sh "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-agent"
           "-c" (str project) (str script))
    sock))

(defn runner-once [project idle-seconds cooldown-seconds]
  (let [runner (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))]
    (run project
         "bb" runner
         "--root" (str project)
         "--once" "--no-serve"
         "--idle-nudge-seconds" (str idle-seconds)
         "--nudge-cooldown-seconds" (str cooldown-seconds))))

(defn regular-file-content [path]
  (if (fs/regular-file? path)
    (slurp (str path))
    ""))

(defn pack-web-test [project & args]
  (apply run project
         "bb" (str (fs/path repo-root "test" "swarmforge" "pack_web_test.bb"))
         args))

(def fake-agent-command
  "sh -c 'echo \"<<AGENT READY>>\"; while IFS= read -r line; do case \"$line\" in \"[phone \"*) id=${line#\\[phone }; id=${id%%]*}; mkdir -p tmp; printf \"fake answer from %s\\n\" \"$id\" > tmp/answer.txt; ./swarmforge/scripts/pack_dashboard_request.sh answer \"$id\" ./tmp/answer.txt; echo \"<<AGENT READY>>\";; esac; done'")

(deftest a-single-agent-project-composes-and-walks-the-template
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")]
    (try
      (testing "the composer writes the template and refuses a second run"
        (let [first-run (run repo-root composer "--forge" (str forge) "agent")]
          (is (zero? (:exit first-run)) (:err first-run)))
        (is (fs/regular-file? (fs/path project "stages.edn")))
        (is (fs/regular-file? (fs/path project "STAGES.md")))
        (is (fs/regular-file? (fs/path project "AGENTS.md")))
        (is (str/includes?
             (slurp (str (fs/path project "swarm")))
             "swarmforge/scripts/agent-runner.bb"))
        (doseq [file ["AGENTS.md" "STAGES.md"]]
          (is (str/includes?
               (slurp (str (fs/path project file)))
               "forgelet:single-agent-commit-policy:begin")))
        (is (fs/regular-file?
             (fs/path project "swarmforge" "scripts" "agent-pre-commit.sh")))
        (is (fs/regular-file? (fs/path project ".git" "hooks" "pre-commit")))
        (is (fs/regular-file?
             (fs/path project "acceptance" "src" "test" "java" "com" "sgo"
                      "acceptance" "AcceptanceRunner.java")))
        (is (fs/regular-file?
             (fs/path project "acceptance" "src" "test" "java" "com" "sgo"
                      "acceptance" "StepHandlers.java")))
        (is (fs/regular-file?
             (fs/path project "scripts" "run-acceptance-tests.sh")))
        (is (fs/executable?
             (fs/path project "scripts" "run-acceptance-tests.sh")))
        (is (not (fs/exists?
                  (fs/path project "scripts" "run-acceptance-mutation.sh"))))
        (is (fs/regular-file? (fs/path project "pom.xml")))
        (is (fs/regular-file? (fs/path project ".mvn" "settings.xml")))
        (is (fs/executable?
             (fs/path project "scripts" "install-snapshot.sh")))
        (is (not (fs/exists?
                  (fs/path project "scripts" "publish-snapshot.sh"))))
        (is (fs/executable?
             (fs/path project "scripts" "github-packages-token.sh")))
        (is (fs/executable?
             (fs/path project "scripts" "check-documentation.sh")))
        (is (fs/regular-file?
             (fs/path project "docs" "manual-contract.edn")))
        (is (= "github-packages\n"
               (slurp (str (fs/path project "swarmforge" "release.conf")))))
        (is (not (fs/exists? (fs/path project "swarmforge" "deploy.conf"))))
        (is (fs/regular-file?
             (fs/path project "acceptance" "runner-worker.sh")))
        (is (fs/executable?
             (fs/path project "acceptance" "runner-worker.sh")))
        (is (fs/regular-file? (fs/path project ".swarmforge" "single-agent")))
        (is (fs/regular-file?
             (fs/path project "swarmforge" "constitution" "articles"
                      "engineering.prompt")))
        (is (= "standard\n" (slurp (str (fs/path project ".swarmforge" "profile")))))
        (is (str/includes?
             (slurp (str (fs/path project "stages.edn")))
             ":task \"agent\""))
        (is (str/includes?
             (slurp (str (fs/path project "stages.edn")))
             "scripts/run-acceptance-tests.sh"))
        (is (str/includes?
             (slurp (str (fs/path project "stages.edn")))
             "target/acceptance/acceptance.log"))
        (let [stage-text (slurp (str (fs/path project "stages.edn")))
              pom-text (slurp (str (fs/path project "pom.xml")))]
          (is (str/includes? stage-text "gherkin-mutation:check"))
          (is (str/includes?
               stage-text "target/gherkin-mutation/reports/mutation-report.json"))
          (is (not (str/includes? stage-text "run-acceptance-mutation.sh")))
          (is (str/includes?
               pom-text "<artifactId>gherkin-mutation-maven-adapter</artifactId>"))
          (is (str/includes? pom-text "<gherkin-mutation.version>0.1.0</gherkin-mutation.version>"))
          (is (str/includes? pom-text
                             "https://maven.pkg.github.com/sgo/gherkin-mutation"))
          (is (str/includes? pom-text "<level>hard</level>"))
          (is (str/includes? pom-text "<workers>4</workers>")))
        (is (= "Java\n" (slurp (str (fs/path project "swarmforge" "language.conf")))))
        (is (str/includes?
             (slurp (str (fs/path project ".swarmforge" "roles.tsv")))
             (str "agent\tmaster\t" project "\tswarmforge-agent\tAgent\tcodex\ttask")))
        (let [second-run (run repo-root composer "--forge" (str forge) "agent")]
          (is (not (zero? (:exit second-run))))
          (is (str/includes? (:err second-run) "already exists"))))

      (seed-local-stage-helpers! forge project)
      (testing "the template lists every stage"
        (let [listing (run-stage project "list")]
          (is (zero? (:exit listing)) (:err listing))
          (doseq [stage ["spec" "code" "clean" "architect"
                         "harden" "clean-final" "qa" "docs" "deploy" "release"]]
            (is (str/includes? (:out listing) stage)))))

      (testing "the code gate runs its command and records evidence"
        (write-file (fs/path project "features" "agent.feature")
                    "Feature: agent\n\n  Scenario: agent\n    Given a card\n")
        (write-file (fs/path project "tasks" "agent.md")
                    "# agent\n\n## Operator-observed problem\n\nA card.\n")
        (seed-active-board-card! project)
        (run-stage project "propose" "spec"
                   "features/*.feature" "tasks/*.md")
        (is (= :approved
               (-> (state project) :proposals vals first :status)))
        (let [fake-bin (fs/path forge "fake-bin")
              mvn (fs/path fake-bin "mvn")]
          (write-file mvn
                      "#!/bin/sh\nmkdir -p target/surefire-reports\necho '<testsuite/>' > target/surefire-reports/TEST.xml\n")
          (fs/set-posix-file-permissions mvn "rwxr-xr-x")
          (let [check (apply sh/sh
                             (concat ["bb" (str (fs/path project "swarmforge" "scripts" "stage.bb"))
                                      "check" "code" "--root" (str project)]
                                     [:dir (str project)
                                      :env {"PATH" (str fake-bin ":" (System/getenv "PATH"))}]))]
            (is (zero? (:exit check)) (:err check))))
        (is (= 1 (count (get-in (state project) [:stages "code" :evidence])))))

      (testing "one dashboard request becomes one agent turn"
        (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                             "req-test.request")
                    "id: req-test\nstatus: pending\ncreated_at: 2026-10-18T00:00:00Z\n\nDo the thing.\n")
        (let [run (run project
                       "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                       "--root" (str project)
                       "--once" "--no-serve"
                       "--agent-command" fake-agent-command)
              done (fs/path project ".swarmforge" "dashboard" "requests"
                             "done" "req-test.request")]
          (is (zero? (:exit run)) (:err run))
          (is (wait-for-path done 3000) "the agent answered the delivered request")
          (is (not (fs/exists? (fs/path project ".swarmforge" "dashboard" "requests"
                                         "pending" "req-test.request"))))
          (let [answer (slurp (str done))]
            (is (str/includes? answer "fake answer from req-test")))))

      (testing "a turn cannot complete while stages are stale"
        (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                             "req-complete.request")
                    "id: req-complete\nstatus: pending\ncreated_at: 2026-10-18T00:00:00Z\n\nTry to complete.\n")
        (let [run (run project
                       "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                       "--root" (str project)
                       "--once" "--no-serve"
                       "--agent-command" fake-agent-command)
              done (fs/path project ".swarmforge" "dashboard" "requests"
                             "done" "req-complete.request")]
          (is (zero? (:exit run)) (:err run))
          (is (wait-for-path done 3000) "the agent answered the delivered request")
          (let [answer (slurp (str done))]
            (is (str/includes? answer "fake answer from req-complete")
                (str "answer was: " answer)))))

      (testing "the runner can own the project dashboard"
        (let [run (run project
                       "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                       "--root" (str project)
                       "--once"
                       "--agent-command"
                       "sh -c 'echo \"<<AGENT READY>>\"; sleep 60'")]
          (is (zero? (:exit run)) (:err run))
          (let [url-file (fs/path project ".swarmforge" "dashboard-url")]
            (is (fs/regular-file? url-file))
            (is (str/starts-with? (slurp (str url-file)) "http://")))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest generic-scaffold-is-language-neutral-and-fails-closed
  (doseq [profile ["standard" "library"]]
    (let [forge (fixture-forge)
          name (str "generic-" profile)
          project (fs/path forge "projects" name)
          profile-args (if (= "library" profile) ["--profile" "library"] [])]
      (try
        (let [created
              (apply run repo-root composer
                     (concat ["--forge" (str forge) "--template" "generic"]
                             profile-args [name]))]
          (is (zero? (:exit created)) (str (:err created) (:out created))))
        (doseq [required ["AGENTS.md" "STAGES.md" "README.md" "ARCHITECTURE.md"
                          "stages.edn" "features" "tasks" "swarm"]]
          (is (fs/exists? (fs/path project required)) required))
        (doseq [absent ["swarmforge/language.conf" "pom.xml" ".mvn"
                        "acceptance/src/test/java" "scripts/install-snapshot.sh"
                        "swarmforge/release.conf"]]
          (is (not (fs/exists? (fs/path project absent))) absent))
        (is (= (str profile "\n")
               (slurp (str (fs/path project ".swarmforge/profile")))))
        (is (fs/regular-file? (fs/path project ".git" "HEAD")))
        (let [stages-before (slurp (str (fs/path project "stages.edn")))]
          (write-file (fs/path project "src" "neutral.txt") "project source\n")
          (let [upgrade (run repo-root composer "--upgrade" name
                             "--forge" (str forge))]
            (is (zero? (:exit upgrade)) (str (:err upgrade) (:out upgrade))))
          (is (= "project source\n"
                 (slurp (str (fs/path project "src" "neutral.txt")))))
          (is (= stages-before
                 (slurp (str (fs/path project "stages.edn")))))
          (is (not (fs/exists? (fs/path project "swarmforge/language.conf"))))
          (is (not (fs/exists? (fs/path project "pom.xml")))))
        (let [config (edn/read-string
                      (slurp (str (fs/path project "stages.edn"))))
              stages (:stages config)
              names (mapv :name stages)
              placeholder (fn [stage stage-name]
                            (= [["scripts/stage-placeholder.sh" stage-name]]
                               (:runs stage)))
              placeholder-named? (fn [stage-name]
                                   (some #(placeholder % stage-name) stages))]
          (is (placeholder-named? "code"))
          (is (placeholder-named? "docs"))
          (is (placeholder-named? "deploy"))
          (if (= profile "standard")
            (do
              (is (placeholder-named? "qa"))
              (is (placeholder-named? "e2e"))
              (is (not (contains? (set names) "verify"))))
            (do
              (is (placeholder-named? "verify"))
              (is (not (contains? (set names) "qa")))
              (is (not (contains? (set names) "e2e"))))))
        (write-file (fs/path project "features" "generic.feature")
                    "Feature: generic\n")
        (write-file (fs/path project "tasks" "generic.md")
                    "# generic\n\n## Operator-observed problem\n\nChoose a language.\n")
        (write-file (fs/path project ".swarmforge/board/tasks.tsv")
                    (str "generic-card\tspec\t2026-11-27T00:00:00Z\t"
                         "2026-11-27T00:00:00Z\tgeneric-task\t0\n"))
        (is (zero? (:exit
                    (run-stage project "propose" "spec"
                               "features/*.feature" "tasks/*.md"))))
        (let [check (run-stage project "check" "code")
              diagnostic (str (:err check) (:out check))
              current (state project)]
          (is (not (zero? (:exit check))))
          (is (str/includes? diagnostic "language-neutral placeholder"))
          (is (str/includes? diagnostic "choose the project language"))
          (is (not= "done" (get-in current [:stages "code" :status])))
          (is (empty? (get-in current [:stages "code" :evidence])))
          (doseq [stage ["clean" "architect" "harden" "clean-final"
                         (if (= profile "standard") "qa" "verify")
                         "docs" "deploy" "release"]]
            (let [placeholder
                  (sh/sh (str (fs/path project "scripts"
                                      "stage-placeholder.sh"))
                         stage
                         :dir (str project))]
              (is (not (zero? (:exit placeholder))))
              (is (str/includes? (str (:err placeholder))
                                 "choose the project language")))))
        (finally
          (stop-agent-session! project)
          (delete-tree! forge))))))

(deftest explicit-java-maven-template-preserves-the-complete-starter
  (doseq [profile ["standard" "library"]]
    (let [forge (fixture-forge)
          name (str "java-" profile)
          project (fs/path forge "projects" name)
          profile-args (if (= "library" profile) ["--profile" "library"] [])]
      (try
        (let [created
              (apply run repo-root composer
                     (concat ["--forge" (str forge)
                              "--template" "java-maven"]
                             profile-args [name]))]
          (is (zero? (:exit created)) (str (:err created) (:out created))))
        (is (= "Java\n"
               (slurp (str (fs/path project "swarmforge/language.conf")))))
        (is (fs/regular-file? (fs/path project "pom.xml")))
        (is (fs/regular-file? (fs/path project ".mvn/settings.xml")))
        (is (fs/regular-file?
             (fs/path project "acceptance/src/test/java/com/sgo/acceptance/StepHandlers.java")))
        (is (fs/regular-file? (fs/path project "scripts/install-snapshot.sh")))
        (let [config (edn/read-string
                      (slurp (str (fs/path project "stages.edn"))))
              names (mapv :name (:stages config))
              code (some #(when (= "code" (:name %)) %) (:stages config))]
          (is (= [["mvn" "-q" "-Pwith-unit-tests" "verify"]]
                 (:runs code)))
          (if (= profile "standard")
            (is (contains? (set names) "qa"))
            (do
              (is (contains? (set names) "verify"))
              (is (not (contains? (set names) "qa"))))))
        (finally
          (stop-agent-session! project)
          (delete-tree! forge))))))

(deftest generic-first-card-can-choose-java-or-another-language
  (doseq [[name language] [["java-first" "Java"]
                           ["python-first" "Python"]]]
    (let [forge (fixture-forge)
          project (fs/path forge "projects" name)]
      (try
        (is (zero? (:exit
                    (run repo-root composer "--forge" (str forge)
                         "--template" "generic" name))))
        (write-file (fs/path project "swarmforge" "language.conf")
                    (str language "\n"))
        (when (= language "Java")
          (write-file (fs/path project "pom.xml") "<project/>\n")
          (write-file (fs/path project ".mvn" "maven.config") "\n"))
        (let [stages (edn/read-string
                      (slurp (str (fs/path project "stages.edn"))))
              updated (update stages :stages
                               (fn [items]
                                 (mapv (fn [stage]
                                         (if (= "code" (:name stage))
                                           (assoc stage
                                                  :runs [["sh" "-c"
                                                          (str "mkdir -p target/"
                                                               (str/lower-case language)
                                                               " && echo passed > target/"
                                                               (str/lower-case language)
                                                               "/code.log")]]
                                                  :evidence [(str "target/"
                                                                  (str/lower-case language)
                                                                  "/code.log")])
                                           stage))
                                       items)))]
          (write-file (fs/path project "stages.edn")
                      (with-out-str (pprint/pprint updated))))
        (write-file (fs/path project "features" "first.feature")
                    "Feature: first\n")
        (write-file (fs/path project "tasks" "first.md")
                    "# first\n\n## Operator-observed problem\n\nChoose a language.\n")
        (write-file (fs/path project ".swarmforge/board/tasks.tsv")
                    (str "first-card\tspec\t2026-11-27T00:00:00Z\t"
                         "2026-11-27T00:00:00Z\tfirst-task\t0\n"))
        (is (zero? (:exit
                    (run-stage project "propose" "spec"
                               "features/*.feature" "tasks/*.md"))))
        (let [check (run-stage project "check" "code")
              evidence (get-in (state project) [:stages "code" :evidence])]
          (is (zero? (:exit check)) (str (:err check) (:out check)))
          (is (= 1 (count evidence)))
          (is (fs/regular-file?
               (fs/path project "target"
                        (str/lower-case language) "code.log"))))
        (if (= language "Java")
          (is (fs/regular-file? (fs/path project "pom.xml")))
          (is (not (fs/exists? (fs/path project "pom.xml")))))
        (finally
          (stop-agent-session! project)
          (delete-tree! forge))))))

(deftest single-agent-projects-persist-and-start-the-chosen-agent
  (let [forge (fixture-forge)
        fake-bin (fs/path forge "fake-agent-bin")
        fake (fs/path fake-bin "fake-agent")
        agents ["codex" "claude" "copilot" "grok"]]
    (write-file fake
                (str "#!/bin/sh\n"
                     "printf '%s %s\\n' \"$(basename \"$0\")\" \"$*\" "
                     "> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
                     "printf '%s|%s|%s\\n' \"${NO_COLOR-unset}\" \"$TERM\" \"$COLORTERM\" "
                     "> \"$SWARMFORGE_TEST_AGENT_ENV_LOG\"\n"
                     "printf '<<AGENT READY>>\\n'\n"
                     "sleep 30\n"))
    (fs/set-posix-file-permissions fake "rwxr-xr-x")
    (try
      (doseq [agent agents]
        (let [name (str "agent-" agent)
              executable (fs/path fake-bin agent)
              log (fs/path forge (str name ".argv"))
              env-log (fs/path forge (str name ".env"))]
          (fs/copy fake executable)
          (let [composed (run repo-root composer "--forge" (str forge)
                              "--agent" agent name)]
            (is (zero? (:exit composed)) (:err composed))
            (is (str/includes? (:out composed) (str "Agent: " agent))))
          (let [project (fs/path forge "projects" name)
                role-line (slurp (str (fs/path project ".swarmforge" "roles.tsv")))
                role-fields (str/split (first (str/split-lines role-line)) #"\t")]
            (is (= agent (nth role-fields 5 nil)))
            (let [started (run-env project
                                   {"PATH" (str fake-bin ":" (System/getenv "PATH"))
                                    "NO_COLOR" "1"
                                    "TERM" "xterm-kitty"
                                    "COLORTERM" "truecolor"
                                    "SWARMFORGE_TEST_AGENT_LOG" (str log)
                                    "SWARMFORGE_TEST_AGENT_ENV_LOG" (str env-log)}
                                   "bb" (str (fs/path project "swarmforge" "scripts"
                                                       "agent-runner.bb"))
                                   "--root" (str project)
                                   "--once" "--no-serve")]
              (is (zero? (:exit started)) (:err started))
              (let [command (str/trim (slurp (str log)))]
                (is (str/starts-with? command (str agent " ")))
                (is (case agent
                      "codex" (str/includes?
                               command
                               "--dangerously-bypass-approvals-and-sandbox")
                      "claude" (str/includes?
                                command
                                "--permission-mode bypassPermissions")
                      "copilot" (str/includes?
                                 command "--name SwarmForge Agent --yolo")
                      "grok" (str/includes?
                              command "--permission-mode bypassPermissions --minimal"))))
              (is (= "unset|xterm-kitty|truecolor\n"
                     (slurp (str env-log))))
            (stop-agent-session! project)))))
      (let [project (fs/path forge "projects" "agent-missing")]
        (write-file (fs/path project ".swarmforge" "single-agent") "agent\n")
        (let [missing (run project
                           "bb" (str (fs/path repo-root "swarmforge" "scripts"
                                               "agent-runner.bb"))
                           "--root" (str project)
                           "--once" "--no-serve")]
          (is (not (zero? (:exit missing))))
          (is (str/includes? (:err missing) "has no agent role"))
          (is (not (fs/exists? (fs/path project ".swarmforge" "agent-tmux.sock"))))))
      (finally
        (doseq [agent agents]
          (stop-agent-session! (fs/path forge "projects" (str "agent-" agent))))
        (delete-tree! forge)))))

(deftest get-agent-project-rejects-invalid-agents-before-writing
  (let [forge (fixture-forge)]
    (try
      (doseq [[index agent] (map-indexed vector
                                        ["rust" "../codex" "codex/../claude" "Codex"])]
        (let [name (str "invalid-" index)
              result (run repo-root composer "--forge" (str forge)
                          "--agent" agent name)]
          (is (not (zero? (:exit result))))
          (is (str/includes? (:err result) "unknown agent"))
          (is (not (fs/exists? (fs/path forge "projects" name))))))
      (let [missing (run repo-root composer "--forge" (str forge)
                         "missing-value" "--agent")]
        (is (not (zero? (:exit missing))))
        (is (str/includes? (:err missing) "--agent needs a value"))
        (is (not (fs/exists? (fs/path forge "projects" "missing-value")))))
      (finally
        (delete-tree! forge)))))

(deftest project-runtime-environment-supplies-defaults-and-fails-visibly
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-env")
        runtime-env (fs/path forge "private" "project-runtime.env")
        missing-env (fs/path forge "private" "missing.env")
        log (fs/path forge "agent-env.log")
        probe (fs/path project ".swarmforge" "env-probe.sh")
        runner (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "agent-env"))))
      (write-file runtime-env
                  (str "RUNTIME_FILE_ONLY=from-file\n"
                       "NO_COLOR=from-file\n"
                       "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY="
                       "'file-snapshots::default::file:///tmp/file-snapshots'\n"))
      (write-file probe
                  (str "#!/bin/sh\n"
                       "printf '%s|%s|%s|%s|%s|%s\\n' "
                       "\"${SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY:-}\" "
                       "\"${RUNTIME_FILE_ONLY:-}\" \"${NO_COLOR:-}\" \"$PATH\" "
                       "\"${TERM:-}\" \"${COLORTERM:-}\" "
                       "> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
                       "printf '<<AGENT READY>>\\n'\n"
                       "sleep 30\n"))
      (fs/set-posix-file-permissions probe "rwxr-xr-x")

      (let [run-probe
            (fn [env-file unset-snapshot? extra-env]
              (let [env (merge {"PATH" (System/getenv "PATH")
                                "NO_COLOR" "1"
                                "TERM" "xterm-kitty"
                                "COLORTERM" "truecolor"
                                "SWARMFORGE_PROJECT_RUNTIME_ENV" (str env-file)
                                "SWARMFORGE_TEST_AGENT_LOG" (str log)}
                               extra-env)
                    prefix (cond-> ["env"]
                             unset-snapshot?
                             (conj "-u"
                                   "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"))]
                (apply run-env project env
                       (concat prefix
                               ["bb" runner "--root" (str project)
                                "--once" "--no-serve"
                                "--agent-command" (str probe)]))))]
        (let [started (run-probe runtime-env true {})]
          (is (zero? (:exit started)) (:err started))
          (is (re-find
               #"file-snapshots::default::file:///tmp/file-snapshots\|from-file\|\|.*\.swarmforge/bin:.*swarmforge/scripts:.*\|xterm-kitty\|truecolor"
               (slurp (str log)))))
        (stop-agent-session! project)

        (let [started
              (run-probe
               runtime-env false
               {"SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"
                "caller-snapshots::default::file:///tmp/caller-snapshots"})]
          (is (zero? (:exit started)) (:err started))
          (is (str/starts-with?
               (slurp (str log))
               "caller-snapshots::default::file:///tmp/caller-snapshots|from-file||")))
        (stop-agent-session! project)

        (let [started (run-probe missing-env true {})]
          (is (zero? (:exit started)) (:err started))
          (is (re-find #"^\|\|\|.*\|xterm-kitty\|truecolor$"
                       (slurp (str log)))))
        (stop-agent-session! project)

        (let [started (run-probe runtime-env true
                                 {"TERM" "dumb"
                                  "SWARMFORGE_TMUX_TERM" "xterm-kitty"})]
          (is (zero? (:exit started)) (:err started))
          (is (re-find #"\|xterm-kitty\|truecolor$" (slurp (str log)))))
        (stop-agent-session! project)

        (doseq [[label body expected]
                [["malformed" "not-an-assignment\n" "malformed assignment"]
                 ["syntax" "export BROKEN='unterminated\n"
                  "malformed shell syntax"]]]
          (write-file runtime-env body)
          (let [failed (run-probe runtime-env true {})]
            (is (not (zero? (:exit failed))) label)
            (is (str/includes? (:err failed) expected) label)))
        (stop-agent-session! project)

        (write-file runtime-env
                    "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY=unreadable\n")
        (fs/set-posix-file-permissions runtime-env "---------")
        (let [failed (run-probe runtime-env true {})]
          (is (not (zero? (:exit failed))))
          (is (str/includes? (:err failed) "cannot read"))))
      (finally
        (when (fs/exists? runtime-env)
          (fs/set-posix-file-permissions runtime-env "rw-r--r--"))
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest persistent-agent-launches-load-device-github-credentials
  (let [root (tmp-dir)
        home (fs/path root "home")
        bin (fs/path root "bin")
        project (fs/path root "ordinary")
        packages-project (fs/path root "packages")
        registry-project (fs/path root "registry")
        hook (fs/path home ".config" "forgelet" "agent-credentials.sh")
        agent-log (fs/path root "agent.log")
        auth-log (fs/path root "auth.log")
        loader (fs/path repo-root "swarmforge" "scripts"
                       "load-project-runtime-env.sh")
        gh-token "gh-token-sentinel-never-log"
        packages-token "packages-token-sentinel-never-log"
        probe (fs/path root "probe.sh")
        gh (fs/path bin "gh")
        git (fs/path bin "git")]
    (try
      (doseq [dir [project packages-project registry-project]]
        (fs/create-dirs (fs/path dir "swarmforge" "scripts"))
        (fs/copy (fs/path repo-root "swarmforge" "templates" "java-maven"
                           "scripts" "github-packages-token.sh")
                 (fs/path dir "swarmforge" "scripts" "github-packages-token.sh")
                 {:replace-existing true})
        (fs/set-posix-file-permissions
         (fs/path dir "swarmforge" "scripts" "github-packages-token.sh")
         "rwxr-xr-x"))
      (write-file (fs/path packages-project "pom.xml") "<project/>\n")
      (write-file (fs/path registry-project "swarmforge" "package-registry.conf")
                  "github-packages\n")
      (write-file
       gh
       (str "#!/bin/sh\n"
            "printf 'gh:%s:%s\\n' \"$*\" \"${GH_TOKEN:+present}\" "
            ">> \"$SWARMFORGE_TEST_AUTH_LOG\"\n"
            "exit 0\n"))
      (write-file
       git
       (str "#!/bin/sh\n"
            "printf 'git:%s:%s\\n' \"$*\" \"${GH_TOKEN:+present}\" "
            ">> \"$SWARMFORGE_TEST_AUTH_LOG\"\n"
            "exit 0\n"))
      (fs/set-posix-file-permissions gh "rwxr-xr-x")
      (fs/set-posix-file-permissions git "rwxr-xr-x")
      (write-file
       probe
       (str "#!/usr/bin/env bash\n"
            "gh_state=absent; [[ -n \"${GH_TOKEN:-}\" ]] && gh_state=present\n"
            "packages_state=absent; [[ -n \"${GITHUB_PACKAGES_TOKEN:-}\" ]] && "
            "packages_state=present\n"
            "printf 'agent:%s|%s\\n' \"$gh_state\" \"$packages_state\" "
            "> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "git ls-remote https://github.com/fixture/repository.git >/dev/null\n"
            "git push --dry-run https://github.com/fixture/repository.git HEAD >/dev/null\n"
            "if maven_token=\"$(./swarmforge/scripts/github-packages-token.sh 2>/dev/null)\"; then\n"
            "  [[ -n \"$maven_token\" ]] && printf 'maven:present\\n' >> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "else\n"
            "  printf 'maven:absent\\n' >> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "fi\n"
            "if [[ -n \"${EXPECTED_GH_TOKEN:-}\" ]]; then\n"
            "  [[ \"$GH_TOKEN\" == \"$EXPECTED_GH_TOKEN\" ]] && "
            "printf 'gh:caller\\n' >> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "fi\n"
            "if [[ -n \"${EXPECTED_PACKAGES_TOKEN:-}\" ]]; then\n"
            "  [[ \"$GITHUB_PACKAGES_TOKEN\" == \"$EXPECTED_PACKAGES_TOKEN\" ]] && "
            "printf 'packages:caller\\n' >> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "fi\n"))
      (fs/set-posix-file-permissions probe "rwxr-xr-x")

      (let [run-probe
            (fn [dir extra]
              (fs/delete-if-exists agent-log)
              (fs/delete-if-exists auth-log)
              (run-env dir
                       (merge {"HOME" (str home)
                               "PATH" (str bin ":" (System/getenv "PATH"))
                               "SWARMFORGE_TEST_AGENT_LOG" (str agent-log)
                               "SWARMFORGE_TEST_AUTH_LOG" (str auth-log)}
                              extra)
                       "bash" (str loader) (str probe)))]
        (testing "an absent hook preserves the previous launch behavior"
          (let [result (run-probe project {})
                text (str (:out result) (:err result))]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? (slurp (str agent-log))
                               "agent:absent|absent"))
            (is (not (str/includes? text gh-token)))
            (is (not (str/includes? text packages-token)))))

        (write-file
         hook
         (str "export GH_TOKEN='" gh-token "'\n"
              "export GITHUB_PACKAGES_TOKEN='" packages-token "'\n"))
        (fs/set-posix-file-permissions hook "rw-------")

        (testing "ordinary projects receive GH_TOKEN but not the packages token"
          (let [result (run-probe project {})
                text (str (:out result) (:err result))]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? (slurp (str agent-log))
                               "agent:present|absent"))
            (is (str/includes? (slurp (str agent-log)) "maven:absent"))
            (is (str/includes? (slurp (str auth-log))
                               "gh:auth setup-git --hostname github.com:present"))
            (is (str/includes? (slurp (str auth-log))
                               "gh:auth status --hostname github.com:present"))
            (is (str/includes? (slurp (str auth-log))
                               "git:ls-remote https://github.com/fixture/repository.git:present"))
            (is (str/includes? (slurp (str auth-log))
                               "git:push --dry-run https://github.com/fixture/repository.git HEAD:present"))
            (is (not (str/includes? text gh-token)))
            (is (not (str/includes? text packages-token)))))

        (testing "ordinary projects never expose even an explicitly supplied packages token"
          (let [result (run-probe project
                                  {"GITHUB_PACKAGES_TOKEN" "ordinary-must-not-receive"})]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? (slurp (str agent-log))
                               "agent:present|absent"))))

        (testing "Maven projects receive both distinct tokens"
          (let [result (run-probe packages-project {})
                text (str (:out result) (:err result))]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? (slurp (str agent-log))
                               "agent:present|present"))
            (is (str/includes? (slurp (str agent-log)) "maven:present"))
            (is (not (str/includes? text gh-token)))
            (is (not (str/includes? text packages-token)))))

        (testing "an explicit package-registry declaration also receives both tokens"
          (let [result (run-probe registry-project {})]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? (slurp (str agent-log))
                               "agent:present|present"))
            (is (str/includes? (slurp (str agent-log)) "maven:present"))))

        (testing "explicit caller values win over the device hook"
          (let [caller-gh "caller-gh-token-value"
                caller-packages "caller-packages-token-value"
                result (run-probe packages-project
                                  {"GH_TOKEN" caller-gh
                                   "GITHUB_PACKAGES_TOKEN" caller-packages
                                   "EXPECTED_GH_TOKEN" caller-gh
                                   "EXPECTED_PACKAGES_TOKEN" caller-packages})
                text (str (:out result) (:err result))
                log (slurp (str agent-log))]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? log "gh:caller"))
            (is (str/includes? log "packages:caller"))
            (is (not (str/includes? text caller-gh)))
            (is (not (str/includes? text caller-packages))))))
      (finally
        (when (fs/exists? hook)
          (fs/set-posix-file-permissions hook "rw-------"))
        (delete-tree! root)))))

(deftest malformed-or-incomplete-device-credential-hooks-fail-bounded
  (let [root (tmp-dir)
        home (fs/path root "home")
        project (fs/path root "project")
        hook (fs/path home ".config" "forgelet" "agent-credentials.sh")
        loader (fs/path repo-root "swarmforge" "scripts"
                       "load-project-runtime-env.sh")
        secret "credential-hook-secret-never-print"]
    (try
      (fs/create-dirs project)
      (write-file (fs/path project "pom.xml") "<project/>\n")
      (let [run-hook
            (fn [extra]
              (run-env project
                       (merge {"HOME" (str home)
                               "PATH" (System/getenv "PATH")}
                              extra)
                       "bash" (str loader) "printf 'unexpected success\\n'"))]
        (doseq [[label body mode expected]
                [["syntax" "if then\n" "rw-------" "malformed shell syntax"]
                 ["missing-gh"
                  (str "export GITHUB_PACKAGES_TOKEN='" secret "'\n")
                  "rw-------" "did not load GH_TOKEN"]
                 ["missing-packages"
                  (str "export GH_TOKEN='" secret "'\n")
                  "rw-------" "did not load GITHUB_PACKAGES_TOKEN"]
                 ["group-readable"
                  (str "export GH_TOKEN='" secret "'\n"
                       "export GITHUB_PACKAGES_TOKEN='" secret "'\n")
                  "rw-r--r--" "must be owner-only"]]]
          (write-file hook body)
          (fs/set-posix-file-permissions hook mode)
          (let [result (run-hook {})
                text (str (:out result) (:err result))]
            (is (not (zero? (:exit result))) label)
            (is (str/includes? text expected) label)
            (is (not (str/includes? text secret)) label)))
        (fs/set-posix-file-permissions hook "---------")
        (let [result (run-hook {})
              text (str (:out result) (:err result))]
          (is (not (zero? (:exit result))))
          (is (str/includes? text "cannot read credential hook"))
          (is (not (str/includes? text secret)))))
      (finally
        (when (fs/exists? hook)
          (fs/set-posix-file-permissions hook "rw-------"))
        (delete-tree! root)))))

(deftest install-agent-credentials-is-safe-idempotent-and-scopes-tokens
  (let [root (tmp-dir)
        home (fs/path root "home")
        bin (fs/path root "bin")
        hook (fs/path home ".config" "forgelet" "agent-credentials.sh")
        keychain (fs/path home "Library" "Keychains" "fixture.keychain-db")
        ordinary (fs/path root "ordinary")
        maven (fs/path root "maven")
        auth-log (fs/path root "auth.log")
        agent-log (fs/path root "agent.log")
        installer (fs/path repo-root "swarmforge" "scripts"
                          "install-agent-credentials.sh")
        loader (fs/path repo-root "swarmforge" "scripts"
                       "load-project-runtime-env.sh")
        security (fs/path bin "security")
        gh (fs/path bin "gh")
        git (fs/path bin "git")
        stat (fs/path bin "stat")
        probe (fs/path root "probe.sh")
        gh-token "gh-token-installer-sentinel-never-print"
        packages-token "packages-token-installer-sentinel-never-print"
        installer-env
        (fn [extra]
          (merge {"HOME" (str home)
                  "PATH" (str bin ":" (System/getenv "PATH"))
                  "SWARMFORGE_SECURITY_COMMAND" (str security)
                  "SWARMFORGE_GH_COMMAND" (str gh)
                  "SWARMFORGE_TEST_AUTH_LOG" (str auth-log)}
                 extra))]
    (try
      (fs/create-dirs keychain)
      (doseq [dir [ordinary maven]]
        (fs/create-dirs dir))
      (write-file (fs/path maven "pom.xml") "<project/>\n")
      (write-file
       security
       (str "#!/bin/sh\n"
            "if [[ -n \"${FAKE_MISSING:-}\" && \"$*\" == *\"-s ${FAKE_MISSING}\"* ]]; then\n"
            "  exit 44\n"
            "fi\n"
            "case \"$*\" in\n"
            "  *\"-s GH_TOKEN\"*) printf '%s\\n' \"" gh-token "\" ;;\n"
            "  *\"-s GITHUB_PACKAGES_TOKEN\"*) printf '%s\\n' \"" packages-token "\" ;;\n"
            "  *) exit 44 ;;\n"
            "esac\n"))
      (write-file
       gh
       (str "#!/bin/sh\n"
            "[[ \"${FAKE_GH_FAIL:-}\" == 1 ]] && exit 1\n"
            "printf 'gh:%s:%s\\n' \"$*\" \"${GH_TOKEN:+present}\" "
            ">> \"$SWARMFORGE_TEST_AUTH_LOG\"\n"))
      (write-file
       git
       (str "#!/bin/sh\n"
            "printf 'git:%s:%s\\n' \"$*\" \"${GH_TOKEN:+present}\" "
            ">> \"$SWARMFORGE_TEST_AUTH_LOG\"\n"))
      (write-file
       stat
       (str "#!/bin/sh\n"
            "if [[ \"$1\" == '-f' && \"$2\" == '%u' ]] || "
            "[[ \"$1\" == '-c' && \"$2\" == '%u' ]]; then\n"
            "  printf '%s\\n' \"${FAKE_OWNER:-$(id -u)}\"\n"
            "  exit 0\n"
            "fi\n"
            "exec /usr/bin/stat \"$@\"\n"))
      (doseq [file [security gh git stat]]
        (fs/set-posix-file-permissions file "rwxr-xr-x"))
      (write-file
       probe
       (str "#!/usr/bin/env bash\n"
            "gh_state=absent; [[ -n \"${GH_TOKEN:-}\" ]] && gh_state=present\n"
            "packages_state=absent; [[ -n \"${GITHUB_PACKAGES_TOKEN:-}\" ]] && "
            "packages_state=present\n"
            "printf 'agent:%s|%s\\n' \"$gh_state\" \"$packages_state\" "
            "> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "if maven_token=\"$(./swarmforge/scripts/github-packages-token.sh "
            "2>/dev/null)\"; then\n"
            "  [[ -n \"$maven_token\" ]] && printf 'maven:present\\n' "
            ">> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "else\n"
            "  printf 'maven:absent\\n' >> \"$SWARMFORGE_TEST_AGENT_LOG\"\n"
            "fi\n"))
      (fs/set-posix-file-permissions probe "rwxr-xr-x")
      (doseq [dir [ordinary maven]]
        (fs/create-dirs (fs/path dir "swarmforge" "scripts"))
        (let [helper (fs/path dir "swarmforge" "scripts"
                              "github-packages-token.sh")]
          (fs/copy (fs/path repo-root "swarmforge" "templates" "java-maven"
                             "scripts" "github-packages-token.sh")
                   helper {:replace-existing true})
          (fs/set-posix-file-permissions helper "rwxr-xr-x")))

      (let [install
            (fn [extra]
              (run-env root (installer-env extra)
                       "bash" (str installer) "--install"
                       "--hook" (str hook) "--keychain" (str keychain)
                       "--account" "fixture"))
            first (install {})]
        (is (zero? (:exit first)) (:err first))
        (is (fs/regular-file? hook))
        (is (not (fs/sym-link? hook)))
        (is (= "600"
               (str/trim (:out (sh/sh "stat" "-f" "%Lp" (str hook))))))
        (is (= "700"
               (str/trim (:out (sh/sh "stat" "-f" "%Lp"
                                      (str (fs/parent hook)))))))
        (let [first-body (slurp (str hook))]
          (is (str/includes? first-body "find-generic-password"))
          (is (str/includes? first-body
                             "SWARMFORGE_PROJECT_NEEDS_PACKAGES_TOKEN"))
          (is (not (str/includes? first-body gh-token)))
          (is (not (str/includes? first-body packages-token)))
          (is (not (str/includes? (str (:out first) (:err first)) gh-token)))
          (is (not (str/includes? (str (:out first) (:err first))
                                  packages-token)))
          (let [second (install {})]
            (is (zero? (:exit second)) (:err second))
            (is (= first-body (slurp (str hook)))))
          (let [checked (run-env root (installer-env {})
                                 "bash" (str installer) "--check"
                                 "--hook" (str hook)
                                 "--keychain" (str keychain)
                                 "--account" "fixture")]
            (is (zero? (:exit checked)) (:err checked))
            (is (not (str/includes? (str (:out checked) (:err checked))
                                    gh-token)))
            (is (not (str/includes? (str (:out checked) (:err checked))
                                    packages-token)))))

        (doseq [[dir agent-expected maven-expected]
                [[ordinary "agent:present|absent" "maven:absent"]
                 [maven "agent:present|present" "maven:present"]]]
          (fs/delete-if-exists agent-log)
          (fs/delete-if-exists auth-log)
          (let [result
                (run-env dir
                         {"HOME" (str home)
                          "PATH" (str bin ":" (System/getenv "PATH"))
                          "SWARMFORGE_TEST_AGENT_LOG" (str agent-log)
                          "SWARMFORGE_TEST_AUTH_LOG" (str auth-log)}
                         "bash" (str loader) (str probe))
                text (str (:out result) (:err result))
                log (slurp (str agent-log))]
            (is (zero? (:exit result)) (:err result))
            (is (str/includes? log agent-expected) dir)
            (is (str/includes? log maven-expected) dir)
            (is (str/includes? (slurp (str auth-log))
                               "gh:auth setup-git --hostname github.com:present"))
            (is (not (str/includes? text gh-token)))
            (is (not (str/includes? text packages-token)))))

        (testing "missing Keychain items fail by name"
          (doseq [service ["GH_TOKEN" "GITHUB_PACKAGES_TOKEN"]]
            (let [failed (run-env root
                                  (installer-env {"FAKE_MISSING" service})
                                  "bash" (str installer) "--check"
                                  "--hook" (str hook)
                                  "--keychain" (str keychain)
                                  "--account" "fixture")]
              (is (not (zero? (:exit failed))) service)
              (is (str/includes? (:err failed) service) service))))

        (let [failed-auth (run-env root (installer-env {"FAKE_GH_FAIL" "1"})
                                   "bash" (str installer) "--check"
                                   "--hook" (str hook)
                                   "--keychain" (str keychain))]
          (is (not (zero? (:exit failed-auth))))
          (is (str/includes? (:err failed-auth)
                             "could not configure Git authentication")))

        (testing "unsafe mode, ownership and malformed syntax fail bounded"
          (let [backup (fs/path root "agent-credentials.backup")]
            (fs/move hook backup)
            (fs/create-sym-link hook backup)
            (let [symlink (run-env root (installer-env {})
                                   "bash" (str installer) "--check"
                                   "--hook" (str hook)
                                   "--keychain" (str keychain))]
              (is (not (zero? (:exit symlink))))
              (is (str/includes? (:err symlink)
                                 "must not be a symbolic link")))
            (fs/delete hook)
            (fs/move backup hook))
          (fs/set-posix-file-permissions hook "rw-r--r--")
          (let [unsafe (run-env root (installer-env {})
                                "bash" (str installer) "--check"
                                "--hook" (str hook) "--keychain" (str keychain))]
            (is (not (zero? (:exit unsafe))))
            (is (str/includes? (:err unsafe) "must be owner-only")))
          (fs/set-posix-file-permissions hook "rw-------")
          (let [wrong-owner
                (run-env root (installer-env {"FAKE_OWNER" "999999"})
                         "bash" (str installer) "--check"
                         "--hook" (str hook) "--keychain" (str keychain))]
            (is (not (zero? (:exit wrong-owner))))
            (is (str/includes? (:err wrong-owner)
                               "must be owned by the current user")))
          (write-file hook "if then\n")
          (fs/set-posix-file-permissions hook "rw-------")
          (let [malformed (run-env root (installer-env {})
                                   "bash" (str installer) "--check"
                                   "--hook" (str hook)
                                   "--keychain" (str keychain))]
            (is (not (zero? (:exit malformed))))
            (is (str/includes? (:err malformed) "malformed shell syntax")))))
      (finally
        (when (fs/exists? hook)
          (fs/set-posix-file-permissions hook "rw-------"))
        (delete-tree! root)))))

(deftest installed-agent-project-cache-is-complete-and-composes-every-agent
  (let [root (tmp-dir)
        forge (fixture-forge)
        home (fs/path root "home")
        cache (fs/path root "cache")
        cmds (fs/path root "commands")
        wrapper (fs/path cmds "get-agent-project")
        installer (fs/path repo-root "devbox/get-agent-project/install.sh")
        env {"HOME" (str home)
             "FORGELET_AGENT_PROJECT_CACHE" (str cache)
             "FORGELET_CMDS_DIR" (str cmds)
             "FORGELET_SWARM_FORGE_DIR" (str repo-root)}
        agents ["codex" "claude" "copilot" "grok"]]
    (try
      ;; Start from the pre-fix shape: current points at a different release
      ;; that lacks agents.conf.
      (let [stale (fs/path cache "releases/stale")]
        (fs/create-dirs (fs/path stale "swarmforge/templates"))
        (write-file (fs/path stale "get-agent-project") "old composer\n")
        (write-file (fs/path stale "convert-pack-project") "old converter\n")
        (fs/create-dirs (fs/path cache))
        (fs/create-sym-link (fs/path cache "current") "releases/stale"))
      (let [installed (run-env repo-root env (str installer))]
        (is (zero? (:exit installed)) (:err installed)))
      (is (fs/executable? wrapper))
      (is (not (fs/exists? (fs/path home "cmds/get-agent-project"))))
      (is (str/starts-with? (str (fs/read-link (fs/path cache "current")))
                           "releases/"))
      (is (not= "releases/stale"
                (str (fs/read-link (fs/path cache "current")))))
      (is (fs/regular-file?
           (fs/path cache "current/swarmforge/scripts/agents.conf")))
      (is (fs/regular-file?
           (fs/path cache "current/swarmforge/scripts/agent-pre-commit.sh")))
      (is (fs/regular-file?
           (fs/path cache "current/swarmforge/scripts/migrate_spec_policy.bb")))
      (is (fs/directory?
           (fs/path cache "current/swarmforge/templates/agent-project")))
      (is (fs/directory?
           (fs/path cache "current/swarmforge/templates/java-maven")))
      (is (fs/executable?
           (fs/path cache
                    "current/swarmforge/templates/agent-project/scripts/stage-placeholder.sh")))

      (doseq [agent agents]
        (let [name (str "cached-" agent)
              result (run-env root env (str wrapper)
                              "--forge" (str forge) "--agent" agent name)
              project (fs/path forge "projects" name)
              role-line (slurp (str (fs/path project ".swarmforge" "roles.tsv")))
              role-fields (str/split (first (str/split-lines role-line)) #"\t")]
          (is (zero? (:exit result)) (:err result))
          (is (= agent (nth role-fields 5 nil)))
          (is (not (fs/exists? (fs/path project "pom.xml"))))
          (is (not (fs/exists? (fs/path project "swarmforge/language.conf"))))))

      (let [java-name "cached-java"
            java (run-env root env (str wrapper)
                          "--forge" (str forge)
                          "--template" "java-maven"
                          java-name)
            java-project (fs/path forge "projects" java-name)]
        (is (zero? (:exit java)) (:err java))
        (is (fs/regular-file? (fs/path java-project "pom.xml")))
        (is (= "Java\n"
               (slurp (str (fs/path java-project
                                    "swarmforge/language.conf"))))))

      (is (zero? (:exit (run-env repo-root env (str installer) "--check"))))

      (fs/delete (fs/path cache "current/swarmforge/scripts/agents.conf"))
      (let [missing (run-env repo-root env (str installer) "--check")]
        (is (not (zero? (:exit missing))))
        (is (str/includes? (str (:err missing) (:out missing))
                           "run install.sh")))
      (is (zero? (:exit (run-env repo-root env (str installer)))))
      (is (zero? (:exit (run-env repo-root env (str installer) "--check"))))

      (fs/delete-tree (fs/path cache "current/swarmforge/templates/java-maven"))
      (let [missing-template (run-env repo-root env (str installer) "--check")]
        (is (not (zero? (:exit missing-template))))
        (is (str/includes? (str (:err missing-template)
                                (:out missing-template))
                           "run install.sh")))
      (is (zero? (:exit (run-env repo-root env (str installer)))))
      (is (zero? (:exit (run-env repo-root env (str installer) "--check"))))

      (spit (str (fs/path cache "current/swarmforge/scripts/agents.conf"))
            "codex\n")
      (let [stale (run-env repo-root env (str installer) "--check")]
        (is (not (zero? (:exit stale))))
        (is (str/includes? (str (:err stale) (:out stale))
                           "cache is behind")))
      (is (zero? (:exit (run-env repo-root env (str installer)))))
      (is (zero? (:exit (run-env repo-root env (str installer) "--check"))))
      (finally
        (delete-tree! forge)
        (delete-tree! root)))))

(deftest a-library-project-uses-the-verify-profile-instead-of-qa
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")]
    (try
      (let [run (run repo-root composer "--forge" (str forge)
                     "--profile" "library" "agent-lib")]
        (is (zero? (:exit run)) (:err run)))
      (is (= "library\n" (slurp (str (fs/path project ".swarmforge" "profile")))))
      (let [stages (slurp (str (fs/path project "stages.edn")))]
        (is (str/includes? stages ":profile :library"))
        (is (str/includes? stages ":task \"agent-lib\""))
        (is (str/includes? stages ":name \"verify\""))
        (let [parsed (edn/read-string stages)
              names (mapv :name (:stages parsed))
              deploy (some #(when (= "deploy" (:name %)) %) (:stages parsed))]
          (is (= ["verify" "docs" "deploy" "release"]
                 (subvec names (- (count names) 4))))
          (is (not (:optional deploy)))
          (is (= [["scripts/install-snapshot.sh"]] (:runs deploy))))
        (is (str/includes? stages "scripts/run-acceptance-tests.sh"))
        (is (str/includes? stages "target/acceptance/acceptance.log"))
        (is (str/includes? stages ":detached true"))
        (is (str/includes? stages "gherkin-mutation:check"))
        (is (str/includes?
             stages "target/gherkin-mutation/reports/mutation-report.json"))
        (is (not (str/includes? stages "scripts/run-acceptance-mutation.sh")))
        (is (not (str/includes? stages ":name \"qa\""))))
      (let [listing (run-stage project "list")]
        (is (zero? (:exit listing)) (:err listing))
        (is (str/includes? (:out listing) "verify"))
        (is (str/includes? (:out listing) "docs"))
        (is (str/includes? (:out listing) "deploy"))
        (is (not (str/includes? (:out listing) "qa"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest generated-java-harden-uses-the-maven-adapter-without-a-global-mutator
  (doseq [profile ["standard" "library"]]
    (let [forge (fixture-forge)
          name (str "agent-" profile)
          project (fs/path forge "projects" name)
          profile-args (if (= "library" profile) ["--profile" "library"] [])]
      (try
        (is (zero? (:exit
                    (apply run repo-root composer
                           (concat ["--forge" (str forge)] profile-args [name])))))
        (seed-local-stage-helpers! forge project)
        (seed-active-board-card! project)
        (let [stages-file (fs/path project "stages.edn")
              config (edn/read-string (slurp (str stages-file)))
              harden (some #(when (= "harden" (:name %)) %)
                           (:stages config))
              feature (fs/path project "features" "agent.feature")
              feature-text
              "Feature: agent\n\n  Scenario: exact text\n    Given a value\n    Then it remains unchanged\n"
              bin (fs/path forge "harden-bin")
              mvn (fs/path bin "mvn")
              parser (fs/path bin "gherkin-parser")
              javac (fs/path bin "javac")
              call-log (fs/path forge "harden-calls.log")
              count-file (fs/path forge "harden-count")
              clean-path (str bin ":/usr/bin:/bin:/usr/sbin:/sbin")
              stage-script (fs/path project "swarmforge" "scripts" "stage.bb")]
          (write-file feature feature-text)
          (write-file count-file "0\n")
          (write-file
           mvn
           (str "#!/bin/sh\n"
                "if command -v gherkin-mutator >/dev/null 2>&1; then\n"
                "  echo 'unexpected global gherkin-mutator on PATH' >&2\n"
                "  exit 99\n"
                "fi\n"
                "printf '%s\\n' \"$*\" >> \"$HARDEN_CALL_LOG\"\n"
                "case \" $* \" in\n"
                "  *\" gherkin-mutation:check \"*)\n"
                "    mkdir -p target/gherkin-mutation/reports\n"
                "    printf '{\"survivors\":[]}\\n' "
                "> target/gherkin-mutation/reports/mutation-report.json\n"
                "    count=$(cat \"$HARDEN_COUNT_FILE\")\n"
                "    count=$((count + 1))\n"
                "    printf '%s\\n' \"$count\" > \"$HARDEN_COUNT_FILE\"\n"
                "    if [ \"$count\" -eq 1 ]; then\n"
                "      echo 'deliberate survivor' >&2\n"
                "      exit 1\n"
                "    fi\n"
                "    ;;\n"
                "  *\" -Pwith-mutation-tests \"*)\n"
                "    mkdir -p target/pit-reports\n"
                "    printf '<mutations/>\\n' > target/pit-reports/mutations.xml\n"
                "    ;;\n"
                "  *\" dependency:build-classpath \"*)\n"
                "    mkdir -p target\n"
                "    : > target/acceptance-classpath.txt\n"
                "    ;;\n"
                "esac\n"
                "exit 0\n"))
          (write-file parser "#!/bin/sh\nexit 0\n")
          (write-file javac "#!/bin/sh\nexit 0\n")
          (doseq [script [mvn parser javac]]
            (fs/set-posix-file-permissions script "rwxr-xr-x"))
          (write-file stages-file
                      (pr-str {:task name :stages [(dissoc harden :detached)]}))
          (let [run-check
                (fn []
                  (sh/sh (str (fs/which "bb")) (str stage-script)
                         "check" "harden" "--root" (str project)
                         :dir (str project)
                         :env {"PATH" clean-path
                               "HARDEN_CALL_LOG" (str call-log)
                               "HARDEN_COUNT_FILE" (str count-file)}))
                survivor (run-check)]
            (is (not (zero? (:exit survivor))))
            (is (str/includes? (str (:out survivor) (:err survivor))
                               "deliberate survivor"))
            (is (= ["-Pwith-mutation-tests -DoutputFormats=XML,HTML verify"
                    "-q test-compile"
                    (str "-q -DincludeScope=test dependency:build-classpath "
                         "-Dmdep.outputFile=target/acceptance-classpath.txt")
                    "-q gherkin-mutation:check"]
                   (str/split-lines (slurp (str call-log)))))
            (let [clean (run-check)
                  calls (str/split-lines (slurp (str call-log)))
                  first-check (.indexOf calls "-q gherkin-mutation:check")
                  second-check (.lastIndexOf calls "-q gherkin-mutation:check")]
              (is (zero? (:exit clean)) (:err clean))
              (is (= 3 first-check))
              (is (= 7 second-check))
              (is (fs/regular-file?
                   (fs/path project "target" "gherkin-mutation" "reports"
                            "mutation-report.json")))
              (is (= feature-text (slurp (str feature))))
              (let [stage-state
                    (get-in
                     (edn/read-string
                      (slurp (str (fs/path project ".swarmforge"
                                           "stages" (str name ".edn")))))
                     [:stages "harden"])]
                (is (string? (:input_hash stage-state)))
                (is (some #(= "target/gherkin-mutation/reports/mutation-report.json"
                              (:path %))
                          (:evidence stage-state)))))))
        (finally
          (delete-tree! forge))))))

(deftest standard-e2e-runs-the-card-procedure-and-redacts-inputs
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project "features" "agent.feature")
                  "Feature: agent\n\n  Scenario: agent\n    Given a card\n")
      (write-file (fs/path project "tasks" "agent.md")
                  "# agent\n\n## Operator-observed problem\n\nA card.\n")
      (seed-active-board-card! project)
      (run-stage project "propose" "spec" "features/*.feature" "tasks/*.md")
      (is (= :approved
             (-> (state project) :proposals vals first :status)))

      (write-file (fs/path project "qa" "agent.md")
                  "# Agent end-to-end procedure\n\nDrive the user-facing path.\n")
      (write-file (fs/path project "scripts" "run-qa-agent.sh")
                  "#!/bin/sh\nprintf 'e2e passed token=%s\\n' \"$E2E_SECRET\"\n")
      (fs/set-posix-file-permissions
       (fs/path project "scripts" "run-qa-agent.sh") "rwxr-xr-x")
      (write-file (fs/path project "qa" "e2e.edn")
                  (pr-str {:cards
                           {"active-card"
                            {:procedure "qa/agent.md"
                             :script "scripts/run-qa-agent.sh"
                             :required-inputs ["E2E_SECRET"]}}}))

      (let [run (sh/sh (str (fs/path project "scripts" "run-qa-e2e.sh"))
                       :dir (str project)
                       :env {"PATH" (System/getenv "PATH")
                             "E2E_SECRET" "test-only-secret"})
            report (slurp (str (fs/path project "target" "e2e" "check.log")))]
        (is (zero? (:exit run)) (:err run))
        (is (str/includes? report "e2e passed"))
        (is (str/includes? report "<redacted:E2E_SECRET>"))
        (is (not (str/includes? report "test-only-secret"))))

      (let [missing (sh/sh (str (fs/path project "scripts" "run-qa-e2e.sh"))
                           :dir (str project)
                           :env {"PATH" (System/getenv "PATH")
                                 "E2E_SECRET" ""})]
        (is (not (zero? (:exit missing))))
        (is (str/includes? (str (:out missing) (:err missing))
                           "missing required inputs: E2E_SECRET")))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest a-routed-card-enters-spec-and-wakes-the-single-agent
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (let [created
            (sh/sh "bb" "-cp" (str (fs/path project "swarmforge" "scripts"))
                   "-e"
                   (str "(require (quote pack-web))"
                        "(pack-web/create-task!"
                        " " (pr-str (str project))
                        " \"routed-card\" \"Do the routed work.\")")
                   :dir (str project))]
        (is (zero? (:exit created)) (:err created)))

      (is (re-find #"(?m)^routed-card\tspec\t.*\t[^\t]+\t0$"
                   (slurp (str (fs/path project ".swarmforge" "board"
                                        "tasks.tsv")))))
      (let [lanes (run project "swarmforge/scripts/pack_board.sh"
                       "lanes" "--root" (str project))]
        (is (zero? (:exit lanes)) (:err lanes))
        (is (= "queued" (first (str/split-lines (:out lanes))))))

      (let [requests (fs/path project ".swarmforge" "dashboard" "requests" "pending")
            bodies (mapv #(slurp (str %)) (fs/list-dir requests))
            task-id (-> (slurp (str (fs/path project ".swarmforge" "board"
                                           "tasks.tsv")))
                        str/split-lines
                        first
                        (#(str/split % #"\t" -1))
                        (nth 4))]
        (is (= 1 (count bodies)))
        (is (str/includes? (first bodies) "event_source: operator\n"))
        (is (str/includes? (first bodies) "event_kind: routed-card\n"))
        (is (str/includes? (first bodies) "reply_policy: none\n"))
        (is (str/includes? (first bodies) (str "task_id: " task-id "\n")))
        (is (str/includes? (first bodies) (str "card_id: " task-id "\n")))
        (is (str/includes? (first bodies) "New routed card: routed-card"))
        (is (str/includes? (first bodies) "Do the routed work.")))
      (is (empty?
           (fs/glob project ".swarmforge/handoffs/outbox/*_from_New_Task_to_agent.handoff")))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest a-card-installs-its-snapshot-in-the-shared-local-repository
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (let [fake-bin (fs/path forge "fake-bin")
            mvn (fs/path fake-bin "mvn")]
        (write-file mvn
                    (str "#!/bin/sh\n"
                         "case \" $* \" in\n"
                         "  *\" help:evaluate \"*) printf '0.1.0-SNAPSHOT\\n' ;;\n"
                         "  *\" deploy \"*) mkdir -p target; "
                         "printf 'args=%s\\n' \"$*\" > target/install.args ;;\n"
                         "  *) printf 'unexpected mvn: %s\\n' \"$*\" >&2; exit 2 ;;\n"
                         "esac\n"))
        (fs/set-posix-file-permissions mvn "rwxr-xr-x")
        (let [install (sh/sh (str (fs/path project "scripts" "install-snapshot.sh"))
                             :dir (str project)
                             :env {"PATH" (str fake-bin ":" (System/getenv "PATH"))
                                   "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"
                                   "fixture-snapshots::default::file:///tmp/fixture-snapshots"})]
          (is (zero? (:exit install)) (:err install))
          (is (= (str "args=-B -Pwith-release-tests deploy "
                      "-DaltSnapshotDeploymentRepository=fixture-snapshots::default::file:///tmp/fixture-snapshots\n")
                 (slurp (str (fs/path project "target" "install.args"))))))
        (doseq [[label value message]
                [["missing" nil "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY is required"]
                 ["legacy" "fixture-snapshots::file:///tmp/snapshots"
                  "<repository-id>::default::<repository-url>"]
                 ["blank" "   " "<repository-id>::default::<repository-url>"]]]
          (let [env (cond-> {"PATH" (str fake-bin ":" (System/getenv "PATH"))}
                      (some? value)
                      (assoc "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY" value))
                refused (sh/sh (str (fs/path project "scripts" "install-snapshot.sh"))
                               :dir (str project) :env env)]
            (is (not (zero? (:exit refused))) label)
            (is (str/includes? (:err refused) message) label)))
        (write-file mvn
                    (str "#!/bin/sh\n"
                         "case \" $* \" in\n"
                         "  *\" help:evaluate \"*) printf '1.0.0\\n' ;;\n"
                         "  *) exit 99 ;;\n"
                         "esac\n"))
        (let [refused (sh/sh (str (fs/path project "scripts" "install-snapshot.sh"))
                             :dir (str project)
                             :env {"PATH" (str fake-bin ":" (System/getenv "PATH"))
                                   "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"
                                   "fixture-snapshots::default::file:///tmp/fixture-snapshots"})]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (:err refused) "is not a snapshot"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest a-snapshot-deploys-timestamped-files-and-installs-locally
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")
        root (tmp-dir)
        home (fs/path root "home")
        snapshots (fs/path root "snapshot-repository")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (write-file (fs/path project "pom.xml")
                  (str "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n"
                       "  <modelVersion>4.0.0</modelVersion>\n"
                       "  <groupId>fixture</groupId>\n"
                       "  <artifactId>snapshot-fixture</artifactId>\n"
                       "  <version>0.1.0-SNAPSHOT</version>\n"
                       "  <properties><maven.compiler.release>17</maven.compiler.release></properties>\n"
                       "  <dependencies>\n"
                       "    <dependency><groupId>org.junit.jupiter</groupId>"
                       "<artifactId>junit-jupiter</artifactId><version>5.10.2</version>"
                       "<scope>test</scope></dependency>\n"
                       "  </dependencies>\n"
                       "  <build><plugins>\n"
                       "    <plugin><artifactId>maven-surefire-plugin</artifactId>"
                       "<version>3.2.5</version></plugin>\n"
                       "    <plugin><artifactId>maven-deploy-plugin</artifactId>"
                       "<version>3.1.4</version></plugin>\n"
                       "  </plugins></build>\n"
                       "  <profiles><profile><id>with-release-tests</id></profile></profiles>\n"
                       "</project>\n"))
      (write-file (fs/path project "src/main/java/fixture/Demo.java")
                  (str "package fixture;\n\n"
                       "public final class Demo {\n"
                       "  public static int answer() { return 42; }\n"
                       "}\n"))
      (write-file (fs/path project "src/test/java/fixture/DemoTest.java")
                  (str "package fixture;\n\n"
                       "import org.junit.jupiter.api.Test;\n"
                       "import static org.junit.jupiter.api.Assertions.assertEquals;\n\n"
                       "final class DemoTest {\n"
                       "  @Test void answers() { assertEquals(42, Demo.answer()); }\n"
                       "}\n"))
      (let [deployed
            (sh/sh (str (fs/path project "scripts" "install-snapshot.sh"))
                   :dir (str project)
                   :env {"HOME" (str home)
                         "MAVEN_OPTS" (str "-Duser.home=" home)
                         "PATH" (System/getenv "PATH")
                         "SWARMFORGE_MAVEN_SNAPSHOT_DEPLOY_REPOSITORY"
                         (str "fixture-snapshots::default::file://" snapshots)})]
        (is (zero? (:exit deployed)) (str (:out deployed) (:err deployed))))
      (is (some #(re-find #"snapshot-fixture-0\.1\.0-\d{8}\.\d{6}-\d+\.jar$"
                          (str %))
                (fs/glob snapshots "**/snapshot-fixture-0.1.0-*.jar")))
      (is (fs/regular-file?
           (fs/path home ".m2/repository/fixture/snapshot-fixture"
                    "0.1.0-SNAPSHOT/snapshot-fixture-0.1.0-SNAPSHOT.jar")))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)
        (delete-tree! root)))))

(deftest a-manual-contract-runs-examples-and-detects-unowned-api-prose
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")
        spaced (fs/path forge "projects" "agent lib")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (write-file (fs/path project "README.md")
                  (str "# Demo\n\n[Manual](docs/manual.md)\n\n"
                       "[Architecture](ARCHITECTURE.md)\n\n## Quick start\n\nRun it.\n"))
      (write-file (fs/path project "docs" "manual.md")
                  (str "# Manual\n\n## Equality\n\n"
                       "Use `Propositions.equal` and interpret it.\n"))
      (write-file (fs/path project "docs" "manual-contract.edn")
                  (pr-str
                   {:documents {:readme "README.md"
                                :manual "docs/manual.md"
                                :architecture "ARCHITECTURE.md"}
                    :sections
                    [{:id "quick-start"
                      :document "README.md"
                      :heading "## Quick start"
                      :examples ["quick"]}
                     {:id "equality"
                      :document "docs/manual.md"
                      :heading "## Equality"
                      :apis ["Propositions.equal"]
                      :examples ["equality"]}
                     {:id "architecture"
                      :document "ARCHITECTURE.md"
                      :heading "# Architecture decision"
                      :conceptual true
                      :reason "the architecture stage owns structural verification"}]
                    :examples
                    [{:id "quick"
                      :section "quick-start"
                      :command ["sh" "-c" "printf 'ready\\n'"]
                      :expect ["ready"]}
                     {:id "plain"
                      :section "quick-start"
                      :command ["sh" "-c"
                                "test \"$#\" -eq 1 && printf 'plain-argument\\n'"
                                "_" "plain-argument"]
                      :expect ["plain-argument"]}
                     {:id "with-options"
                      :section "quick-start"
                      :command ["sh" "-c"
                                "test \"$#\" -eq 2 && test \"$1\" = \"--literal-option\" && printf '%s\\n' \"$2\""
                                "_" "--literal-option" "option-value"]
                      :expect ["option-value"]}
                     {:id "quoted"
                      :section "quick-start"
                      :command ["sh" "-c"
                                "test \"$#\" -eq 1 && printf '<%s>\\n' \"$1\""
                                "_" "quoted value"]
                      :expect ["<quoted value>"]}
                     {:id "equality"
                      :section "equality"
                      :command ["sh" "-c" "printf 'true\\n'"]
                      :expect ["true"]}]}))
      (is (= (slurp (str (fs/path repo-root
                                  "swarmforge" "scripts"
                                  "check-documentation.bb")))
             (slurp (str (fs/path project
                                  "swarmforge" "scripts"
                                  "check-documentation.bb"))))
          "the composed project owns the current shared checker")
      (let [check (run project "scripts/check-documentation.sh")]
        (is (zero? (:exit check)) (:err check))
        (is (str/includes? (:out check) "5 executable examples passed"))
        (is (fs/regular-file?
             (fs/path project "target" "documentation" "check.log"))))

      (fs/move project spaced)
      (let [check (run spaced "scripts/check-documentation.sh")]
        (is (zero? (:exit check))
            (str "project paths with spaces must work\n" (:err check)))
        (is (str/includes? (:out check) "5 executable examples passed")))

      (write-file (fs/path spaced "docs" "manual.md")
                  "# Manual\n\n## Equality\n\nUse equality.\n")
      (let [stale (run spaced "scripts/check-documentation.sh")]
        (is (not (zero? (:exit stale))))
        (is (str/includes? (str (:out stale) (:err stale))
                           "does not name public API Propositions.equal")))
      (finally
        (stop-agent-session! project)
        (stop-agent-session! spaced)
        (delete-tree! forge)))))

(deftest existing-java-projects-adopt-gherkin-mutation-only-after-opt-in
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")
        stages-file (fs/path project "stages.edn")
        pom-file (fs/path project "pom.xml")
        agents-file (fs/path project "AGENTS.md")
        legacy-script (fs/path project "scripts" "run-acceptance-mutation.sh")
        marker
        "<forgelet.gherkin-mutation-adapter>managed-v1</forgelet.gherkin-mutation-adapter>"
        adapter
        (str "        <groupId>sgo.innersource</groupId>\n"
             "        <artifactId>gherkin-mutation-maven-adapter</artifactId>")
        placeholder
        (str "        <groupId>sgo.innersource</groupId>\n"
             "        <artifactId>legacy-adapter-placeholder</artifactId>")
        legacy-harden
        {:name "harden"
         :runs [["mvn" "-Pwith-mutation-tests"
                 "-DoutputFormats=XML,HTML" "verify"]
                ["scripts/project-acceptance-mutation.sh"]]
         :evidence ["target/pit-reports/mutations.xml"
                    "target/acceptance-mutation/mutation.log"]
         :stamp [:features :sources "acceptance"
                 "scripts/run-acceptance-tests.sh"
                 "scripts/project-acceptance-mutation.sh"]}
        expected-harden
        {:name "harden"
         :detached true
         :runs [["mvn" "-Pwith-mutation-tests"
                 "-DoutputFormats=XML,HTML" "verify"]
                ["scripts/run-acceptance-tests.sh" "--prepare"]
                ["mvn" "-q" "gherkin-mutation:check"]]
         :evidence ["target/pit-reports/mutations.xml"
                    "target/gherkin-mutation/reports/mutation-report.json"]
         :stamp [:features :sources "acceptance"
                 "scripts/run-acceptance-tests.sh"
                 "pom.xml"]}
        add-marker
        (fn [pom]
          (str/replace
           pom
           "    <gherkin-mutation.version>0.1.0</gherkin-mutation.version>\n"
           (str "    <gherkin-mutation.version>0.1.0</gherkin-mutation.version>\n"
                "    " marker "\n")))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (let [modern-pom (slurp (str pom-file))
            custom-pom
            (-> modern-pom
                (str/replace (str "    " marker "\n") "")
                (str/replace adapter placeholder)
                (str/replace
                 "${project.basedir}/acceptance/runner-worker.sh"
                 "${project.basedir}/acceptance/project-owned-runner.sh"))
            config (edn/read-string (slurp (str stages-file)))]
        (write-file pom-file custom-pom)
        (write-file
         stages-file
         (pr-str (update config :stages
                         #(mapv (fn [stage]
                                  (if (= "harden" (:name stage))
                                    legacy-harden
                                    stage))
                                %))))
        (write-file legacy-script "#!/bin/sh\nexit 0\n")
        (fs/set-posix-file-permissions legacy-script "rwxr-xr-x")

        (testing "an unmarked project remains on its existing mutation path"
          (let [check (run repo-root composer "--forge" (str forge)
                           "--upgrade" (str project) "--check")]
            (is (not (str/includes? (:out check)
                                    "adopt Gherkin mutation Maven plugin")))
            (is (not (str/includes? (:out check)
                                    "remove legacy acceptance mutation script")))
            (is (fs/regular-file? legacy-script))
            (is (= legacy-harden
                   (some #(when (= "harden" (:name %)) %)
                         (:stages (edn/read-string
                                   (slurp (str stages-file)))))))))

        (testing "the marker and adapter artifact are both required to opt in"
          (let [marked-pom (add-marker custom-pom)]
            (write-file pom-file marked-pom)
            (let [check (run repo-root composer "--forge" (str forge)
                             "--upgrade" (str project) "--check")]
              (is (not (str/includes? (:out check)
                                      "adopt Gherkin mutation Maven plugin")))
              (is (not (str/includes? (:out check)
                                      "remove legacy acceptance mutation script")))
              (is (fs/regular-file? legacy-script)))))

        (write-file agents-file
                    (str (slurp (str agents-file))
                         "\nPROJECT-OWNED AGENT INSTRUCTION\n"))
        (let [adopted-pom (str/replace (add-marker custom-pom)
                                       placeholder adapter)]
          (write-file pom-file adopted-pom)
          (let [check (run repo-root composer "--forge" (str forge)
                           "--upgrade" (str project) "--check")]
            (is (not (zero? (:exit check))))
            (is (str/includes? (:out check)
                               "adopt Gherkin mutation Maven plugin"))
            (is (str/includes? (:out check)
                               "remove legacy acceptance mutation script")))
          (let [upgrade (run repo-root composer "--forge" (str forge)
                             "--upgrade" (str project))
                adopted-stages
                (edn/read-string (slurp (str stages-file)))]
            (is (zero? (:exit upgrade)) (:err upgrade))
            (is (= expected-harden
                   (some #(when (= "harden" (:name %)) %)
                         (:stages adopted-stages))))
            (is (not (fs/exists? legacy-script)))
            (is (= adopted-pom (slurp (str pom-file))))
            (is (str/includes? (slurp (str pom-file))
                               "${project.basedir}/acceptance/project-owned-runner.sh"))
            (is (str/includes? (slurp (str agents-file))
                               "PROJECT-OWNED AGENT INSTRUCTION"))
            (is (zero? (:exit
                        (run repo-root composer "--forge" (str forge)
                             "--upgrade" (str project) "--check")))))))
      (finally
        (delete-tree! forge)))))

(deftest an-existing-project-can-adopt-the-documentation-gate
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")
        stages-file (fs/path project "stages.edn")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (let [stage-text (slurp (str stages-file))
            pom-text (slurp (str (fs/path project "pom.xml")))]
        (is (= "library\n"
               (slurp (str (fs/path project ".swarmforge" "profile")))))
        (is (str/includes? stage-text "gherkin-mutation:check"))
        (is (str/includes?
             stage-text "target/gherkin-mutation/reports/mutation-report.json"))
        (is (not (str/includes? stage-text "run-acceptance-mutation.sh")))
        (is (str/includes?
             pom-text "<artifactId>gherkin-mutation-maven-adapter</artifactId>"))
        (is (not (fs/exists?
                  (fs/path project "scripts" "run-acceptance-mutation.sh")))))
      ;; Make the project look like one composed before the docs gate existed.
      (let [config (edn/read-string (slurp (str stages-file)))]
        (write-file stages-file
                    (pr-str (update config :stages
                                    #(vec (remove (fn [stage]
                                                    (contains? #{"docs" "deploy"}
                                                               (:name stage)))
                                                  %))))))
      (fs/delete-if-exists (fs/path project "scripts" "check-documentation.sh"))
      (fs/delete-if-exists
       (fs/path project "swarmforge" "scripts" "check-documentation.bb"))
      (fs/delete-if-exists (fs/path project "docs" "manual-contract.edn"))
      (fs/delete-if-exists (fs/path project "swarmforge" "release.conf"))
      (write-file (fs/path project "swarmforge" "deploy.conf") "github-packages\n")
      (write-file (fs/path project ".mvn" "maven.config")
                  "-Dmaven.repo.local=.m2/repository\n-s\n.mvn/settings.xml\n")
      (write-file (fs/path project "core" ".mvn" "maven.config")
                  "-Dmaven.repo.local=../.m2/repository\n-s\n../.mvn/settings.xml\n")
      (write-file (fs/path project "AGENTS.md") "# Old agent instructions\n")
      (write-file (fs/path project "STAGES.md") "# Old stages\n")

      (let [check (run repo-root composer "--forge" (str forge)
                       "--upgrade" (str project) "--check")]
        (is (not (zero? (:exit check))))
        (is (str/includes? (:out check) "add required docs stage"))
        (is (str/includes? (:out check) "install local-snapshot deploy stage"))
        (is (str/includes? (:out check) "rename deploy.conf to release.conf"))
        (is (str/includes? (:out check) "use the shared Maven repository"))
        (is (str/includes? (:out check) "install single-agent correction policy"))
        (is (str/includes? (:out check) "install single-agent commit policy")))

      (let [upgrade (run repo-root composer "--forge" (str forge)
                         "--upgrade" (str project))]
        (is (zero? (:exit upgrade)) (:err upgrade))
        (is (str/includes? (:out upgrade) "upgraded: add required docs stage"))
        (is (str/includes? (:out upgrade) "upgraded: install local-snapshot deploy stage"))
        (is (str/includes? (:out upgrade) "upgraded: rename deploy.conf to release.conf"))
        (is (str/includes? (:out upgrade) "upgraded: use the shared Maven repository"))
        (is (str/includes? (:out upgrade) "upgraded: install single-agent correction policy"))
        (is (str/includes? (:out upgrade) "upgraded: install single-agent commit policy")))

      (let [stages (:stages (edn/read-string (slurp (str stages-file))))
            names (mapv :name stages)
            docs-index (.indexOf names "docs")
            deploy-index (.indexOf names "deploy")
            release-index (.indexOf names "release")]
        (is (< docs-index deploy-index))
        (is (< deploy-index release-index))
        (is (not (:optional (nth stages docs-index))))
        (is (= [["scripts/install-snapshot.sh"]]
               (:runs (nth stages deploy-index)))))
      (is (fs/executable?
           (fs/path project "scripts" "check-documentation.sh")))
      (is (fs/regular-file?
           (fs/path project "swarmforge" "scripts" "check-documentation.bb")))
      (is (fs/regular-file? (fs/path project "docs" "manual-contract.edn")))
      (is (fs/executable? (fs/path project "scripts" "install-snapshot.sh")))
      (is (fs/regular-file? (fs/path project "swarmforge" "release.conf")))
      (is (not (fs/exists? (fs/path project "swarmforge" "deploy.conf"))))
      (is (= "-s\n.mvn/settings.xml\n"
             (slurp (str (fs/path project ".mvn" "maven.config")))))
      (is (= "-s\n../.mvn/settings.xml\n"
             (slurp (str (fs/path project "core" ".mvn" "maven.config")))))
      (doseq [file ["AGENTS.md" "STAGES.md"]]
        (let [text (slurp (str (fs/path project file)))]
          (is (str/includes?
               text "forgelet:single-agent-correction-policy:begin"))
          (is (str/includes?
               text "approves its spec automatically by default"))
          (is (str/includes? text "spec=operator"))))
      (doseq [file ["AGENTS.md" "STAGES.md"]]
        (let [text (slurp (str (fs/path project file)))]
          (is (str/includes?
               text "forgelet:single-agent-commit-policy:begin"))
          (is (str/includes?
               text "Do not wait for every gate or for deployment"))
          (is (str/includes?
               text "does not\ninvalidate a stage that has passed"))))
      (is (str/starts-with?
           (slurp (str (fs/path project "AGENTS.md")))
           "# Old agent instructions\n")
          "managed upgrade guidance preserves project-authored instructions")
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                              "--upgrade" (str project) "--check"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest an-existing-standard-project-can-adopt-the-e2e-gate
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        stages-file (fs/path project "stages.edn")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (let [config (edn/read-string (slurp (str stages-file)))]
        (write-file stages-file
                    (pr-str (update config :stages
                                    #(vec (remove (fn [stage]
                                                    (= "e2e" (:name stage)))
                                                  %))))))
      (fs/delete-if-exists (fs/path project "qa" "e2e.edn"))
      (fs/delete-if-exists (fs/path project "scripts" "run-qa-e2e.sh"))
      (fs/delete-if-exists
       (fs/path project "swarmforge" "scripts" "check-e2e.bb"))

      (let [check (run repo-root composer "--forge" (str forge)
                       "--upgrade" (str project) "--check")]
        (is (not (zero? (:exit check))))
        (is (str/includes? (:out check) "add required e2e stage")))
      (let [upgrade (run repo-root composer "--forge" (str forge)
                         "--upgrade" (str project))]
        (is (zero? (:exit upgrade)) (:err upgrade))
        (is (str/includes? (:out upgrade) "upgraded: add required e2e stage")))
      (let [names (mapv :name (:stages (edn/read-string (slurp (str stages-file)))))
            qa-index (.indexOf names "qa")]
        (is (= ["qa" "e2e" "docs"]
               (subvec names qa-index (+ qa-index 3)))))
      (is (fs/regular-file? (fs/path project "qa" "e2e.edn")))
      (is (fs/executable?
           (fs/path project "scripts" "run-qa-e2e.sh")))
      (is (fs/regular-file?
           (fs/path project "swarmforge" "scripts" "check-e2e.bb")))
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                              "--upgrade" (str project) "--check"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest an-outdated-managed-spec-approval-block-is-refreshed
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent-lib")
        old (str "<!-- forgelet:single-agent-correction-policy:begin -->\n"
                 "## Spec corrections after the first approval\n\n"
                 "The first spec proposal for each card requires the operator's approval.\n"
                 "<!-- forgelet:single-agent-correction-policy:end -->")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                            "--profile" "library" "agent-lib"))))
      (doseq [file ["AGENTS.md" "STAGES.md"]]
        (let [path (fs/path project file)
              updated (str/replace
                       (slurp (str path))
                       #"(?s)<!-- forgelet:single-agent-correction-policy:begin -->.*?<!-- forgelet:single-agent-correction-policy:end -->"
                       old)]
          (write-file path updated)))
      (let [check (run repo-root composer "--forge" (str forge)
                       "--upgrade" (str project) "--check")]
        (is (not (zero? (:exit check))))
        (is (str/includes? (:out check) "install single-agent correction policy")))
      (is (zero? (:exit (run repo-root composer "--forge" (str forge)
                              "--upgrade" (str project)))))
      (doseq [file ["AGENTS.md" "STAGES.md"]]
        (is (str/includes?
             (slurp (str (fs/path project file)))
             "approves its spec automatically by default")))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest an-old-ready-marker-does-not-deliver-into-a-busy-agent
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           "req-busy.request")
                  "id: req-busy\nstatus: pending\ncreated_at: 2026-10-20T21:24:12Z\n\nApproved. Continue.\n")
      (fs/create-dirs (fs/parent sock))
      (is (zero? (:exit
                  (sh/sh "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-agent"
                         "sh -c 'echo \"<<AGENT READY>>\"; echo \"• Working (1s • esc to interrupt)\"; sleep 60'"))))

      (let [while-busy (run project
                            "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                            "--root" (str project)
                            "--once" "--no-serve"
                            "--agent-command" fake-agent-command)]
        (is (zero? (:exit while-busy)) (:err while-busy))
        (is (str/includes? (:out while-busy) "agent is still in a turn"))
        (is (fs/regular-file? (fs/path project ".swarmforge" "dashboard" "requests"
                                        "pending" "req-busy.request"))))

      (sh/sh "tmux" "-S" sock "kill-server")
      (let [once-ready (run project
                            "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                            "--root" (str project)
                            "--once" "--no-serve"
                            "--agent-command" fake-agent-command)]
        (is (zero? (:exit once-ready)) (:err once-ready))
        (is (wait-for-path
             (fs/path project ".swarmforge" "dashboard" "requests"
                      "done" "req-busy.request")
             3000)
            (str "runner output: " (:out once-ready) (:err once-ready))))
      (finally
        (sh/sh "tmux" "-S" sock "kill-server")
        (delete-tree! forge)))))

(deftest continuation-nudges-wait-for-open-project-clarifications
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        request-id "req-promote-hold"
        first-id "clar-hold-first"
        second-id "clar-hold-second"
        answered-id "clar-hold-answered"
        input-log (fs/path project ".swarmforge" "agent-input.log")
        question-file (fs/path project "tmp" "clarification-question.md")
        clarify-command (str (fs/path project "swarmforge" "scripts"
                                        "pack_dashboard_request.sh"))
        delivery-file (delivery-state-path project request-id)]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           (str request-id ".request"))
                  (str "id: " request-id "\nstatus: pending\n"
                       "created_at: 2026-11-14T17:00:00Z\n\nRouted card.\n"))
      (seed-delivered-request! project request-id)
      (start-fake-idle-agent! project input-log)
      (write-file question-file "Which contract should be used?")

      (let [created (run project clarify-command "clarify-chat" first-id
                         (str question-file) "--root" (str project))
            held (runner-once project 0 0)
            repeated (runner-once project 0 0)
            stored (edn/read-string (slurp (str delivery-file)))]
        (is (zero? (:exit created)) (:err created))
        (is (= "" (regular-file-content input-log))
            "creating a typed clarification does not wake the agent")
        (is (zero? (:exit held)) (:err held))
        (is (str/includes? (:out held) "waiting for clarification"))
        (is (zero? (:exit repeated)) (:err repeated))
        (is (= {:state "open"
                :clarification-id first-id
                :open-count 1}
               (:clarification-hold stored)))
        (is (= "" (regular-file-content input-log))
            "repeated idle passes do not nudge while clarification is open"))

      (let [seen (pack-web-test project "--test-mark-chat-clarification-seen"
                                (str project) first-id)]
        (is (zero? (:exit seen)) (:err seen)))
      (age-delivery-state! project request-id)
      (let [seen-pass (runner-once project 0 0)
            stored (edn/read-string (slurp (str delivery-file)))]
        (is (zero? (:exit seen-pass)) (:err seen-pass))
        (is (= "open" (get-in stored [:clarification-hold :state])))
        (is (= "" (regular-file-content input-log))
            "marking a clarification seen does not release the nudge hold"))

      (let [withdrawn (run project clarify-command "withdraw-clarification"
                           first-id "--root" (str project))]
        (is (zero? (:exit withdrawn)) (:err withdrawn)))
      (age-delivery-state! project request-id)
      (let [released (runner-once project 3600 0)
            stored (edn/read-string (slurp (str delivery-file)))]
        (is (zero? (:exit released)) (:err released))
        (is (str/includes? (:out released) "nudge hold cleared"))
        (is (not (contains? stored :clarification-hold)))
        (is (< (- (System/currentTimeMillis)
                  (long (:last-activity-at stored)))
               60000))
        (is (= "" (regular-file-content input-log))
            "resolution refreshes activity instead of nudging immediately"))

      (age-delivery-state! project request-id)
      (let [resumed (runner-once project 0 0)
            sent (regular-file-content input-log)]
        (is (zero? (:exit resumed)) (:err resumed))
        (is (str/includes? (:out resumed) "nudging delivered request"))
        (is (str/includes? sent "[phone req-promote-hold] Continuation nudge"))
        (is (str/includes? sent "clarify-chat <clarification-id> <question-file>"))
        (is (not (str/includes? sent "clarification channel"))))

      (write-file input-log "")
      (doseq [id [second-id answered-id]]
        (let [created (run project clarify-command "clarify-chat" id
                           (str question-file) "--root" (str project))]
          (is (zero? (:exit created)) (:err created))))
      (let [answered
            (pack-web-test
             project "--test-post-chat-json" (str project)
             (json/generate-string
              {:text "Use the shared contract."
               :request_id "req-promote-zanswer"
               :clarification_id answered-id}))
            mixed (runner-once project 0 0)
            stored (edn/read-string (slurp (str delivery-file)))]
        (is (zero? (:exit answered)) (:err answered))
        (is (str/includes?
             (slurp (str (fs/path project ".swarmforge" "dashboard" "requests"
                                 "pending" (str answered-id ".request"))))
             "status: answered"))
        (is (zero? (:exit mixed)) (:err mixed))
        (is (= 1 (get-in stored [:clarification-hold :open-count])))
        (is (= second-id
               (get-in stored [:clarification-hold :clarification-id])))
        (is (= "" (regular-file-content input-log))
            "one open clarification still holds after another is answered"))

      (let [withdrawn (run project clarify-command "withdraw-clarification"
                           second-id "--root" (str project))]
        (is (zero? (:exit withdrawn)) (:err withdrawn)))
      (age-delivery-state! project request-id)
      (let [released (runner-once project 3600 0)
            stored (edn/read-string (slurp (str delivery-file)))]
        (is (zero? (:exit released)) (:err released))
        (is (not (contains? stored :clarification-hold)))
        (is (= "" (regular-file-content input-log))))
      (finally
        (sh/sh "tmux" "-S" (str (fs/path project ".swarmforge"
                                           "agent-tmux.sock"))
               "kill-server")
        (delete-tree! forge)))))

(deftest typed-clarification-answer-is-the-first-agent-wake
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        request-id "req-promote-wake"
        chat-id "req-20261114T180000000000Z"
        clarification-id "clar-first-wake"
        input-log (fs/path project ".swarmforge" "agent-input.log")
        question-file (fs/path project "tmp" "clarification-question.md")
        clarify-command (str (fs/path project "swarmforge" "scripts"
                                        "pack_dashboard_request.sh"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           (str request-id ".request"))
                  (str "id: " request-id "\nstatus: pending\n"
                       "created_at: 2026-11-14T17:00:00Z\n\nRouted card.\n"))
      (seed-delivered-request! project request-id)
      (start-fake-idle-agent! project input-log)
      (write-file question-file "May I proceed with the shared contract?")
      (let [created (run project clarify-command "clarify-chat" clarification-id
                         (str question-file) "--root" (str project))]
        (is (zero? (:exit created)) (:err created))
        (is (= "" (regular-file-content input-log))))

      (let [answered
            (pack-web-test
             project "--test-post-chat-json" (str project)
             (json/generate-string
              {:text "Yes, proceed with the shared contract."
               :request_id chat-id
               :clarification_id clarification-id}))]
        (is (zero? (:exit answered)) (:err answered))
        (is (= "" (regular-file-content input-log))
            "recording the operator answer does not bypass the normal delivery path"))

      (let [delivered (runner-once project 3600 0)
            sent (regular-file-content input-log)]
        (is (zero? (:exit delivered)) (:err delivered))
        (is (str/includes? sent (str "[phone " chat-id "]"))
            "the operator's project-chat answer is delivered first")
        (is (str/includes? sent "Yes, proceed with the shared contract."))
        (is (not (str/includes? sent "Continuation nudge"))))
      (finally
        (sh/sh "tmux" "-S" (str (fs/path project ".swarmforge"
                                           "agent-tmux.sock"))
               "kill-server")
        (delete-tree! forge)))))

(deftest delivered-routed-card-survives-restart-without-blocking-clarification
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        task-id "card-routed-reply-persistence"
        routed-id (str "req-promote-" task-id)
        chat-id "req-20261205T153000000000Z"
        clarification-id "clar-routed-reply-persistence"
        input-log (fs/path project ".swarmforge" "agent-input.log")
        question-file (fs/path project "tmp" "routed-clarification.md")
        board-file (fs/path project ".swarmforge" "board" "tasks.tsv")
        clarify-command (str (fs/path project "swarmforge" "scripts"
                                        "pack_dashboard_request.sh"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file board-file
                  (str "routed-reply\tcode\t2026-12-05T15:20:00Z"
                       "\t2026-12-05T15:20:00Z\t" task-id "\t0\n"))
      (let [board-before (slurp (str board-file))
            created
            (run project
                 "bb" "-cp" (str (fs/path project "swarmforge" "scripts"))
                 "-e"
                 (str "(require '[pack-dashboard-request :as request])"
                      "(request/create-routed-card!"
                      " " (pr-str (str project))
                      " " (pr-str routed-id)
                      " \"routed-reply\""
                      " " (pr-str task-id)
                      " \"Routed card body.\\n\")"))]
        (is (zero? (:exit created)) (:err created))
        (start-fake-idle-agent! project input-log)
        (let [routed (runner-once project 3600 0)
              after-routed (regular-file-content input-log)]
          (is (zero? (:exit routed)) (:err routed))
          (is (str/includes? after-routed (str "[system " routed-id "]")))
          (is (= board-before (slurp (str board-file)))
              "delivery does not rewrite the active board"))

        (write-file question-file "May the project continue?")
        (let [clarified
              (run project clarify-command "clarify-chat" clarification-id
                   (str question-file) "--root" (str project))]
          (is (zero? (:exit clarified)) (:err clarified)))
        (let [answered
              (pack-web-test
               project "--test-post-chat-json" (str project)
               (json/generate-string
                {:text "continue"
                 :request_id chat-id
                 :clarification_id clarification-id}))]
          (is (zero? (:exit answered)) (:err answered)))

        (let [reply (runner-once project 3600 0)
              after-reply (regular-file-content input-log)]
          (is (zero? (:exit reply)) (:err reply))
          (is (str/includes? after-reply (str "[phone " chat-id "]")))
          (is (str/includes? after-reply "continue"))
          (is (= 1
                 (count
                  (re-seq (re-pattern
                           (str "\\[system "
                                (java.util.regex.Pattern/quote routed-id)
                                "\\]"))
                          after-reply)))
              "the routed event is delivered once")

          (stop-agent-session! project)
          (start-fake-idle-agent! project input-log)
          (let [restarted (runner-once project 3600 0)
                after-restart (regular-file-content input-log)]
            (is (zero? (:exit restarted)) (:err restarted))
            (is (= after-reply after-restart)
                "runner and project-session restart do not redeliver either request")
            (is (= 1
                   (count
                    (re-seq (re-pattern
                             (str "\\[phone "
                                  (java.util.regex.Pattern/quote chat-id)
                                  "\\]"))
                            after-restart)))
                "the clarification response remains exactly once")))

        (is (fs/regular-file?
             (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                      (str routed-id ".request")))
            "the active routed request remains pending until card completion")
        (is (= board-before (slurp (str board-file))))
        (let [completed
              (run project
                   "bb" "-cp" (str (fs/path project "swarmforge" "scripts"))
                   "-e"
                   (str "(require '[pack-dashboard-request :as request])"
                        "(request/complete-routed-card-request!"
                        " " (pr-str (str project))
                        " " (pr-str task-id) ")"))]
          (is (zero? (:exit completed)) (:err completed))
          (is (fs/regular-file?
               (fs/path project ".swarmforge" "dashboard" "requests" "done"
                        (str routed-id ".request"))))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest continuation-nudge-clarification-state-is-project-scoped-and-fails-closed
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        other-project (fs/path forge "projects" "other")
        request-id "req-promote-scoped"
        other-clarification "clar-other-project"
        malformed-clarification "clar-malformed"
        input-log (fs/path project ".swarmforge" "agent-input.log")
        question-file (fs/path project "tmp" "clarification-question.md")
        clarify-command (str (fs/path project "swarmforge" "scripts"
                                        "pack_dashboard_request.sh"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "other"))))
      (write-file question-file "Other project question?")
      (let [other-created
            (run other-project clarify-command "clarify-chat"
                 other-clarification (str question-file)
                 "--root" (str other-project))]
        (is (zero? (:exit other-created)) (:err other-created)))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           (str request-id ".request"))
                  (str "id: " request-id "\nstatus: pending\n"
                       "created_at: 2026-11-14T17:00:00Z\n\nRouted card.\n"))
      (seed-delivered-request! project request-id)
      (start-fake-idle-agent! project input-log)

      (let [normal (runner-once project 0 0)]
        (is (zero? (:exit normal)) (:err normal))
        (is (str/includes? (:out normal) "nudging delivered request"))
        (is (str/includes? (regular-file-content input-log)
                           "Continuation nudge")
            "another project's clarification does not suppress this project"))

      (write-file input-log "")
      (write-file question-file "Target project question?")
      (let [created (run project clarify-command "clarify-chat"
                         malformed-clarification (str question-file)
                         "--root" (str project))
            record (fs/path project ".swarmforge" "dashboard" "requests"
                            "pending" (str malformed-clarification ".request"))]
        (is (zero? (:exit created)) (:err created))
        (write-file record
                    (str/replace (slurp (str record))
                                 "attention_state: unseen"
                                 "attention_state: mystery")))
      (age-delivery-state! project request-id)
      (let [first-pass (runner-once project 0 0)
            second-pass (runner-once project 0 0)
            stored (edn/read-string
                    (slurp (str (delivery-state-path project request-id))))]
        (is (zero? (:exit first-pass)) (:err first-pass))
        (is (str/includes? (:out first-pass)
                           "clarification state is invalid"))
        (is (zero? (:exit second-pass)) (:err second-pass))
        (is (not (str/includes? (:out second-pass)
                                "clarification state is invalid"))
            "the bounded malformed-state diagnostic is emitted once")
        (is (= {:state "invalid" :reason "malformed-clarification"}
               (:clarification-hold stored)))
        (is (= "" (regular-file-content input-log))
            "malformed clarification state fails closed across passes"))

      (let [record (fs/path project ".swarmforge" "dashboard" "requests"
                            "pending" (str malformed-clarification ".request"))
            duplicate (fs/path project ".swarmforge" "dashboard" "requests"
                             "done" (str malformed-clarification ".request"))]
        (write-file record
                    (str/replace (slurp (str record))
                                 "attention_state: mystery"
                                 "attention_state: unseen"))
        (fs/create-dirs (fs/parent duplicate))
        (fs/copy record duplicate {:replace-existing true})
        (age-delivery-state! project request-id)
        (let [ambiguous (runner-once project 0 0)
              stored (edn/read-string
                      (slurp (str (delivery-state-path project request-id))))]
          (is (zero? (:exit ambiguous)) (:err ambiguous))
          (is (str/includes? (:out ambiguous)
                             "ambiguous-clarification-id"))
          (is (= {:state "invalid"
                  :reason "ambiguous-clarification-id"}
                 (:clarification-hold stored)))
          (is (= "" (regular-file-content input-log))
              "duplicate clarification identities fail closed")))
      (finally
        (sh/sh "tmux" "-S" (str (fs/path project ".swarmforge"
                                           "agent-tmux.sock"))
               "kill-server")
        (delete-tree! forge)))))

(deftest an-idle-agent-with-a-request-in-its-composer-is-given-enter
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))
        fake (fs/path project ".swarmforge" "fake-composer.sh")
        request "req-composer"]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           (str request ".request"))
                  (str "id: " request "\nstatus: pending\n"
                       "created_at: 2026-10-29T20:00:00Z\n\nQueued card.\n"))
      ;; A non-empty composer removes Codex's "Ask Codex to do anything"
      ;; placeholder and its previous ready marker is no longer visible.
      (write-file fake
                  (str "#!/bin/sh\n"
                       "printf '› [phone " request "] Queued card\\n'\n"
                       "IFS= read -r line\n"
                       "mkdir -p .swarmforge/dashboard/requests/done\n"
                       "printf 'id: " request "\\nstatus: done\\n\\nreceived\\n' "
                       "> .swarmforge/dashboard/requests/done/" request ".request\n"
                       "printf '• Working (1s • esc to interrupt)\\n'\n"
                       "sleep 30\n"))
      (fs/set-posix-file-permissions fake "rwxr-xr-x")
      (fs/create-dirs (fs/parent sock))
      (is (zero? (:exit
                  (sh/sh "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-agent"
                         "-c" (str project) (str fake)))))
      (let [once (run project
                      "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                      "--root" (str project)
                      "--once" "--no-serve"
                      "--agent-command" "unused")]
        (is (zero? (:exit once)) (:err once))
        (is (str/includes? (:out once)
                           "submitting request already in the composer"))
        (is (fs/regular-file?
             (fs/path project ".swarmforge" "dashboard" "requests" "done"
                      (str request ".request")))))
      (finally
        (sh/sh "tmux" "-S" sock "kill-server")
        (delete-tree! forge)))))

(deftest an-idle-agent-submits-one-collapsed-pending-paste-without-repasting
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))
        fake (fs/path project ".swarmforge" "fake-collapsed-composer.sh")
        submission-log (fs/path project ".swarmforge" "submission.log")
        request "req-collapsed"]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project ".swarmforge" "dashboard" "requests" "pending"
                           (str request ".request"))
                  (str "id: " request "\nstatus: pending\n"
                       "created_at: 2026-11-03T14:03:39Z\n\nLarge routed card.\n"))
      ;; Codex collapses a large bracketed paste in the idle composer. The
      ;; request marker is no longer visible, but the sole pending request is
      ;; already the composer contents.
      (write-file fake
                  (str "#!/bin/sh\n"
                       "printf '› [Pasted Content 4096 chars]\\n'\n"
                       "IFS= read -r line\n"
                       "if [ -n \"$line\" ]; then\n"
                       "  printf 'paste:%s\\n' \"$line\" >> .swarmforge/submission.log\n"
                       "else\n"
                       "  printf 'enter\\n' >> .swarmforge/submission.log\n"
                       "fi\n"
                       "mkdir -p .swarmforge/dashboard/requests/done\n"
                       "printf 'id: " request "\\nstatus: done\\n\\nreceived\\n' "
                       "> .swarmforge/dashboard/requests/done/" request ".request\n"
                       "printf '• Working (1s • esc to interrupt)\\n'\n"
                       "sleep 30\n"))
      (fs/set-posix-file-permissions fake "rwxr-xr-x")
      (fs/create-dirs (fs/parent sock))
      (is (zero? (:exit
                  (sh/sh "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-agent"
                         "-c" (str project) (str fake)))))
      (let [once (run project
                      "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                      "--root" (str project)
                      "--once" "--no-serve"
                      "--agent-command" "unused")]
        (is (zero? (:exit once)) (:err once))
        (is (str/includes? (:out once)
                           "submitting request already in the composer"))
        (is (= "enter\n" (slurp (str submission-log))))
        (is (fs/regular-file?
             (fs/path project ".swarmforge" "dashboard" "requests" "done"
                      (str request ".request")))))
      (finally
        (sh/sh "tmux" "-S" sock "kill-server")
        (delete-tree! forge)))))

(deftest a-single-agent-window-is-named-for-its-project
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "propositions")
        sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "propositions"))))
      (let [once (run project
                      "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                      "--root" (str project)
                      "--once" "--no-serve"
                      "--agent-command"
                      "sh -c 'echo \"<<AGENT READY>>\"; sleep 60'")]
        (is (zero? (:exit once)) (:err once)))
      (sh/sh "tmux" "-S" sock "rename-window" "-t" "swarmforge-agent:0" "codex")
      (sh/sh "tmux" "-S" sock "set-window-option" "-t" "swarmforge-agent:0"
             "automatic-rename" "on")
      (let [again (run project
                       "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                       "--root" (str project)
                       "--once" "--no-serve"
                       "--agent-command"
                       "sh -c 'echo \"<<AGENT READY>>\"; sleep 60'")]
        (is (zero? (:exit again)) (:err again)))
      (let [windows (sh/sh "tmux" "-S" sock "list-windows"
                           "-t" "swarmforge-agent"
                           "-F" "#{window_name}:#{automatic-rename}:#{allow-rename}")]
        (is (zero? (:exit windows)) (:err windows))
        (is (= "propositions:0:0\n" (:out windows))))
      (finally
        (sh/sh "tmux" "-S" sock "kill-server")
        (delete-tree! forge)))))

(deftest stop-closes-the-agent-session
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        sock (str (fs/path project ".swarmforge" "agent-tmux.sock"))
        pointer (fs/path project ".swarmforge" "tmux-socket")]
    (try
      (run repo-root composer "--forge" (str forge) "agent")
      (spit (str pointer) (str sock "\n"))
      (sh/sh "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-agent" "sleep" "60")
      (is (zero? (:exit (sh/sh "tmux" "-S" sock "has-session" "-t" "swarmforge-agent"))))
      (let [stop (run project
                      "bb" (str (fs/path project "swarmforge" "scripts" "agent-runner.bb"))
                      "--root" (str project) "--stop")]
        (is (zero? (:exit stop)) (:err stop)))
      (is (not (zero? (:exit (sh/sh "tmux" "-S" sock "has-session" "-t" "swarmforge-agent")))))
      (is (not (fs/exists? pointer)))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest a-commit-before-the-spec-is-approved-is-refused
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")]
    (try
      (run repo-root composer "--forge" (str forge) "agent")
      (write-file (fs/path project "README.md") "changed\n")
      (sh/sh "git" "-C" (str project) "add" "README.md")
      (let [commit (sh/sh "git" "-C" (str project) "commit" "-m" "try")]
        (is (not (zero? (:exit commit))))
        (is (str/includes? (str (:err commit) (:out commit)) "Commit refused")))
      (write-file (fs/path project "features" "agent.feature")
                  "Feature: agent\n\n  Scenario: agent\n    Given a card\n")
      (write-file (fs/path project "tasks" "agent.md")
                  "# agent\n\n## Operator-observed problem\n\nA card.\n")
      (seed-active-board-card! project)
      (write-file (fs/path forge "swarmforge" "local-spec-approval.conf")
                  "spec=operator\n")
      (run-stage project "propose" "spec" "features/*.feature" "tasks/*.md")
      (let [id (-> (state project) :proposals vals first :id)]
        (is (zero? (:exit (run-stage project "approve" id "--words" "approve")))))
      (sh/sh "git" "-C" (str project) "add" "-A")
      (let [commit (sh/sh "git" "-C" (str project) "commit" "-m" "approved spec")]
        (is (zero? (:exit commit)) (:err commit)))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest the-host-can-commit-the-operator-mission-before-a-card-exists
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (write-file (fs/path project "mission.md")
                  "# Mission\n\nBuild the office app\n")
      (is (zero? (:exit (sh/sh "git" "-C" (str project) "add" "mission.md"))))
      (let [commit (sh/sh "git" "-C" (str project)
                          "-c" "user.name=forgelet-host"
                          "-c" "user.email=forgelet-host@localhost"
                          "commit" "-m" "Record project mission")]
        (is (zero? (:exit commit)) (:err commit))
        (is (= "# Mission\n\nBuild the office app\n"
               (:out (sh/sh "git" "-C" (str project)
                            "show" "HEAD:mission.md")))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest opening-commits-only-refreshed-runtime-files-and-preserves-user-work
  (let [forge-root (fixture-forge)
        project (fs/path forge-root "projects" "agent")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge-root)
                            "agent"))))
      (write-file (fs/path forge-root "swarmforge/mcp-only-projects.conf")
                  "# legacy unlisted project\n")
      (seed-local-stage-helpers! forge-root project)
      (let [shared-stage (fs/path forge-root "swarmforge/scripts/stage.bb")
            shared-article (fs/path forge-root "swarmforge/constitution/articles"
                                    "engineering.prompt")]
        (write-file shared-stage
                    (str (slurp (str shared-stage)) "\n;; managed runtime marker\n"))
        (write-file shared-article "engineering refreshed\n"))
      (write-file (fs/path project "notes" "user.md") "staged user work\n")
      (is (zero? (:exit (git project "add" "notes/user.md"))))
      (write-file (fs/path project "AGENTS.md")
                  (str (slurp (str (fs/path project "AGENTS.md")))
                       "\nunstaged user work\n"))
      (let [subject-at-start (atom nil)]
        (with-redefs [forge/skip-start? (constantly false)
                      forge/start-project-runtime!
                      (fn [_ _]
                        (reset! subject-at-start
                                (git-out project "log" "-1" "--format=%s"))
                        {:name "agent" :started true :reused false})]
          (forge/open-project! (str forge-root) "agent"))
        (is (= "Sync SwarmForge runtime" @subject-at-start))
        (is (= "Sync SwarmForge runtime"
               (git-out project "log" "-1" "--format=%s")))
        (is (= "SwarmForge Runtime"
               (git-out project "log" "-1" "--format=%an")))
        (is (= "swarmforge-runtime@localhost"
               (git-out project "log" "-1" "--format=%ae")))
        (is (= #{"swarmforge/constitution/articles/engineering.prompt"
                 "swarmforge/scripts/stage.bb"
                 "swarmforge/scripts/stage.sh"}
               (set (str/split-lines
                     (git-out project "show" "--pretty=" "--name-only" "HEAD")))))
        (is (= (str/trim
                (slurp (str (fs/path forge-root "swarmforge/scripts/stage.bb"))))
               (git-out project "show" "HEAD:swarmforge/scripts/stage.bb")))
        (is (= ["notes/user.md"]
               (str/split-lines
                (git-out project "diff" "--cached" "--name-only"))))
        (is (str/includes? (git-out project "diff" "--" "AGENTS.md")
                           "unstaged user work"))
        (is (fs/executable? (fs/path project ".git/hooks/pre-commit")))
        (is (= (str/trim
                (slurp (str (fs/path repo-root
                                     "swarmforge/scripts/agent-pre-commit.sh"))))
               (str/trim
                (slurp (str (fs/path project ".git/hooks/pre-commit")))))))
      (let [head (git-out project "rev-parse" "HEAD")]
        (with-redefs [forge/skip-start? (constantly true)]
          (forge/close-project! (str forge-root) "agent"))
        (open-without-start! forge-root "agent")
        (is (= head (git-out project "rev-parse" "HEAD"))))
      (finally
        (delete-tree! forge-root)))))

(deftest managed-runtime-hook-exception-does-not-admit-non-runtime-work
  (let [forge-root (fixture-forge)
        project (fs/path forge-root "projects" "agent")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge-root)
                            "agent"))))
      (write-file (fs/path project "README.md") "unapproved source\n")
      (is (zero? (:exit (git project "add" "README.md"))))
      (let [commit (run-env project
                            {"SWARMFORGE_MANAGED_RUNTIME_SYNC" "1"
                             "HOME" (System/getenv "HOME")
                             "PATH" (System/getenv "PATH")}
                            "git" "commit" "-m" "not a runtime sync")]
        (is (not (zero? (:exit commit))))
        (is (str/includes? (str (:err commit) (:out commit))
                           "Commit refused")))
      (finally
        (delete-tree! forge-root)))))

(deftest opening-refuses-detached-head-and-a-failing-managed-hook
  (let [forge-root (fixture-forge)
        project (fs/path forge-root "projects" "agent")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge-root)
                            "agent"))))
      (is (zero? (:exit (git project "checkout" "--detach" "HEAD"))))
      (let [started-ref (atom false)
            error (try
                    (with-redefs [forge/skip-start? (constantly true)
                                  forge/start-project-runtime!
                                  (fn [_ _] (reset! started-ref true))]
                      (forge/open-project! (str forge-root) "agent"))
                    nil
                    (catch Exception e e))]
        (is error)
        (is (str/includes? (ex-message error) "HEAD is detached"))
        (is (false? @started-ref))
        (let [open-file (fs/path forge-root ".swarmforge/open-projects")]
          (is (or (not (fs/exists? open-file))
                  (not (str/includes? (slurp (str open-file)) "agent"))))))

      (is (zero? (:exit (git project "checkout" "master"))))
      (write-file (fs/path forge-root "swarmforge/scripts/agent-pre-commit.sh")
                  "#!/usr/bin/env bash\necho managed hook refused >&2\nexit 7\n")
      (write-file (fs/path project "notes" "staged.md") "user staged\n")
      (is (zero? (:exit (git project "add" "notes/staged.md"))))
      (let [started (atom false)
            error (try
                    (with-redefs [forge/skip-start? (constantly true)
                                  forge/start-project-runtime!
                                  (fn [_ _] (reset! started true))]
                      (forge/open-project! (str forge-root) "agent"))
                    nil
                    (catch Exception e e))]
        (is error)
        (is (str/includes? (ex-message error) "Managed runtime sync failed"))
        (is (str/includes? (ex-message error) "managed hook refused"))
        (is (false? @started))
        (is (= ["notes/staged.md"]
               (str/split-lines
                (git-out project "diff" "--cached" "--name-only")))))
      (finally
        (delete-tree! forge-root)))))

(deftest the-source-layer-project-does-not-commit-its-own-source-during-open
  (let [forge-root (fixture-forge)
        project (fs/path forge-root "projects" "forgelet-swarmforge")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge-root)
                            "forgelet-swarmforge"))))
      (seed-local-stage-helpers! forge-root project)
      (let [stage (fs/path project "swarmforge/scripts/stage.bb")
            head-before (git-out project "rev-parse" "HEAD")]
        (write-file stage (str (slurp (str stage)) "\n;; source edit\n"))
        (write-file (fs/path forge-root "swarmforge/scripts/stage.bb")
                    "#!/usr/bin/env bb\n(println :runtime-copy)\n")
        (let [{:keys [started]} (open-without-start! forge-root
                                                    "forgelet-swarmforge")]
          (is (false? started))
          (is (= head-before (git-out project "rev-parse" "HEAD")))
          (is (str/includes? (slurp (str stage)) ";; source edit"))
          (is (not (= "Sync SwarmForge runtime"
                      (git-out project "log" "-1" "--format=%s"))))))
      (finally
        (delete-tree! forge-root)))))

(deftest queue-aware-stage-is-in-head-before-stashed-work-is-restored
  (let [forge-root (fixture-forge)
        project (fs/path forge-root "projects" "queue")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge-root)
                            "queue"))))
      (write-file (fs/path forge-root "swarmforge/mcp-only-projects.conf")
                  "# legacy unlisted project\n")
      (seed-local-stage-helpers! forge-root project)
      (let [stage (fs/path forge-root "swarmforge/scripts/stage.bb")]
        (write-file stage
                    (str (slurp (str stage))
                         "\n;; queue-aware managed runtime marker\n")))
      (open-without-start! forge-root "queue")
      (let [board (fs/path project "swarmforge/scripts/pack_board.sh")
            route (fn [name id]
                    (run project (str board) "route"
                         "--name" name "--task-id" id
                         "--text" (str name " card\n")))]
        (is (zero? (:exit (route "active" "task-active"))))
        (is (zero? (:exit (route "queued" "task-queued")))))
      (let [proposal (run-stage project "propose" "spec" "tasks/*.md")]
        (is (zero? (:exit proposal)) (str (:err proposal) (:out proposal))))
      (is (fs/regular-file? (fs/path project "tasks" "active.md")))
      (is (not (fs/exists? (fs/path project "tasks" "queued.md"))))
      (is (zero? (:exit (git project "add" "tasks/active.md"))))
      (is (zero? (:exit (git project "commit" "-q" "-m" "queue cards"))))
      (let [status (-> (run-stage project "status" "--json")
                       :out
                       (json/parse-string true))
            state-file (fs/path project ".swarmforge/stages/queue.edn")
            current (edn/read-string (slurp (str state-file)))
            stages (into {}
                         (map (fn [stage]
                                (let [name (:name stage)
                                      previous (get-in current [:stages name])]
                                  [name (assoc previous
                                               :tree (:tree status)
                                               :input_hash (:input_hash stage))])))
                         (:stages status))]
        (write-file state-file
                    (pr-str (assoc current :stages stages))))
      (let [head-stage (git-out project "show" "HEAD:swarmforge/scripts/stage.bb")]
        (is (str/includes? head-stage "queue-aware managed runtime marker"))
        (is (str/includes? head-stage "complete-promote")))
      (write-file (fs/path project "AGENTS.md")
                  (str (slurp (str (fs/path project "AGENTS.md")))
                       "\noperator work to restore\n"))
      (is (zero? (:exit (git project "stash" "push" "-m" "user work"
                             "--" "AGENTS.md"))))
      (is (= "" (git-out project "status" "--porcelain")))
      (let [complete (run project "bb"
                          (str (fs/path project "swarmforge/scripts/stage.bb"))
                          "complete" "--root" (str project))]
        (is (zero? (:exit complete)) (:err complete))
        (is (str/includes? (:out complete) "PROMOTED:queued:task-queued:")))
      (is (= {"active" "done" "queued" "spec"}
             (into {}
                   (map (fn [line]
                          (let [[name lane] (str/split line #"\t" -1)]
                            [name lane])))
                   (str/split-lines
                    (slurp (str (fs/path project ".swarmforge/board/tasks.tsv")))))))
      (is (fs/regular-file? (fs/path project "tasks" "queued.md")))
      (is (zero? (:exit (git project "stash" "pop"))))
      (is (str/includes? (slurp (str (fs/path project "AGENTS.md")))
                         "operator work to restore"))
      (finally
        (delete-tree! forge-root)))))

(deftest mcp-only-template-uses-the-shared-approval-interface
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        allowlist (fs/path forge "swarmforge" "mcp-only-projects.conf")
        shared-stage (fs/path repo-root "swarmforge" "scripts" "stage.sh")]
    (try
      (write-file allowlist "agent\n")
      (let [created (run repo-root composer "--forge" (str forge) "agent")]
        (is (zero? (:exit created)) (str (:err created) (:out created))))
      (is (fs/regular-file? (fs/path project "stages.edn")))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.sh"))))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.bb"))))
      (write-file (fs/path project "tasks" "mcp-card.md")
                  "# mcp-card\n\n## Operator-observed problem\n\nA card.\n")
      (is (zero? (:exit (git project "add" "tasks/mcp-card.md"))))
      (let [home (fs/path forge "empty-home")
            missing (run-env project
                             {"HOME" (str home)
                              "XDG_CONFIG_HOME" (str home)
                              "FORGELET_STAGE_RUNTIME_CONFIG"
                              (str home "missing.json")}
                             "git" "commit" "-m" "unapproved")]
        (is (not (zero? (:exit missing))))
        (is (str/includes? (str (:err missing))
                           "no stage approval interface")))
      (let [invalid-helper (fs/path forge "invalid-stage-helper.sh")]
        (write-file invalid-helper "#!/bin/sh\necho invalid\n")
        (fs/set-posix-file-permissions invalid-helper "rwxr-xr-x")
        (let [invalid (run-env project
                               {"SWARMFORGE_STAGE_HELPER" (str invalid-helper)}
                               "git" "commit" "-m" "invalid helper")]
          (is (not (zero? (:exit invalid))))
          (is (str/includes? (str (:err invalid))
                             "current spec bundle is not approved"))))
      (seed-active-board-card! project)
      (let [proposal (run project (str shared-stage)
                          "propose" "spec" "tasks/mcp-card.md"
                          "--root" (str project))]
        (is (zero? (:exit proposal)) (str (:err proposal) (:out proposal))))
      (let [runtime-config (fs/path forge "stage-runtime.json")]
        (write-file runtime-config
                    (json/generate-string
                     {:stageHome (str (fs/path repo-root
                                               "swarmforge" "scripts"))}))
        (fs/set-posix-file-permissions runtime-config "rw-------")
        (let [commit (run-env project
                              {"FORGELET_STAGE_RUNTIME_CONFIG"
                               (str runtime-config)}
                              "git" "commit" "-m"
                              "approved without local stage")]
          (is (zero? (:exit commit)) (str (:err commit) (:out commit)))))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.sh"))))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.bb"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest composed-project-runs-two-consecutive-current-spec-launches
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        shared-stage (fs/path repo-root "swarmforge" "scripts" "stage.sh")
        job-env {"STAGE_JOB_HEARTBEAT_MS" "50"
                 "STAGE_JOB_POLL_MS" "20"
                 "STAGE_JOB_HEARTBEAT_STALE_MS" "500"
                 "STAGE_JOB_LAUNCH_GRACE_MS" "1000"}
        board (fs/path project ".swarmforge" "board" "tasks.tsv")
        job-id-for
        (fn [result]
          (some-> (re-find #"stage job (stage-job-spec-[A-Za-z0-9._-]+):"
                           (str (:out result) (:err result)))
                  second))]
    (try
      (is (zero? (:exit
                  (run repo-root composer "--forge" (str forge)
                       "--template" "generic" "agent"))))
      (write-file (fs/path project "features" "player-controller.feature")
                  "Feature: player controller\n\n  Scenario: control a player\n    Given a player\n")
      (write-file (fs/path project "tasks" "player-controller-abstraction.md")
                  "# player-controller-abstraction\n\n## Operator-observed problem\n\nAbstract the player controller.\n")
      (write-file board
                  (str "strict-card\tspec\t2026-12-05T14:59:00Z"
                       "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"))

      (let [initial (run-env project {}
                             (str shared-stage)
                             "propose" "spec"
                             "features/*.feature" "tasks/*.md"
                             "--root" (str project))]
        (is (zero? (:exit initial)) (str (:err initial) (:out initial))))
      (is (zero? (:exit (git project "add" "-A"))))
      (let [commit (git project "commit" "-m" "spec fixture")]
        (is (zero? (:exit commit)) (str (:err commit) (:out commit))))

      (write-file board
                  (str "strict-card\tdone\t2026-12-05T14:59:00Z"
                       "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"
                       "player-controller-abstraction\tspec"
                       "\t2026-12-05T16:00:00Z"
                       "\t2026-12-05T16:00:00Z\tplayer-task\t0\n"))
      (let [first-launch
            (run-env project job-env
                     (str shared-stage) "check" "spec" "--detach"
                     "--root" (str project))
            first-id (job-id-for first-launch)
            first-exit (fs/path project ".swarmforge" "stage-jobs"
                                 (str first-id ".exit.edn"))]
        (is (zero? (:exit first-launch))
            (str (:err first-launch) (:out first-launch)))
        (is (string? first-id))
        (is (wait-for-path first-exit 5000))
        (is (= "succeeded"
               (:status
                (edn/read-string (slurp (str first-exit))))))
        (is (= "player-task"
               (:card_id
                (edn/read-string
                 (slurp (str (fs/path project ".swarmforge" "stage-jobs"
                                      (str first-id ".edn"))))))))

        (write-file board
                    (str "strict-card\tdone\t2026-12-05T14:59:00Z"
                         "\t2026-12-05T15:00:00Z\tstrict-task\t0\n"
                         "player-controller-abstraction\tdone"
                         "\t2026-12-05T16:00:00Z"
                         "\t2026-12-05T16:05:00Z\tplayer-task\t0\n"
                         "player-collision\tspec"
                         "\t2026-12-05T16:06:00Z"
                         "\t2026-12-05T16:06:00Z\tcollision-task\t0\n"))
        (let [second-launch
              (run-env project job-env
                       (str shared-stage) "check" "spec" "--detach"
                       "--root" (str project))
              second-id (job-id-for second-launch)
              second-exit (fs/path project ".swarmforge" "stage-jobs"
                                    (str second-id ".exit.edn"))]
          (is (zero? (:exit second-launch))
              (str (:err second-launch) (:out second-launch)))
          (is (string? second-id))
          (is (wait-for-path second-exit 5000))
          (is (= "succeeded"
                 (:status
                  (edn/read-string (slurp (str second-exit))))))
          (is (= "collision-task"
                 (:card_id
                  (edn/read-string
                   (slurp (str (fs/path project ".swarmforge" "stage-jobs"
                                        (str second-id ".edn"))))))))))
      (is (= "done" (some (fn [line]
                             (let [[name lane] (str/split line #"\t" -1)]
                               (when (= name "strict-card") lane)))
                           (str/split-lines (slurp (str board))))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest mcp-only-allowlist-controls-existing-project-migration
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "agent")
        allowlist (fs/path forge "swarmforge" "mcp-only-projects.conf")]
    (try
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (is (= "agent\n" (slurp (str allowlist))))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.sh"))))
      (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.bb"))))
      ;; Model a project created before allowlisting became the creation
      ;; default: unlisted with the legacy local helpers already present.
      (write-file allowlist "# existing unlisted projects\n")
      (seed-local-stage-helpers! forge project)
      (is (fs/regular-file? (fs/path project "swarmforge/scripts/stage.sh")))
      (is (fs/regular-file? (fs/path project "swarmforge/scripts/stage.bb")))
      (let [stages-before (slurp (str (fs/path project "stages.edn")))]
        (is (zero? (:exit
                    (run repo-root composer "--upgrade" "agent"
                         "--forge" (str forge) "--check"))))
        (write-file allowlist "agent\n")
        (let [check (run repo-root composer "--upgrade" "agent"
                         "--forge" (str forge) "--check")]
          (is (pos? (:exit check)))
          (is (str/includes? (:out check)
                             "remove project-local stage helpers")))
        (let [upgraded (run repo-root composer "--upgrade" "agent"
                            "--forge" (str forge))]
          (is (zero? (:exit upgraded)) (str (:err upgraded) (:out upgraded))))
        (write-file (fs/path project ".swarmforge/mcp/stage-grants.json")
                    (json/generate-string
                     {:family "forgelet"
                      :project "agent"
                      :stages [{:name "spec" :timeoutSeconds 600}]}))
        (fs/set-posix-file-permissions
         (fs/path project ".swarmforge/mcp/stage-grants.json") "rw-------")
        (is (zero? (:exit
                    (run repo-root composer "--upgrade" "agent"
                         "--forge" (str forge)))))
        (is (str/includes? (slurp (str (fs/path project "AGENTS.md")))
                           "This project is MCP-first."))
        (is (str/includes? (slurp (str (fs/path project "STAGES.md")))
                           "`stage_job_launch`"))
        (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.sh"))))
        (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.bb"))))
        (is (= stages-before (slurp (str (fs/path project "stages.edn")))))
        (open-without-start! forge "agent")
        (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.sh"))))
        (is (not (fs/exists? (fs/path project "swarmforge/scripts/stage.bb"))))
        (is (= stages-before (slurp (str (fs/path project "stages.edn"))))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest fresh-generic-and-java-projects-join-the-mcp-only-allowlist
  (let [forge (fixture-forge)
        allowlist (fs/path forge "swarmforge/mcp-only-projects.conf")
        generic (fs/path forge "projects" "agent")
        java (fs/path forge "projects" "java-agent")
        helper (fn [project name]
                 (fs/path project "swarmforge" "scripts" name))]
    (try
      (is (zero? (:exit
                  (run repo-root composer "--forge" (str forge)
                       "--template" "generic" "agent"))))
      (is (= "agent\n" (slurp (str allowlist))))
      (is (fs/regular-file? (fs/path generic "stages.edn")))
      (is (fs/regular-file?
           (fs/path generic "scripts/stage-placeholder.sh")))
      (is (not (fs/exists? (helper generic "stage.sh"))))
      (is (not (fs/exists? (helper generic "stage.bb"))))
      (doseq [file ["AGENTS.md" "STAGES.md"]]
        (is (str/includes? (slurp (str (fs/path generic file)))
                           "This project is MCP-first."))
        (is (str/includes? (slurp (str (fs/path generic file)))
                           "`stage_job_launch`")))

      (is (zero? (:exit
                  (run repo-root composer "--forge" (str forge)
                       "--template" "java-maven" "java-agent"))))
      (is (= "agent\njava-agent\n" (slurp (str allowlist))))
      (is (fs/regular-file? (fs/path java "pom.xml")))
      (is (fs/regular-file? (fs/path java "stages.edn")))
      (is (not (fs/exists? (helper java "stage.sh"))))
      (is (not (fs/exists? (helper java "stage.bb"))))

      (let [duplicate (run repo-root composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit duplicate))))
        (is (= "agent\njava-agent\n" (slurp (str allowlist)))))
      (open-without-start! forge "agent")
      (is (not (fs/exists? (helper generic "stage.sh"))))
      (is (not (fs/exists? (helper generic "stage.bb"))))
      (finally
        (stop-agent-session! generic)
        (stop-agent-session! java)
        (delete-tree! forge)))))

(deftest allowlist-update-preserves-comments-order-and-newlines
  (let [forge (fixture-forge)
        allowlist (fs/path forge "swarmforge/mcp-only-projects.conf")
        original "# operator choices\n\nother-project\n# keep this last\nlast-project"]
    (try
      (write-file allowlist original)
      (is (zero? (:exit (run repo-root composer "--forge" (str forge) "agent"))))
      (is (= (str original "\nagent\n") (slurp (str allowlist))))
      (finally
        (stop-agent-session! (fs/path forge "projects" "agent"))
        (delete-tree! forge)))))

(deftest failed-project-creation-rolls-back-only-the-allowlist-entry
  (let [forge (fixture-forge)
        allowlist (fs/path forge "swarmforge/mcp-only-projects.conf")
        original "# keep\nother-project\n"
        installer (fs/path forge "swarmforge/scripts/install-agent-hooks.sh")]
    (try
      (write-file allowlist original)
      (write-file installer "#!/bin/sh\nexit 23\n")
      (fs/set-posix-file-permissions installer "rwxr-xr-x")
      (let [failed (run repo-root composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit failed))))
        (is (= original (slurp (str allowlist)))))

      ;; A retry can find the slug already present. Failure must leave that
      ;; pre-existing entry alone rather than deleting it as this run's addition.
      (fs/delete-tree (fs/path forge "projects" "agent"))
      (write-file allowlist "agent\n")
      (let [failed (run repo-root composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit failed))))
        (is (= "agent\n" (slurp (str allowlist)))))

      (fs/delete-if-exists allowlist)
      (let [failed (run repo-root composer "--forge" (str forge) "other")]
        (is (not (zero? (:exit failed))))
        (is (not (fs/exists? allowlist))))
      (finally
        (delete-tree! forge)))))

(deftest unsafe-allowlist-paths-fail-before-project-creation
  (let [forge (fixture-forge)
        allowlist (fs/path forge "swarmforge/mcp-only-projects.conf")
        target (fs/path forge "outside-allowlist")
        linked-parent (fs/path forge "linked-allowlist")]
    (try
      (write-file target "outside\n")
      (fs/create-sym-link allowlist target)
      (let [failed (run repo-root composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit failed))))
        (is (= "outside\n" (slurp (str target))))
        (is (not (fs/exists? (fs/path forge "projects" "agent")))))
      (fs/delete allowlist)

      (let [failed (run-env repo-root
                           {"SWARMFORGE_MCP_ONLY_ALLOWLIST" "relative.conf"}
                           composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit failed))))
        (is (str/includes? (str (:err failed))
                           "must be an absolute path"))
        (is (not (fs/exists? (fs/path forge "projects" "agent")))))

      (fs/create-dirs (fs/path forge "real-allowlist-parent"))
      (fs/create-sym-link linked-parent
                          (fs/path forge "real-allowlist-parent"))
      (let [failed
            (run-env repo-root
                     {"SWARMFORGE_MCP_ONLY_ALLOWLIST"
                      (str (fs/path linked-parent "projects.conf"))}
                     composer "--forge" (str forge) "agent")]
        (is (not (zero? (:exit failed))))
        (is (str/includes? (str (:err failed)) "must not be a symlink"))
        (is (not (fs/exists? (fs/path forge "projects" "agent")))))
      (finally
        (delete-tree! forge)))))

(deftest an-absolute-configured-allowlist-is-the-only-creation-marker
  (let [forge (fixture-forge)
        custom-dir (fs/path forge "operator-config")
        custom (fs/path custom-dir "mcp-only-projects.conf")
        project (fs/path forge "projects" "agent")]
    (try
      (fs/create-dirs custom-dir)
      (let [created
            (run-env repo-root
                     {"SWARMFORGE_MCP_ONLY_ALLOWLIST" (str custom)}
                     composer "--forge" (str forge)
                     "--template" "generic" "agent")]
        (is (zero? (:exit created)) (str (:err created) (:out created))))
      (is (= "agent\n" (slurp (str custom))))
      (is (not (fs/exists? (fs/path forge
                                    "swarmforge/mcp-only-projects.conf"))))
      (is (not (fs/exists? (fs/path project
                                    "swarmforge/scripts/stage.sh"))))
      (is (not (fs/exists? (fs/path project
                                    "swarmforge/scripts/stage.bb"))))
      (finally
        (stop-agent-session! project)
        (delete-tree! forge)))))

(deftest existing-unlisted-projects-keep-local-helpers-until-explicit-migration
  (let [forge (fixture-forge)
        allowlist (fs/path forge "swarmforge/mcp-only-projects.conf")
        generic (fs/path forge "projects" "generic-agent")
        java (fs/path forge "projects" "java-agent")
        helper (fn [project name]
                 (fs/path project "swarmforge" "scripts" name))]
    (try
      (is (zero? (:exit
                  (run repo-root composer "--forge" (str forge)
                       "--template" "generic" "generic-agent"))))
      (is (zero? (:exit
                  (run repo-root composer "--forge" (str forge)
                       "--template" "java-maven" "java-agent"))))
      (write-file allowlist "# projects not opted into MCP-only\n")
      (seed-local-stage-helpers! forge generic)
      (seed-local-stage-helpers! forge java)

      (open-without-start! forge "generic-agent")
      (open-without-start! forge "java-agent")
      (doseq [project [generic java]
              name ["stage.sh" "stage.bb"]]
        (is (fs/regular-file? (helper project name))))

      (let [upgraded
            (run repo-root "bb"
                 (str (fs/path repo-root
                               "swarmforge/scripts/upgrade-agent-project.bb"))
                 "--root" (str generic)
                 "--template" (str (fs/path repo-root
                                            "swarmforge/templates/agent-project"))
                 "--template-kind" "generic"
                 "--mcp-only")]
        (is (zero? (:exit upgraded)) (str (:err upgraded) (:out upgraded))))
      (is (not (fs/exists? (helper generic "stage.sh"))))
      (is (not (fs/exists? (helper generic "stage.bb"))))
      (is (fs/regular-file? (helper java "stage.sh")))
      (is (fs/regular-file? (helper java "stage.bb")))
      (finally
        (stop-agent-session! generic)
        (stop-agent-session! java)
        (delete-tree! forge)))))

(deftest a-pack-project-converts-in-place-after-a-safe-dry-run
  (let [forge (fixture-forge)
        project (fs/path forge "projects" "pack")
        worktree (fs/path project ".worktrees" "qa")
        board (fs/path project ".swarmforge" "board" "tasks.tsv")
        git (fn [dir & args]
              (apply sh/sh "git" "-c" "user.name=Converter Test"
                     "-c" "user.email=converter@test.invalid"
                     (concat ["-C" (str dir)] args)))
        convert (fn [& extra]
                  (apply run repo-root composer "--forge" (str forge)
                         "--convert" "pack" extra))]
    (try
      (write-file (fs/path project ".gitignore")
                  ".swarmforge/\n.worktrees/\ntarget/\n")
      (write-file (fs/path project ".mvn" "maven.config")
                  "-Dmaven.repo.local=.m2/repository\n-s\n.mvn/settings.xml\n")
      (write-file (fs/path project "pom.xml") "<project/>\n")
      (write-file (fs/path project "src" "main" "java" "Demo.java")
                  "package demo; final class Demo {}\n")
      (write-file (fs/path project "features" "existing.feature")
                  "Feature: existing\n")
      (write-file (fs/path project "tasks" "existing.md")
                  "# Existing card\n")
      (write-file (fs/path project "qa" "existing.md")
                  "# Existing QA procedure\n")
      (write-file (fs/path project "scripts" "local-check.sh")
                  "#!/bin/sh\nexit 0\n")
      (write-file (fs/path project "swarmforge" "roles" "specifier.prompt")
                  "pack role\n")
      (write-file (fs/path project "swarmforge" "constitution" "articles"
                           "local-project.prompt")
                  "project-local rule\n")
      (write-file (fs/path project "swarmforge" "swarmforge.conf")
                  "window specifier codex specifier\n")
      (write-file (fs/path project "swarmforge" "hooks" "card-complete.sh")
                  "#!/bin/sh\necho old completion hook\n")
      (write-file (fs/path project ".swarmforge" "pack") "six-pack\n")
      (write-file (fs/path project ".swarmforge" "roles.tsv")
                  "specifier\tspecifier\t/tmp/specifier\tswarmforge-specifier\n")
      (write-file board
                  (str "finished\tdone\t2026-10-20T00:00:00Z\t2026-10-20T01:00:00Z\ttask-finished\t1\n"
                       "active\tcoder\t2026-10-21T00:00:00Z\t2026-10-21T01:00:00Z\ttask-active\t0\n"))
      (write-file (fs/path project ".swarmforge" "board" "lanes.tsv")
                  "specifier\ncoder\nQA\ndone\n")
      (write-file (fs/path project ".swarmforge" "stages" "old.edn")
                  "{:pack-state true}\n")
      (is (zero? (:exit (git project "init" "-q" "-b" "main"))))
      (is (zero? (:exit (git project "add" "."))))
      (is (zero? (:exit (git project "commit" "-q" "-m" "pack project"))))
      (is (zero? (:exit (git project "branch" "swarmforge-qa"))))
      (is (zero? (:exit (git project "worktree" "add" "-q"
                          (str worktree) "swarmforge-qa"))))
      (write-file (fs/path worktree "qa" "from-worktree.md")
                  "# Work landed by QA\n")
      (is (zero? (:exit (git worktree "add" "qa/from-worktree.md"))))
      (is (zero? (:exit (git worktree "commit" "-q" "-m" "QA result"))))

      (testing "an unmerged worktree blocks conversion"
        (let [plan (convert)]
          (is (not (zero? (:exit plan))))
          (is (str/includes? (:err plan) "not merged into HEAD"))
          (is (fs/regular-file? (fs/path project ".swarmforge" "pack")))))
      (is (zero? (:exit (git project "merge" "--no-ff" "-q"
                          "-m" "merge QA" "swarmforge-qa"))))
      (let [head (str/trim (:out (git project "rev-parse" "HEAD")))]

        (testing "an open project or dirty checkout blocks conversion"
          (write-file (fs/path forge ".swarmforge" "open-projects") "pack\n")
          (let [open (convert)]
            (is (not (zero? (:exit open))))
            (is (str/includes? (:err open) "close pack through")))
          (fs/delete (fs/path forge ".swarmforge" "open-projects"))
          (write-file (fs/path project "README.md") "dirty\n")
          (let [dirty (convert)]
            (is (not (zero? (:exit dirty))))
            (is (str/includes? (:err dirty) "not clean")))
          (fs/delete (fs/path project "README.md")))

        (testing "the default is a non-mutating plan"
          (let [plan (convert)]
            (is (zero? (:exit plan)) (:err plan))
            (is (str/includes? (:out plan) "Conversion plan for"))
            (is (str/includes? (:out plan) "1 active card(s) will move to spec"))
            (is (str/includes? (:out plan) "DRY RUN: nothing changed"))
            (is (fs/regular-file? (fs/path project ".swarmforge" "pack")))
            (is (fs/directory? worktree))
            (is (not (fs/exists?
                      (fs/path project ".swarmforge" "single-agent")))))

        (testing "apply preserves the project and converts its runtime"
          (let [result (convert "--apply")]
            (is (zero? (:exit result)) (:err result)))
          (is (= "main\n" (:out (git project "branch" "--show-current"))))
          (is (zero? (:exit (git project "merge-base" "--is-ancestor" head "HEAD"))))
          (is (fs/regular-file?
               (fs/path project "src" "main" "java" "Demo.java")))
          (is (fs/regular-file? (fs/path project "features" "existing.feature")))
          (is (fs/regular-file? (fs/path project "tasks" "existing.md")))
          (is (fs/regular-file? (fs/path project "qa" "existing.md")))
          (is (fs/regular-file? (fs/path project "qa" "from-worktree.md")))
          (is (fs/regular-file? (fs/path project "scripts" "local-check.sh")))
          (is (fs/regular-file?
               (fs/path project "swarmforge" "constitution" "articles"
                        "local-project.prompt")))
          (let [rows (str/split-lines (slurp (str board)))]
            (is (re-find #"^finished\tdone\t.*\ttask-finished\t1$" (first rows)))
            (is (re-find #"^active\tspec\t.*\ttask-active\t0$" (second rows))))
          (let [lanes (str/split-lines
                       (:out (run project "swarmforge/scripts/pack_board.sh"
                                  "lanes" "--root" (str project))))]
            (is (= "queued" (first lanes)))
            (is (= "done" (last lanes)))
            (is (some #{"qa"} lanes))
            (is (some #{"e2e"} lanes))
            (is (some #{"docs"} lanes)))
          (is (not (fs/exists? worktree)))
          (is (not (zero? (:exit (git project "show-ref" "--verify" "--quiet"
                                  "refs/heads/swarmforge-qa")))))
          (is (= "standard\n"
                 (slurp (str (fs/path project ".swarmforge" "profile")))))
          (is (re-find #"(?m)^agent\tmain\t.*\tswarmforge-agent\t"
                       (slurp (str (fs/path project ".swarmforge" "roles.tsv")))))
          (is (= "agent\n"
                 (:out (run project "swarmforge/scripts/pack_board.sh"
                            "master-lane" "--root" (str project)))))
          (let [probe (run project "bb" "-cp"
                           (str (fs/path project "swarmforge" "scripts"))
                           "-e"
                           (str "(require (quote pack-web)) "
                                "(println (first (pack-web/master-row "
                                (pr-str (str project)) ")))"))]
            (is (zero? (:exit probe)) (:err probe))
            (is (= "agent\n" (:out probe))))
          (is (fs/regular-file?
               (fs/path project ".swarmforge" "single-agent")))
          (is (fs/regular-file? (fs/path project "swarmforge" "scripts" "stage.bb")))
          (is (fs/regular-file? (fs/path project "qa" "e2e.edn")))
          (is (fs/executable?
               (fs/path project "scripts" "install-snapshot.sh")))
          (is (fs/regular-file? (fs/path project "swarmforge" "release.conf")))
          (is (= "-s\n.mvn/settings.xml\n"
                 (slurp (str (fs/path project ".mvn" "maven.config")))))
          (is (fs/regular-file? (fs/path project ".git" "hooks" "pre-commit")))
          (is (fs/executable? (fs/path project ".git" "hooks" "pre-commit")))
          (let [stages (edn/read-string
                        (slurp (str (fs/path project "stages.edn"))))
                names (mapv :name (:stages stages))]
            (is (= "pack" (:task stages)))
            (is (= ["qa" "e2e" "docs"]
                   (subvec names (.indexOf names "qa")
                           (+ (.indexOf names "qa") 3)))))
          (let [archives (sort (fs/glob project
                                        ".swarmforge/archive/pack-conversion-*"))
                archive (last archives)]
            (is (= 1 (count archives)))
            (is (fs/regular-file?
                 (fs/path archive ".swarmforge" "pack")))
            (is (fs/regular-file?
                 (fs/path archive ".swarmforge" "roles.tsv")))
            (is (fs/regular-file?
                 (fs/path archive "swarmforge" "roles" "specifier.prompt")))
            (is (fs/regular-file?
                 (fs/path archive "swarmforge" "hooks" "card-complete.sh")))
            (is (fs/regular-file?
                 (fs/path archive "swarmforge" "swarmforge.conf")))
            (is (fs/regular-file?
                 (fs/path archive ".swarmforge" "stages" "old.edn")))
            (is (fs/regular-file?
                 (fs/path archive "tasks.before.tsv")))))))
      (finally
        (delete-tree! forge)))))

(deftest conversion-refuses-a-forge-with-the-old-master-only-runtime
  (let [forge (fixture-forge)
        package (fs/path forge "swarmforge" "scripts" "pack_board.sh")]
    (try
      (fs/create-dirs (fs/path forge "projects" "pack"))
      (write-file package "#!/bin/sh\nprintf 'master\\n'\n")
      (fs/set-posix-file-permissions package "rwxr-xr-x")
      (let [result (run repo-root composer "--forge" (str forge)
                        "--convert" "pack")]
        (is (not (zero? (:exit result))))
        (is (str/includes?
             (:err result)
             "does not support single-agent projects on a non-master branch"))
        (is (str/includes? (:err result) "upgrade")))
      (finally
        (delete-tree! forge)))))
