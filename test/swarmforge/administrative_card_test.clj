(ns swarmforge.administrative-card-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def repo-root (fs/cwd))
(def scripts (fs/path repo-root "swarmforge" "scripts"))

(load-file (str (fs/path scripts "card_lifecycle.bb")))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn run-script [dir script & args]
  (apply sh/sh
         (concat ["bb" (str script)] args [:dir (str dir)])))

(defn git! [root & args]
  (let [result (apply sh/sh "git" "-C" (str root) args)]
    (when-not (zero? (:exit result))
      (throw (ex-info "git failed" result)))
    result))

(defn commit-all! [root message]
  (git! root "add" "-A")
  (git! root "-c" "user.name=Fixture" "-c" "user.email=fixture@test.invalid"
        "commit" "-q" "-m" message))

(defn route! [forge & args]
  (apply sh/sh
         (concat ["bb" (str (fs/path scripts "route_card.bb"))]
                 args
                 ["--forge-root" (str forge)])))

(defn stage! [root & args]
  (apply sh/sh
         (concat ["bb" (str (fs/path scripts "stage.bb"))]
                 args
                 ["--root" (str root)]
                 [:dir (str root)])))

(defn board! [root & args]
  (apply sh/sh
         (concat ["bb" (str (fs/path scripts "pack_board.bb"))]
                 args
                 ["--root" (str root)])))

