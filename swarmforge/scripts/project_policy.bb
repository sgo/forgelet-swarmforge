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

(defn write-policy! [root value]
  (let [policy (policy-value value)
        file (policy-file root)
        text (str "# Forgelet project specification policy.\n"
                  policy-key "=" (name policy) "\n")]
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

(defn remove-feature-inputs [stage]
  (update stage :stamp
          (fn [inputs]
            (vec (remove #(contains? #{:features "features"} %) inputs)))))

(defn acceptance-command? [command]
  (let [parts (if (string? command) [command] command)]
    (boolean
     (some #(str/includes? (str %) "scripts/run-acceptance-tests.sh")
           parts))))

(defn remove-acceptance-evidence [stage]
  (update stage :evidence
          (fn [evidence]
            (vec (remove #(= "target/acceptance/acceptance.log" %)
                         (or evidence []))))))

(defn language-only-mutation-stage [template-kind stage]
  (let [stage (-> stage
                  remove-feature-inputs
                  (update :stamp
                          (fn [inputs]
                            (vec (remove #(contains? #{"acceptance"
                                                      "scripts/run-acceptance-tests.sh"}
                                                    %)
                                         inputs)))))]
    (if (= "java-maven" template-kind)
      (assoc stage
             :runs [["mvn" "-Pwith-mutation-tests"
                     "-DoutputFormats=XML,HTML" "verify"]]
             :evidence ["target/pit-reports/mutations.xml"])
      stage)))

(defn family-stage [template-kind stage]
  (let [name (:name stage)]
    (cond
      (= name "spec") nil

      (= name "harden")
      (language-only-mutation-stage template-kind stage)

      (and (= template-kind "java-maven")
           (contains? #{"qa" "verify"} name))
      (-> stage
          remove-feature-inputs
          remove-acceptance-evidence
          (update :runs (fn [runs]
                          (vec (remove acceptance-command? runs))))
          (update :stamp
                  (fn [inputs]
                    (vec (remove #(contains? #{"acceptance"
                                              "scripts/run-acceptance-tests.sh"}
                                            %)
                                 inputs)))))

      :else
      (remove-feature-inputs stage))))

(defn family-stage-config [template-kind config]
  (when-not (and (map? config)
                 (seq (:stages config)))
    (throw (ex-info "stages.edn has no stages"
                    {:reason :stages-invalid})))
  (let [stages (->> (:stages config)
                    (keep #(family-stage template-kind %))
                    vec)]
    (when-not (some #(= "harden" (:name %)) stages)
      (throw (ex-info "Family-spec stages.edn needs a harden stage"
                      {:reason :stages-invalid})))
    (when (some #(= "spec" (:name %)) stages)
      (throw (ex-info "Family-spec stages.edn must not have a spec stage"
                      {:reason :stages-invalid})))
    (assoc config :stages stages)))

(defn project-stage-config [config]
  (when-not (some #(= "spec" (:name %)) (:stages config))
    (throw (ex-info "Project-spec stages.edn needs a spec stage"
                    {:reason :stages-invalid})))
  config)

(defn write-edn! [file value]
  (let [temporary (fs/create-temp-file
                   {:dir (fs/parent file)
                    :prefix ".project-policy-stages."})]
    (try
      (spit (str temporary)
            (with-out-str
              (binding [pprint/*print-right-margin* 100]
                (pprint/pprint value))))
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
