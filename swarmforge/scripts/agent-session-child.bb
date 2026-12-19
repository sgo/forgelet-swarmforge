#!/usr/bin/env bb

(ns agent-session-child
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(def process-schema "forgelet.agent-process/v1")
(def exit-schema "forgelet.agent-exit/v1")

(defn start-identity [pid]
  (let [result (sh/sh "ps" "-o" "lstart=" "-p" (str pid))]
    (when (zero? (:exit result))
      (not-empty (str/trim (:out result))))))

(defn atomic-write! [file value]
  (fs/create-dirs (fs/parent file))
  (let [temporary (fs/create-temp-file
                   {:dir (fs/parent file)
                    :prefix (str "." (fs/file-name file) ".")})]
    (try
      (spit (str temporary) (str (pr-str value) "\n"))
      (fs/move temporary file
               {:replace-existing true :atomic-move true})
      (catch Throwable error
        (fs/delete-if-exists temporary)
        (throw error)))))

(defn inherited-process [env-loader agent-command]
  (let [builder (java.lang.ProcessBuilder.
                 (java.util.ArrayList.
                  ["bash" (str env-loader) (str agent-command)]))]
    (.inheritIO builder)
    (.start builder)))

(defn run-foreground!
  [env-loader agent-command generation state-dir]
  (let [process-file (fs/path state-dir "agent-process.edn")
        exit-file (fs/path state-dir "agent-exit.edn")
        process (inherited-process env-loader agent-command)
        pid (.pid process)
        identity (start-identity pid)]
    (atomic-write!
     process-file
     {:schema process-schema
      :generation generation
      :pid pid
      :start_identity (or identity "")
      :state :running})
    (let [exit-status (.waitFor process)]
      (atomic-write!
       exit-file
       {:schema exit-schema
        :generation generation
        :pid pid
        :exit_status exit-status})))
  (loop []
    (Thread/sleep 60000)
    (recur)))

(defn -main [& args]
  (when-not (= 4 (count args))
    (binding [*out* *err*]
      (println "usage: agent-session-child.bb ENV_LOADER COMMAND GENERATION STATE_DIR"))
    (System/exit 64))
  (apply run-foreground! args))

(when (= (str *file*) (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
