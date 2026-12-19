#!/usr/bin/env bb

(ns card-lifecycle
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str])
  (:import [java.math BigInteger]
           [java.nio.channels FileChannel]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]))

(load-file (str (fs/path (fs/parent *file*) "project_policy.bb")))

(def policy-schema "forgelet.administrative-policy/v1")
(def policy-input-keys #{:reason :waived-stages :hook})
(def policy-keys (conj policy-input-keys :schema))
(def hook-keys #{:kind :event})
(def hook-event-re #"[a-z][a-z0-9-]{0,63}")
(def ^:dynamic *held-state-locks* nil)

(defn now []
  (str (java.time.Instant/now)))

(defn fail! [message data]
  (throw (ex-info message (merge {:exit 1} data))))

(defn single-agent? [root]
  (fs/regular-file? (fs/path root ".swarmforge" "single-agent")))

(defn existing-stages-file [root]
  (some #(when (fs/regular-file? %) %)
        [(fs/path root "stages.edn")
         (fs/path root ".swarmforge" "stages.edn")
         (fs/path root "swarmforge" "stages.edn")]))

(defn stages-file [root]
  (or (existing-stages-file root)
      (fail! "No stages.edn in the project" {:reason :stages-missing})))

(defn load-config [root]
  (let [file (stages-file root)
        config (try
                 (edn/read-string (slurp (str file)))
                 (catch Exception _
                   (fail! "Project stages.edn is malformed"
                          {:reason :stages-malformed})))]
    (when-not (and (map? config) (seq (:stages config)))
      (fail! "Project stages.edn has no stages"
             {:reason :stages-malformed}))
    (assoc config :file (str file))))

(defn initial-route-lane [root]
  (if (project-policy/family? root)
    (project-policy/initial-stage-lane root (load-config root))
    "spec"))

(defn required-stage-names [config]
  (->> (:stages config)
       (remove :optional)
       (map :name)
       (map str)
       vec))

(defn state-file [root task]
  (fs/path root ".swarmforge" "stages" (str task ".edn")))

(defn atomic-write-edn! [file value]
  (fs/create-dirs (fs/parent file))
  (let [temporary (fs/create-temp-file {:dir (fs/parent file)
                                        :prefix ".card-state."})]
    (try
      (spit (str temporary) (with-out-str (pp/pprint value)))
      (fs/move temporary file {:replace-existing true :atomic-move true})
      (catch Throwable error
        (fs/delete-if-exists temporary)
        (throw error)))))

(defn load-state [root task]
  (let [file (state-file root task)]
    (if (fs/regular-file? file)
      (try
        (let [state (edn/read-string (slurp (str file)))]
          (when-not (map? state)
            (fail! "Project stage state is malformed"
                   {:reason :stage-state-malformed}))
          state)
        (catch clojure.lang.ExceptionInfo error
          (throw error))
        (catch Exception _
          (fail! "Project stage state is malformed"
                 {:reason :stage-state-malformed})))
      {:task task :proposals {} :stages {}})))

(defn save-state! [root task state]
  (atomic-write-edn! (state-file root task) state))

(defn snapshot-state [root task]
  (let [file (state-file root task)]
    (when (fs/regular-file? file)
      (slurp (str file)))))

(defn restore-state! [root task snapshot]
  (let [file (state-file root task)]
    (if snapshot
      (do
        (fs/create-dirs (fs/parent file))
        (let [temporary (fs/create-temp-file {:dir (fs/parent file)
                                              :prefix ".card-state-restore."})]
          (spit (str temporary) snapshot)
          (fs/move temporary file {:replace-existing true :atomic-move true})))
      (fs/delete-if-exists file))))

(defn state-lock-file [root task]
  (fs/path root ".swarmforge" "stages"
           (str "." task ".complete.lock")))

(defn state-lock-token [root task]
  (str (try
         (fs/canonicalize (fs/absolutize root))
         (catch Exception _
           (fs/absolutize root)))
       "\t" task))

(defn state-lock-held? [root task]
  (or (contains? (or *held-state-locks* #{}) (state-lock-token root task))
      (= (state-lock-token root task)
         (System/getenv "SWARMFORGE_STAGE_STATE_LOCK_HELD"))))

(defn with-state-lock
  ([root f]
   (if-let [_ (existing-stages-file root)]
     (let [config (load-config root)
           task (:task config)]
       (with-state-lock root task f))
     (f)))
  ([root task f]
   (if (state-lock-held? root task)
     (f)
     (let [lock-file (state-lock-file root task)
           token (state-lock-token root task)]
       (fs/create-dirs (fs/parent lock-file))
       (with-open [channel
                   (FileChannel/open
                    lock-file
                    (into-array OpenOption [StandardOpenOption/CREATE
                                           StandardOpenOption/WRITE]))]
         (let [lock (.lock channel)]
           (try
             (binding [*held-state-locks*
                       (conj (or *held-state-locks* #{}) token)]
               (f))
             (finally
               (.close lock)))))))))

(defn sha256 [^bytes bytes]
  (let [digest (.digest
                (java.security.MessageDigest/getInstance "SHA-256")
                bytes)]
    (format "%064x" (BigInteger. 1 digest))))

(defn canonical-hook [hook]
  (into (sorted-map) hook))

(defn canonical-policy [policy]
  (into (sorted-map)
        {:schema policy-schema
         :reason (:reason policy)
         :waived-stages (vec (:waived-stages policy))
         :hook (canonical-hook (:hook policy))}))

(defn policy-digest [policy]
  (sha256 (.getBytes (pr-str (canonical-policy policy)) "UTF-8")))

(defn normalize-hook-kind [value]
  (let [kind (cond
               (keyword? value) value
               (string? value) (keyword value)
               :else nil)]
    (when-not (contains? #{:completion :verification} kind)
      (fail! (str "Administrative hook kind must be completion or verification")
             {:reason :administrative-policy-invalid}))
    kind))

(defn validate-policy [root config raw]
  (when-not (map? raw)
    (fail! "Administrative policy must be an EDN map"
           {:reason :administrative-policy-invalid}))
  (let [keys (set (keys raw))
        schema (:schema raw)]
    (when (and (contains? keys :schema)
               (not= policy-schema schema))
      (fail! (str "Administrative policy schema must be " policy-schema)
             {:reason :administrative-policy-invalid}))
    (when-not (or (= keys policy-input-keys)
                  (= keys policy-keys))
      (fail! "Administrative policy must contain only reason, waived-stages and hook"
             {:reason :administrative-policy-invalid})))
  (let [reason (some-> (:reason raw) str str/trim)
        waived (:waived-stages raw)
        hook (:hook raw)
        required (required-stage-names config)]
    (when (or (str/blank? (or reason ""))
              (> (count reason) 500)
              (re-find #"[\p{Cc}\p{Cf}]" reason))
      (fail! "Administrative policy reason must be one bounded line of at most 500 characters"
             {:reason :administrative-policy-invalid}))
    (when-not (and (vector? waived)
                   (every? #(and (string? %) (not (str/blank? %))) waived)
                   (= (count waived) (count (distinct waived)))
                   (= (set waived) (set required)))
      (fail! (str "Administrative policy must waive exactly these required stages: "
                  (str/join ", " required))
             {:reason :administrative-policy-invalid}))
    (when-not (and (map? hook)
                   (= hook-keys (set (keys hook))))
      (fail! "Administrative policy hook must contain exactly kind and event"
             {:reason :administrative-policy-invalid}))
    (let [kind (normalize-hook-kind (:kind hook))
          event (:event hook)]
      (when-not (and (string? event)
                     (re-matches hook-event-re event))
        (fail! "Administrative policy hook event is invalid"
               {:reason :administrative-policy-invalid}))
      (when (and (= kind :completion)
                 (not= event "card-complete"))
        (fail! "A completion hook policy must name the card-complete event"
               {:reason :administrative-policy-invalid}))
      (when (and (= kind :verification)
                 (= event "card-complete"))
        (fail! "Use hook kind completion for card-complete"
               {:reason :administrative-policy-invalid}))
      (canonical-policy
       {:schema policy-schema
        :reason reason
        :waived-stages required
        :hook {:kind kind :event event}}))))

(defn load-policy-file [root path]
  (when (str/blank? (or path ""))
    (fail! "Administrative policy file is missing"
           {:reason :administrative-policy-invalid}))
  (let [file (fs/absolutize path)]
    (when (or (not (fs/regular-file? file))
              (Files/isSymbolicLink file))
      (fail! "Administrative policy must be a regular, non-symlink file"
             {:reason :administrative-policy-invalid}))
    (when (> (fs/size file) 16384)
      (fail! "Administrative policy file is too large"
             {:reason :administrative-policy-invalid}))
    (let [raw (try
                (edn/read-string (slurp (str file)))
                (catch Exception _
                  (fail! "Administrative policy file is malformed EDN"
                         {:reason :administrative-policy-invalid})))]
      (validate-policy root (load-config root) raw))))

(defn policy-presentation [policy digest]
  (str "administrative policy " policy-schema "\n"
       "reason: " (:reason policy) "\n"
       "waived stages: " (str/join ", " (:waived-stages policy)) "\n"
       "hook: " (name (get-in policy [:hook :kind]))
       " event " (get-in policy [:hook :event]) "\n"
       "sha256: " digest))

(defn board-file [root]
  (fs/path root ".swarmforge" "board" "tasks.tsv"))

(defn board-rows [root]
  (let [file (board-file root)]
    (if (fs/regular-file? file)
      (->> (str/split-lines (slurp (str file)))
           (remove str/blank?)
           (mapv (fn [line]
                   (let [[name lane created updated task-id audit]
                         (str/split line #"\t" -1)]
                     {:name name
                      :lane lane
                      :created created
                      :updated updated
                      :id (or (not-empty task-id) name)
                      :display name
                      :audit (or audit "0")}))))
      [])))

(defn active-card [root config]
  (let [active (->> (board-rows root)
                    (remove #(contains? #{"done" "queued"} (:lane %)))
                    (remove #(= (:task config) (:name %)))
                    vec)]
    (when (empty? active)
      (fail! "Could not select the routed board card: no active cards"
             {:reason :active-card-missing}))
    (when (> (count active) 1)
      (fail! (str "More than one active card: "
                  (str/join ", " (map :name active)))
             {:reason :active-card-ambiguous}))
    (first active)))

(defn same-card? [left right]
  (and (map? left)
       (map? right)
       (not (str/blank? (str (:id left))))
       (= (str (:id left)) (str (:id right)))
       (= (str (:name left)) (str (:name right)))))

(defn valid-instant? [value]
  (and (string? value)
       (try
         (java.time.Instant/parse value)
         true
         (catch Exception _ false))))

(defn approval-source-valid? [source]
  (and (map? source)
       (not (str/blank? (str (:kind source))))
       (not (str/blank? (str (:via source))))))

(defn proposal-status [proposal]
  (cond
    (or (not (str/blank? (str (or (:invalidated-at proposal) ""))))
        (not (str/blank? (str (or (:invalidated-reason proposal) "")))))
    :invalidated

    (or (not (str/blank? (str (or (:superseded-at proposal) ""))))
        (not (str/blank? (str (or (:superseded-by proposal) "")))))
    :superseded

    (and (valid-instant? (:consumed-at proposal))
         (valid-instant? (:approved-at proposal)))
    :approved

    :else :pending))

(defn read-proposal [file]
  (try
    (let [value (edn/read-string (slurp (str file)))]
      (when (map? value) value))
    (catch Exception _ nil)))

(defn owning-forge [root]
  (let [project (fs/absolutize root)
        projects (fs/parent project)
        forge (when projects (fs/parent projects))]
    (when (and projects
               (= "projects" (str (fs/file-name projects))))
      forge)))

(defn proposal-files [forge]
  (let [dir (fs/path forge ".swarmforge" "route-proposals")]
    (if (fs/directory? dir)
      (->> (fs/list-dir dir)
           (filter #(and (fs/regular-file? %)
                         (not (Files/isSymbolicLink %))
                         (str/ends-with? (str (fs/file-name %)) ".edn")))
           (sort-by str)
           vec)
      [])))

(defn canonical-project [value]
  (try
    (str (fs/canonicalize (fs/path value)))
    (catch Exception _ nil)))

(defn proposals-for-card [root card]
  (let [forge (owning-forge root)
        project (canonical-project root)]
    (if-not (and forge project)
      []
      (->> (proposal-files forge)
           (keep read-proposal)
           (filter #(and (= project (canonical-project (:project %)))
                         (= (str (:name %)) (str (:name card)))
                         (= (str (:task-id %)) (str (:id card)))))
           vec))))

(defn approved-administrative-binding [root config card]
  (let [matches (proposals-for-card root card)
        admin (filterv #(or (contains? % :administrative-policy)
                            (contains? % :approved-administrative-policy)
                            (contains? % :approved-administrative-policy-digest))
                       matches)]
    (when (> (count admin) 1)
      (fail! (str "More than one administrative policy proposal names "
                  (:name card) " (" (:id card) ")")
             {:reason :administrative-policy-ambiguous}))
    (when-let [proposal (first admin)]
      (when-not (= :approved (proposal-status proposal))
        (fail! (str "Administrative policy for " (:name card)
                    (if (= :invalidated (proposal-status proposal))
                      " is no longer approved"
                      " is not approved"))
               {:reason :administrative-policy-unapproved}))
      (when-not (and (approval-source-valid? (:approval-source proposal))
                     (not (str/blank? (str (:approved-by proposal))))
                     (not (str/blank? (str (:approved-text proposal)))))
        (fail! "Route-card approval evidence is incomplete"
               {:reason :administrative-policy-unapproved}))
      (let [declared (:administrative-policy proposal)
            declared-digest (:administrative-policy-digest proposal)
            approved (:approved-administrative-policy proposal)
            approved-digest
            (:approved-administrative-policy-digest proposal)
            policy (validate-policy root config declared)
            digest (policy-digest policy)]
        (when-not (and (= policy (validate-policy root config approved))
                       (= declared policy)
                       (= approved policy)
                       (= declared-digest digest)
                       (= approved-digest digest))
          (fail! "Administrative policy does not match its approved declaration"
                 {:reason :administrative-policy-invalid}))
        (when-not (and (valid-instant?
                        (:administrative-policy-approved-at proposal))
                       (approval-source-valid?
                        (:administrative-policy-approval-source proposal)))
          (fail! "Administrative policy approval source is missing"
                 {:reason :administrative-policy-unapproved}))
        {:policy policy
         :policy-digest digest
         :proposal-id (:id proposal)
         :approved-at (:administrative-policy-approved-at proposal)
         :approval-source (:administrative-policy-approval-source proposal)
         :origin (:administrative-policy-origin proposal)}))))

(defn preparation-for-card [root card]
  (if (single-agent? root)
    (if (existing-stages-file root)
      (let [config (load-config root)]
        {:config config
         :binding (approved-administrative-binding root config card)})
      (let [administration-declared?
            (some #(or (contains? % :administrative-policy)
                       (contains? % :approved-administrative-policy)
                       (contains? % :approved-administrative-policy-digest))
                  (proposals-for-card root card))]
        (when administration-declared?
          ;; Let the normal validation produce the bounded stages-missing
          ;; explanation; a waiver is never valid without a stage contract.
          (load-config root))
        {:config nil :binding nil}))
    {:config nil :binding nil}))

(defn validate-card-binding! [root card]
  (preparation-for-card root card)
  card)

(defn completion-history-with-state [state]
  (if-let [complete (:complete state)]
    (let [id (or (get-in complete [:card :id])
                 (get-in state [:card :id]))]
      (if (str/blank? (str id))
        state
        (update state :completion-history
                (fn [history]
                  (assoc (or history {})
                         id
                         (cond-> complete
                           (seq (:stages state))
                           (assoc :stage-records (:stages state))))))))
    state))

(defn bind-card-state [root config state card preparation]
  (let [previous-card (:card state)
        changed? (and previous-card
                      (not (same-card? previous-card card)))
        state (if changed?
                (completion-history-with-state
                 (assoc state :stages {} :running nil))
                state)
        existing-policy (:administrative-policy state)
        binding (:binding preparation)
        policy (:policy binding)
        approval (when binding
                   (select-keys binding
                                [:proposal-id :policy-digest :approved-at
                                 :approval-source :origin]))]
    (when (and existing-policy
               (not changed?)
               (nil? binding))
      (fail! (str "Administrative policy for " (:name card)
                  " is no longer approved")
             {:reason :administrative-policy-revoked}))
    (when (and existing-policy
               policy
               (not= existing-policy policy))
      (fail! "Bound administrative policy differs from its approved proposal"
             {:reason :administrative-policy-contradictory}))
    (cond-> (assoc state
                   :card card
                   :card_task_id (:task-id config))
      binding
      (assoc :administrative-policy policy
             :administrative-policy-approval approval)

      (and (not binding) changed?)
      (dissoc :administrative-policy :administrative-policy-approval))))

(defn bind-active-card! [root config state]
  (if (single-agent? root)
    (let [card (active-card root config)
          preparation (preparation-for-card root card)]
      (bind-card-state root config state card preparation))
    state))

(defn bind-promoted-card! [root card]
  (when (single-agent? root)
    (if-not (existing-stages-file root)
      (preparation-for-card root card)
      (with-state-lock
       root
       (fn []
         (let [config (load-config root)
               active (active-card root config)]
           (when-not (same-card? card active)
             (fail! (str "Promoted card " (:name card)
                         " does not match the active board card")
                    {:reason :promoted-card-mismatch}))
           (let [state (load-state root (:task config))
                 preparation (preparation-for-card root active)
                 bound (bind-card-state root config state active preparation)]
             (save-state! root (:task config) bound)
             bound)))))))

(defn adopt-active-card! [root]
  (when-not (single-agent? root)
    (fail! "Administrative card adoption requires a single-agent project"
           {:reason :administrative-policy-invalid}))
  (with-state-lock
   root
   (fn []
     (let [config (load-config root)
           card (active-card root config)
           state (load-state root (:task config))
           preparation (preparation-for-card root card)
           bound (bind-card-state root config state card preparation)]
       (save-state! root (:task config) bound)
       {:card card
        :state bound}))))

(defn current-active-card-matches? [root config state]
  (try
    (let [active (active-card root config)]
      (same-card? active (:card state)))
    (catch Exception _
      false)))

(defn completion-belongs-to-current-card? [state]
  (let [complete (:complete state)
        card (:card state)]
    (and (map? complete)
         (same-card? (:card complete) card))))
