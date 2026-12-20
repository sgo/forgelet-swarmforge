#!/usr/bin/env bb

(ns project-policy
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def policy-file-name "spec-policy.conf")
(def policy-directory "swarmforge")
(def policy-key "spec_policy")
(def policy-values #{"project" "family"})
(def migration-record-name "spec-policy-migration.conf")
(def migration-schema "forgelet.spec-policy-migration/v1")

(defn migration-record-file [root]
  (fs/path root ".swarmforge" migration-record-name))

(defn policy-file [root]
  (fs/path root policy-directory policy-file-name))

(defn policy-value [value]
  (let [text (cond
               (keyword? value) (name value)
               (string? value) (str/trim value)
               :else nil)]
    (when-not (contains? policy-values text)
      (throw (ex-info
              (str "Invalid spec_policy value: expected project or family")
              {:reason :spec-policy-invalid :value value})))
    (keyword text)))

(defn active-policy-lines [text]
  (->> (str/split-lines (str/replace (or text "") #"\r$" ""))
       (map str/trim)
       (remove #(or (str/blank? %)
                    (str/starts-with? % "#")))
       vec))

(defn parse-policy [text]
  (let [lines (active-policy-lines text)]
    (when-not (= 1 (count lines))
      (throw (ex-info
              "Invalid spec-policy configuration: expected one spec_policy=project|family line"
              {:reason :spec-policy-invalid})))
    (let [[_ value] (re-matches #"spec_policy=(project|family)"
                                (first lines))]
      (when-not value
        (throw (ex-info
                "Invalid spec-policy configuration: expected spec_policy=project|family"
                {:reason :spec-policy-invalid})))
      (keyword value))))

(defn read-policy
  "Read the committed project policy. A missing file keeps the backward-compatible
  project policy; a present but malformed, linked or unreadable file fails closed."
  [root]
  (let [file (policy-file root)]
    (if-not (fs/exists? file)
      :project
      (do
        (when (or (fs/sym-link? file)
                  (not (fs/regular-file? file))
                  (> (fs/size file) 4096))
          (throw (ex-info
                  "Invalid spec-policy configuration: policy file must be regular, non-symlink and bounded"
                  {:reason :spec-policy-invalid})))
        (parse-policy (slurp (str file)))))))

(defn family? [root]
  (= :family (read-policy root)))

(defn policy-content [value]
  (let [policy (policy-value value)]
    (str "# Forgelet project specification policy.\n"
         policy-key "=" (name policy) "\n")))

(defn write-policy! [root value]
  (let [policy (policy-value value)
        file (policy-file root)
        text (policy-content policy)]
    (fs/create-dirs (fs/parent file))
    (let [temporary (fs/create-temp-file
                     {:dir (fs/parent file)
                      :prefix ".spec-policy."})]
      (try
        (spit (str temporary) text)
        (fs/move temporary file
                 {:replace-existing true :atomic-move true})
        (catch Throwable error
          (fs/delete-if-exists temporary)
          (throw error))))
    policy))

(defn render-edn [value]
  (with-out-str
    (binding [pprint/*print-right-margin* 100]
      (pprint/pprint value))))

(defn project-gherkin-input? [input]
  (contains? #{:features "features" "acceptance"
               "scripts/run-acceptance-tests.sh"}
             input))

(defn remove-project-gherkin-inputs [stage]
  (if (contains? stage :stamp)
    (update stage :stamp
            (fn [inputs]
              (vec (remove project-gherkin-input? inputs))))
    stage))

(defn project-gherkin-command? [command]
  (let [parts (if (string? command) [command] command)]
    (boolean
     (some #(or (str/includes? (str %) "scripts/run-acceptance-tests.sh")
                (str/includes? (str %) "gherkin-mutation"))
           parts))))

(defn project-gherkin-evidence? [path]
  (let [text (str path)]
    (or (str/includes? text "target/acceptance/")
        (str/includes? text "target/gherkin-mutation/"))))

(defn remove-project-gherkin [stage]
  (cond-> (remove-project-gherkin-inputs stage)
    (contains? stage :runs)
    (update :runs
            (fn [runs]
              (vec (remove project-gherkin-command? runs))))

    (contains? stage :evidence)
    (update :evidence
            (fn [evidence]
              (vec (remove project-gherkin-evidence?
                           (or evidence [])))))))

(defn family-stage [stage]
  (let [name (:name stage)]
    (cond
      (= name "spec") nil

      (= name "harden")
      (remove-project-gherkin stage)

      (contains? #{"qa" "verify"} name)
      (remove-project-gherkin stage)

      :else
      (remove-project-gherkin stage))))

(defn validate-stage-config! [config]
  (when-not (and (map? config)
                 (sequential? (:stages config))
                 (seq (:stages config)))
    (throw (ex-info "stages.edn must contain a non-empty :stages list"
                    {:reason :stages-invalid})))
  (let [stages (:stages config)]
    (when-not (every? map? stages)
      (throw (ex-info "Every stage must be an EDN map"
                      {:reason :stages-invalid})))
    (let [names (map :name stages)]
      (when-not (every? #(and (string? %) (not (str/blank? %))) names)
        (throw (ex-info "Every stage needs a non-empty string :name"
                        {:reason :stages-invalid})))
      (when-not (= (count names) (count (distinct names)))
        (throw (ex-info "Stage names must be unique"
                        {:reason :stages-invalid}))))
    config))

(defn validate-project-stage-config! [config]
  (validate-stage-config! config)
  (let [stages (:stages config)
        specs (filter #(= "spec" (:name %)) stages)
        hardens (filter #(= "harden" (:name %)) stages)]
    (when-not (= 1 (count specs))
      (throw (ex-info
              "Project-spec migration needs exactly one spec stage"
              {:reason :stages-invalid})))
    (when (:optional (first specs))
      (throw (ex-info "The spec stage must be required"
                      {:reason :stages-invalid})))
    (when-not (= 1 (count hardens))
      (throw (ex-info
              "Project-spec migration needs exactly one harden stage"
              {:reason :stages-invalid})))
    (when (:optional (first hardens))
      (throw (ex-info "The harden stage must be required"
                      {:reason :stages-invalid})))
    (when-not (some #(and (not (:optional %))
                          (not= "spec" (:name %)))
                    stages)
      (throw (ex-info
              "Project-spec migration needs a required implementation stage"
              {:reason :stages-invalid})))
    config))

(defn family-stage-config [template-kind config]
  (when-not (contains? #{"generic" "java-maven"} template-kind)
    (throw (ex-info "template state must be generic or java-maven"
                    {:reason :stages-invalid})))
  (validate-project-stage-config! config)
  (let [stages (->> (:stages config)
                    (keep family-stage)
                    vec)
        harden (some #(when (= "harden" (:name %)) %) stages)]
    (when-not (and harden
                   (not (:optional harden))
                   (seq (:runs harden)))
      (throw (ex-info
              "Family-spec stages.edn needs a harden stage with language mutation"
                      {:reason :stages-invalid})))
    (when (some #(= "spec" (:name %)) stages)
      (throw (ex-info "Family-spec stages.edn must not have a spec stage"
                      {:reason :stages-invalid})))
    (assoc config :stages stages)))

(defn project-stage-config [config]
  (validate-project-stage-config! config)
  config)

(defn placeholder-stage? [stage]
  (some (fn [command]
          (let [parts (if (string? command) [command] command)]
            (some #(str/includes? (str %) "scripts/stage-placeholder.sh")
                  parts)))
        (:runs stage)))

(defn read-language [root]
  (let [file (fs/path root "swarmforge" "language.conf")]
    (when (or (fs/exists? file) (fs/sym-link? file))
      (when (or (fs/sym-link? file)
                (not (fs/regular-file? file))
                (> (fs/size file) 4096))
        (throw (ex-info "Invalid language.conf"
                        {:reason :language-invalid})))
      (let [value (str/trim (slurp (str file)))]
        (when (or (str/blank? value)
                  (re-find #"[\r\n]" value))
          (throw (ex-info "Invalid language.conf"
                          {:reason :language-invalid})))
        value))))

(defn detected-template-state [root config]
  (let [language (read-language root)
        maven? (or (fs/regular-file? (fs/path root "pom.xml"))
                   (fs/regular-file? (fs/path root ".mvn" "maven.config"))
                   (fs/directory? (fs/path root "acceptance" "src" "test" "java")))
        placeholders? (some placeholder-stage? (:stages config))]
    (cond
      placeholders? "generic"

      (and language maven? (not= "Java" language))
      (throw (ex-info
              "Project language and Maven template evidence conflict"
              {:reason :template-ambiguous}))

      (or maven? (= "Java" language)) "java-maven"

      :else "generic")))

(defn write-edn! [file value]
  (let [temporary (fs/create-temp-file
                   {:dir (fs/parent file)
                    :prefix ".project-policy-stages."})]
    (try
      (spit (str temporary)
            (render-edn value))
      (fs/move temporary file
               {:replace-existing true :atomic-move true})
      (catch Throwable error
        (fs/delete-if-exists temporary)
        (throw error)))))

(defn initial-stage-lane [root config]
  (if (family? root)
    (or (some (fn [stage]
                (when (and (not (:optional stage))
                           (not= "spec" (:name stage)))
                  (some-> (:name stage) str not-empty)))
              (:stages config))
        (throw (ex-info
                "Family-spec project has no implementation stage"
                {:reason :stages-invalid})))
    "spec"))

(defn configure! [root policy template-kind]
  (let [policy (policy-value policy)
        file (fs/path root "stages.edn")
        _ (when-not (fs/regular-file? file)
            (throw (ex-info "stages.edn is missing" {:reason :stages-invalid})))
        config (try
                 (edn/read-string (slurp (str file)))
                 (catch Exception error
                   (throw (ex-info "stages.edn is malformed"
                                   {:reason :stages-invalid}
                                   error))))
        configured (if (= policy :family)
                     (family-stage-config template-kind config)
                     (project-stage-config config))]
    (when (= policy :family)
      (write-edn! file configured))
    (write-policy! root policy)
    configured))

(defn option [args name]
  (second (drop-while #(not= name %) args)))

(defn -main [& args]
  (let [command (first args)
        root (or (option args "--root")
                 (throw (ex-info "--root is required" {:exit 1})))
        policy (or (option args "--spec-policy")
                   (throw (ex-info "--spec-policy is required" {:exit 1})))
        template-kind (or (option args "--template-kind") "generic")]
    (when-not (#{"generic" "java-maven"} template-kind)
      (throw (ex-info "--template-kind must be generic or java-maven"
                      {:exit 1})))
    (case command
      "configure" (configure! root policy template-kind)
      (throw (ex-info "Usage: project_policy.bb configure --root DIR --spec-policy project|family --template-kind generic|java-maven"
                      {:exit 1})))))

(when (= (str *file*) (System/getProperty "babashka.file"))
  (try
    (apply -main *command-line-args*)
    (catch Exception error
      (binding [*out* *err*]
        (println (str "project_policy: "
                      (or (ex-message error) "configuration failed"))))
      (System/exit (or (:exit (ex-data error)) 1)))))