(defn board-rows [root]
  (let [file (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (if (fs/regular-file? file)
      (->> (str/split-lines (slurp (str file)))
           (remove str/blank?)
           (mapv (fn [line]
                   (let [[name lane _ _ task-id audit]
                         (str/split line #"\t" -1)]
                     {:name name :lane lane :task-id task-id :audit audit}))))
      [])))

(defn stage-state [root]
  (edn/read-string
   (slurp (str (fs/path root ".swarmforge" "stages" "agent.edn")))))

(defn proposal-record [forge id]
  (edn/read-string
   (slurp (str (fs/path forge ".swarmforge" "route-proposals"
                       (str id ".edn"))))))

(defn request-files [root state]
  (let [dir (fs/path root ".swarmforge" "dashboard" "requests" state)]
    (if (fs/directory? dir)
      (->> (fs/list-dir dir)
           (filter #(str/ends-with? (str (fs/file-name %)) ".request"))
           (sort-by str)
           vec)
      [])))

(defn task-note [name reason]
  (str "# " name "\n\nAdministrative card " reason ".\n\n"
       "## Verification\n\n"
       "Approved administrative hook verifies the existing pushed commit.\n\n"
       "## Operator acceptance\n\n"
       "None.\n"))

(defn policy [hook]
  {:reason "Publish the already-reviewed artifact without rerunning product stages"
   :waived-stages ["spec" "code" "clean"]
   :hook hook})

(defn project-fixture
  ([]
   (project-fixture {:kind :verification :event "administrative-verify"}))
  ([hook]
   (let [forge (fs/create-temp-dir {:dir "/tmp" :prefix "sf-admin-forge."})
         project (fs/path forge "projects" "agent")]
     (write-file (fs/path forge ".swarmforge" "roles.tsv")
                 (format "lieutenant\tmaster\t%s\tswarmforge-lieutenant\tLieutenant\tgrok\ttask\n"
                         forge))
     (write-file (fs/path project ".swarmforge" "single-agent") "agent\n")
     (write-file (fs/path project ".swarmforge" "roles.tsv")
                 (format "agent\tmaster\t%s\tswarmforge-agent\tAgent\tcodex\ttask\n"
                         project))
     (write-file (fs/path project ".gitignore")
                 ".swarmforge/\ntarget/\ntmp/\n")
     (write-file (fs/path project "stages.edn")
                 (pr-str
                  {:task "agent"
                   :stages
                   [{:name "spec"
                     :approval :operator
                     :spec ["tasks/*.md"]
                     :stamp ["tasks"]}
                    {:name "code"
                     :runs [["true"]]
                     :stamp ["source.txt"]}
                    {:name "clean"
                     :runs [["true"]]
                     :stamp ["source.txt"]}
                    {:name "release"
                     :optional true
                     :runs [["true"]]
                     :stamp ["source.txt"]}]}))
     (write-file (fs/path project "source.txt") "existing reviewed source\n")
     (write-file
      (fs/path project "swarmforge" "hooks" "administrative-verify.sh")
      (str "#!/bin/sh\nset -eu\n"
           "printf 'verification\\n' >> .swarmforge/administrative-hook-runs\n"
           "test ! -e .swarmforge/fail-administrative-hook\n"))
     (write-file
      (fs/path project "swarmforge" "hooks" "card-complete.sh")
      (str "#!/bin/sh\nset -eu\n"
           "printf 'completion\\n' >> .swarmforge/completion-hook-runs\n"))
     (fs/set-posix-file-permissions
      (fs/path project "swarmforge" "hooks" "administrative-verify.sh")
      "rwxr-xr-x")
     (fs/set-posix-file-permissions
      (fs/path project "swarmforge" "hooks" "card-complete.sh")
      "rwxr-xr-x")
     (git! project "init" "-q")
     (commit-all! project "existing reviewed commit")
     {:forge forge :project project :hook hook})))

(defn write-policy-file! [forge hook]
  (let [file (fs/path forge "policy.edn")
        value (policy hook)]
    (write-file file (str (pr-str value) "\n"))
    {:file file :value value}))

(defn propose-admin! [{:keys [forge project hook]} name]
  (let [{:keys [file]} (write-policy-file! forge hook)
        note (fs/path forge (str name "-note.md"))]
    (write-file note (task-note name "ships the reviewed artifact"))
    (let [result
          (route! forge "propose" (str project) name (str note)
                  "--administrative-policy" (str file))]
      (is (zero? (:exit result)) (str (:err result) (:out result)))
      (second (re-find #"PROPOSED: (\S+)" (:out result))))))

(defn commit-route! [fixture proposal-id]
  (let [result (route! (:forge fixture)
                       "commit" proposal-id
                       "--operator-said" (str "approve " proposal-id))]
    (is (zero? (:exit result)) (str (:err result) (:out result)))
    result))

(defn queued-card! [{:keys [forge project]} name]
  (let [note (fs/path forge (str name "-note.md"))]
    (write-file note (task-note name "is promoted after the administrative card"))
    (let [proposed (route! forge "propose" (str project) name (str note))
          id (second (re-find #"PROPOSED: (\S+)" (:out proposed)))]
      (is (zero? (:exit proposed)) (:err proposed))
      (commit-route! {:forge forge :project project} id)
      id)))

(defn approved-admin-project
  []
  (let [fixture (project-fixture)
        id (propose-admin! fixture "publish-artifact")
        route (commit-route! fixture id)]
    (is (str/includes? (:out route) "in lane spec"))
    (commit-all! (:project fixture) "add administrative card note")
    (assoc fixture :proposal-id id)))

(deftest approved-administrative-card-completes-and-binds-one-promotion
  (let [{:keys [forge project proposal-id] :as fixture}
        (approved-admin-project)
        queued-proposal-id (queued-card! fixture "next-product-card")
        old-request (first (request-files project "pending"))
        old-task-id (:task-id (first (board-rows project)))]
    (try
      (let [bound (stage-state project)
            proposal (proposal-record forge proposal-id)]
        (is (= (:task-id (first (board-rows project)))
               (get-in bound [:card :id])))
        (is (= "forgelet.administrative-policy/v1"
               (get-in bound [:administrative-policy :schema])))
        (is (= (:reason (policy {:kind :verification
                                 :event "administrative-verify"}))
               (get-in bound [:administrative-policy :reason])))
        (is (= (:policy-digest
                (card-lifecycle/approved-administrative-binding
                 project (card-lifecycle/load-config project)
                 (:card bound)))
               (get-in bound [:administrative-policy-approval :policy-digest])))
        (is (= (:administrative-policy-digest proposal)
               (get-in bound [:administrative-policy-approval :policy-digest])))
        (is (empty? (:stages bound))))
      (let [status (json/parse-string
                    (:out (stage! project "status" "--json")) true)
            product-check (stage! project "check" "code")]
        (is (true? (:automation_complete status)))
        (is (= #{"waived"}
               (set (map :status
                         (remove #(= "release" (:name %)) (:stages status))))))
        (is (not (zero? (:exit product-check))))
        (is (empty? (:stages (stage-state project)))))

      (let [completed (stage! project "complete")
            state (stage-state project)
            rows (board-rows project)
            next-row (first (filter #(= "next-product-card" (:name %)) rows))
            old-row (first (filter #(= "publish-artifact" (:name %)) rows))
            history (get-in state [:completion-history old-task-id])]
        (is (zero? (:exit completed)) (str (:err completed) (:out completed)))
        (is (= (str/trim (:out (git! project "rev-parse" "HEAD")))
               (get-in state [:complete :commit])))
        (is (= "done" (:lane old-row)))
        (is (= "spec" (:lane next-row)))
        (is (= "next-product-card" (get-in state [:card :name])))
        (is (= (:task-id next-row) (get-in state [:card :id])))
        (is (nil? (get-in state [:administrative-policy])))
        (is (empty? (:stages state)))
        (is (= :administrative-waiver
               (get-in state [:complete :completion-policy :kind])))
        (is (= "Publish the already-reviewed artifact without rerunning product stages"
               (get-in state [:complete :completion-policy :reason])))
        (is (= ["spec" "code" "clean"]
               (get-in state [:complete :completion-policy :waived-stages])))
        (is (= "completed"
               (get-in state [:complete :hook :status])))
        (is (= "completed"
               (get-in state [:complete :administrative-hook :status])))
        (is (= 1 (count (str/split-lines
                         (slurp (str (fs/path project
                                             ".swarmforge"
                                             "administrative-hook-runs")))))))
        (is (= 1 (count (str/split-lines
                         (slurp (str (fs/path project
                                             ".swarmforge"
                                             "completion-hook-runs")))))))
        (is (= old-task-id (get-in history [:card :id])))
        (is (= (:tree (get-in state [:complete]))
               (:tree history)))
        (is (= :administrative-waiver
               (get-in history [:completion-policy :kind]))))

      (testing "the next request is the sole routed request and prior evidence survives"
        (let [done (request-files project "done")
              pending (request-files project "pending")
              state (stage-state project)]
          (is (= 1 (count done)))
          (is (= 1 (count pending)))
          (is (some #(= (fs/file-name old-request) (fs/file-name %)) done))
          (is (not-any? #(= (fs/file-name old-request) (fs/file-name %))
                        pending))
          (is (str/includes? (slurp (str (first pending)))
                             "task_name: next-product-card\n"))
          (is (= old-task-id
                 (get-in state [:completion-history old-task-id :card :id])))))

      (testing "the normal next card still needs every product stage"
        (commit-all! project "add promoted card note")
        (let [refused (stage! project "complete")
              rows-after (board-rows project)]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "Stages not current: spec, code, clean"))
          (is (= "spec" (:lane (first (filter #(= "next-product-card" (:name %))
                                              rows-after)))))))
      (finally
        (fs/delete-tree forge)))))

(deftest completion-hook-policy-runs-the-project-hook-exactly-once
  (let [{:keys [forge project] :as fixture}
        (project-fixture {:kind :completion :event "card-complete"})
        proposal-id (propose-admin! fixture "publish-with-hook")
        _ (commit-route! fixture proposal-id)]
    (try
      (commit-all! project "add completion-hook administrative card")
      (let [completed (stage! project "complete")
            state (stage-state project)
            runs (fs/path project ".swarmforge" "completion-hook-runs")]
        (is (zero? (:exit completed)) (str (:err completed) (:out completed)))
        (is (= :completion
               (get-in state [:complete :completion-policy :hook :kind])))
        (is (= "completed" (get-in state [:complete :hook :status])))
        (is (true? (get-in state [:complete :hook :administrative])))
        (is (= ["completion"]
               (str/split-lines (slurp (str runs))))
            "the pre-completion gate is not run again as a post-completion hook"))
      (finally
        (fs/delete-tree forge)))))

(deftest administrative-completion-fails-closed-before-hook-or-promotion
  (doseq [[case-name prepare expected]
          [["dirty-work"
            (fn [project]
              (write-file (fs/path project "uncommitted.txt") "dirty\n"))
            "working tree is not committed"]
           ["failed-hook"
            (fn [project]
              (write-file (fs/path project ".swarmforge"
                                   "fail-administrative-hook") "fail\n"))
            "Administrative hook administrative-verify failed"]
           ["hook-moves-head"
            (fn [project]
              (write-file
               (fs/path project "swarmforge" "hooks" "administrative-verify.sh")
               "#!/bin/sh\nprintf 'changed\\n' >> source.txt\n")
              (commit-all! project "hook leaves tracked work"))
            "working tree is not committed"]
           ["mismatched-board"
            (fn [project]
              (let [file (fs/path project ".swarmforge" "board" "tasks.tsv")
                    rows (str/split-lines (slurp (str file)))
                    changed
                    (mapv (fn [line]
                            (let [[name lane created updated _ audit]
                                  (str/split line #"\t" -1)]
                              (str/join "\t" [name lane created updated
                                              "different-task-id" audit])))
                          rows)]
                (write-file file (str (str/join "\n" changed) "\n"))))
            "does not match active card"]]]
    (let [{:keys [forge project] :as fixture}
          (approved-admin-project)]
      (try
        (queued-card! fixture "waiting-next-card")
        (prepare project)
        (let [refused (stage! project "complete")
              state (stage-state project)
              rows (board-rows project)]
          (is (not (zero? (:exit refused))) case-name)
          (is (str/includes? (str (:err refused) (:out refused)) expected)
              case-name)
          (is (not= "done" (:lane (first (filter #(= "publish-artifact" (:name %))
                                                 rows))))
              "the administrative card stays active")
          (is (= "queued" (:lane (first (filter #(= "waiting-next-card" (:name %))
                                                rows))))
              "the queued successor is not promoted")
          (is (nil? (:complete state)) case-name)
          (is (not (fs/exists?
                    (fs/path project ".swarmforge" "completion-hook-runs")))
              "the normal completion hook does not run after refusal"))
        (finally
          (fs/delete-tree forge))))))

(deftest administrative-policies-fail-closed-unless-approved-and-exact
  (testing "missing, extra and malformed stage declarations are refused at proposal"
    (doseq [bad [{:reason "short"
                  :waived-stages ["code" "clean"]
                  :hook {:kind :verification :event "administrative-verify"}}
                 {:reason "extra"
                  :waived-stages ["spec" "code" "clean" "release"]
                  :hook {:kind :verification :event "administrative-verify"}}
                 {:reason "bad hook"
                  :waived-stages ["spec" "code" "clean"]
                  :hook {:kind :verification :event "card-complete"}}
                 {:reason "contradictory"
                  :waived-stages ["spec" "code" "clean"]
                  :hook {:kind :completion :event "administrative-verify"}}]]
      (let [{:keys [forge project]} (project-fixture)
            policy-file (fs/path forge "bad-policy.edn")
            note (fs/path forge "note.md")]
        (try
          (write-file policy-file (pr-str bad))
          (write-file note (task-note "bad" "must be refused"))
          (let [result
                (route! forge "propose" (str project) "bad" (str note)
                        "--administrative-policy" (str policy-file))]
            (is (not (zero? (:exit result))))
            (is (not (str/blank? (str (:err result) (:out result))))))
          (is (not (fs/directory?
                    (fs/path forge ".swarmforge" "route-proposals"))))
          (finally
            (fs/delete-tree forge)))))
    (let [{:keys [forge project]} (project-fixture)
          policy-file (fs/path forge "malformed-policy.edn")
          note (fs/path forge "malformed-note.md")]
      (try
        (write-file policy-file "{:reason")
        (write-file note (task-note "malformed" "must be refused"))
        (let [result
              (route! forge "propose" (str project) "malformed" (str note)
                      "--administrative-policy" (str policy-file))]
          (is (not (zero? (:exit result))))
          (is (str/includes? (str (:err result) (:out result))
                             "malformed EDN")))
        (finally
          (fs/delete-tree forge)))))

  (testing "an unapproved declaration cannot be selected at promotion"
    (let [fixture (project-fixture)
          proposal-id (propose-admin! fixture "pending-administrative")
          file (fs/path (:forge fixture) ".swarmforge" "route-proposals"
                        (str proposal-id ".edn"))
          proposal (edn/read-string (slurp (str file)))]
      (try
        ;; A forged binding attempt needs a task id; making the pending record
        ;; match one still cannot turn it into an approval.
        (write-file file (pr-str (assoc proposal :task-id "task-pending")))
        (let [result
              (board! (:project fixture) "route"
                      "--name" "pending-administrative"
                      "--task-id" "task-pending"
                      "--text" "note\n")]
          (is (not (zero? (:exit result))))
          (is (str/includes? (str (:err result) (:out result))
                             "not approved"))
          (is (empty? (board-rows (:project fixture)))))
        (finally
          (fs/delete-tree (:forge fixture))))))

  (testing "a revoked policy and a changed stage contract fail closed"
    (let [{:keys [forge project] :as fixture} (approved-admin-project)]
      (try
        (let [file (fs/path forge ".swarmforge" "route-proposals"
                            (str (:proposal-id fixture) ".edn"))
              proposal (edn/read-string (slurp (str file)))]
          (write-file file
                      (pr-str (assoc proposal
                                     :invalidated-at (str (java.time.Instant/now))
                                     :invalidated-reason "operator revoked")))
          (let [refused (stage! project "complete")]
            (is (not (zero? (:exit refused))))
            (is (str/includes? (str (:err refused) (:out refused))
                               "no longer approved"))
            (is (nil? (:complete (stage-state project))))))
      (finally
        (fs/delete-tree forge))))

  (testing "changing the required stage contract contradicts an approved waiver"
    (let [{:keys [forge project] :as fixture} (approved-admin-project)
          config (card-lifecycle/load-config project)
          changed (update config :stages
                           (fn [stages]
                             (conj (vec stages)
                                   {:name "new-required"
                                    :runs [["true"]]
                                    :stamp ["source.txt"]})))]
      (try
        (write-file (fs/path project "stages.edn") (pr-str changed))
        (commit-all! project "add a required stage")
        (let [refused (stage! project "complete")]
          (is (not (zero? (:exit refused))))
          (is (str/includes? (str (:err refused) (:out refused))
                             "must waive exactly"))
          (is (nil? (:complete (stage-state project)))))
        (finally
          (fs/delete-tree (:forge fixture))))))

  (testing "completion cannot select or invent a waiver"
    (let [{:keys [forge project]} (approved-admin-project)
          policy-file (fs/path forge "operator-only-policy.edn")
          state-file (fs/path project ".swarmforge" "stages" "agent.edn")]
      (try
        (write-file policy-file (pr-str (policy {:kind :completion
                                                :event "card-complete"})))
        (let [selected (stage! project "complete"
                               "--administrative-policy" (str policy-file))]
          (is (not (zero? (:exit selected))))
          (is (str/includes? (str (:err selected) (:out selected))
                             "Unknown option")))
        (let [state (edn/read-string (slurp (str state-file)))]
          (write-file state-file
                      (pr-str
                       (assoc state
                              :administrative-policy
                              (policy {:kind :completion
                                       :event "card-complete"}))))
          (let [invented (stage! project "complete")]
            (is (not (zero? (:exit invented))))
            (is (str/includes? (str (:err invented) (:out invented))
                               "does not match")))
          (is (nil? (:complete (edn/read-string (slurp (str state-file)))))))
        (finally
          (fs/delete-tree forge)))))))

(defn create-answer-record!
  [project proposal-id digest]
  (let [request-id "req-admin-adoption"
        answer (fs/path project "tmp" "admin-adoption-answer.txt")
        dashboard (fs/path scripts "pack_dashboard_request.bb")]
    (run-script project dashboard "create"
                "--root" (str project)
                "--id" request-id
                "--body" (str "Adopt administrative policy for " proposal-id))
    (write-file answer
                (str "approve " proposal-id " with policy sha256 " digest "\n"))
    (let [answered
          (run-script project dashboard "answer" request-id (str answer)
                      "--without-quick-reply")]
      (is (zero? (:exit answered)) (str (:err answered) (:out answered))))
    request-id))

(deftest operator-adoption-recovers-one-pre-feature-active-card
  (let [{:keys [forge project]} (project-fixture)
        note (fs/path forge "admin-note.md")
        _ (write-file note (task-note "administrative-adoption"
                                     "uses the explicit operator adoption path"))
        proposed (route! forge "propose" (str project)
                         "administrative-adoption" (str note))
        proposal-id (second (re-find #"PROPOSED: (\S+)" (:out proposed)))]
    (try
      (is (zero? (:exit proposed)) (:err proposed))
      (is (zero? (:exit (commit-route!
                         {:forge forge :project project} proposal-id))))
      (commit-all! project "pre-feature active card")
      (let [active (first (board-rows project))
            old-card {:name "previous-card"
                      :id "previous-task"
                      :display "previous-card"
                      :lane "done"}
            state-file (fs/path project ".swarmforge" "stages" "agent.edn")]
        ;; This is the preserved state left by the pre-feature promotion: the
        ;; active board card is unbound and the old card is still at :complete.
        (write-file state-file
                    (pr-str {:task "agent"
                             :card old-card
                             :complete {:tree "old-tree"
                                        :card old-card
                                        :operator_acceptance {:status :none}}
                             :proposals {}
                             :stages {"code" {:input_hash "old-input"}}}))
        (let [refused (stage! project "complete")]
          (is (not (zero? (:exit refused)))
              "canonical completion cannot self-adopt an active card"))

        (let [policy-file (fs/path forge "adoption-policy.edn")
              value {:reason "Publish an existing operator-reviewed hook commit"
                     :waived-stages ["spec" "code" "clean"]
                     :hook {:kind :verification
                            :event "administrative-verify"}}
              digest
              (card-lifecycle/policy-digest
               (card-lifecycle/validate-policy project
                                               (card-lifecycle/load-config project)
                                               value))]
          (write-file policy-file (pr-str value))
          (let [approval-id (create-answer-record!
                             project proposal-id digest)
                adopted
                (route! forge "adopt-administrative" proposal-id
                        "--project" "agent"
                        "--card" (:name active)
                        "--task-id" (:task-id active)
                        "--policy" (str policy-file)
                        "--approval" approval-id)
                bound (stage-state project)]
            (is (zero? (:exit adopted)) (str (:err adopted) (:out adopted)))
            (is (= (:task-id active) (get-in bound [:card :id])))
            (is (= "forgelet.administrative-policy/v1"
                   (get-in bound [:administrative-policy :schema])))
            (is (= "operator-adopted"
                   (name (get-in bound [:administrative-policy-approval
                                        :origin]))))
            (is (= "old-tree"
                   (get-in bound [:completion-history "previous-task"
                                  :tree]))))

          (testing "a different card, free-form words and an inexact answer are refused"
            (let [wrong-card
                  (route! forge "adopt-administrative" proposal-id
                          "--project" "agent"
                          "--card" "some-other-card"
                          "--task-id" (:task-id active)
                          "--policy" (str policy-file)
                          "--approval" "req-admin-adoption")
                  words
                  (route! forge "adopt-administrative" proposal-id
                          "--project" "agent"
                          "--card" (:name active)
                          "--task-id" (:task-id active)
                          "--policy" (str policy-file)
                          "--operator-said" "approve")]
              (is (not (zero? (:exit wrong-card))))
              (is (not (zero? (:exit words))))))
          (let [completed (stage! project "complete")
                final-state (stage-state project)]
            (is (zero? (:exit completed))
                (str (:err completed) (:out completed)))
            (is (= "done" (:lane (first (filter
                                         #(= (:task-id active) (:task-id %))
                                         (board-rows project))))))
            (is (= :administrative-waiver
                   (get-in final-state [:complete :completion-policy :kind]))))))
    (finally
      (fs/delete-tree forge)))))
