#!/usr/bin/env bb

(ns mcp-only-allowlist
  (:require [babashka.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.file Files]))

(def default-relative-path "swarmforge/mcp-only-projects.conf")
(def project-re #"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

(defn fail! [message]
  (binding [*out* *err*]
    (println (str "mcp-only-allowlist: " message)))
  (System/exit 1))

(defn option [args name]
  (loop [remaining args]
    (cond
      (empty? remaining) nil
      (= (first remaining) name)
      (or (second remaining) (fail! (str name " needs a value")))
      :else (recur (next remaining)))))

(defn symbolic-link? [path]
  (Files/isSymbolicLink (fs/path path)))

(defn allowlist-path [forge]
  (let [raw (or (not-empty (System/getenv "SWARMFORGE_MCP_ONLY_ALLOWLIST"))
                (str (fs/path forge default-relative-path)))]
    (when (re-find #"[\p{Cc}\p{Cf}]" raw)
      (fail! "SWARMFORGE_MCP_ONLY_ALLOWLIST contains an unsafe character"))
    (when-not (fs/absolute? raw)
      (fail! "SWARMFORGE_MCP_ONLY_ALLOWLIST must be an absolute path"))
    (fs/normalize (fs/absolutize raw))))

(defn validate! [forge]
  (when-not (fs/directory? forge)
    (fail! "forge root is not a directory"))
  (let [path (allowlist-path forge)
        parent (fs/parent path)]
    (when-not (fs/directory? parent)
      (fail! "allowlist parent directory is missing"))
    (when (symbolic-link? parent)
      (fail! "allowlist parent directory must not be a symlink"))
    (when (symbolic-link? path)
      (fail! "allowlist must not be a symlink"))
    (when (and (fs/exists? path)
               (not (fs/regular-file? path)))
      (fail! "allowlist must be a regular file"))
    path))

(defn entry? [line project]
  (let [line (str/trim line)]
    (and (not (str/blank? line))
         (not (str/starts-with? line "#"))
         (= line project))))

(defn contains-project? [path project]
  (and (fs/regular-file? path)
       (some #(entry? % project)
             (str/split-lines (slurp (str path))))))

(defn append-entry! [path project]
  (let [parent (fs/parent path)
        original (when (fs/regular-file? path) (slurp (str path)))
        separator (if (or (str/blank? original)
                          (str/ends-with? original "\n"))
                    ""
                    "\n")
        text (str (or original "") separator project "\n")
        tmp (fs/create-temp-file {:dir parent
                                  :prefix ".mcp-only-projects."})]
    (try
      (spit (str tmp) text)
      (if (fs/regular-file? path)
        (fs/set-posix-file-permissions
         tmp (fs/posix-file-permissions path))
        (fs/set-posix-file-permissions tmp "rw-r--r--"))
      (fs/move tmp path {:replace-existing true :atomic-move true})
      (finally
        (fs/delete-if-exists tmp)))))

(defn add-project! [path project]
  (if (contains-project? path project)
    "unchanged"
    (do
      (append-entry! path project)
      "added")))

(defn -main [& args]
  (let [mode (first args)
        forge (some-> (option args "--forge") fs/absolutize)
        project (option args "--project")]
    (when-not forge
      (fail! "--forge is required"))
    (let [path (validate! forge)]
      (case mode
        "contains"
        (do
          (when-not (re-matches project-re (str project))
            (fail! "project must be a validated slug"))
          (println (if (contains-project? path project) "true" "false")))

        "check"
        (println (str path))

        "add"
        (do
          (when-not (re-matches project-re (str project))
            (fail! "project must be a validated slug"))
          (println (add-project! path project)))

        (fail! "usage: mcp_only_allowlist.bb <contains|check|add> --forge <dir> [--project <slug>]")))))

(apply -main *command-line-args*)

