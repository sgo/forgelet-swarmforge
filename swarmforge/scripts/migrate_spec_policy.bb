#!/usr/bin/env bb

(ns migrate-spec-policy
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(load-file (str (fs/path (fs/parent (fs/absolutize *file*))
                         "project_policy.bb")))

(def target-policy "family")
(def tracked-paths ["stages.edn" "swarmforge/spec-policy.conf"])
(def canonical-hook-name "agent-pre-commit.sh")

(defn canonical-hook []
  (fs/path (fs/parent (fs/absolutize *file*)) canonical-hook-name))

(defn fail! [message & data]
  (throw (ex-info message (merge {:exit 1} (apply hash-map data)))))

(defn git [root & args]
  (apply sh/sh
         (concat ["git" "-C" (str root)]
                 args)))

(defn git-out! [root args message]
  (let [result (apply git root args)]
    (when-not (zero? (:exit result))
      (fail! message
             :stderr (str/trim (:err result))
             :stdout (str/trim (:out result))))
    (str/trim (:out result))))

(defn git-path-blob [root revision path]
  (let [result (git root "rev-parse" "--verify"
                    (str revision ":" path))]
    (when (zero? (:exit result))
      (str/trim (:out result)))))

(defn blob-id [root text]
  (let [result (git root "hash-object" "--stdin" :in text)]
    (when-not (zero? (:exit result))
      (fail! "Could not hash migration target"
             :stderr (str/trim (:err result))))
    (str/trim (:out result))))

(defn read-bounded-regular [file label maximum]
  (when (or (fs/sym-link? file)
            (not (fs/regular-file? file))
            (> (fs/size file) maximum))
    (fail! (str label " must be a bounded, regular, non-symlink file")))
  (slurp (str file)))

(defn source-policy-state [root]
  (let [file (project-policy/policy-file root)]
    (cond
      (fs/sym-link? file) (fail! "spec-policy.conf must not be a symlink")
      (fs/exists? file) "project"
      :else "absent")))

(defn validate-board! [root project-name]
  (let [file (fs/path root ".swarmforge" "board" "tasks.tsv")]
    (when (fs/exists? file)
      (let [text (read-bounded-regular file "board tasks" 1048576)
            rows (->> (str/split-lines text)
                      (remove str/blank?))]
        (doseq [row rows]
          (let [[name lane _created _updated task-id]
                (str/split row #"\t" -1)]
            (when (or (str/blank? (or name ""))
                      (str/blank? (or lane ""))
                      (str/blank? (or task-id "")))
              (fail! "Project board contains a malformed card row"))))
        (let [blocking
              (->> rows
                   (map #(str/split % #"\t" -1))
                   (remove #(= project-name (first %)))
                   (remove #(= "done" (second %)))
                   (mapv (fn [parts]
                           (str (first parts) " ("
                                (second parts) ")"))))]
          (when (seq blocking)
            (fail! (str "Migration requires no active or queued cards: "
                        (str/join ", " blocking)))))))))

(defn validate-project-root! [root]
  (when-not (fs/directory? root)
    (fail! (str "Project root not found: " root)))
  (let [canonical (fs/canonicalize root)
        git-root (git-out! root ["rev-parse" "--show-toplevel"]
                           "Project is not a Git worktree")]
    (when-not (= (str canonical) git-root)
      (fail! "Migration requires the root of a Git project checkout"))
    (when-not (and (fs/regular-file? (fs/path root ".swarmforge" "single-agent"))
                   (not (fs/sym-link? (fs/path root ".swarmforge" "single-agent"))))
      (fail! "Migration requires a single-agent project"))
    canonical))

(defn validate-clean-head! [root]
  (let [status (git root "status" "--porcelain=v1"
                    "--untracked-files=all")]
    (when-not (zero? (:exit status))
      (fail! "Could not inspect the project worktree"))
    (when-not (str/blank? (:out status))
      (fail! "Migration requires a clean working tree and index")))
  (let [commit (git-out! root ["rev-parse" "--verify" "HEAD^{commit}"]
                         "Migration requires a committed HEAD")
        tree (git-out! root ["rev-parse" "HEAD^{tree}"]
                       "Migration requires a committed HEAD tree")]
    {:commit commit :tree tree}))

(defn read-stages [root]
  (let [file (fs/path root "stages.edn")
        text (read-bounded-regular file "stages.edn" 1048576)]
    (try
      (edn/read-string text)
      (catch Exception error
        (fail! "stages.edn is malformed: " (.getMessage error))))))

(defn atomic-write! [file text permissions]
  (fs/create-dirs (fs/parent file))
  (let [temporary (fs/create-temp-file
                   {:dir (fs/parent file)
                    :prefix ".migrate-spec-policy."})]
    (try
      (spit (str temporary) text)
      (fs/set-posix-file-permissions temporary permissions)
      (fs/move temporary file
               {:replace-existing true :atomic-move true})
      (catch Throwable error
        (fs/delete-if-exists temporary)
        (throw error)))))

(defn restore-file! [file original-text]
  (if (nil? original-text)
    (fs/delete-if-exists file)
    (atomic-write! file original-text "rw-r--r--")))

(defn reset-staged-paths! [root]
  (apply git root
         (concat ["reset" "-q" "HEAD" "--"]
                 tracked-paths)))

(defn validate-hook-source! [file]
  (let [text (read-bounded-regular file "pre-commit hook" 2097152)]
    (when-not (and (str/includes? text project-policy/migration-schema)
                   (str/includes? text
                                  ".swarmforge/spec-policy-migration.conf"))
      (fail! "The supplied pre-commit hook does not support policy migration"))
    text))

(defn validate-staged! [root expected-policy-blob expected-stages-blob]
  (let [staged (->> (git-out! root ["diff" "--cached" "--name-only"]
                              "Could not inspect staged migration files")
                    str/split-lines
                    (remove str/blank?)
                    (sort)
                    vec)]
    (when-not (= ["stages.edn" "swarmforge/spec-policy.conf"] staged)
      (fail! "Migration must stage exactly stages.edn and swarmforge/spec-policy.conf"))
    (when-not (= expected-stages-blob
                 (git-path-blob root "" "stages.edn"))
      (fail! "Staged stages.edn does not match the canonical Family graph"))
    (when-not (= expected-policy-blob
                 (git-path-blob root "" "swarmforge/spec-policy.conf"))
      (fail! "Staged spec-policy.conf does not match target family policy"))))

(defn migration-record [source target template-state language
                       policy-blob stages-blob
                       source-policy-blob source-stages-blob]
  (let [order
        [["schema" project-policy/migration-schema]
         ["source_policy" source]
         ["target_policy" target-policy]
         ["source_commit" (:commit target)]
         ["source_tree" (:tree target)]
         ["source_policy_blob" (or source-policy-blob "absent")]
         ["source_stages_blob" source-stages-blob]
         ["target_policy_blob" policy-blob]
         ["target_stages_blob" stages-blob]
         ["template_state" template-state]
         ["language" (or language "absent")]
         ["migrated_at" (str (java.time.Instant/now))]]]
    order))

(defn render-record [entries]
  (str (str/join "\n" (map (fn [[key value]] (str key "=" value)) entries))
       "\n"))

(defn rollback! [root hook-file original-hook
                 stages-file original-stages
                 policy-file original-policy
                 record-file]
  (reset-staged-paths! root)
  (restore-file! stages-file original-stages)
  (restore-file! policy-file original-policy)
  (if original-hook
    (atomic-write! hook-file original-hook "rwxr-xr-x")
    (fs/delete-if-exists hook-file))
  (fs/delete-if-exists record-file))

(defn migrate! [root target]
  (when-not (= target-policy target)
    (fail! "Only --target family is supported"))
  (let [hook (canonical-hook)
        root (validate-project-root! (fs/absolutize root))
        _ (validate-clean-head! root)
        config (read-stages root)
        _ (project-policy/validate-project-stage-config! config)
        project-name (:task config)
        _ (when-not (and (string? project-name)
                         (not (str/blank? project-name)))
            (fail! "stages.edn needs a non-empty :task name"))
        _ (validate-board! root project-name)
        source-policy (source-policy-state root)
        policy (try
                 (project-policy/read-policy root)
                 (catch Exception error
                   (fail! (or (ex-message error)
                              "Invalid spec-policy configuration"))))
        _ (when (= :family policy)
            (fail! "Project is already on the Family-spec policy"))
        template-state (try
                         (project-policy/detected-template-state root config)
                         (catch Exception error
                           (fail! (or (ex-message error)
                                      "Project template state is ambiguous"))))
        language (project-policy/read-language root)
        family-config (try
                        (project-policy/family-stage-config
                         template-state config)
                        (catch Exception error
                          (fail! (or (ex-message error)
                                     "Project stages cannot migrate"))))
        head (validate-clean-head! root)
        source-stages-blob (or (git-path-blob root "HEAD" "stages.edn")
                               (fail! "HEAD has no stages.edn blob"))
        source-policy-blob (when (= "project" source-policy)
                             (or (git-path-blob
                                  root "HEAD" "swarmforge/spec-policy.conf")
                                 (fail! "HEAD has no spec-policy.conf blob")))
        stages-text (project-policy/render-edn family-config)
        policy-text (project-policy/policy-content :family)
        target-stages-blob (blob-id root stages-text)
        target-policy-blob (blob-id root policy-text)
        stages-file (fs/path root "stages.edn")
        policy-file (project-policy/policy-file root)
        record-file (project-policy/migration-record-file root)
        hook-file (fs/path root ".git" "hooks" "pre-commit")
        original-stages (slurp (str stages-file))
        original-policy (when (fs/exists? policy-file)
                          (slurp (str policy-file)))
        original-hook (when (or (fs/exists? hook-file)
                                (fs/sym-link? hook-file))
                        (when (or (fs/sym-link? hook-file)
                                  (not (fs/regular-file? hook-file)))
                          (fail! "The existing pre-commit hook is not a regular file"))
                        (slurp (str hook-file)))
        hook-text (validate-hook-source! hook)
        entries (migration-record source-policy head template-state language
                                  target-policy-blob target-stages-blob
                                  source-policy-blob source-stages-blob)
        record-text (render-record entries)]
    (try
      (atomic-write! stages-file stages-text "rw-r--r--")
      (atomic-write! policy-file policy-text "rw-r--r--")
      (let [added (apply git root
                         (concat ["add" "--"] tracked-paths))]
        (when-not (zero? (:exit added))
          (fail! "Could not stage migration files"
                 :stderr (str/trim (:err added)))))
      (validate-staged! root target-policy-blob target-stages-blob)
      (atomic-write! record-file record-text "rw-------")
      (atomic-write! hook-file hook-text "rwxr-xr-x")
      (println (str "MIGRATED: " source-policy " -> family"))
      (println (str "source commit: " (:commit head)))
      (println (str "template: " template-state))
      (println (str "language: " (or language "unchanged/absent")))
      (println "staged files: stages.edn, swarmforge/spec-policy.conf")
      (println (str "provenance: "
                    (fs/relativize root record-file)))
      (println "Review the staged tree, then run: git commit -m \"Migrate project to Family-spec policy\"")
      {:source source-policy
       :target target-policy
       :commit (:commit head)
       :tree (:tree head)
       :template template-state
       :policy_blob target-policy-blob
       :stages_blob target-stages-blob}
      (catch Throwable error
        (rollback! root hook-file original-hook
                   stages-file original-stages
                   policy-file original-policy
                   record-file)
        (throw error)))))

(defn parse-args [args]
  (loop [remaining args options {}]
    (cond
      (empty? remaining) options
      (not (contains? #{"--root" "--target"} (first remaining)))
      (fail! (str "Unknown migration option: " (first remaining)))
      (nil? (second remaining))
      (fail! (str (first remaining) " needs a value"))
      :else
      (recur (nnext remaining)
             (assoc options
                    (keyword (subs (first remaining) 2))
                    (second remaining))))))

(defn -main [& args]
  (let [{:keys [root target]} (parse-args args)]
    (when-not (and root target)
      (fail! "Usage: migrate_spec_policy.bb --root DIR --target family"))
    (migrate! root target)
    (flush)))

(when (= (str *file*) (System/getProperty "babashka.file"))
  (try
    (apply -main *command-line-args*)
    (catch Exception error
      (binding [*out* *err*]
        (println (str "migrate-spec-policy: "
                      (or (ex-message error) "migration failed"))))
      (System/exit (or (:exit (ex-data error)) 1)))))
