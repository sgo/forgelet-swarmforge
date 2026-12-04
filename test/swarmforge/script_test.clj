(ns swarmforge.script-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [swarmforge.hermetic :as hermetic]))

(deftest dsh-acp-probe-proves-the-hermetic-runner-boundary
  (let [result (sh/sh "node" "--test"
                      (str (fs/path (fs/cwd)
                                    "test" "swarmforge"
                                    "dsh_acp_probe.test.mjs"))
                      :dir (str (fs/cwd)))]
    (is (zero? (:exit result))
        (str (:err result) (:out result)))))

(def repo-root (fs/cwd))
(def scripts-dir (fs/path repo-root "swarmforge" "scripts"))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn run
  [{:keys [dir env ok?]} & args]
  (hermetic/guard! dir args)
  (hermetic/with-isolated-codex-home
    dir env
    (fn [env]
      (let [result (apply sh/sh
                          (concat args
                                  [:dir (str dir)
                                   :env (merge
                                         {"PATH" (System/getenv "PATH")
                                          "GIT_CONFIG_NOSYSTEM" "1"}
                                         env)]))]
        (when (and (not (false? ok?)) (not= 0 (:exit result)))
          (throw (ex-info (str "Command failed: " (str/join " " args))
                          (assoc result :args args))))
        result))))

(defn symlink-dashboard-command! [bin command]
  (when-let [target (fs/which command)]
    (let [link (fs/path bin command)]
      (when-not (fs/exists? link)
        (fs/create-sym-link link target)))))

(defn dashboard-path-without-browser-launcher [root]
  (let [bin (fs/path root "dashboard-bin")]
    (fs/create-dirs bin)
    (doseq [command ["bb" "tmux" "lsof" "ps" "kill" "uname" "sh" "zsh" "dirname"]]
      (symlink-dashboard-command! bin command))
    (str bin)))

(defn dashboard-path-with-fake-browser-launcher [root]
  (let [bin (fs/path root "dashboard-bin")
        marker (fs/path root "browser-opened")]
    (write-file (fs/path bin "open")
                (str "#!/bin/sh\nprintf '%s\\n' \"$*\" >> \""
                     marker "\"\n"))
    (run {:dir root} "chmod" "+x" (str (fs/path bin "open")))
    {:path (str bin ":" (System/getenv "PATH"))
     :marker marker}))

(defn init-repo! [root]
  (run {:dir root} "git" "init" "-q")
  (run {:dir root} "git" "config" "user.email" "test@example.com")
  (run {:dir root} "git" "config" "user.name" "Test User")
  (write-file (fs/path root "README.md") "initial\n")
  (run {:dir root} "git" "add" "README.md")
  (run {:dir root} "git" "commit" "-q" "-m" "Initial commit"))

(defn tmp-dir []
  ;; A short base rather than TMPDIR: on this machine TMPDIR is /var/folders/<...>/T,
  ;; and a long random suffix plus a socket name runs past the unix socket path limit,
  ;; so every tmux the fixtures start answers "File name too long" - which is how
  ;; a-role-session-says-what-it-serves-in-the-status-bar and the role-session tests
  ;; flaked (2 runs of 3, 2026-09-28). The name stays recognizable for a directory a
  ;; crashing run leaves behind; each test still deletes its own in its finally.
  (fs/create-temp-dir {:dir "/tmp" :prefix "sf-script."}))

(defn script [name]
  (str (fs/path scripts-dir name)))

(declare tmp-dir)

(deftest ordinary-gates-refuse-live-lifecycle-roots
  (let [live-root "/Users/sgo/forgelet-forge"
        fixture (tmp-dir)]
    (try
      (doseq [args [[(script "swarmforge.bb") "--restart-role" live-root "lieutenant"]
                    ["tmux" "-S" (str (fs/path live-root ".swarmforge/tmux-socket"))
                     "kill-session" "-t" "swarmforge-lieutenant"]
                    [(str (fs/path repo-root "get-swarm-forge"))
                     "project-manager"]]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (hermetic/guard! live-root args))))
      (is (hermetic/guard!
           fixture
           [(script "swarmforge.bb") "--restart-role" (str fixture) "lieutenant"]))
      (is (hermetic/guard!
           repo-root [(script "swarmforge.bb") "--test-required-helpers"]))
      (finally
        (fs/delete-tree fixture)))))

(defn role-launch-script [root role]
  (str/trim
   (slurp (str (fs/path root ".swarmforge" "launch-commands"
                       (str role "-1.sh"))))))

(defn tmux-session-names [socket]
  (let [result (run {:dir repo-root :ok? false}
                    "tmux" "-S" socket "list-sessions" "-F" "#{session_name}")]
    (if (zero? (:exit result))
      (->> (str/split-lines (:out result))
           (remove str/blank?)
           sort
           vec)
      [])))

(defn dashboard-http-reachable? [url]
  (try
    (slurp url)
    true
    (catch Exception _
      false)))

(defn dashboard-url-port [url]
  (Long/parseLong (second (re-matches #".*:(\d+)\s*$" (str/trim url)))))

(defn free-port []
  (with-open [socket (doto (java.net.ServerSocket.)
                       (.bind (java.net.InetSocketAddress. "127.0.0.1" 0)))]
    (.getLocalPort socket)))

(defn start-direct-dashboard [root & port-args]
  (let [pb (doto (java.lang.ProcessBuilder.
                  (into [(script "pack_web.sh") "--serve" (str root)] port-args))
             (.directory (java.io.File. (str root))))
        _ (doto (.environment pb)
            (.put "PATH" (System/getenv "PATH"))
            (.put "GIT_CONFIG_NOSYSTEM" "1"))]
    (.start pb)))

(defn wait-for-dashboard-url [root timeout-ms]
  (let [file (fs/path root ".swarmforge" "dashboard-url")
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (fs/regular-file? file) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 50) (recur))))))

(defn stop-direct-dashboard [^java.lang.Process process]
  (when (.isAlive process)
    (.destroyForcibly process)
    (.waitFor process 5 java.util.concurrent.TimeUnit/SECONDS)))

(defn kill-tmux-server! [socket]
  (run {:dir repo-root :ok? false} "tmux" "-S" socket "kill-server"))

(defn open-projects-names [forge]
  (let [file (fs/path forge ".swarmforge" "open-projects")]
    (if (fs/regular-file? file)
      (->> (str/split-lines (slurp (str file)))
           (map str/trim)
           (remove str/blank?)
           vec)
      [])))

(deftest a-started-project-tells-its-forge-it-is-open
  ;; Given a forge with a project in it
  ;; When the project's runtime starts or stops, whichever way it was started
  ;; Then the forge's own list says so - because that file is what the dashboard,
  ;; the phone and the Close guard read, and only the dashboard's own Open wrote
  ;; it before this
  (let [root (tmp-dir)]
    (try
      (let [forge (fs/path root "forge")
            project (fs/path forge "projects" "thing")]
        (write-file (fs/path forge "packs" "keep") "")
        (fs/create-dirs project)
        (write-file (fs/path forge ".swarmforge" "open-projects") "other\n")
        (run {:dir root} (script "swarmforge.bb") "--test-mark-project" (str project) "open")
        (is (= ["other" "thing"] (open-projects-names forge)))
        (run {:dir root} (script "swarmforge.bb") "--test-mark-project" (str project) "closed")
        (is (= ["other"] (open-projects-names forge)))
        (let [modern (fs/path root "modern")
              modern-project (fs/path modern "projects" "thing")]
          (fs/create-dirs (fs/path modern ".swarmforge/project-pack/swarmforge"))
          (fs/create-dirs modern-project)
          (run {:dir root} (script "swarmforge.bb")
               "--test-mark-project" (str modern-project) "open")
          (is (= ["thing"] (open-projects-names modern)))
          (is (= (str modern)
                 (str/trim
                  (:out (run {:dir root} (script "swarmforge.bb")
                             "--test-enclosing-forge" (str modern-project)))))))
        ;; A project composed on its own - a pack installed into a directory - has
        ;; no forge above it, and nothing is written for one.
        (run {:dir root} (script "swarmforge.bb") "--test-mark-project" (str root) "open")
        (is (not (fs/exists? (fs/path root ".swarmforge" "open-projects")))))
      (finally
        (fs/delete-tree root)))))

(deftest a-forge-that-is-up-refuses-a-bare-restart
  ;; Given a forge that is already running with a project open
  ;; When it is started by hand with no arguments
  ;; Then it refuses, names the command that opens one project, and stops nothing -
  ;; a bare start stops every project in the list and empties it, which is a
  ;; restart of the whole forge rather than the way a project opens
  (let [root (tmp-dir)]
    (try
      (let [forge (fs/path root "forge")
            sock (str root "/forge.sock")]
        (write-file (fs/path forge "packs" "keep") "")
        (fs/create-dirs (fs/path forge "projects"))
        (write-file (fs/path forge ".swarmforge" "open-projects") "thing\n")
        (write-file (fs/path forge ".swarmforge" "tmux-socket") (str sock "\n"))
        (run {:dir root} "tmux" "-S" sock "new-session" "-d" "-s" "probe" "sleep" "120")
        (let [result (run {:dir root :ok? false} (script "swarmforge.bb") (str forge))]
          (is (= 1 (:exit result)))
          (is (str/includes? (str (:out result) (:err result)) "--open-project"))
          (is (= ["thing"] (open-projects-names forge))))
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server"))
      (finally
        (fs/delete-tree root)))))

(deftest lifecycle-help-and-option-errors-have-no-side-effects
  (let [command (script "swarmforge.sh")
        expected-options
        ["--restart-forge" "--open-project" "--close-project"
         "--start-project" "--stop-project" "--health" "--health-project"
         "--stop-forge-runtime" "--restart-role" "--restart-dead-roles"]]
    (doseq [option ["-h" "--help"]]
      (let [root (tmp-dir)]
        (try
          (let [result (run {:dir root} command option)]
            (is (zero? (:exit result)) (:err result))
            (doseq [expected expected-options]
              (is (str/includes? (:out result) expected)))
            (is (empty? (fs/list-dir root))))
          (finally
            (fs/delete-tree root)))))

    (doseq [[id args fragment]
            [["unknown" ["--not-a-lifecycle-option"] "Unknown lifecycle option"]
             ["missing-open" ["--open-project"] "requires <forge-root> <project>"]
             ["missing-health" ["--health"] "requires <forge-root>"]]]
      (let [root (tmp-dir)]
        (try
          (let [result (apply run {:dir root :ok? false} command args)
                text (str (:err result) (:out result))]
            (is (not (zero? (:exit result))) id)
            (is (str/includes? text "Usage:") id)
            (is (str/includes? text fragment) id)
            (is (empty? (fs/list-dir root)) id))
          (finally
            (fs/delete-tree root)))))))

(defn write-completion-hook! [root body]
  (let [hook (fs/path root "swarmforge/hooks/card-complete.sh")]
    (write-file hook (str "#!/bin/sh\n" body))
    (run {:dir root} "chmod" "+x" (str hook))
    hook))

(defn write-board-row! [root task lane]
  (write-file (fs/path root ".swarmforge/board/tasks.tsv")
              (format "%s\t%s\t2026-09-25T00:00:00Z\t2026-09-25T00:00:00Z\ttask-id\t0\n"
                      task lane)))

(deftest completion-hook-runs-the-projects-own-script
  ;; Given a project with a finishing step of its own and a card the board calls done
  ;; When the tooling runs the card-complete event for that card
  ;; Then the project's script runs, told which card and which sender, and its output is the tooling's output
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "done")
      (write-completion-hook! root
                              (str "echo \"ran for $SWARMFORGE_TASK from $SWARMFORGE_FROM ($SWARMFORGE_COMMIT)\"\n"
                                   "echo ran > .swarmforge/hook-ran\n"))
      (let [result (run {:dir root} (script "run_hook.sh") "card-complete"
                        "--task" "HTW" "--from" "coder" "--commit" "abc123")]
        (is (zero? (:exit result)) (:err result))
        (is (str/includes? (:out result) "--- hook card-complete (card HTW) from coder abc123 ---"))
        (is (str/includes? (:out result) "ran for HTW from coder (abc123)"))
        (is (str/includes? (:out result) "--- hook card-complete exit 0 ---"))
        (is (fs/exists? (fs/path root ".swarmforge/hook-ran"))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-receives-only-the-documented-context
  ;; Given caller state that is unrelated to a card-complete event
  ;; When the standard runner starts the project's hook
  ;; Then the hook receives the event context, the branch and basic execution
  ;; settings, but not credentials or arbitrary caller variables
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "done")
      (write-completion-hook!
       root
       (str "env | sort > .swarmforge/hook-env\n"
            "git rev-parse --abbrev-ref HEAD > .swarmforge/board-branch\n"))
      (let [branch (str/trim
                    (:out (run {:dir root} "git" "rev-parse" "--abbrev-ref" "HEAD")))
            result (run {:dir root
                         :env {"UNRELATED_CALLER_SECRET" "must-not-reach-hook"
                               "GH_TOKEN" "must-not-reach-hook"}}
                        (script "run_hook.sh") "card-complete"
                        "--task" "HTW" "--from" "stage"
                        "--commit" "abc123" "--role" "agent")
            environment (slurp (str (fs/path root ".swarmforge/hook-env")))
            canonical-root (str (fs/canonicalize root))]
        (is (zero? (:exit result)) (:err result))
        (is (str/includes? environment "SWARMFORGE_EVENT=card-complete\n"))
        (is (str/includes?
             environment
             (str "SWARMFORGE_PROJECT=" canonical-root "\n")))
        (is (str/includes? environment "SWARMFORGE_TASK=HTW\n"))
        (is (str/includes? environment (str "SWARMFORGE_BRANCH=" branch "\n")))
        (is (str/includes? environment "SWARMFORGE_COMMIT=abc123\n"))
        (is (str/includes? environment "SWARMFORGE_FROM=stage\n"))
        (is (str/includes? environment "SWARMFORGE_ROLE=agent\n"))
        (is (str/includes?
             environment
             (str "SWARMFORGE_HOOK="
                  (fs/path canonical-root "swarmforge/hooks/card-complete.sh")
                  "\n")))
        (is (not (str/includes? environment "UNRELATED_CALLER_SECRET")))
        (is (not (str/includes? environment "GH_TOKEN")))
        (is (= branch
               (str/trim
                (slurp (str (fs/path root ".swarmforge/board-branch")))))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-missing-and-non-executable-are-safe
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "done")
      (let [missing (run {:dir root} (script "run_hook.sh")
                         "card-complete" "--task" "HTW")]
        (is (zero? (:exit missing)) (:err missing))
        (is (str/blank? (:out missing)))
        (is (str/blank? (:err missing))))
      (let [hook (fs/path root "swarmforge/hooks/card-complete.sh")]
        (write-file hook "#!/bin/sh\necho ran > .swarmforge/hook-ran\n")
        (run {:dir root} "chmod" "-x" (str hook))
        (let [ignored (run {:dir root} (script "run_hook.sh")
                           "card-complete" "--task" "HTW")]
          (is (zero? (:exit ignored)) (:err ignored))
          (is (str/includes? (:out ignored)
                             (str "HOOK_IGNORED card-complete: "
                                  (fs/canonicalize hook)
                                  " is not executable")))
          (is (not (fs/exists? (fs/path root ".swarmforge/hook-ran"))))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-waits-for-the-board-to-call-the-card-done
  ;; Given the same project with the card still in a role's lane
  ;; When the tooling runs the event for it
  ;; Then the project's script does not run, and the tooling says why
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "coder")
      (write-completion-hook! root "echo ran > .swarmforge/hook-ran\n")
      (let [result (run {:dir root} (script "run_hook.sh") "card-complete"
                        "--task" "HTW" "--from" "coder")]
        (is (zero? (:exit result)) (:err result))
        (is (str/includes? (:out result) "HOOK_DEFERRED card-complete HTW (card lane: coder)"))
        (is (not (fs/exists? (fs/path root ".swarmforge/hook-ran")))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-does-not-run-from-a-role-worktree
  (let [root (tmp-dir)
        worktree (fs/path root ".worktrees" "coder")]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "done")
      (write-completion-hook!
       root
       "echo ran > .swarmforge/hook-ran\n")
      (run {:dir root} "git" "add" ".")
      (run {:dir root} "git" "commit" "-q" "-m" "completion hook")
      (run {:dir root} "git" "worktree" "add" "-q" "-b" "coder"
           (str worktree) "HEAD")
      (let [result (run {:dir worktree} (script "run_hook.sh")
                        "card-complete" "--task" "HTW" "--from" "agent")]
        (is (zero? (:exit result)) (:err result))
        (is (str/blank? (:out result)))
        (is (str/blank? (:err result)))
        (is (not (fs/exists?
                  (fs/path root ".swarmforge" "hook-ran")))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-reports-a-failure-without-failing-the-merge
  ;; Given a project whose finishing step fails
  ;; When the tooling runs the event
  ;; Then it reports the failure and still succeeds itself: the merge has already
  ;; happened, and a failed finishing step never un-merges work
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-board-row! root "HTW" "done")
      (write-completion-hook! root "exit 3\n")
      (let [result (run {:dir root} (script "run_hook.sh") "card-complete"
                        "--task" "HTW" "--from" "coder")]
        (is (zero? (:exit result)) (:err result))
        (is (str/includes? (:out result) "--- hook card-complete exit 3 ---"))
        (is (str/includes? (:out result) "HOOK_FAILED card-complete HTW (exit 3)")))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-fires-when-a-cards-work-lands-on-master
  ;; Given a project the board calls done, a finishing step of its own, and a
  ;; handoff carrying the card's commit
  ;; When the role on master reads it with ready_for_next
  ;; Then the work is merged and the project's finishing step runs for that card
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (let [branch (str/trim (:out (run {:dir root} "git" "rev-parse" "--abbrev-ref" "HEAD")))]
        (run {:dir root} "git" "checkout" "-q" "-b" "work")
        (write-file (fs/path root "work.txt") "work\n")
        (run {:dir root} "git" "add" "work.txt")
        (run {:dir root} "git" "commit" "-q" "-m" "work")
        (let [commit (str/trim (:out (run {:dir root} "git" "rev-parse" "HEAD")))]
          (run {:dir root} "git" "checkout" "-q" branch)
          (write-file (fs/path root ".swarmforge/roles.tsv")
                      (format "sender\tmaster\t%s\tsession\tSender\tcodex\ttask\tforward-only\n" root))
          (doseq [dir [".swarmforge/handoffs/outbox/tmp"
                       ".swarmforge/handoffs/sent"
                       ".swarmforge/handoffs/failed"
                       ".swarmforge/handoffs/inbox/new"
                       ".swarmforge/handoffs/inbox/in_process"
                       ".swarmforge/handoffs/inbox/completed"]]
            (fs/create-dirs (fs/path root dir)))
          (write-board-row! root "HTW" "done")
          (write-file (fs/path root "tasks/HTW.md") "# HTW\n")
          (write-completion-hook! root "echo \"ran for $SWARMFORGE_TASK\" > .swarmforge/hook-ran\n")
          (write-file (fs/path root ".swarmforge/handoffs/inbox/new/50_item.handoff")
                      (str "id: 1\n"
                           "from: coder\n"
                           "to: sender\n"
                           "priority: 50\n"
                           "type: git_handoff\n"
                           "task: HTW\n"
                           "commit: " commit "\n"
                           "\n"
                           "the card's work\n"))
          (let [ready (run {:dir root :env {"SWARMFORGE_ROLE" "sender"}} (script "ready_for_next.sh"))]
            (is (zero? (:exit ready)) (:err ready))
            (is (str/includes? (:out ready) "--- hook card-complete (card HTW) from coder"))
            (is (fs/exists? (fs/path root "work.txt")))
            (is (fs/exists? (fs/path root ".swarmforge/hook-ran"))))))
      (finally
        (fs/delete-tree root)))))

(deftest completion-hook-fires-when-the-last-role-hands-the-card-back-unchanged
  ;; Given a project the board calls done, a finishing step of its own, and a
  ;; handoff from the last role in the pack carrying a commit the master worktree
  ;; already has - which is what a role with nothing to add sends back
  ;; When the role on master reads it
  ;; Then the finishing step still runs, because the board says the card finished,
  ;; not the freshness of the merge: waiting only for a fresh merge left a finished
  ;; card unpushed (saibillx-peppol, 2026-09-30)
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root "work.txt") "work\n")
      (run {:dir root} "git" "add" "work.txt")
      (run {:dir root} "git" "commit" "-q" "-m" "work")
      (let [commit (str/trim (:out (run {:dir root} "git" "rev-parse" "HEAD")))]
        (write-file (fs/path root ".swarmforge/roles.tsv")
                    (format (str "sender\tmaster\t%s\tswarmforge-sender\tSender\tcodex\ttask\tforward-only\n"
                                 "cleaner\tcleaner\t%s/.worktrees/cleaner\tswarmforge-cleaner\tCleaner\tcodex\tbatch\tback-one\n")
                            root root))
        (doseq [dir [".swarmforge/handoffs/outbox/tmp"
                     ".swarmforge/handoffs/sent"
                     ".swarmforge/handoffs/failed"
                     ".swarmforge/handoffs/inbox/new"
                     ".swarmforge/handoffs/inbox/in_process"
                     ".swarmforge/handoffs/inbox/completed"]]
          (fs/create-dirs (fs/path root dir)))
        (write-board-row! root "HTW" "done")
        (write-file (fs/path root "tasks/HTW.md") "# HTW\n")
        (write-completion-hook! root "echo \"ran for $SWARMFORGE_TASK\" > .swarmforge/hook-ran\n")
        (write-file (fs/path root ".swarmforge/handoffs/inbox/new/00_item.handoff")
                    (str "id: 1\n"
                         "from: cleaner\n"
                         "to: sender\n"
                         "priority: 00\n"
                         "type: git_handoff\n"
                         "role: cleaner\n"
                         "task: HTW\n"
                         "commit: " commit "\n"
                         "non-forwarding: true\n"
                         "\n"
                         "nothing to add\n"))
        (let [ready (run {:dir root :env {"SWARMFORGE_ROLE" "sender"}} (script "ready_for_next.sh"))]
          (is (zero? (:exit ready)) (:err ready))
          (is (str/includes? (:out ready) "--- hook card-complete (card HTW) from cleaner"))
          (is (fs/exists? (fs/path root ".swarmforge/hook-ran")))))
      (finally
        (fs/delete-tree root)))))

(deftest handoff-lib-parses-and-prints-handoff-files
  (let [root (tmp-dir)
        handoff-file (fs/path root "task.handoff")]
    (try
      (write-file handoff-file
                  (str "id: 1\n"
                       "from: coder\n"
                       "to: cleaner\n"
                       "priority: 10\n"
                       "type: git_handoff\n"
                       "task: task-alpha\n"
                       "\n"
                       "merge_and_process coder abcdef1234\n"))
      (let [header (run {:dir root} (script "handoff_lib.bb") "header-field" "task.handoff" "task")
            body (run {:dir root} (script "handoff_lib.bb") "body" "task.handoff")
            task (run {:dir root} (script "handoff_lib.bb") "print-task" "task.handoff")]
        (is (str/includes? (:out header) "task-alpha"))
        (is (str/includes? (:out body) "merge_and_process coder abcdef1234"))
        (is (str/includes? (:out task) "TASK: task.handoff"))
        (is (str/includes? (:out task) "FROM: coder"))
        (is (str/includes? (:out task) "TASK_NAME: task-alpha")))
      (finally
        (fs/delete-tree root)))))

(deftest handoff-lib-updates-headers-and-reads-role-state
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (str "coder\tmaster\t" root "\tsession\tCoder\tcodex\ttask\n"
                       "cleaner\tcleaner\t" root "/.worktrees/cleaner\tsession\tCleaner\tcodex\tbatch\n"))
      (write-file (fs/path root ".swarmforge/handoffs/inbox/new/item.handoff")
                  (str "id: 1\n"
                       "from: coder\n"
                       "to: cleaner\n"
                       "priority: 20\n"
                       "type: note\n"
                       "\n"
                       "payload\n"))
      (run {:dir root} (script "handoff_lib.bb") "role-known" "cleaner")
      (run {:dir root} (script "handoff_lib.bb") "set-header" ".swarmforge/handoffs/inbox/new/item.handoff" "dequeued_at" "2026-06-16T00:00:00Z")
      (let [mode (run {:dir root} (script "handoff_lib.bb") "role-receive-mode" "cleaner")
            worktree (run {:dir root} (script "handoff_lib.bb") "role-worktree-name" "cleaner")
            dequeued (run {:dir root} (script "handoff_lib.bb") "header-field" ".swarmforge/handoffs/inbox/new/item.handoff" "dequeued_at")
            seq-1 (run {:dir root} (script "handoff_lib.bb") "next-sequence")
            seq-2 (run {:dir root} (script "handoff_lib.bb") "next-sequence")]
        (is (str/includes? (:out mode) "batch"))
        (is (str/includes? (:out worktree) "cleaner"))
        (is (str/includes? (:out dequeued) "2026-06-16T00:00:00Z"))
        (is (str/includes? (:out seq-1) "000001"))
        (is (str/includes? (:out seq-2) "000002")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-launcher-parses-config-and-writes-state-files
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  (str "# comment\n"
                       "window coder codex master\n"
                       "window cleaner codex cleaner batch\n"))
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (write-file (fs/path root "swarmforge/roles/cleaner.prompt") "cleaner\n")
      (let [result (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (str/includes? (:out result) "coder Coder"))
        (is (str/includes? (:out result) "cleaner Cleaner"))
        (is (str/includes? (:out result) "cleaner batch"))
        (is (str/includes? (:out result) "swarmforge-coder"))
        (is (str/includes? (:out result) "swarmforge-cleaner"))
        (is (fs/exists? (fs/path root ".swarmforge/tmux-socket"))))
      (finally
        (fs/delete-tree root)))))

(defn lieutenant-root! [root marker]
  (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
  (write-file (fs/path root "swarmforge/roles/lieutenant.prompt")
              "Lieutenant prompt.\n")
  (write-file (fs/path root "swarmforge/swarmforge.conf")
              "lieutenant claude\n")
  (case marker
    :modern (fs/create-dirs (fs/path root ".swarmforge/project-pack/swarmforge"))
    :legacy (write-file (fs/path root "packs/keep") "")
    nil))

(defn lieutenant-start-env [root]
  (let [bin (fs/path root "test-bin")
        home (fs/path root "home")
        claude (fs/path bin "claude")]
    (fs/create-dirs home)
    (write-file claude "#!/bin/sh\nexec sleep 120\n")
    (run {:dir root} "chmod" "+x" (str claude))
    {"HOME" (str home)
     "PATH" (str bin ":" (System/getenv "PATH"))
     "SWARMFORGE_AGENT_START_DELAY_MS" "0"
     "SWARMFORGE_PREVENT_SLEEP" "0"
     "SWARMFORGE_TERMINAL" "none"}))

(defn start-and-check-lieutenant! [marker]
  (let [root (tmp-dir)]
    (try
      (lieutenant-root! root marker)
      (let [env (lieutenant-start-env root)
            started (run {:dir root :env env}
                         (script "swarmforge.bb") (str root))
            health (run {:dir root :env env}
                        (script "swarmforge.bb") "--health" (str root))]
        (is (zero? (:exit started)) (str (:err started) (:out started)))
        (is (zero? (:exit health)) (str (:err health) (:out health)))
        (is (= "healthy\n" (:out health)))
        (is (= (= :legacy marker) (fs/exists? (fs/path root "packs"))))
        (is (fs/regular-file? (fs/path root ".swarmforge/dashboard-url")))
        (is (fs/regular-file? (fs/path root ".swarmforge/tmux-socket"))))
      (finally
        (run {:dir root :ok? false}
             (script "swarmforge.bb") "--stop-forge-runtime" (str root))
        (let [socket-file (fs/path root ".swarmforge/tmux-socket")]
          (when (fs/regular-file? socket-file)
            (kill-tmux-server! (str/trim (slurp (str socket-file))))))
        (fs/delete-tree root)))))

(deftest modern-lieutenant-forge-starts-without-packs
  (start-and-check-lieutenant! :modern))

(deftest legacy-lieutenant-forge-still-starts
  (start-and-check-lieutenant! :legacy))

(deftest lieutenant-forge-without-a-marker-fails-closed
  (let [root (tmp-dir)]
    (try
      (lieutenant-root! root nil)
      (let [result (run {:dir root :ok? false}
                        (script "swarmforge.bb") (str root))]
        (is (= 1 (:exit result)))
        (is (str/includes? (str (:err result))
                           "requires .swarmforge/project-pack or a legacy packs/ directory"))
        (is (not (fs/exists? (fs/path root ".swarmforge/tmux-socket")))))
      (finally
        (fs/delete-tree root)))))

(deftest modern-lieutenant-forge-keeps-its-supported-agent-check
  (let [root (tmp-dir)]
    (try
      (lieutenant-root! root :modern)
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  "lieutenant unsupported\n")
      (let [result (run {:dir root :ok? false}
                        (script "swarmforge.bb")
                        "--test-lieutenant-launch-command"
                        (str root))]
        (is (= 1 (:exit result)))
        (is (str/includes? (str (:err result))
                           "Unsupported agent 'unsupported' for lieutenant")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-uses-portable-tmux-socket-dir
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  "window coder codex master\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
      (let [socket-path (str/trim (slurp (str (fs/path root ".swarmforge/tmux-socket"))))]
        (is (str/starts-with? socket-path "/tmp/swarmforge-"))
        (is (not (str/starts-with? socket-path "/private/tmp/"))))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-launcher-rejects-invalid-config
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  (str "window coder codex master\n"
                       "window coder codex other\n"))
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (let [result (run {:dir root :ok? false} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (= 1 (:exit result)))
        (is (str/includes? (:err result) "Duplicate role 'coder'")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-parses-window-invisible
  ;; Given window-invisible specifier codex master
  ;; When --test-parse
  ;; Then specifier is listed and visible? is false
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  "window-invisible specifier codex master\n")
      (write-file (fs/path root "swarmforge/roles/specifier.prompt") "specifier\n")
      (let [result (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (str/includes? (:out result) "specifier"))
        (is (str/includes? (:out result) "invisible")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-required-helpers-include-pack-scripts
  ;; Given the launcher required-helpers list
  ;; When --test-required-helpers
  ;; Then pack_web.sh and pack_board.sh are listed
  (let [result (run {:dir repo-root} (script "swarmforge.bb") "--test-required-helpers")
        names (set (str/split-lines (str/trim (:out result))))]
    (is (contains? names "pack_web.sh"))
    (is (contains? names "pack_board.sh"))
    (is (contains? names "pack_dashboard_request.sh"))
    (is (contains? names "completed_card_report.sh"))))

(defn write-pack-conf! [root conf]
  (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
  (write-file (fs/path root "swarmforge/swarmforge.conf") conf)
  (write-file (fs/path root "swarmforge/roles/specifier.prompt") "specifier\n")
  (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n"))

(deftest swarmforge-launch-plan-starts-pack-web-and-skips-invisible-terminals
  ;; Given window-invisible specifier and a visible coder window
  ;; When --test-launch-plan
  ;; Then pack_web starts, specifier skips Terminal, and coder still opens Terminal
  (let [root (tmp-dir)]
    (try
      (write-pack-conf! root
                        (str "window-invisible specifier codex master\n"
                             "window coder codex coder\n"))
      (let [out (:out (run {:dir root} (script "swarmforge.bb")
                           "--test-launch-plan" (str root)))]
        (is (str/includes? out "pack_web start"))
        (is (str/includes? out "skip-terminal specifier"))
        (is (str/includes? out "open-terminal coder"))
        (is (not (str/includes? out "skip-terminal coder")))
        (is (not (str/includes? out "open-terminal specifier"))))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-fails-without-a-master-worktree
  ;; Given only window coder codex coder
  ;; When --test-parse
  ;; Then exit 1 and error mentions master
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  "window coder codex coder\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (let [result (run {:dir root :ok? false} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (= 1 (:exit result)))
        (is (str/includes? (:err result) "master")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-fails-with-two-master-worktrees
  ;; Given two windows whose worktree is master
  ;; When --test-parse
  ;; Then exit 1 and error mentions master
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  (str "window specifier codex master\n"
                       "window coder codex master\n"))
      (write-file (fs/path root "swarmforge/roles/specifier.prompt") "specifier\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (let [result (run {:dir root :ok? false} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (= 1 (:exit result)))
        (is (str/includes? (:err result) "master")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-terminal-bridge-preserves-adapter-globals
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/scripts/swarm-terminal-adapter.sh")
                  (str "load_terminal_backend() {\n"
                       "  source \"$SCRIPT_DIR/terminal-adapters/$1.sh\"\n"
                       "}\n"))
      (write-file (fs/path root "swarmforge/scripts/terminal-adapters/probe.sh")
                  (str "terminal_open_session() {\n"
                       "  printf '%s\\n' \"$WORKING_DIR|$TMUX_SOCKET|$1|$2|$3\"\n"
                       "}\n"))
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-terminal-bridge"
                        (str root)
                        "probe")]
        (is (str/includes? (:out result) (str root "|")))
        (is (str/includes? (:out result) "|swarmforge-specifier|SwarmForge Specifier|"))
        (is (not (str/includes? (:out result) "cd ''")))
        (is (not (str/includes? (:out result) "-S ''"))))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-agent-start-delay-is-configurable
  (let [default-result (run {:dir repo-root}
                            (script "swarmforge.bb")
                            "--test-agent-start-delay")
        configured-result (run {:dir repo-root
                                :env {"SWARMFORGE_AGENT_START_DELAY_MS" "2750"}}
                               (script "swarmforge.bb")
                               "--test-agent-start-delay")
        invalid-result (run {:dir repo-root
                             :env {"SWARMFORGE_AGENT_START_DELAY_MS" "fast"}}
                            (script "swarmforge.bb")
                            "--test-agent-start-delay")]
    (is (= "1500" (str/trim (:out default-result))))
    (is (= "2750" (str/trim (:out configured-result))))
    (is (= "1500" (str/trim (:out invalid-result))))))

(deftest swarmforge-sleep-prevention-can-be-disabled
  (let [result (run {:dir repo-root
                     :env {"SWARMFORGE_PREVENT_SLEEP" "0"}}
                    (script "swarmforge.bb")
                    "--test-sleep-inhibitor-prefix")]
    (is (= "" (str/trim (:out result))))))

(deftest swarmforge-launcher-parses-extra-cli-args
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  (str "window coder copilot master --yolo\n"
                       "window cleaner copilot cleaner batch --allow-all-tools\n"))
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (write-file (fs/path root "swarmforge/roles/cleaner.prompt") "cleaner\n")
      (let [result (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))]
        (is (str/includes? (:out result) "coder Coder"))
        (is (str/includes? (:out result) "task forward-only --yolo"))
        (is (str/includes? (:out result) "batch forward-only --allow-all-tools")))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-parses-propagation-tokens
  ;; Given omitted, back-one, and back-all after receive-mode, plus extra CLI args
  ;; When --test-parse
  ;; Then omitted is forward-only, tokens round-trip in roles.tsv, extra args still apply
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt")
                  "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf")
                  (str "window specifier grok master\n"
                       "window coder grok coder task --yolo\n"
                       "window refactorer grok refactorer task back-one\n"
                       "window architect grok architect batch back-all --allow-all-tools\n"))
      (write-file (fs/path root "swarmforge/roles/specifier.prompt") "specifier\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (write-file (fs/path root "swarmforge/roles/refactorer.prompt") "refactorer\n")
      (write-file (fs/path root "swarmforge/roles/architect.prompt") "architect\n")
      (let [result (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
            out (:out result)]
        (is (zero? (:exit result)))
        (is (str/includes? out "specifier Specifier"))
        (is (str/includes? out "task forward-only"))
        (is (str/includes? out "task forward-only --yolo"))
        (is (str/includes? out "task back-one"))
        (is (str/includes? out "batch back-all --allow-all-tools"))
        (let [roles (slurp (str (fs/path root ".swarmforge/roles.tsv")))
              lines (str/split-lines roles)]
          (is (str/ends-with? (first lines) "\ttask\tforward-only"))
          (is (str/includes? (nth lines 1) "\ttask\tforward-only"))
          (is (str/ends-with? (nth lines 2) "\ttask\tback-one"))
          (is (str/ends-with? (nth lines 3) "\tbatch\tback-all"))))
      (finally
        (fs/delete-tree root)))))

(deftest handoff-lib-reads-role-propagation
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (str "coder\tmaster\t" root "\tsession\tCoder\tcodex\ttask\n"
                       "cleaner\tcleaner\t" root "\tsession\tCleaner\tcodex\tbatch\tback-one\n"
                       "architect\tarchitect\t" root "\tsession\tArchitect\tcodex\tbatch\tback-all\n"))
      (let [coder (run {:dir root} (script "handoff_lib.bb") "role-propagation" "coder")
            cleaner (run {:dir root} (script "handoff_lib.bb") "role-propagation" "cleaner")
            architect (run {:dir root} (script "handoff_lib.bb") "role-propagation" "architect")]
        (is (str/includes? (:out coder) "forward-only"))
        (is (str/includes? (:out cleaner) "back-one"))
        (is (str/includes? (:out architect) "back-all")))
      (finally
        (fs/delete-tree root)))))

(deftest copilot-launch-command-passes-extra-cli-args
  (let [root (tmp-dir)]
    (try
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-launch-command"
                        (str root)
                        "copilot"
                        "--yolo")
            command (:out result)
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch "copilot -C "))
        (is (re-find #"--name 'SwarmForge Coder' --yolo -i" launch)))
      (finally
        (fs/delete-tree root)))))

(deftest grok-launch-command-passes-initial-prompt
  (let [root (tmp-dir)]
    (try
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-launch-command"
                        (str root)
                        "grok")
            command (:out result)
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch "grok --cwd "))
        (is (str/includes? launch "--permission-mode bypassPermissions"))
        (is (str/includes? launch "--rules \"$(cat "))
        (is (str/includes? launch "--verbatim \"$(cat "))
        (is (str/includes? launch ".swarmforge/prompts/coder.md"))
        (is (fs/exists? (fs/path root ".swarmforge/prompts/coder.md"))))
      (finally
        (fs/delete-tree root)))))

(deftest start-pack-web-drops-stale-dashboard-url
  ;; Given a leftover dashboard-url, pack_web.pid and remembered port from a prior run
  ;; When SwarmForge prepares to start the dashboard
  ;; Then liveness files are removed while the stable port preference remains
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/dashboard-url") "http://127.0.0.1:64002\n")
      (write-file (fs/path root ".swarmforge/dashboard-port") "64002\n")
      (write-file (fs/path root ".swarmforge/pack_web.pid") "99999999\n")
      (let [out (str/trim (:out (run {:dir root}
                                     (script "swarmforge.bb")
                                     "--test-reset-pack-web-state"
                                     (str root))))]
        (is (= "false false" out))
        (is (not (fs/exists? (fs/path root ".swarmforge/dashboard-url"))))
        (is (not (fs/exists? (fs/path root ".swarmforge/pack_web.pid"))))
        (is (= "64002\n" (slurp (str (fs/path root ".swarmforge/dashboard-port"))))))
      (finally
        (fs/delete-tree root)))))

(deftest a-forge-dashboard-is-one-supervised-runtime
  ;; Given a forge with no dashboard running
  ;; When SwarmForge starts its dashboard
  ;; Then one tmux session owns a live dashboard after the launcher exits, and
  ;; stop removes that session and process without touching a sibling session
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        port-file (fs/path state "dashboard-port")
        pid-file (fs/path state "pack_web.pid")]
    (try
      (let [started (run {:dir root}
                         (script "swarmforge.bb")
                         "--test-start-pack-web" (str root))
            url (str/trim (slurp (str url-file)))
            port (second (re-matches #".*:(\d+)$" url))
            pid (str/trim (slurp (str pid-file)))
            status (run {:dir root} (script "swarmforge.bb")
                        "--dashboard-status" (str root))]
        (is (str/includes? (:out started) "Dashboard: "))
        (is (= ["swarmforge-dashboard"] (tmux-session-names socket)))
        (is (= (str port "\n") (slurp (str port-file))))
        (is (zero? (:exit (run {:dir root :ok? false} "kill" "-0" pid))))
        (is (dashboard-http-reachable? url))
        (is (str/includes? (:out status) "supervisor=running"))
        (is (str/includes? (:out status) "process=running")))
      (run {:dir root} "tmux" "-S" socket "new-session" "-d"
           "-s" "dashboard-probe" "sleep" "120")
      (let [stopped (run {:dir root} (script "swarmforge.bb")
                         "--test-stop-pack-web" (str root))]
        (is (str/includes? (:out stopped) "supervisor=stopped"))
        (is (str/includes? (:out stopped) "process=stopped"))
        (is (= ["dashboard-probe"] (tmux-session-names socket)))
        (is (not (fs/exists? url-file)))
        (is (not (fs/exists? pid-file)))
        (is (re-matches #"\d+" (str/trim (slurp (str port-file))))))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest a-forge-dashboard-is-idempotent-and-recovers
  ;; Given a supervised dashboard already serving on its preferred port
  ;; When it is started again, then killed and started a third time
  ;; Then each start leaves exactly one supervisor on the same address
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        port-file (fs/path state "dashboard-port")]
    (try
      (run {:dir root}
           (script "swarmforge.bb") "--test-start-pack-web" (str root))
      (let [first-url (str/trim (slurp (str url-file)))]
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (is (= first-url (str/trim (slurp (str url-file)))))
        (is (= (second (re-matches #".*:(\d+)$" first-url))
               (str/trim (slurp (str port-file)))))
        (is (= ["swarmforge-dashboard"] (tmux-session-names socket)))
        (is (dashboard-http-reachable? first-url))

        (run {:dir root} "tmux" "-S" socket "kill-session"
             "-t" "=swarmforge-dashboard")
        (is (= [] (tmux-session-names socket)))
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (is (= first-url (str/trim (slurp (str url-file)))))
        (is (= (second (re-matches #".*:(\d+)$" first-url))
               (str/trim (slurp (str port-file)))))
        (is (= ["swarmforge-dashboard"] (tmux-session-names socket)))
        (is (dashboard-http-reachable? first-url)))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest a-dashboard-starts-without-a-browser-launcher
  ;; Given a PATH with the dashboard's required tools but no browser launcher
  ;; When the supervised dashboard starts and stops
  ;; Then startup, URL publication, port recording and supervision remain working
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        port-file (fs/path state "dashboard-port")
        restricted-path (dashboard-path-without-browser-launcher root)]
    (try
      (let [started (run {:dir root
                          :env {"PATH" restricted-path
                                "SWARMFORGE_PREVENT_SLEEP" "0"}}
                         (script "swarmforge.bb")
                         "--test-start-pack-web" (str root))
            url (str/trim (slurp (str url-file)))
            port (dashboard-url-port url)]
        (is (str/includes? (:out started) url))
        (is (= (str port "\n") (slurp (str port-file))))
        (is (dashboard-http-reachable? url)))
      (let [stopped (run {:dir root :env {"PATH" restricted-path}}
                         (script "swarmforge.bb")
                         "--test-stop-pack-web" (str root))]
        (is (str/includes? (:out stopped) "supervisor=stopped"))
        (is (str/includes? (:out stopped) "process=stopped")))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest dashboard-start-stop-and-restart-never-invoke-open
  ;; Given a fake `open` first on PATH
  ;; When a dashboard starts, stops and starts again
  ;; Then every run prints its URL and the fake browser launcher is never called
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        {:keys [path marker]} (dashboard-path-with-fake-browser-launcher root)
        env {"PATH" path "SWARMFORGE_PREVENT_SLEEP" "0"}]
    (try
      (let [first (run {:dir root :env env}
                       (script "swarmforge.bb")
                       "--test-start-pack-web" (str root))
            first-url (str/trim (slurp (str url-file)))]
        (is (str/includes? (:out first) first-url))
        (is (dashboard-http-reachable? first-url))
        (is (not (fs/exists? marker))))
      (run {:dir root :env env}
           (script "swarmforge.bb") "--test-stop-pack-web" (str root))
      (is (not (fs/exists? marker)))
      (let [second (run {:dir root :env env}
                        (script "swarmforge.bb")
                        "--test-start-pack-web" (str root))
            second-url (str/trim (slurp (str url-file)))]
        (is (str/includes? (:out second) second-url))
        (is (dashboard-http-reachable? second-url))
        (is (not (fs/exists? marker))))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest standalone-stop-and-start-reuse-the-dashboard-port
  ;; Given a running dashboard stopped and started as separate commands
  ;; Then the live URL disappears while the preferred port survives and returns
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        pid-file (fs/path state "pack_web.pid")
        port-file (fs/path state "dashboard-port")]
    (try
      (run {:dir root}
           (script "swarmforge.bb") "--test-start-pack-web" (str root))
      (let [first-url (str/trim (slurp (str url-file)))
            first-port (dashboard-url-port first-url)]
        (run {:dir root} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (is (not (fs/exists? url-file)))
        (is (not (fs/exists? pid-file)))
        (is (= (str first-port "\n") (slurp (str port-file))))
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (is (= first-url (str/trim (slurp (str url-file)))))
        (is (= (str first-port "\n") (slurp (str port-file)))))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest direct-dashboard-start-honors-and-records-its-persisted-port
  ;; Given a persisted port that is available
  ;; When pack_web starts directly without an explicit port
  ;; Then it binds that port and leaves the preference unchanged
  (let [root (tmp-dir)
        port-file (fs/path root ".swarmforge/dashboard-port")
        preferred (free-port)]
    (try
      (write-file port-file (str preferred "\n"))
      (let [process (start-direct-dashboard root)]
        (try
          (is (wait-for-dashboard-url root 5000) "dashboard-url was written")
          (let [url (str/trim (slurp (str (fs/path root ".swarmforge/dashboard-url"))))]
            (is (= preferred (dashboard-url-port url)))
            (is (= (str preferred "\n") (slurp (str port-file)))))
          (finally
            (stop-direct-dashboard process))))
      (finally
        (fs/delete-tree root)))))

(deftest direct-dashboard-start-reuses-records-and-falls-back-from-a-persisted-port
  ;; Given a direct dashboard with no saved address
  ;; When it starts, restarts, and then starts while its recorded port is held
  ;; Then the first two runs share a recorded port and the third records its fallback
  (let [root (tmp-dir)
        port-file (fs/path root ".swarmforge/dashboard-port")]
    (try
      (let [first-process (start-direct-dashboard root)]
        (try
          (is (wait-for-dashboard-url root 5000) "first dashboard-url was written")
          (finally
            (stop-direct-dashboard first-process))))
      (fs/delete-if-exists (fs/path root ".swarmforge/dashboard-url"))
      (let [first-port (Long/parseLong (str/trim (slurp (str port-file))))]
        (is (<= 1 first-port 65535))
        (let [second-process (start-direct-dashboard root)]
          (try
            (is (wait-for-dashboard-url root 5000) "second dashboard-url was written")
            (let [second-url (str/trim
                              (slurp (str (fs/path root ".swarmforge/dashboard-url"))))]
              (is (= first-port (dashboard-url-port second-url)))
              (is (= (str first-port "\n") (slurp (str port-file)))))
            (finally
              (stop-direct-dashboard second-process))))
        (fs/delete-if-exists (fs/path root ".swarmforge/dashboard-url"))
        (with-open [held (doto (java.net.ServerSocket.)
                           (.bind (java.net.InetSocketAddress.
                                   "127.0.0.1" (int first-port))))]
          (let [third-process (start-direct-dashboard root)]
            (try
              (is (wait-for-dashboard-url root 5000) "third dashboard-url was written")
              (let [third-url (str/trim
                               (slurp (str (fs/path root ".swarmforge/dashboard-url"))))
                    fallback-port (dashboard-url-port third-url)]
                (is (not= first-port fallback-port))
                (is (= (str fallback-port "\n") (slurp (str port-file))))
                (is (dashboard-http-reachable? third-url)))
              (finally
                (stop-direct-dashboard third-process))))))
      (finally
        (fs/delete-tree root)))))

(deftest direct-dashboard-explicit-port-overrides-and-replaces-the-persisted-port
  ;; Given an unavailable persisted port and a free explicit port
  ;; When pack_web starts directly
  ;; Then the explicit port is authoritative and becomes the new preference
  (let [root (tmp-dir)
        port-file (fs/path root ".swarmforge/dashboard-port")
        held (java.net.ServerSocket.)
        explicit-socket (java.net.ServerSocket.)]
    (try
      (.bind held (java.net.InetSocketAddress. "127.0.0.1" 0))
      (.bind explicit-socket (java.net.InetSocketAddress. "127.0.0.1" 0))
      (let [explicit (.getLocalPort explicit-socket)]
        (.close explicit-socket)
        (write-file port-file (str (.getLocalPort held) "\n"))
        (let [process (start-direct-dashboard root (str explicit))]
          (try
            (is (wait-for-dashboard-url root 5000) "dashboard-url was written")
            (let [url (str/trim (slurp (str (fs/path root ".swarmforge/dashboard-url"))))]
              (is (= explicit (dashboard-url-port url)))
              (is (= (str explicit "\n") (slurp (str port-file)))))
            (finally
              (stop-direct-dashboard process)))))
      (finally
        (.close held)
        (.close explicit-socket)
        (fs/delete-tree root)))))

(deftest an-abrupt-dashboard-exit-reuses-the-preferred-port
  ;; Given a dashboard process that died abruptly while its supervisor and URL remain
  ;; When startup replaces it
  ;; Then the remembered port is reused
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        pid-file (fs/path state "pack_web.pid")]
    (try
      (run {:dir root}
           (script "swarmforge.bb") "--test-start-pack-web" (str root))
      (let [first-url (str/trim (slurp (str url-file)))
            pid (str/trim (slurp (str pid-file)))]
        (run {:dir root :ok? false} "kill" "-KILL" pid)
        (Thread/sleep 200)
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (is (= first-url (str/trim (slurp (str url-file)))))
        (is (dashboard-http-reachable? first-url)))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest an-occupied-preferred-port-chooses-and-records-a-new-one
  ;; Given a preferred port held by another process
  ;; When the dashboard starts
  ;; Then it binds elsewhere and updates dashboard-port to the serving port
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        port-file (fs/path state "dashboard-port")
        held (java.net.ServerSocket.)]
    (try
      (run {:dir root}
           (script "swarmforge.bb") "--test-start-pack-web" (str root))
      (let [first-url (str/trim (slurp (str url-file)))
            first-port (dashboard-url-port first-url)]
        (run {:dir root} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (.bind held (java.net.InetSocketAddress. "127.0.0.1" first-port))
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (let [next-url (str/trim (slurp (str url-file)))
              next-port (dashboard-url-port next-url)]
          (is (not= first-port next-port))
          (is (= (str next-port "\n") (slurp (str port-file))))
          (is (dashboard-http-reachable? next-url))))
      (finally
        (.close held)
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest a-failed-supervisor-leaves-the-preferred-port-unchanged
  ;; Given a saved port and an unusable dashboard supervisor socket
  ;; When startup fails before a bind
  ;; Then the preference remains available for the next start
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        port-file (fs/path state "dashboard-port")
        socket-file (fs/path state "dashboard-tmux.sock")
        held (java.net.ServerSocket.)]
    (try
      (fs/create-dirs state)
      (.bind held (java.net.InetSocketAddress. "127.0.0.1" 0))
      (let [preferred (.getLocalPort held)]
        (.close held)
        (write-file port-file (str preferred "\n"))
        (write-file socket-file "not a tmux socket\n")
        (let [failed (run {:dir root :ok? false}
                          (script "swarmforge.bb")
                          "--test-start-pack-web" (str root))]
          (is (not (zero? (:exit failed))))
          (is (= (str preferred "\n") (slurp (str port-file))))
          (is (not (fs/exists? (fs/path state "dashboard-url"))))
          (is (not (fs/exists? (fs/path state "pack_web.pid"))))))
      (finally
        (.close held)
        (fs/delete-tree root)))))

(deftest a-supervised-start-replaces-a-detached-dashboard
  ;; Given a dashboard started by the pre-supervisor lifecycle
  ;; When the forge is started after the upgrade
  ;; Then the old detached process is replaced by the supervised one without
  ;; changing the operator's saved address
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        socket (str (fs/path state "dashboard-tmux.sock"))
        url-file (fs/path state "dashboard-url")
        pb (doto (java.lang.ProcessBuilder. [(script "pack_web.sh")
                                             "--serve" (str root)])
             (.directory (java.io.File. (str root))))
        _ (doto (.environment pb)
            (.put "PATH" (System/getenv "PATH"))
            (.put "GIT_CONFIG_NOSYSTEM" "1"))
        old (.start pb)]
    (try
      (is (do
            (let [deadline (+ (System/currentTimeMillis) 5000)]
              (loop []
                (cond
                  (fs/regular-file? url-file) true
                  (> (System/currentTimeMillis) deadline) false
                  :else (do (Thread/sleep 50) (recur))))))
          "detached dashboard wrote its address")
      (let [old-url (str/trim (slurp (str url-file)))]
        (run {:dir root}
             (script "swarmforge.bb") "--test-start-pack-web" (str root))
        (is (= old-url (str/trim (slurp (str url-file)))))
        (is (= ["swarmforge-dashboard"] (tmux-session-names socket)))
        (is (.waitFor old 5 java.util.concurrent.TimeUnit/SECONDS))
        (is (not (.isAlive old)))
        (is (dashboard-http-reachable? old-url)))
      (finally
        (run {:dir root :ok? false} (script "swarmforge.bb")
             "--test-stop-pack-web" (str root))
        (when (.isAlive old)
          (.destroyForcibly old)
          (.waitFor old))
        (kill-tmux-server! socket)
        (fs/delete-tree root)))))

(deftest grok-lieutenant-launch-waits-for-chat
  ;; Given a host lieutenant
  ;; When SwarmForge builds the grok launch command
  ;; Then grok loads rules and stays idle — no initial --verbatim prompt
  (let [root (tmp-dir)]
    (try
      (let [command (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-lieutenant-launch-command"
                               (str root)))
            launch (role-launch-script root "lieutenant")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch "grok --cwd "))
        (is (str/includes? launch "--minimal --rules \"$(cat "))
        (is (str/includes? launch ".swarmforge/prompts/lieutenant.md"))
        (is (not (str/includes? launch "--verbatim")))
        (is (fs/exists? (fs/path root ".swarmforge/prompts/lieutenant.md"))))
      (finally
        (fs/delete-tree root)))))

(deftest a-lieutenant-whose-agent-reads-no-prompt-file-is-handed-its-prompt
  ;; Given a host lieutenant on an agent with no flag that reads its instruction
  ;; file, and the same lieutenant on an agent that has one
  ;; When SwarmForge builds the lieutenant launch command
  ;; Then the first names the instructions to read - not their contents, and not
  ;; nothing at all - and the second is left to read the file through its flag
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/swarmforge.conf") "Lieutenant codex --yolo\n")
      (let [codex (:out (run {:dir root}
                             (script "swarmforge.bb")
                             "--test-lieutenant-launch-command"
                             (str root)))
            launch (role-launch-script root "lieutenant")]
        (is (str/includes? codex "load-project-runtime-env.sh"))
        (is (str/includes? launch "codex -C "))
        (is (str/includes? launch "Read swarmforge/roles/lieutenant.prompt"))
        (is (not (str/includes? launch "$(cat "))))
      (write-file (fs/path root "swarmforge/swarmforge.conf") "Lieutenant copilot --yolo\n")
      (let [copilot (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-lieutenant-launch-command"
                               (str root)))
            launch (role-launch-script root "lieutenant")]
        (is (str/includes? copilot "load-project-runtime-env.sh"))
        (is (str/includes? launch "-i \"Read swarmforge/roles/lieutenant.prompt")))
      (write-file (fs/path root "swarmforge/swarmforge.conf") "Lieutenant claude --yolo\n")
      (let [claude (:out (run {:dir root}
                              (script "swarmforge.bb")
                              "--test-lieutenant-launch-command"
                              (str root)))
            launch (role-launch-script root "lieutenant")]
        (is (str/includes? claude "load-project-runtime-env.sh"))
        (is (str/includes? launch "--append-system-prompt-file "))
        (is (not (str/includes? launch "Read swarmforge/roles/lieutenant.prompt"))))
      (finally
        (fs/delete-tree root)))))

(deftest lieutenant-launch-reads-host-conf
  ;; Given a host conf line Lieutenant claude --yolo
  ;; When SwarmForge builds the lieutenant launch command
  ;; Then the command uses claude with --yolo
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/swarmforge.conf") "Lieutenant claude --yolo\n")
      (let [command (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-lieutenant-launch-command"
                               (str root)))
            launch (role-launch-script root "lieutenant")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch "claude --append-system-prompt-file "))
        (is (str/includes? launch "--yolo"))
        (is (not (str/includes? launch "grok --cwd "))))
      (finally
        (fs/delete-tree root)))))

(defn lieutenant-host-fixture []
  (let [root (tmp-dir)]
    (write-file (fs/path root "packs" "keep") "")
    (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
    (write-file (fs/path root "swarmforge/roles/lieutenant.prompt") "Lieutenant prompt.\n")
    (write-file (fs/path root "swarmforge/swarmforge.conf")
                "Lieutenant claude --yolo\n")
    root))

(defn fake-claude! [root log]
  (let [file (fs/path root ".swarmforge/bin/claude")]
    (write-file file
                (str "#!/bin/sh\n"
                     "printf '%s|%s|%s|%s|%s|%s|%s\\n' "
                     "\"${NO_COLOR-unset}\" \"$TERM\" \"${COLORTERM:-}\" "
                     "\"${LANG:-}\" \"${SWARMFORGE_ROLE:-}\" \"$PWD\" \"$*\" "
                     "> \"$SWARMFORGE_TEST_AGENT_ENV_LOG\"\n"))
    (fs/set-posix-file-permissions file "rwxr-xr-x")
    log))

(defn fake-persistent-codex! [root]
  (let [file (fs/path root ".swarmforge/bin/codex")]
    (write-file
     file
     (str "#!/bin/sh\n"
          "if [ -n \"${GH_TOKEN:-}\" ]; then gh_status=present; else gh_status=absent; fi\n"
          "if [ -n \"${GITHUB_PACKAGES_TOKEN:-}\" ]; then packages_status=present; "
          "else packages_status=absent; fi\n"
          "printf '%s|gh=%s|packages=%s|role=%s|arg=%s\\n' "
          "\"$$\" \"$gh_status\" \"$packages_status\" "
          "\"${SWARMFORGE_ROLE:-}\" \"${1:-}\" "
          ">> \"${SWARMFORGE_TEST_AGENT_ENV_LOG:?}\"\n"
          "exec sleep 120\n"))
    (fs/set-posix-file-permissions file "rwxr-xr-x")
    file))

(defn wait-for-file [file timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (fs/regular-file? file) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 50) (recur))))))

(defn wait-for-line-count [file target-count timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [lines (when (fs/regular-file? file)
                    (->> (str/split-lines (slurp (str file)))
                         (remove str/blank?)
                         vec))]
        (cond
          (<= target-count (count lines)) lines
          (> (System/currentTimeMillis) deadline) lines
          :else (do (Thread/sleep 50) (recur)))))))

(defn tmux-pane-identity [socket session]
  (let [line (str/trim
              (:out (run {:dir repo-root} "tmux" "-S" socket
                         "list-panes" "-s" "-t" (str "=" session)
                         "-F" "#{pane_id}|#{pane_pid}|#{pane_current_command}")))
        [pane-id pane-pid command] (str/split line #"\|" -1)]
    {:pane_id pane-id
     :pane_pid (Long/parseLong pane-pid)
     :command command}))

(defn process-descendant-of? [ancestor pid]
  (loop [current pid]
    (cond
      (= current ancestor) true
      (<= current 1) false
      :else
      (let [result (run {:dir repo-root :ok? false}
                        "ps" "-o" "ppid=" "-p" (str current))
            parent (some-> (str/trim (:out result)) not-empty Long/parseLong)]
        (if parent
          (recur parent)
          false)))))

(defn process-running? [pid]
  (zero? (:exit (run {:dir repo-root :ok? false}
                     "kill" "-0" (str pid)))))

(defn restart-e2e-fixture []
  (let [root (tmp-dir)]
    (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
    (write-file (fs/path root "swarmforge/roles/primary.prompt") "Primary role.\n")
    (write-file (fs/path root "swarmforge/roles/secondary.prompt") "Secondary role.\n")
    (write-file (fs/path root "swarmforge/swarmforge.conf")
                (str "window primary codex master\n"
                     "window secondary codex worker\n"))
    (fs/create-dirs (fs/path root ".worktrees/worker"))
    (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
    {:root root
     :socket (str/trim (slurp (str (fs/path root ".swarmforge/tmux-socket"))))
     :fake (fake-persistent-codex! root)}))

(deftest restart-role-replaces-only-the-stable-live-process-tree
  ;; Given one live shell-backed TUI, one dead shell and unrelated runtimes
  ;; When the live role is restarted
  ;; Then only that pane is replaced and the replacement is credential-aware
  (let [{:keys [root socket fake]} (restart-e2e-fixture)
        project-sock (str (fs/path root "project.sock"))
        foreign-sock (str (fs/path root "foreign.sock"))
        home (fs/path root "home")
        bin (fs/path root "bin")
        hook (fs/path home ".config/forgelet/agent-credentials.sh")
        log (fs/path root "agent-restart.log")
        gh-log (fs/path root "gh.log")
        gh-token "restart-gh-token-never-print"
        packages-token "restart-packages-token-never-print"]
    (try
      (write-file
       hook
       (str "export GH_TOKEN='" gh-token "'\n"
            "export GITHUB_PACKAGES_TOKEN='" packages-token "'\n"))
      (fs/set-posix-file-permissions hook "rw-------")
      (fs/create-dirs bin)
      (write-file (fs/path bin "gh")
                  (str "#!/bin/sh\nprintf '%s\\n' \"$*\" >> \""
                       gh-log "\"\n"))
      (fs/set-posix-file-permissions (fs/path bin "gh") "rwxr-xr-x")
      (let [env {"HOME" (str home)
                 "PATH" (str bin ":" (System/getenv "PATH"))
                 "TERM" "xterm-256color"
                 "SWARMFORGE_TEST_AGENT_ENV_LOG" (str log)}]
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-primary" "-n" "Primary" "zsh" "-f")
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-secondary" "-n" "Secondary" "zsh" "-f")
        (run {:dir root :env env} "tmux" "-S" project-sock
             "new-session" "-d" "-s" "project-runtime" "sleep" "120")
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "unrelated" "sleep" "120")
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-primary-other" "sleep" "120")
        (run {:dir root :env env} "tmux" "-S" foreign-sock
             "new-session" "-d" "-s" "swarmforge-primary" "sleep" "120")

        (run {:dir root :env env} "tmux" "-S" socket
             "send-keys" "-l" "-t" "=swarmforge-primary:"
             (str "SWARMFORGE_ROLE=primary SWARMFORGE_TEST_AGENT_ENV_LOG="
                  (str log) " " (str fake) " old &"))
        (run {:dir root :env env} "tmux" "-S" socket
             "send-keys" "-t" "=swarmforge-primary:" "Enter")
        (let [first-lines (wait-for-line-count log 1 5000)
              old-pid (some-> (first first-lines)
                              (str/split #"\|")
                              first
                              Long/parseLong)
              primary-before (tmux-pane-identity socket "swarmforge-primary")
              secondary-before (tmux-pane-identity socket "swarmforge-secondary")
              unrelated-before (tmux-pane-identity socket "unrelated")
              prefix-before (tmux-pane-identity socket "swarmforge-primary-other")
              foreign-before (tmux-pane-identity foreign-sock "swarmforge-primary")
              project-before (tmux-pane-identity project-sock "project-runtime")]
          (is (some? old-pid))
          (is (process-running? old-pid))
          (is (= "zsh" (:command primary-before))
              "the live child leaves tmux naming the enclosing shell")

          (let [restarted (run {:dir root :env env}
                               (script "swarmforge.bb")
                               "--restart-role" (str root) "primary")
                lines (wait-for-line-count log 2 5000)
                [new-pid gh packages role _ :as new-line]
                (str/split (second lines) #"\|" -1)
                new-pid (Long/parseLong new-pid)
                primary-after (tmux-pane-identity socket "swarmforge-primary")
                secondary-after (tmux-pane-identity socket "swarmforge-secondary")
                unrelated-after (tmux-pane-identity socket "unrelated")
                project-after (tmux-pane-identity project-sock "project-runtime")]
            (is (zero? (:exit restarted)) (str (:err restarted) (:out restarted)))
            (is (str/includes? (:out restarted) "replacing live process"))
            (is (str/includes? (:out restarted) "replacement process"))
            (is (str/includes? (:out restarted) "1 agent started again"))
            (is (= 5 (count new-line)))
            (is (= "gh=present" gh))
            (is (= "packages=absent" packages))
            (is (= "role=primary" role))
            (is (not (process-running? old-pid))
                "a successful replacement leaves no stale target process")
            (is (process-running? new-pid))
            (is (not= (:pane_pid primary-before) (:pane_pid primary-after)))
            (is (= (:pane_id primary-before) (:pane_id primary-after)))
            (is (process-descendant-of? (:pane_pid primary-after) new-pid))
            (is (= secondary-before secondary-after))
            (is (= unrelated-before unrelated-after))
            (is (= prefix-before
                   (tmux-pane-identity socket "swarmforge-primary-other")))
            (is (= foreign-before
                   (tmux-pane-identity foreign-sock "swarmforge-primary")))
            (is (= project-before project-after))

            (let [secondary-restarted
                  (run {:dir root :env env}
                       (script "swarmforge.bb")
                       "--restart-role" (str root) "secondary")
                  secondary-lines (wait-for-line-count log 3 5000)
                  [secondary-pid gh packages role _]
                  (str/split (last secondary-lines) #"\|" -1)
                  secondary-after (tmux-pane-identity socket "swarmforge-secondary")
                  primary-still (tmux-pane-identity socket "swarmforge-primary")]
              (is (zero? (:exit secondary-restarted))
                  (str (:err secondary-restarted) (:out secondary-restarted)))
              (is (str/includes? (:out secondary-restarted)
                                 "its agent is gone"))
              (is (= "gh=present" gh))
              (is (= "packages=absent" packages))
              (is (= "role=secondary" role))
              (is (= (:pane_id secondary-before) (:pane_id secondary-after)))
              (is (= primary-after primary-still))
              (is (= unrelated-before
                     (tmux-pane-identity socket "unrelated")))
              (is (= prefix-before
                     (tmux-pane-identity socket "swarmforge-primary-other")))
              (is (= foreign-before
                     (tmux-pane-identity foreign-sock "swarmforge-primary")))
              (is (= project-before
                     (tmux-pane-identity project-sock "project-runtime")))
              (let [dead-recovery
                    (run {:dir root :env env}
                         (script "swarmforge.bb")
                         "--restart-dead-roles" (str root))]
                (is (zero? (:exit dead-recovery))
                    (str (:err dead-recovery) (:out dead-recovery)))
                (is (str/includes? (:out dead-recovery)
                                   "not replacing it during dead-role recovery"))
                (is (str/includes? (:out dead-recovery)
                                   "0 agents started again"))
                (is (process-running? new-pid))
                (is (process-running? (Long/parseLong secondary-pid)))
                (is (= primary-after
                       (tmux-pane-identity socket "swarmforge-primary")))
                (is (= secondary-after
                       (tmux-pane-identity socket "swarmforge-secondary")))))))

          (let [primary-launch
                (slurp (str (fs/path root ".swarmforge/launch-commands/primary-0.sh")))
                secondary-launch
                (slurp (str (fs/path root ".worktrees/worker/.swarmforge/launch-commands/secondary-1.sh")))
                pane-output
                (str (:out (run {:dir root :env env} "tmux" "-S" socket
                                "capture-pane" "-p" "-t" "=swarmforge-primary:"
                                "-S" "-1000"))
                     (:out (run {:dir root :env env} "tmux" "-S" socket
                                "capture-pane" "-p" "-t" "=swarmforge-secondary:"
                                "-S" "-1000")))]
            (is (str/includes? pane-output "load-project-runtime-env.sh"))
            (doseq [text [(slurp (str log)) primary-launch secondary-launch]]
              (is (not (str/includes? text gh-token)))
              (is (not (str/includes? text packages-token))))))
      (finally
        (run {:dir repo-root :ok? false} "tmux" "-S" socket "kill-server")
        (run {:dir repo-root :ok? false} "tmux" "-S" project-sock "kill-server")
        (run {:dir repo-root :ok? false} "tmux" "-S" foreign-sock "kill-server")
        (fs/delete-tree root)))))

(deftest restart-role-refuses-ambiguous-pane-ownership-before-changing-it
  ;; Given two panes in the target role's session
  ;; When restart cannot prove which pane owns the role
  ;; Then it fails without killing or replacing either pane
  (let [{:keys [root socket fake]} (restart-e2e-fixture)
        home (fs/path root "home")]
    (try
      (fs/create-dirs home)
      (let [env {"HOME" (str home) "TERM" "xterm-256color"}]
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-primary" "-n" "Primary"
             "zsh" "-f")
        (run {:dir root :env env} "tmux" "-S" socket
             "split-window" "-d" "-t" "=swarmforge-primary:" "zsh" "-f")
        (let [panes-before
              (->> (:out (run {:dir root :env env} "tmux" "-S" socket
                              "list-panes" "-s" "-t" "=swarmforge-primary"
                              "-F" "#{pane_id}|#{pane_pid}"))
                   str/split-lines
                   sort
                   vec)
              failed (run {:dir root :env env :ok? false}
                          (script "swarmforge.bb")
                          "--restart-role" (str root) "primary")
              diagnostic (str (:err failed) (:out failed))
              panes-after
              (->> (:out (run {:dir root :env env} "tmux" "-S" socket
                              "list-panes" "-s" "-t" "=swarmforge-primary"
                              "-F" "#{pane_id}|#{pane_pid}"))
                   str/split-lines
                   sort
                   vec)]
          (is (not (zero? (:exit failed))))
          (is (str/includes? diagnostic "more than one pane"))
          (is (= panes-before panes-after))
          (is (not (fs/exists?
                    (fs/path root ".swarmforge/launch-commands/primary-0.sh"))))))
      (finally
        (run {:dir repo-root :ok? false} "tmux" "-S" socket "kill-server")
        (fs/delete-tree root)))))

(deftest forge-lieutenant-launch-normalizes-a-stale-terminal
  ;; Given a forge launched from TERM=dumb and NO_COLOR=1
  ;; When the Lieutenant command runs
  ;; Then it gets a usable terminal, no NO_COLOR, and preserved colour locale values
  (let [root (lieutenant-host-fixture)
        log (fs/path root "lieutenant.env")
        home (fs/path root "home")]
    (try
      (fs/create-dirs home)
      (fake-claude! root log)
      (doseq [[terminal expected-term]
              [["dumb" "tmux-256color"]
               ["xterm-kitty" "xterm-kitty"]
               ["tmux-256color" "tmux-256color"]]]
        (fs/delete-if-exists log)
        (let [env {"TERM" terminal
                   "HOME" (str home)
                   "NO_COLOR" "1"
                   "COLORTERM" "truecolor"
                   "LANG" "en_US.UTF-8"
                   "SWARMFORGE_TEST_AGENT_ENV_LOG" (str log)}
              command (str/trim
                       (:out (run {:dir root :env env}
                                  (script "swarmforge.bb")
                                  "--test-lieutenant-launch-command"
                                  (str root))))
              result (run {:dir root :env env} "sh" "-c" command)]
          (is (zero? (:exit result)) (:err result))
          (is (str/includes? (role-launch-script root "lieutenant")
                             "unset NO_COLOR"))
          (is (fs/regular-file? log))
          (let [[no-color term colorterm lang role pwd args]
                (str/split (str/trim (slurp (str log))) #"\|" 7)]
            (is (= "unset" no-color))
            (is (= expected-term term))
            (is (= "truecolor" colorterm))
            (is (= "en_US.UTF-8" lang))
            (is (= "lieutenant" role))
            (is (= (str root) pwd))
            (is (str/includes? args "--append-system-prompt-file"))
            (is (str/includes? args "--permission-mode bypassPermissions")))))
      (finally
        (fs/delete-tree root)))))

(deftest lieutenant-launch-loads-device-github-credentials-in-the-child
  ;; Given an owner-only hook with synthetic credential sentinels
  ;; When the Lieutenant launch wrapper executes
  ;; Then GH_TOKEN reaches the child, the ordinary forge gets no package token,
  ;; and no token value appears in the command, script, logs or output
  (let [root (lieutenant-host-fixture)
        home (fs/path root "home")
        bin (fs/path root "bin")
        hook (fs/path home ".config" "forgelet" "agent-credentials.sh")
        agent-log (fs/path root "agent-credentials.env")
        gh-log (fs/path root "gh-auth.log")
        gh-token "lieutenant-gh-token-never-print"
        packages-token "lieutenant-packages-token-never-print"
        claude (fs/path root ".swarmforge/bin/claude")
        gh (fs/path bin "gh")]
    (try
      (fs/create-dirs bin)
      (write-file
       hook
       (str "export GH_TOKEN='" gh-token "'\n"
            "export GITHUB_PACKAGES_TOKEN='" packages-token "'\n"))
      (fs/set-posix-file-permissions hook "rw-------")
      (write-file
       gh
       (str "#!/bin/sh\n"
            "printf '%s:%s\\n' \"$*\" \"${GH_TOKEN:+present}\" >> \""
            gh-log "\"\n"))
      (fs/set-posix-file-permissions gh "rwxr-xr-x")
      (write-file
       claude
       (str "#!/bin/sh\n"
            "printf 'gh:%s packages:%s role:%s args:%s\\n' "
            "\"${GH_TOKEN:+present}\" \"${GITHUB_PACKAGES_TOKEN:+present}\" "
            "\"${SWARMFORGE_ROLE:-}\" \"$*\" > \"" agent-log "\"\n"))
      (fs/set-posix-file-permissions claude "rwxr-xr-x")
      (let [env {"HOME" (str home)
                 "PATH" (str bin ":" (System/getenv "PATH"))
                 "TERM" "xterm-kitty"}
            command (str/trim
                     (:out (run {:dir root :env env}
                                (script "swarmforge.bb")
                                "--test-lieutenant-launch-command"
                                (str root))))
            launch-script (role-launch-script root "lieutenant")
            result (run {:dir root :env env} "sh" "-c" command)]
        (is (zero? (:exit result)) (str (:err result) (:out result)))
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch-script "claude --append-system-prompt-file "))
        (is (str/includes? (str/trim (slurp (str gh-log)))
                           "auth status --hostname github.com:present"))
        (let [agent-env (str/trim (slurp (str agent-log)))]
          (is (str/includes? agent-env "gh:present"))
          (is (str/includes? agent-env "role:lieutenant"))
          (is (not (str/includes? agent-env "packages:present"))))
        (doseq [text [command launch-script (:out result) (:err result)]]
          (is (not (str/includes? text gh-token)))
          (is (not (str/includes? text packages-token)))))
      (finally
        (fs/delete-tree root)))))

(deftest lieutenant-restart-refuses-an-invalid-credential-hook-before-launch
  ;; Given a malformed owner-only credential hook
  ;; When --restart-role would repair the Lieutenant
  ;; Then credential verification fails visibly before any agent launch
  (let [root (lieutenant-host-fixture)
        home (fs/path root "home")
        hook (fs/path home ".config" "forgelet" "agent-credentials.sh")]
    (try
      (write-file hook "if then\n")
      (fs/set-posix-file-permissions hook "rw-------")
      (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
      (let [socket (str/trim (slurp (str (fs/path root ".swarmforge/tmux-socket"))))
            env {"HOME" (str home)}]
        (try
          (run {:dir root :env env} "tmux" "-S" socket
               "new-session" "-d" "-s" "swarmforge-lieutenant"
               "-n" "Lieutenant")
          (let [failed (run {:dir root :env env :ok? false}
                            (script "swarmforge.bb")
                            "--restart-role" (str root) "lieutenant")]
            (is (not (zero? (:exit failed))))
            (is (str/includes? (str (:err failed) (:out failed))
                               "malformed shell syntax"))
            (is (not (fs/exists?
                      (fs/path root ".swarmforge" "launch-commands"
                               "lieutenant-1.sh")))))
          (finally
            (run {:dir root :ok? false} "tmux" "-S" socket "kill-server"))))
      (finally
        (fs/delete-tree root)))))

(deftest legacy-lieutenant-config-restarts-through-the-public-command
  ;; Given a host-started Lieutenant using the legacy configuration form
  ;; When --restart-role repairs the shell-left pane
  ;; Then it starts the configured prompt and permissions without touching a project session
  (let [root (lieutenant-host-fixture)
        log (fs/path root "restart.env")
        project-sock (str (fs/path root "project.sock"))
        home (fs/path root "home")]
    (try
      (fs/create-dirs home)
      (fake-claude! root log)
      (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
      (let [socket (str/trim (slurp (str (fs/path root ".swarmforge/tmux-socket"))))
            env {"TERM" "dumb"
                 "HOME" (str home)
                 "NO_COLOR" "1"
                 "COLORTERM" "truecolor"
                 "LANG" "en_US.UTF-8"
                 "SWARMFORGE_TEST_AGENT_ENV_LOG" (str log)}]
        (run {:dir root :env env} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-lieutenant"
             "-n" "Lieutenant")
        (run {:dir root :env env} "tmux" "-S" project-sock
             "new-session" "-d" "-s" "project-runtime" "sleep" "120")
        (let [restarted (run {:dir root :env env}
                             (script "swarmforge.bb")
                             "--restart-role" (str root) "lieutenant")]
          (is (zero? (:exit restarted)) (str (:err restarted) (:out restarted)))
          (is (str/includes? (:out restarted) "started again"))
          (is (wait-for-file log 5000))
          (let [launch (slurp (str (fs/path root ".swarmforge"
                                            "launch-commands"
                                            "lieutenant-0.sh")))]
            (is (str/includes? launch "exit_code=$?"))
            (is (str/includes? launch "swarm-cleanup.sh"))
            (is (str/includes? launch "--because 'lieutenant'")))
          (let [[no-color term colorterm lang role pwd args]
                (str/split (str/trim (slurp (str log))) #"\|" 7)]
            (is (= "unset" no-color))
            (is (= "tmux-256color" term))
            (is (= "truecolor" colorterm))
            (is (= "en_US.UTF-8" lang))
            (is (= "lieutenant" role))
            (is (= (str root) pwd))
            (is (str/includes? args "--append-system-prompt-file"))
            (is (str/includes? args "--yolo")))
          (is (= "Lieutenant claude --yolo\n"
                 (slurp (str (fs/path root "swarmforge/swarmforge.conf")))))
          (is (str/includes?
               (:out (run {:dir root} "tmux" "-S" project-sock
                          "list-sessions" "-F" "#{session_name}"))
               "project-runtime")))
        (let [dead (run {:dir root :env env}
                        (script "swarmforge.bb")
                        "--restart-dead-roles" (str root))]
          (is (zero? (:exit dead)) (str (:err dead) (:out dead)))
          (is (str/includes? (:out dead) "no session"))
          (is (str/includes? (:out dead) "0 agents started again")))
        (run {:dir root :ok? false} "tmux" "-S" socket "kill-server")
        (run {:dir root :ok? false} "tmux" "-S" project-sock "kill-server"))
      (finally
        (let [socket-file (fs/path root ".swarmforge/tmux-socket")]
          (when (fs/regular-file? socket-file)
            (run {:dir root :ok? false} "tmux" "-S"
                 (str/trim (slurp (str socket-file))) "kill-server")))
        (run {:dir root :ok? false} "tmux" "-S" project-sock "kill-server")
        (fs/delete-tree root)))))

(deftest lieutenant-restart-refuses-bad-configuration-without-touching-sessions
  ;; Given missing Lieutenant prompt and unsupported agent configurations
  ;; When restart is requested
  ;; Then it fails before touching the forge or an unrelated project session
  (let [root (lieutenant-host-fixture)
        project-sock (str (fs/path root "project.sock"))
        prompt (fs/path root "swarmforge/roles/lieutenant.prompt")]
    (try
      (run {:dir root} (script "swarmforge.bb") "--test-parse" (str root))
      (let [socket (str/trim (slurp (str (fs/path root ".swarmforge/tmux-socket"))))]
        (run {:dir root} "tmux" "-S" socket
             "new-session" "-d" "-s" "swarmforge-lieutenant"
             "-n" "Lieutenant")
        (run {:dir root} "tmux" "-S" project-sock
             "new-session" "-d" "-s" "project-runtime" "sleep" "120")
        (fs/delete-if-exists prompt)
        (let [missing (run {:dir root :ok? false}
                           (script "swarmforge.bb")
                           "--restart-role" (str root) "lieutenant")]
          (is (not (zero? (:exit missing))))
          (is (str/includes? (str (:err missing) (:out missing))
                             "Missing Lieutenant prompt")))
        (write-file prompt "Lieutenant prompt.\n")
        (write-file (fs/path root "swarmforge/swarmforge.conf")
                    "Lieutenant unsupported-agent\n")
        (let [unsupported (run {:dir root :ok? false}
                               (script "swarmforge.bb")
                               "--restart-role" (str root) "lieutenant")]
          (is (not (zero? (:exit unsupported))))
          (is (str/includes? (str (:err unsupported) (:out unsupported))
                             "Unsupported agent")))
        (is (str/includes?
             (:out (run {:dir root} "tmux" "-S" socket
                        "list-sessions" "-F" "#{session_name}"))
             "swarmforge-lieutenant"))
        (is (str/includes?
             (:out (run {:dir root} "tmux" "-S" project-sock
                        "list-sessions" "-F" "#{session_name}"))
             "project-runtime"))
        (run {:dir root :ok? false} "tmux" "-S" socket "kill-server")
        (run {:dir root :ok? false} "tmux" "-S" project-sock "kill-server"))
      (finally
        (let [socket-file (fs/path root ".swarmforge/tmux-socket")]
          (when (fs/regular-file? socket-file)
            (run {:dir root :ok? false} "tmux" "-S"
                 (str/trim (slurp (str socket-file))) "kill-server")))
        (run {:dir root :ok? false} "tmux" "-S" project-sock "kill-server")
        (fs/delete-tree root)))))

(deftest grok-launch-command-uses-minimal-for-scrollback
  ;; Given a grok pack role
  ;; When SwarmForge builds the launch command
  ;; Then grok runs --minimal so finalized chatter is in tmux scrollback
  (let [root (tmp-dir)]
    (try
      (let [command (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-launch-command"
                               (str root)
                               "grok"))
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch " --minimal ")))
      (finally
        (fs/delete-tree root)))))

(deftest launch-command-puts-transcript-in-tmux-scrollback
  ;; Given each pack backend
  ;; When SwarmForge builds the launch command
  ;; Then Codex and Copilot use --no-alt-screen, Claude disables the
  ;; alternate screen, and Grok keeps --minimal
  (doseq [[agent needle] [["codex" "--no-alt-screen"]
                          ["copilot" "--no-alt-screen"]
                          ["claude" "CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN=1"]
                          ["grok" "--minimal"]]]
    (let [root (tmp-dir)]
      (try
        (let [command (:out (run {:dir root}
                                 (script "swarmforge.bb")
                                 "--test-launch-command"
                                 (str root)
                                 agent))
              launch (role-launch-script root "coder")]
          (is (str/includes? command "load-project-runtime-env.sh") agent)
          (is (str/includes? launch needle) agent))
        (finally
          (fs/delete-tree root))))))

(deftest grok-launch-command-uses-bypass-permissions-with-always-approve
  (let [root (tmp-dir)]
    (try
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-launch-command"
                        (str root)
                        "grok"
                        "--always-approve")
            command (:out result)
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch "--permission-mode bypassPermissions"))
        (is (str/includes? launch "--always-approve"))
        (is (not (str/includes? launch "--permission-mode acceptEdits"))))
      (finally
        (fs/delete-tree root)))))

(deftest launch-command-yolos-every-backend
  ;; Given a pack role with no extra-args
  ;; When --test-launch-command for each backend
  ;; Then the start command bypasses permission prompts
  (doseq [[agent needle] [["codex" "--yolo"]
                          ["copilot" "--yolo"]
                          ["claude" "--permission-mode bypassPermissions"]
                          ["grok" "--permission-mode bypassPermissions"]]]
    (let [root (tmp-dir)]
      (try
        (let [command (:out (run {:dir root}
                                 (script "swarmforge.bb")
                                 "--test-launch-command"
                                 (str root)
                                 agent))
              launch (role-launch-script root "coder")]
          (is (str/includes? command "load-project-runtime-env.sh") agent)
          (is (str/includes? launch needle) agent))
        (finally
          (fs/delete-tree root))))))

(deftest launch-command-puts-this-forges-own-helpers-on-path
  ;; Given a launched role in a project that may keep helpers of its own
  ;; When the start command is built
  ;; Then swarmforge/local-scripts comes before the shared scripts on PATH, so a
  ;; project's own helper is found and is not the one an update replaces
  (let [root (tmp-dir)]
    (try
      (let [command (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-launch-command"
                               (str root)
                               "codex"))
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch (str "swarmforge/local-scripts'")))
        (is (< (.indexOf launch "swarmforge/local-scripts")
               (.indexOf launch "swarmforge/scripts'"))))
      (finally
        (fs/delete-tree root)))))

(deftest the-instructions-name-where-a-forges-own-helpers-live
  ;; Given the shared engineering article and the lieutenant's instructions
  ;; When they are read
  ;; Then both name swarmforge/local-scripts, so a session knows where a helper of
  ;; its own belongs rather than putting it among the shared, replaced scripts
  (let [article (slurp (str (fs/path repo-root "swarmforge" "constitution"
                                    "articles" "engineering.prompt")))
        lieutenant (slurp (str (fs/path repo-root "swarmforge" "roles"
                                       "lieutenant.prompt")))]
    (is (str/includes? article "swarmforge/local-scripts/"))
    (is (str/includes? lieutenant "swarmforge/local-scripts/"))))

(deftest launch-command-puts-project-tool-bin-on-path
  ;; Given a launched role
  ;; When the start command is built
  ;; Then `.swarmforge/bin` is on PATH so require/ensure wrappers are found
  (let [root (tmp-dir)]
    (try
      (let [command (:out (run {:dir root}
                               (script "swarmforge.bb")
                               "--test-launch-command"
                               (str root)
                               "codex"))
            launch (role-launch-script root "coder")]
        (is (str/includes? command "load-project-runtime-env.sh"))
        (is (str/includes? launch (str ".swarmforge/bin':'"))))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-trusts-codex-worktree-once
  ;; Given a Codex worktree with no projects block
  ;; When startup ensures trust
  ;; Then config.toml gains trust_level trusted for that exact path, once
  (let [root (tmp-dir)
        home (fs/create-temp-dir {:prefix "codex-home."})
        wt (str (fs/absolutize root))]
    (try
      (doseq [_ [1 2]]
        (run {:dir root :env {"CODEX_HOME" (str home)
                              "HOME" (str home)
                              "PATH" (System/getenv "PATH")
                              "GIT_CONFIG_NOSYSTEM" "1"}}
             (script "swarmforge.bb")
             "--test-ensure-codex-trust"
             wt))
      (let [cfg (slurp (str (fs/path home "config.toml")))
            header (str "[projects." (pr-str wt) "]")
            hits (count (re-seq (re-pattern (java.util.regex.Pattern/quote header)) cfg))]
        (is (str/includes? cfg header))
        (is (str/includes? cfg "trust_level = \"trusted\""))
        (is (= 1 hits)))
      (finally
        (fs/delete-tree root)
        (fs/delete-tree home)))))

(deftest swarmforge-does-not-overwrite-existing-codex-project-block
  ;; Given an existing projects block for the worktree
  ;; When startup ensures trust
  ;; Then that block is left unchanged
  (let [root (tmp-dir)
        home (fs/create-temp-dir {:prefix "codex-home."})
        wt (str (fs/absolutize root))
        header (str "[projects." (pr-str wt) "]")
        original (str header "\ntrust_level = \"untrusted\"\nnote = \"keep\"\n")]
    (try
      (write-file (fs/path home "config.toml") original)
      (run {:dir root :env {"CODEX_HOME" (str home)
                            "PATH" (System/getenv "PATH")
                            "GIT_CONFIG_NOSYSTEM" "1"}}
           (script "swarmforge.bb")
           "--test-ensure-codex-trust"
           wt)
      (is (= original (slurp (str (fs/path home "config.toml")))))
      (finally
        (fs/delete-tree root)
        (fs/delete-tree home)))))

(deftest swarmforge-trust-does-not-duplicate-existing-config
  ;; Given a config.toml that already has another project table
  ;; When startup trusts a new worktree
  ;; Then the old table appears once and the new path appears once
  (let [root (tmp-dir)
        home (fs/create-temp-dir {:prefix "codex-home."})
        wt (str (fs/absolutize root))
        other "[projects.\"/other\"]\ntrust_level = \"trusted\"\n"]
    (try
      (write-file (fs/path home "config.toml") (str "model = \"gpt-5.5\"\n\n" other))
      (run {:dir root :env {"CODEX_HOME" (str home)
                            "PATH" (System/getenv "PATH")
                            "GIT_CONFIG_NOSYSTEM" "1"}}
           (script "swarmforge.bb")
           "--test-ensure-codex-trust"
           wt)
      (let [cfg (slurp (str (fs/path home "config.toml")))]
        (is (= 1 (count (re-seq #"model = \"gpt-5.5\"" cfg))))
        (is (= 1 (count (re-seq #"\[projects\.\"/other\"\]" cfg))))
        (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote
                                             (str "[projects." (pr-str wt) "]")))
                                cfg)))))
      (finally
        (fs/delete-tree root)
        (fs/delete-tree home)))))

(deftest project-start-trust-uses-a-disposable-owner-only-codex-home
  ;; Given a project-start path that writes Codex trust
  ;; When a test invokes it without supplying CODEX_HOME
  ;; Then the write lands in a temporary owner-only home under the fixture and
  ;; the live operator configuration remains byte-identical
  (let [root (tmp-dir)
        wt (str (fs/absolutize root))
        marker (fs/path root ".swarmforge-codex-home")
        before (hermetic/operator-codex-config-fingerprint)]
    (try
      (let [result
            (run {:dir root}
                 "sh" "-c"
                 (str "set -eu\n"
                      "bb \"$1\" --test-ensure-codex-trust \"$2\"\n"
                      "grep -F \"[projects.\\\"$2\\\"]\" "
                      "\"$CODEX_HOME/config.toml\" >/dev/null\n"
                      "mode=$(stat -f '%Lp' \"$CODEX_HOME\" 2>/dev/null || "
                      "stat -c '%a' \"$CODEX_HOME\")\n"
                      "test \"$mode\" = \"700\"\n"
                      "printf '%s' \"$CODEX_HOME\" > .swarmforge-codex-home\n")
                 "fixture"
                 (script "swarmforge.bb")
                 wt)
            home (fs/path (slurp (str marker)))
            canonical-root (fs/canonicalize root)]
        (is (zero? (:exit result)) (str (:err result) (:out result)))
        (is (str/starts-with?
             (str (fs/canonicalize home))
             (str (fs/path canonical-root "tmp" "codex-home."))))
        (is (not (fs/exists? home)))
        (is (= before (hermetic/operator-codex-config-fingerprint))))
      (finally
        (fs/delete-tree root)))))

(deftest explicit-codex-home-overrides-survive-the-harness
  (let [root (tmp-dir)
        home (fs/path root "explicit-codex-home")]
    (try
      (fs/create-dirs home)
      (fs/set-posix-file-permissions home "rwx------")
      (let [result
            (run {:dir root
                  :env {"CODEX_HOME" (str home)}}
                 "sh" "-c"
                 "printf '%s' \"$CODEX_HOME\" > explicit-home-path")
            reported
            (str (fs/canonicalize
                  (fs/path (slurp (str (fs/path root
                                               "explicit-home-path"))))))]
        (is (zero? (:exit result)) (:err result))
        (is (= (str (fs/canonicalize home)) reported))
        (is (fs/directory? home)))
      (finally
        (fs/delete-tree root)))))

(deftest disposable-codex-home-is-removed-on-success-and-failure
  (let [root (tmp-dir)
        seen (atom [])]
    (try
      (hermetic/with-isolated-codex-home
        root {}
        (fn [env]
          (let [home (fs/path (get env "CODEX_HOME"))]
            (swap! seen conj home)
            (is (fs/directory? home))
            (is (= "rwx------"
                   (fs/posix->str
                    (fs/posix-file-permissions home)))))))
      (is (not (fs/exists? (first @seen))))

      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"fixture failure"
           (hermetic/with-isolated-codex-home
             root {}
             (fn [env]
               (let [home (fs/path (get env "CODEX_HOME"))]
                 (swap! seen conj home)
                 (is (fs/directory? home))
                 (throw (ex-info "fixture failure" {})))))))
      (is (not (fs/exists? (second @seen))))
      (is (= 2 (count @seen)))
      (finally
        (fs/delete-tree root)))))

(deftest the-tool-registry-knows-each-languages-recipe
  ;; Given the shared tool registry
  ;; When it is read
  ;; Then every language our projects are written in has the recipe its tools need -
  ;; a Go tool built from its package, and Kotlin's slopguard built through Gradle -
  ;; so a refresh from upstream cannot quietly leave a language without one
  (let [registry (slurp (str (fs/path repo-root "swarmforge" "scripts" "swarm_tool.bb")))]
    (is (str/includes? registry ":go-package \"github.com/unclebob/crap4go/cmd/crap4go\""))
    (is (str/includes? registry ":go-package \"github.com/unclebob/dry4go/cmd/dry4go\""))
    (is (str/includes? registry ":go-package \"github.com/unclebob/mutate4go/cmd/mutate4go\""))
    (is (str/includes? registry
                       "\"slopguard\" {:source \"github.com/JeevanThandi/slopguard-kotlin\""))
    (is (str/includes? registry ":gradle-install \"app:installDist\""))))

(deftest swarm-tool-knows-constitution-tool-names
  ;; Given a pack project
  ;; When require runs for clj-mutate
  ;; Then it is a known tool (missing until ensure), not Unknown tool
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (let [missing (run {:dir root :ok? false}
                         (script "swarm_tool.sh") "require" "clj-mutate")
            help (run {:dir root :ok? false}
                      (script "swarm_tool.sh") "--help")]
        (is (not= 0 (:exit missing)))
        (is (str/includes? (:err missing) "MISSING: clj-mutate"))
        (is (not (str/includes? (:err missing) "Unknown tool")))
        (is (str/includes? (str (:err help) (:out help)) "clj-mutate"))
        (is (str/includes? (str (:err help) (:out help)) "crap4clj"))
        (is (str/includes? (str (:err help) (:out help)) "dry4clj"))
        (is (str/includes? (str (:err help) (:out help)) "cloverage"))
        (is (str/includes? (str (:err help) (:out help)) "speclj"))
        (is (str/includes? (str (:err help) (:out help)) "speclj-structure-check")))
      (finally
        (fs/delete-tree root)))))

(deftest swarm-tool-ensure-cloverage-invokes-cloverage
  ;; Given a pack project
  ;; When swarm_tool.sh ensure cloverage
  ;; Then the wrapper launches cloverage.coverage, not crap4clj
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (run {:dir root} (script "swarm_tool.sh") "ensure" "cloverage")
      (let [wrapper (slurp (str (fs/path root ".swarmforge/bin/cloverage")))]
        (is (str/includes? wrapper "cloverage.coverage"))
        (is (str/includes? wrapper "cloverage/cloverage"))
        (is (str/includes? wrapper "\"src\""))
        (is (str/includes? wrapper "\"spec\""))
        (is (str/includes? wrapper "\"test\""))
        (is (str/includes? wrapper "-s spec"))
        (is (str/includes? wrapper "-r speclj"))
        (is (str/includes? wrapper "speclj/speclj"))
        (is (not (str/includes? wrapper "crap4clj")))
        (is (zero? (:exit (run {:dir root} (script "swarm_tool.sh") "require" "cloverage"))))
        (is (zero? (:exit (run {:dir root} (script "swarm_tool.sh") "require" "Cloverage")))))
      (finally
        (fs/delete-tree root)))))

(deftest swarm-tool-ensure-speclj-uses-speclj-main
  ;; Given a pack project
  ;; When swarm_tool.sh ensure speclj
  ;; Then the wrapper runs speclj.main -c spec, not speclj.cli
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (run {:dir root} (script "swarm_tool.sh") "ensure" "speclj")
      (let [wrapper (slurp (str (fs/path root ".swarmforge/bin/speclj")))]
        (is (str/includes? wrapper "speclj.main"))
        (is (str/includes? wrapper "-c spec"))
        (is (str/includes? wrapper "3.13.0"))
        (is (not (str/includes? wrapper "speclj.cli"))))
      (finally
        (fs/delete-tree root)))))

(deftest swarm-tool-ensure-crap4clj-also-installs-cloverage
  ;; Given a pack project with local crap4clj source
  ;; When swarm_tool.sh ensure crap4clj
  ;; Then both crap4clj and cloverage wrappers are installed
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (write-file (fs/path root ".swarmforge/tools/crap4clj/bb.edn")
                  "{:tasks {crap4clj identity}}\n")
      (run {:dir root} (script "swarm_tool.sh") "ensure" "crap4clj")
      (is (fs/executable? (fs/path root ".swarmforge/bin/crap4clj")))
      (is (fs/executable? (fs/path root ".swarmforge/bin/cloverage")))
      (is (str/includes? (slurp (str (fs/path root ".swarmforge/bin/cloverage")))
                         "cloverage.coverage"))
      (finally
        (fs/delete-tree root)))))

(deftest swarm-tool-ensure-clj-mutate-also-installs-cloverage
  ;; Given a pack project with local clj-mutate source
  ;; When swarm_tool.sh ensure clj-mutate
  ;; Then both clj-mutate and cloverage wrappers are installed
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (write-file (fs/path root ".swarmforge/tools/clj-mutate/bb.edn")
                  "{:tasks {clj-mutate identity}}\n")
      (run {:dir root} (script "swarm_tool.sh") "ensure" "clj-mutate")
      (is (fs/executable? (fs/path root ".swarmforge/bin/clj-mutate")))
      (is (fs/executable? (fs/path root ".swarmforge/bin/cloverage")))
      (is (str/includes? (slurp (str (fs/path root ".swarmforge/bin/cloverage")))
                         "cloverage.coverage"))
      (finally
        (fs/delete-tree root)))))

(deftest swarm-tool-require-and-ensure-install-aps-wrappers
  ;; Given a project without APS tools
  ;; When require runs, it reports missing
  ;; When ensure runs against a local APS source, wrappers land in .swarmforge/bin
  (let [root (tmp-dir)
        aps (fs/path root "aps-src")]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (write-file (fs/path aps "bb.edn") "{:tasks {gherkin-parser identity\n  gherkin-ir-dry-checker identity}}\n")
      (let [missing (run {:dir root :ok? false}
                         (script "swarm_tool.sh") "require" "gherkin-parser")]
        (is (not= 0 (:exit missing)))
        (is (str/includes? (:err missing) "MISSING: gherkin-parser")))
      (run {:dir root
            :env {"SWARMFORGE_TOOL_SRC" (str aps)
                  "PATH" (System/getenv "PATH")
                  "GIT_CONFIG_NOSYSTEM" "1"}}
           (script "swarm_tool.sh") "ensure" "gherkin-parser")
      (run {:dir root
            :env {"SWARMFORGE_TOOL_SRC" (str aps)
                  "PATH" (System/getenv "PATH")
                  "GIT_CONFIG_NOSYSTEM" "1"}}
           (script "swarm_tool.sh") "ensure" "ir-dry-checker")
      (let [parser (fs/path root ".swarmforge/bin/gherkin-parser")
            dry (fs/path root ".swarmforge/bin/ir-dry-checker")]
        (is (fs/executable? parser))
        (is (fs/executable? dry))
        (is (zero? (:exit (run {:dir root} (script "swarm_tool.sh") "require" "gherkin-parser"))))
        (is (zero? (:exit (run {:dir root} (script "swarm_tool.sh") "require" "ir-dry-checker")))))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-start-order-opens-dashboard-before-agents
  ;; Given a pack
  ;; When --test-start-order
  ;; Then pack_web starts before agents
  (let [root (tmp-dir)]
    (try
      (write-pack-conf! root
                        (str "window-invisible specifier codex master\n"
                             "window coder codex coder\n"))
      (let [out (:out (run {:dir root} (script "swarmforge.bb")
                           "--test-start-order" (str root)))
            pack (.indexOf out "pack_web start")
            agents (.indexOf out "start-agents")]
        (is (>= pack 0))
        (is (>= agents 0))
        (is (< pack agents)))
      (finally
        (fs/delete-tree root)))))

(defn commit-body [root]
  (:out (run {:dir root} "git" "log" "-1" "--format=%B")))

(deftest commit-msg-hook-adds-missing-role-byline
  ;; Given a specifier commit whose message has no byline
  ;; When the commit-msg hook runs
  ;; Then it appends `By specifier.` and does not duplicate an existing byline
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (run {:dir root}
           (script "swarmforge.bb")
           "--test-install-hooks"
           (str root))
      (write-file (fs/path root "spec.md") "hunt\n")
      (run {:dir root} "git" "add" "spec.md")
      (run {:dir root :env {"SWARMFORGE_ROLE" "specifier"
                            "PATH" (System/getenv "PATH")
                            "GIT_CONFIG_NOSYSTEM" "1"}}
           "git" "commit" "-q" "-m" "Specify Hunt the Wumpus console app")
      (let [body (commit-body root)]
        (is (str/includes? body "Specify Hunt the Wumpus console app"))
        (is (str/includes? body "By specifier."))
        (is (= 1 (count (re-seq #"By specifier\." body)))))
      (write-file (fs/path root "spec.md") "hunt two\n")
      (run {:dir root} "git" "add" "spec.md")
      (run {:dir root :env {"SWARMFORGE_ROLE" "specifier"
                            "PATH" (System/getenv "PATH")
                            "GIT_CONFIG_NOSYSTEM" "1"}}
           "git" "commit" "-q" "-m" "Add a scenario\n\nBy specifier.")
      (is (= 1 (count (re-seq #"By specifier\." (commit-body root)))))
      (finally
        (fs/delete-tree root)))))

(deftest commit-msg-hook-infers-role-from-worktree
  ;; Given SWARMFORGE_ROLE is unset and roles.tsv maps this worktree to specifier
  ;; When a commit is made
  ;; Then the hook still adds `By specifier.`
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (run {:dir root}
           (script "swarmforge.bb")
           "--test-install-hooks"
           (str root))
      (write-file (fs/path root "spec.md") "hunt\n")
      (run {:dir root} "git" "add" "spec.md")
      (run {:dir root} "git" "commit" "-q" "-m" "Specify Hunt the Wumpus console app")
      (is (str/includes? (commit-body root) "By specifier."))
      (finally
        (fs/delete-tree root)))))

(deftest window-watchdog-rewrites-window-state-and-id-list
  (let [root (tmp-dir)
        state-file (fs/path root "windows.tsv")
        ids-file (fs/path root "window-ids")]
    (try
      (write-file state-file
                  (str "1\told-a\tswarmforge-coder\tSwarmForge Coder\n"
                       "2\told-b\tswarmforge-cleaner\tSwarmForge Cleaner\n"))
      (write-file ids-file "old-a\nold-b\n")
      (run {:dir root} (script "swarm_window_watchdog.bb") "--rewrite-window-id" "windows.tsv" "window-ids" "2" "new-b")
      (let [state (slurp (str state-file))
            ids (slurp (str ids-file))]
        (is (str/includes? state "1\told-a\tswarmforge-coder\tSwarmForge Coder"))
        (is (str/includes? state "2\tnew-b\tswarmforge-cleaner\tSwarmForge Cleaner"))
        (is (= "old-a\nnew-b\n" ids)))
      (finally
        (fs/delete-tree root)))))

(deftest swarmforge-detects-nonzero-pane-base-index
  (let [root (tmp-dir)
        sock (str root "/test.sock")
        conf (fs/path root "tmux.conf")]
    (try
      (write-file conf "set -g base-index 1\nset -g pane-base-index 1\n")
      (run {:dir root} "tmux" "-S" sock "-f" (str conf) "new-session" "-d" "-s" "probe" "sleep" "120")
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-tmux-base-indexes"
                        sock)]
        (is (= "1 1" (str/trim (:out result)))))
      (finally
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server")
        (fs/delete-tree root)))))

(deftest role-session-keeps-tmux-scrollback
  ;; Given a tmux socket
  ;; When SwarmForge creates a role session
  ;; Then history-limit keeps thousands of lines
  (let [root (tmp-dir)
        sock (str root "/test.sock")
        conf (fs/path root "tmux.conf")]
    (try
      (write-file conf "set -g history-limit 50\n")
      (run {:dir root} "tmux" "-S" sock "-f" (str conf) "new-session" "-d" "-s" "probe" "sleep" "120")
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-create-role-session"
                        sock
                        "swarmforge-specifier")
            limit (Long/parseLong (str/trim (:out result)))]
        (is (zero? (:exit result)))
        (is (>= limit 2000)))
      (finally
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server")
        (fs/delete-tree root)))))

(deftest a-role-session-says-what-it-serves-in-the-status-bar
  ;; Given a session's subject - a project's directory, as a project's session has
  ;; When SwarmForge creates the role's session
  ;; Then the status bar's window entries name the role and the subject, because
  ;; the bar truncates the session name and every forge's sessions are named for
  ;; their roles
  (let [root (tmp-dir)
        sock (str root "/status.sock")
        subject (fs/path root "forgelet-app")]
    (fs/create-dirs subject)
    (try
      (let [result (run {:dir root}
                        (script "swarmforge.bb")
                        "--test-create-role-session"
                        sock
                        "swarmforge-specifier"
                        (str subject))
            option (fn [name]
                     (str/trim (:out (run {:dir root} "tmux" "-S" sock
                                          "show-options" "-t" "swarmforge-specifier"
                                          "-qv" name))))]
        (is (zero? (:exit result)))
        (is (= "#I:Specifier:forgelet-app" (option "window-status-format")))
        (is (= "#I:Specifier:forgelet-app" (option "window-status-current-format"))))
      (finally
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server")
        (fs/delete-tree root)))))

(deftest swarm-cleanup-tolerates-missing-runtime-state
  (let [root (tmp-dir)
        ids-file (fs/path root ".swarmforge/window-ids")]
    (try
      (write-file ids-file "window-a\nwindow-b\n")
      (let [result (run {:dir root
                         :env {"SWARMFORGE_TERMINAL_BACKEND" "none"}}
                        (str (fs/path scripts-dir "swarm-cleanup.sh"))
                        "/tmp/nonexistent.sock"
                        (str ids-file))]
        (is (= 0 (:exit result)))
        (is (= "" (:err result))))
      (finally
        (fs/delete-tree root)))))

(defn close-swarm []
  (str (fs/path repo-root "close-swarm")))

(deftest close-swarm-reports-when-no-swarm-state
  (let [root (tmp-dir)]
    (try
      (let [result (run {:dir root :ok? false
                         :env {"SWARMFORGE_TERMINAL_BACKEND" "none"}}
                        (close-swarm)
                        (str root))]
        (is (not= 0 (:exit result)))
        (is (str/includes? (str (:err result) (:out result)) "No SwarmForge swarm")))
      (finally
        (fs/delete-tree root)))))

(deftest the-handoff-daemon-runs-in-the-projects-own-tmux-session
  ;; Given a project with a tmux socket of its own
  ;; When SwarmForge starts that project's handoff daemon
  ;; Then the daemon runs in a session on that socket rather than as a child of
  ;; whoever asked for the start - because the runtime exits as soon as the swarm
  ;; is up, and a caller can take its process group with it, which on 2026-09-28
  ;; twice left a project running with a daemon that had already died and its
  ;; handoffs stuck in the outbox
  (let [root (tmp-dir)
        sock (str (fs/path root "swarm.sock"))
        daemon-dir (fs/path root ".swarmforge" "daemon")
        pid-file (fs/path daemon-dir "handoffd.pid")
        ctx {:script-dir scripts-dir
             :working-dir root
             :tmux-socket sock
             :daemon-dir daemon-dir
             :handoff-daemon-log (fs/path daemon-dir "handoffd.log")}]
    (try
      (write-file (fs/path root ".swarmforge/tmux-socket") (str sock "\n"))
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (require 'swarmforge)
      ((resolve 'swarmforge/start-handoff-daemon!) ctx)
      (let [deadline (+ (System/currentTimeMillis) 5000)]
        (while (and (not (fs/exists? pid-file)) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50)))
      (is (fs/exists? pid-file) "the daemon did not write its pid file")
      (is (= 0 (:exit (run {:dir root :ok? false}
                           "tmux" "-S" sock "has-session" "-t" "swarmforge-handoffd")))
          "the daemon must run in a session of the project's own")
      (let [pid (Long/parseLong (str/trim (slurp (str pid-file))))
            handle (java.lang.ProcessHandle/of pid)]
        (is (.isPresent handle) "the daemon recorded a pid that is not running")
        (let [parent (.parent (.get handle))]
          (is (not= (.pid (java.lang.ProcessHandle/current))
                    (when (.isPresent parent) (.pid (.get parent))))
              "the daemon must not be a child of the process that started it")))
      (run {:dir root} (script "stop_handoff_daemon.sh") (str root))
      (is (not (fs/exists? pid-file)) "stopping must clear the pid file")
      (is (not= 0 (:exit (run {:dir root :ok? false}
                              "tmux" "-S" sock "has-session" "-t" "swarmforge-handoffd")))
          "stopping must end the session too")
      (finally
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server")
        (fs/delete-tree root)))))

(deftest close-swarm-kills-tmux-sessions-and-stops-daemon
  (let [root (tmp-dir)
        sock (str (fs/path root "swarm.sock"))
        pid-file (fs/path root ".swarmforge/daemon/handoffd.pid")
        daemon (.start (java.lang.ProcessBuilder. ["sleep" "120"]))
        pid (str (.pid daemon))]
    (try
      (write-file (fs/path root ".swarmforge/tmux-socket") (str sock "\n"))
      (write-file (fs/path root ".swarmforge/sessions.tsv")
                  (str "1\tcoder\tswarmforge-coder\tCoder\tcodex\n"
                       "2\tcleaner\tswarmforge-cleaner\tCleaner\tcodex\n"))
      (write-file (fs/path root ".swarmforge/window-ids") "win-a\nwin-b\n")
      (write-file pid-file (str pid "\n"))
      (run {:dir root} "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-coder" "sleep" "120")
      (run {:dir root} "tmux" "-S" sock "new-session" "-d" "-s" "swarmforge-cleaner" "sleep" "120")
      (let [result (run {:dir root
                         :env {"SWARMFORGE_TERMINAL_BACKEND" "none"}}
                        (close-swarm)
                        (str root))]
        (is (= 0 (:exit result)))
        (is (not= 0 (:exit (run {:dir root :ok? false}
                                "tmux" "-S" sock "has-session" "-t" "swarmforge-coder"))))
        (is (not= 0 (:exit (run {:dir root :ok? false}
                                "tmux" "-S" sock "has-session" "-t" "swarmforge-cleaner"))))
        (is (not (fs/exists? pid-file)))
        (is (false? (.isAlive daemon))))
      (finally
        (when (.isAlive daemon)
          (.destroyForcibly daemon))
        (run {:dir root :ok? false} "tmux" "-S" sock "kill-server")
        (fs/delete-tree root)))))

(defn write-echo-tool! [root tool]
  (write-file (fs/path root ".swarmforge/roles.tsv")
              (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
  (write-file (fs/path root ".swarmforge/tools" tool "bb.edn")
              (str "{:tasks {" tool " (apply println *command-line-args*)}}\n")))

(deftest clj-mutate-wrapper-is-differential-with-four-workers
  ;; Given an installed clj-mutate wrapper
  ;; When it is invoked with --mutate-all
  ;; Then --mutate-all is dropped and --max-workers 4 is used
  (let [root (tmp-dir)]
    (try
      (write-echo-tool! root "clj-mutate")
      (run {:dir root
            :env {"SWARMFORGE_TOOL_SRC"
                  (str (fs/path root ".swarmforge" "tools" "clj-mutate"))}}
           (script "swarm_tool.sh") "ensure" "clj-mutate")
      (let [out (:out (run {:dir root}
                           (str (fs/path root ".swarmforge/bin/clj-mutate"))
                           "src/htw/game.clj" "--reuse-lcov" "--mutate-all"
                           "--test-command" "bb test"))]
        (is (str/includes? out "--max-workers 4"))
        (is (not (str/includes? out "--mutate-all"))))
      (finally
        (fs/delete-tree root)))))

(deftest clj-mutate-scan-does-not-inject-max-workers
  ;; Given an installed clj-mutate wrapper
  ;; When it is invoked with --scan
  ;; Then it does not add --max-workers
  (let [root (tmp-dir)]
    (try
      (write-echo-tool! root "clj-mutate")
      (run {:dir root
            :env {"SWARMFORGE_TOOL_SRC"
                  (str (fs/path root ".swarmforge" "tools" "clj-mutate"))}}
           (script "swarm_tool.sh") "ensure" "clj-mutate")
      (let [out (:out (run {:dir root}
                           (str (fs/path root ".swarmforge/bin/clj-mutate"))
                           "src/htw/game.clj" "--scan"))]
        (is (not (str/includes? out "--max-workers"))))
      (finally
        (fs/delete-tree root)))))

(deftest gherkin-mutator-wrapper-is-differential-with-four-workers
  ;; Given an installed gherkin-mutator wrapper
  ;; When it is invoked with --level full
  ;; Then the level is hard and --workers 4 is used
  (let [root (tmp-dir)
        aps (fs/path root "aps-src")]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (write-file (fs/path aps "bb.edn")
                  "{:tasks {gherkin-mutator (apply println *command-line-args*)}}\n")
      (run {:dir root :env {"SWARMFORGE_TOOL_SRC" (str aps)
                            "PATH" (System/getenv "PATH")
                            "GIT_CONFIG_NOSYSTEM" "1"}}
           (script "swarm_tool.sh") "ensure" "gherkin-mutator")
      (let [out (:out (run {:dir root}
                           (str (fs/path root ".swarmforge/bin/gherkin-mutator"))
                           "--feature" "features/a.feature" "--level" "full"
                           "--runner-worker" "true"))]
        (is (str/includes? out "--level hard"))
        (is (str/includes? out "--workers 4"))
        (is (not (str/includes? out "--level full"))))
      (finally
        (fs/delete-tree root)))))

(deftest constitution-tool-wrappers-do-not-use-a-lock-file
  ;; Given an installed constitution tool wrapper
  ;; When it is written
  ;; Then it does not take a project lock directory
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "specifier\tmaster\t%s\tsession\tSpecifier\tcodex\ttask\n" root))
      (write-file (fs/path root ".swarmforge/tools/crap4clj/bb.edn")
                  "{:tasks {crap4clj identity}}\n")
      (run {:dir root} (script "swarm_tool.sh") "ensure" "crap4clj")
      (let [wrapper (slurp (str (fs/path root ".swarmforge/bin/crap4clj")))]
        (is (not (str/includes? wrapper "constitution-tools.lock")))
        (is (not (str/includes? wrapper "SWARMFORGE_TOOL_HELD"))))
      (finally
        (fs/delete-tree root)))))

(deftest ready-for-next-treats-blank-receive-mode-as-task
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "sender\tmaster\t%s\tsession\tSender\tcodex\t\n" root))
      (doseq [dir [".swarmforge/handoffs/outbox/tmp"
                   ".swarmforge/handoffs/sent"
                   ".swarmforge/handoffs/failed"
                   ".swarmforge/handoffs/inbox/new"
                   ".swarmforge/handoffs/inbox/in_process"
                   ".swarmforge/handoffs/inbox/completed"]]
        (fs/create-dirs (fs/path root dir)))
      (let [mode (run {:dir root :env {"SWARMFORGE_ROLE" "sender"}}
                      (script "handoff_lib.bb") "role-receive-mode" "sender")
            ready (run {:dir root :env {"SWARMFORGE_ROLE" "sender"} :ok? false}
                       (script "ready_for_next.sh"))]
        (is (str/includes? (:out mode) "task"))
        (is (zero? (:exit ready)))
        (is (str/includes? (:out ready) "NO_TASK")))
      (write-file (fs/path root ".swarmforge/handoffs/inbox/in_process/50_item.handoff")
                  (str "id: 1\n"
                       "from: sender\n"
                       "to: sender\n"
                       "priority: 50\n"
                       "type: note\n"
                       "task: HTW\n"
                       "\n"
                       "body\n"))
      (let [done (run {:dir root :env {"SWARMFORGE_ROLE" "sender"} :ok? false}
                      (script "done_with_current.sh"))]
        (is (zero? (:exit done)))
        (is (str/includes? (:out done) "COMPLETED:"))
        (is (re-find #"MAIL_WAITING|NO_TASK" (:out done))))
      (finally
        (fs/delete-tree root)))))

(deftest ready-for-next-unknown-role-fails
  (let [root (tmp-dir)]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "sender\tmaster\t%s\tsession\tSender\tcodex\ttask\n" root))
      (let [ready (run {:dir root :env {"SWARMFORGE_ROLE" "ghost"} :ok? false}
                       (script "ready_for_next.sh"))
            done (run {:dir root :env {"SWARMFORGE_ROLE" "ghost"} :ok? false}
                      (script "done_with_current.sh"))]
        (is (not (zero? (:exit ready))))
        (is (str/includes? (str (:err ready) (:out ready)) "Unknown role"))
        (is (not (zero? (:exit done))))
        (is (str/includes? (str (:err done) (:out done)) "Unknown role")))
      (finally
        (fs/delete-tree root)))))

(deftest finish-done-logs-archive-throw-and-still-announces
  (let [root (tmp-dir)
        lib (fs/path root "handoff_lib.bb")]
    (try
      (init-repo! root)
      (write-file (fs/path root ".swarmforge/roles.tsv")
                  (format "sender\tmaster\t%s\tsession\tSender\tcodex\ttask\n" root))
      (fs/create-dirs (fs/path root ".swarmforge/handoffs/inbox/new"))
      (fs/copy (script "handoff_lib.bb") lib)
      (let [result (run {:dir root :env {"SWARMFORGE_ROLE" "sender"} :ok? false}
                        "bb" (str lib) "finish-done")]
        (is (zero? (:exit result)))
        (is (re-find #"MAIL_WAITING|NO_TASK" (:out result)))
        (is (str/includes? (str (:err result)) "archive failed"))
        (is (str/includes? (str (:err result)) "sender"))
        (is (str/includes? (str (:err result)) (str root))))
      (finally
        (fs/delete-tree root)))))

(deftest a-dashboard-reuses-its-port-only-when-the-port-is-free
  ;; Given a forge whose dashboard last served on a port
  ;; When the launcher is asked what it would reuse
  ;; Then it names that port, and it says whether the port it was given is free -
  ;; including a port another process is holding, which is the case that would
  ;; otherwise hand a taken port to the new dashboard
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root ".swarmforge/dashboard-url") "http://127.0.0.1:49999\n")
      (let [held (java.net.ServerSocket.)
            _ (.bind held (java.net.InetSocketAddress. "127.0.0.1" 0))
            free-port (.getLocalPort held)]
        (try
          (.close held)
          (let [free (run {:dir root} (script "swarmforge.bb") "--test-dashboard-address"
                          (str root) (str free-port))]
            (is (str/includes? (:out free) "previous=49999"))
            (is (str/includes? (:out free) "available=true")))
          (let [taken-socket (doto (java.net.ServerSocket.)
                               (.setReuseAddress true)
                               (.bind (java.net.InetSocketAddress. "127.0.0.1" free-port)))
                taken (run {:dir root} (script "swarmforge.bb") "--test-dashboard-address"
                           (str root) (str free-port))]
            (try
              (is (str/includes? (:out taken) "previous=49999"))
              (is (str/includes? (:out taken) "available=false"))
              (finally (.close taken-socket))))
          (fs/delete-tree (fs/path root ".swarmforge"))
          (let [none (run {:dir root} (script "swarmforge.bb") "--test-dashboard-address"
                          (str root) (str free-port))]
            (is (str/includes? (:out none) "previous=none")))
          (finally (.close held))))
      (finally (fs/delete-tree root)))))

(deftest dashboard-port-migrates-and-rejects-malformed-state
  ;; Given URL-only legacy state, both files, and malformed or unsafe values
  ;; When the launcher reads its preferred port
  ;; Then it migrates safely, trusts valid dashboard-port state, and ignores bad values
  (let [root (tmp-dir)
        state (fs/path root ".swarmforge")
        url-file (fs/path state "dashboard-url")
        port-file (fs/path state "dashboard-port")
        probe (java.net.ServerSocket.)]
    (try
      (.bind probe (java.net.InetSocketAddress. "127.0.0.1" 0))
      (let [free-port (.getLocalPort probe)
            address! (fn []
                       (:out (run {:dir root}
                                  (script "swarmforge.bb")
                                  "--test-dashboard-address"
                                  (str root) (str free-port))))]
        (.close probe)
        (write-file url-file "http://127.0.0.1:49999\n")
        (is (str/includes? (address!) "previous=49999"))
        (is (= "49999\n" (slurp (str port-file))))

        (write-file url-file "http://127.0.0.1:49999\n")
        (write-file port-file "50011\n")
        (is (str/includes? (address!) "previous=50011"))

        (write-file port-file "$(touch /tmp/not-a-port)\n")
        (is (str/includes? (address!) "previous=49999"))
        (is (= "49999\n" (slurp (str port-file))))

        (write-file url-file "http://127.0.0.1:70000\n")
        (write-file port-file "../../unsafe\n")
        (is (str/includes? (address!) "previous=none"))
        (is (= "../../unsafe\n" (slurp (str port-file))))

        (write-file url-file "http://127.0.0.1:50012\n")
        (write-file port-file "not-a-port\n")
        (is (str/includes? (address!) "previous=50012"))
        (is (= "50012\n" (slurp (str port-file)))))
      (finally
        (.close probe)
        (fs/delete-tree root)))))

(deftest dashboard-prefers-a-time-wait-port-over-a-listener
  ;; Given a recently closed listener whose connection remains in TIME_WAIT
  ;; Then the strict bind and listener checks keep the port reusable
  (let [server (java.net.ServerSocket.)
        accepted (atom nil)
        client (java.net.Socket.)]
    (try
      (.bind server (java.net.InetSocketAddress. "127.0.0.1" 0))
      (let [port (.getLocalPort server)]
        (.connect client (java.net.InetSocketAddress. "127.0.0.1" port))
        (reset! accepted (.accept server))
        (.close client)
        (Thread/sleep 50)
        (.close ^java.net.Socket @accepted)
        (.close server)
        (let [result (run {:dir repo-root}
                          (script "swarmforge.bb")
                          "--test-dashboard-port-usable" (str port))
              out (:out result)]
          (is (str/includes? out "usable=true"))
          (is (str/includes? out "listening=false"))))
      (finally
        (when-let [socket @accepted] (.close ^java.net.Socket socket))
        (.close client)
        (.close server)))))

(deftest pack-web-production-main-does-not-run-test-flags
  (let [result (run {:dir repo-root :ok? false}
                    "bb" (script "pack_web.bb") "--test-html")]
    (is (not (zero? (:exit result))))
    (is (str/includes? (slurp (script "pack_web.bb")) "--serve"))
    (is (not (re-find #"--test-state\" \(test-state!" (slurp (script "pack_web.bb")))))
    (is (str/includes? (slurp (str (fs/path repo-root "test/swarmforge/pack_web_test.bb"))) "--test-state"))))

(deftest a-forwarded-approval-carries-the-gate-with-it
  ;; Given a request whose text is an approval notification the bridge wrote,
  ;; an old clarification notice, and a request that is neither
  ;; When the dashboard wakes the pane
  ;; Then only the approval notification carries the rule that the decision is
  ;; the operator's, and the others carry only the answering command
  (let [approval (run {:dir repo-root} (script "pack_web.sh") "--test-chat-wake"
                      "req-a" (str "Approval for initial-setup in forgelet-app\n"
                                   "Gate: specifier → coder\n"
                                   "React ✅ to approve, or reply in this thread to send it back."))
        clarification (run {:dir repo-root} (script "pack_web.sh") "--test-chat-wake"
                           "req-c" (str "Clarification for forgelet-app from specifier\n"
                                        "Question: restart the daemon?\n"
                                        "Reply in this thread with the answer."))
        ordinary (run {:dir repo-root} (script "pack_web.sh") "--test-chat-wake"
                      "req-o" "is the build green?")]
    (is (str/includes? (:out approval) "the gate is the operator's"))
    (is (str/includes? (:out approval) "Do not approve unless the operator says to"))
    (is (not (str/includes? (:out clarification) "the operator's")))
    (is (not (str/includes? (:out clarification) "Do not answer it")))
    (is (not (str/includes? (:out ordinary) "the operator's")))))

(deftest chat-request-carries-the-command-that-answers-it
  ;; Given a chat request the dashboard took for the operator
  ;; When the dashboard wakes the master role's pane
  ;; Then the request carries the command that answers it, so a session that
  ;; never read its prompt, or read a stale one, still answers through the tool
  (let [result (run {:dir repo-root}
                    (script "pack_web.sh") "--test-chat-wake"
                    "req-1" "is the build green?")
        wake (:out result)]
    (is (zero? (:exit result)) (:err result))
    (is (str/includes? wake "[req-1] is the build green?"))
    (is (str/includes? wake
                       "Answer with: pack_dashboard_request.sh answer req-1 ./tmp/answer.txt"))
    (is (str/includes? wake "a reply only in this pane reaches nobody"))))

(deftest get-swarm-forge-help-names-the-layer-readme
  ;; Given an operator who asks the helper what it does
  ;; When it prints its usage
  ;; Then the usage points at this fork's README, which is where what the layer is
  ;; and where a forge's own things go are documented - and a composition aimed at
  ;; another branch by override points at that branch's page, not at ours
  (let [helper (str (fs/path repo-root "get-swarm-forge"))
        usage (fn [result] (str (:out result) (:err result)))
        mine (run {:dir repo-root} helper "-h")
        other (run {:dir repo-root
                    :env {"SWARMFORGE_REPO_URL" "https://example.test/other"
                          "SWARMFORGE_BASE_REF" "somebranch"}}
                   helper "-h")]
    (is (zero? (:exit mine)) (:err mine))
    (is (str/includes? (usage mine) "blob/forgelet/README.md") (usage mine))
    (is (str/includes? (usage mine) "local-scripts") (usage mine))
    (is (str/includes? (usage other)
                       "https://example.test/other/blob/somebranch/README.md")
        (usage other))))

(deftest get-swarm-forge-keeps-its-scratch-when-it-fails
  ;; Given a bridge whose build fails
  ;; When the composition runs
  ;; Then it names the scratch it left, and that scratch is there to be read
  (let [host (tmp-dir)
        base (tmp-dir)
        packs (tmp-dir)
        bridge (tmp-dir)
        marker "get-swarm-forge: failed, and left its scratch at "]
    (try
      (doseq [name ["swarmforge.sh" "handoffd.bb" "done_with_current.sh"
                    "route_card.sh" "route_card.bb"
                    "install-agent-credentials.sh"]]
        (write-file (fs/path base "swarmforge/scripts" name) (str name "\n")))
      (write-file (fs/path base "swarmforge/roles/lieutenant.prompt") "LIEUTENANT\n")
      (write-file (fs/path base "swarmforge/constitution/articles/engineering.prompt") "ENG\n")
      (write-file (fs/path base "swarmforge/constitution/articles/workflow.prompt") "WF\n")
      (write-file (fs/path base "swarmforge/constitution/articles/handoffs.prompt") "HO\n")
      (fs/create-dirs (fs/path base "swarmforge/launchers/forge-root"))
      (fs/copy (fs/path repo-root "swarmforge/launchers/forge-root/swarm")
               (fs/path base "swarmforge/launchers/forge-root/swarm"))
      (write-file (fs/path base "swarm") "#!/bin/sh\necho swarm\n")
      (doseq [pack-name ["two-pack" "four-pack" "six-pack"]]
        (let [pack (fs/path packs pack-name)]
          (write-file (fs/path pack "swarm") "#!/bin/sh\necho swarm\n")
          (write-file (fs/path pack "swarmforge/swarmforge.conf") "window specifier grok master\n")
          (write-file (fs/path pack "swarmforge/roles/specifier.prompt") "specifier\n")))
      (write-file (fs/path bridge "scripts/build.sh") "#!/bin/sh\nexit 1\n")
      (run {:dir bridge} "chmod" "+x" "scripts/build.sh")
      (let [result (run {:dir host
                         :ok? false
                         :env {"SWARMFORGE_BASE_DIR" (str base)
                               "SWARMFORGE_PACKS_DIR" (str packs)
                               "SWARMFORGE_BRIDGE_DIR" (str bridge)}}
                        (str (fs/path repo-root "get-swarm-forge"))
                        "project-manager")
            named (some (fn [line]
                          (let [line (str/trim line)]
                            (when (str/starts-with? line marker)
                              (subs line (count marker)))))
                        (str/split-lines (str (:err result))))]
        (is (not (zero? (:exit result))))
        (is (some? named) (str "the failure did not name its scratch: " (:err result)))
        (is (fs/directory? named))
        ;; /var is a symlink to /private/var on macOS, so compare the real paths.
        (is (str/starts-with? (str (fs/real-path named)) (str (fs/real-path host))))
        (is (str/includes? (str named) "/tmp/swarmforge-compose-")))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree packs)
        (fs/delete-tree bridge)))))

(deftest get-swarm-forge-separates-forge-and-single-agent-launchers
  (let [host (tmp-dir)
        base (tmp-dir)
        packs (tmp-dir)
        project-launcher
        (str "#!/usr/bin/env zsh\n"
             "set -euo pipefail\n"
             "SCRIPT_DIR=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n"
             "exec bb \"$SCRIPT_DIR/swarmforge/scripts/agent-runner.bb\""
             " --root \"$SCRIPT_DIR\" \"$@\"\n")
        family-launcher
        (slurp (str (fs/path repo-root "swarmforge/launchers/forge-root/swarm")))
        nested-launcher (fs/path host "projects" "existing" "swarm")]
    (try
      (fs/copy-tree (fs/path repo-root "swarmforge/scripts")
                    (fs/path base "swarmforge/scripts")
                    {:replace-existing true})
      (fs/create-dirs (fs/path base "swarmforge/launchers/forge-root"))
      (fs/copy (fs/path repo-root "swarmforge/launchers/forge-root/swarm")
               (fs/path base "swarmforge/launchers/forge-root/swarm"))
      (write-file (fs/path base "swarmforge/constitution.prompt")
                  "Constitution.\n")
      (write-file (fs/path base "swarmforge/roles/lieutenant.prompt")
                  "Lieutenant.\n")
      (doseq [name ["engineering.prompt" "workflow.prompt" "handoffs.prompt"
                    "privacy.prompt" "stopping-without-finishing.prompt"]]
        (write-file (fs/path base "swarmforge/constitution/articles" name)
                    (str name "\n")))
      (write-file (fs/path base "swarm") project-launcher)
      (fs/set-posix-file-permissions (fs/path base "swarm") "rwxr-xr-x")
      (write-file (fs/path packs "swarmforge/swarmforge.conf")
                  "window coder codex master\n")
      (write-file (fs/path packs "swarmforge/roles/coder.prompt")
                  "Coder.\n")
      (write-file nested-launcher project-launcher)
      (fs/set-posix-file-permissions nested-launcher "rwxr-xr-x")
      (run {:dir base} "git" "init" "-q")
      (run {:dir base} "git" "config" "user.email" "test@example.com")
      (run {:dir base} "git" "config" "user.name" "Test User")
      (run {:dir base} "git" "add" ".")
      (run {:dir base} "git" "commit" "-q" "-m" "layer")

      (let [result
            (run {:dir host
                  :env {"SWARMFORGE_BASE_DIR" (str base)
                        "SWARMFORGE_PACKS_DIR" (str packs)
                        "SWARMFORGE_SKIP_BRIDGE" "1"
                        "SWARMFORGE_NO_SELF_UPDATE" "1"}}
                 (str (fs/path repo-root "get-swarm-forge"))
                 "lieutenant")
            manifest (edn/read-string
                      (slurp (str (fs/path host
                                           ".swarmforge/runtime-manifest.edn"))))]
        (is (zero? (:exit result)) (str (:err result) (:out result)))
        (is (= family-launcher (slurp (str (fs/path host "swarm")))))
        (is (str/includes? (slurp (str (fs/path host "swarm")))
                           "swarmforge/scripts/swarmforge.sh"))
        (is (str/includes? (slurp (str (fs/path base "swarm")))
                           "agent-runner.bb"))
        (is (= project-launcher (slurp (str nested-launcher))))
        (is (= "forge-root" (:entrypoint_owner manifest)))
        (is (= ["swarm"] (mapv first (:entrypoint_files manifest))))
        (is (not-any? #(= "swarm" (first %)) (:files manifest))))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree packs)))))

(deftest get-swarm-forge-rejects-conflicting-layer-sources-before-composition
  (let [host (tmp-dir)
        base (tmp-dir)
        git-dir (tmp-dir)
        sentinel (fs/path host "operator-work.txt")]
    (try
      (write-file sentinel "keep\n")
      (let [result
            (run {:dir host
                  :ok? false
                  :env {"SWARMFORGE_BASE_DIR" (str base)
                        "SWARMFORGE_GIT_DIR" (str git-dir)
                        "SWARMFORGE_SKIP_BRIDGE" "1"}}
                 (str (fs/path repo-root "get-swarm-forge"))
                 "project-manager")]
        (is (not (zero? (:exit result))))
        (is (str/includes? (str (:err result))
                           "SWARMFORGE_BASE_DIR and SWARMFORGE_GIT_DIR select different layer sources"))
        (is (= "keep\n" (slurp (str sentinel))))
        (is (not (fs/exists? (fs/path host "projects"))))
        (is (not (fs/exists? (fs/path host ".swarmforge/project-pack")))))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree git-dir)))))

(deftest get-swarm-forge-rejects-a-local-layer-without-one-committed-identity
  (let [host (tmp-dir)
        base (tmp-dir)]
    (try
      (write-file (fs/path base "swarm") "#!/bin/sh\n# committed\n")
      (run {:dir base} "git" "init" "-q")
      (run {:dir base} "git" "config" "user.email" "test@example.com")
      (run {:dir base} "git" "config" "user.name" "Test User")
      (run {:dir base} "git" "add" "swarm")
      (run {:dir base} "git" "commit" "-q" "-m" "layer")
      (write-file (fs/path base "swarm") "#!/bin/sh\n# uncommitted\n")
      (let [result
            (run {:dir host
                  :ok? false
                  :env {"SWARMFORGE_BASE_DIR" (str base)
                        "SWARMFORGE_SKIP_BRIDGE" "1"}}
                 (str (fs/path repo-root "get-swarm-forge"))
                 "project-manager")]
        (is (not (zero? (:exit result))))
        (is (str/includes? (str (:err result))
                           "uncommitted runtime changes"))
        (is (not (fs/exists? (fs/path host "projects"))))
        (is (not (fs/exists? (fs/path host "swarm")))))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)))))

(deftest get-swarm-forge-keeps-the-layer-commit-resolved-before-a-branch-advance
  (let [root (tmp-dir)
        host (fs/path root "host")
        layer (fs/path root "layer")
        product-parent (fs/path root "product")
        pack (fs/path product-parent "two-pack")
        bin (fs/path root "bin")
        curl (fs/path bin "curl")]
    (try
      (fs/create-dirs host)
      (doseq [name ["swarmforge.sh" "handoffd.bb" "done_with_current.sh"
                    "route_card.sh" "route_card.bb"
                    "install-agent-credentials.sh"
                    "matrix-bridge.sh"]]
        (write-file (fs/path layer "swarmforge/scripts" name) (str name "\n")))
      (fs/copy (fs/path scripts-dir "forge_runtime_upgrade.bb")
               (fs/path layer "swarmforge/scripts/forge_runtime_upgrade.bb"))
      (fs/copy (fs/path scripts-dir "forge_runtime_upgrade.sh")
               (fs/path layer "swarmforge/scripts/forge_runtime_upgrade.sh"))
      (write-file (fs/path layer "swarmforge/scripts/doorbell.bb")
                  "OLD-DOORBELL\n")
      (write-file (fs/path layer "swarmforge/scripts/role_health.bb")
                  "OLD-ROLE-HEALTH\n")
      (doseq [name ["engineering.prompt" "workflow.prompt" "handoffs.prompt"
                    "privacy.prompt" "stopping-without-finishing.prompt"]]
        (write-file (fs/path layer "swarmforge/constitution/articles" name)
                    (str "OLD-" name "\n")))
      (write-file (fs/path layer "swarmforge/constitution.prompt")
                  "OLD-CONSTITUTION\n")
      (write-file (fs/path layer "swarmforge/roles/lieutenant.prompt")
                  "OLD-LIEUTENANT\n")
      (write-file (fs/path layer "swarm") "#!/bin/sh\necho old\n")
      (run {:dir layer} "git" "init" "-q")
      (run {:dir layer} "git" "config" "user.email" "test@example.com")
      (run {:dir layer} "git" "config" "user.name" "Test User")
      (run {:dir layer} "git" "add" ".")
      (run {:dir layer} "git" "commit" "-q" "-m" "old runtime")
      (run {:dir layer} "git" "branch" "-M" "forgelet")
      (let [old-commit (str/trim
                        (:out (run {:dir layer} "git" "rev-parse" "HEAD")))]
        (write-file (fs/path pack "swarm") "#!/bin/sh\necho pack\n")
        (write-file (fs/path pack "swarmforge/swarmforge.conf")
                    "window coder\n")
        (write-file (fs/path pack "swarmforge/roles/coder.prompt")
                    "coder\n")
        (write-file
         curl
         (str "#!/bin/sh\n"
              "set -eu\n"
              "out=''\n"
              "url=''\n"
              "while [ $# -gt 0 ]; do\n"
              "  case \"$1\" in\n"
              "    -o) out=\"$2\"; shift 2 ;;\n"
              "    -*) shift ;;\n"
              "    *) url=\"$1\"; shift ;;\n"
              "  esac\n"
              "done\n"
              "case \"$url\" in\n"
              "  */archive/refs/heads/two-pack.tar.gz)\n"
              "    tar -czf \"$out\" -C " (str product-parent) " two-pack\n"
              "    printf 'NEW-ROLE-HEALTH\\n' > "
              (str (fs/path layer "swarmforge/scripts/role_health.bb")) "\n"
              "    git -C " (str layer) " add swarmforge/scripts/role_health.bb\n"
              "    git -C " (str layer)
              " -c user.name='Test User' -c user.email='test@example.com'"
              " commit -q -m 'branch advanced during composition'\n"
              "    ;;\n"
              "  *) exit 22 ;;\n"
              "esac\n"))
        (run {:dir root} "chmod" "+x" (str curl))
        (let [result
              (run {:dir host
                    :env {"PATH" (str bin ":" (System/getenv "PATH"))
                          "SWARMFORGE_REPO_URL" "https://fixture.invalid"
                          "SWARMFORGE_GIT_DIR" (str layer)
                          "SWARMFORGE_SKIP_BRIDGE" "1"
                          "SWARMFORGE_NO_SELF_UPDATE" "1"}}
                   (str (fs/path repo-root "get-swarm-forge"))
                   "two-pack")
              manifest (edn/read-string
                        (slurp (str (fs/path host
                                             ".swarmforge/runtime-manifest.edn"))))
              advanced (str/trim
                        (:out (run {:dir layer} "git" "rev-parse" "HEAD")))]
          (is (zero? (:exit result)) (str (:err result) (:out result)))
          (is (not= old-commit advanced))
          (is (= old-commit (:source_commit manifest)))
          (is (= "OLD-ROLE-HEALTH\n"
                 (slurp (str (fs/path host
                                      "swarmforge/scripts/role_health.bb")))))
          (is (= "OLD-DOORBELL\n"
                 (slurp (str (fs/path host
                                      "swarmforge/scripts/doorbell.bb")))))
          (is (= "#!/bin/sh\necho pack\n"
                 (slurp (str (fs/path host "swarm")))))
          (is (= "pack" (:entrypoint_owner manifest)))))
      (finally
        (fs/delete-tree root)))))

(deftest get-swarm-forge-updates-its-own-copy-from-the-layer
  ;; Given an installed helper and a layer whose branch carries a different one
  ;; When the installed copy composes
  ;; Then it replaces itself with the layer's copy and starts again as that - and
  ;; the escape hatch leaves it alone, for working on the helper itself
  (let [dir (tmp-dir)
        installed (fs/path dir "get-swarm-forge")
        layer (fs/path dir "layer")
        stub "#!/usr/bin/env zsh\necho 'the newer helper ran'\n"
        env {"SWARMFORGE_REPO_URL" "http://127.0.0.1:9/archive"
             "SWARMFORGE_GIT_DIR" (str layer)}]
    (try
      (fs/copy (fs/path repo-root "get-swarm-forge") installed)
      (write-file (fs/path layer "get-swarm-forge") stub)
      (run {:dir layer} "chmod" "+x" "get-swarm-forge")
      (run {:dir layer} "git" "init" "-q")
      (run {:dir layer} "git" "config" "user.email" "test@example.com")
      (run {:dir layer} "git" "config" "user.name" "Test User")
      (run {:dir layer} "git" "add" "get-swarm-forge")
      (run {:dir layer} "git" "commit" "-q" "-m" "the layer")
      (run {:dir layer} "git" "branch" "-M" "forgelet")
      ;; The product is fetched before the layer, so the layer repository needs a
      ;; branch by that name for the run to reach the self-update at all.
      (run {:dir layer} "git" "branch" "project-manager")

      (let [result (run {:dir dir :env env :ok? false} (str installed) "project-manager")]
        (is (str/includes? (:out result) "replaced itself with the helper from forgelet")
            (:out result))
        (is (str/includes? (:out result) "the newer helper ran") (:out result))
        (is (= stub (slurp (str installed)))))

      (fs/copy (fs/path repo-root "get-swarm-forge") installed {:replace-existing true})
      (run {:dir dir :env (assoc env "SWARMFORGE_NO_SELF_UPDATE" "1") :ok? false}
           (str installed) "project-manager")
      (is (str/includes? (slurp (str installed)) "maybe-update-self")
          "the escape hatch left the installed copy alone")
      (finally
        (fs/delete-tree dir)))))

(deftest get-swarm-forge-seeds-this-forges-own-lieutenant-file-once
  ;; Given a layer that carries a default for the forge's own lieutenant additions
  ;; When a forge is composed twice, with the forge's own file written in between
  ;; Then the first composition seeds it and the second leaves it alone
  (let [host (tmp-dir)
        base (tmp-dir)
        packs (tmp-dir)
        local-file (fs/path host "swarmforge/roles/local-lieutenant.prompt")]
    (try
      (doseq [name ["swarmforge.sh" "handoffd.bb" "done_with_current.sh"
                    "route_card.sh" "route_card.bb"
                    "install-agent-credentials.sh"]]
        (write-file (fs/path base "swarmforge/scripts" name) (str name "\n")))
      (write-file (fs/path base "swarmforge/roles/lieutenant.prompt") "LAYER-LIEUTENANT\n")
      (write-file (fs/path base "swarmforge/roles/local-lieutenant.prompt") "LAYER-DEFAULT-LOCAL\n")
      (write-file (fs/path base "swarmforge/constitution/articles/engineering.prompt") "MAIN-ENGINEERING\n")
      (write-file (fs/path base "swarmforge/constitution/articles/workflow.prompt") "MAIN-WORKFLOW\n")
      (write-file (fs/path base "swarmforge/constitution/articles/handoffs.prompt") "MAIN-HANDOFFS\n")
      (fs/create-dirs (fs/path base "swarmforge/launchers/forge-root"))
      (fs/copy (fs/path repo-root "swarmforge/launchers/forge-root/swarm")
               (fs/path base "swarmforge/launchers/forge-root/swarm"))
      (write-file (fs/path base "swarm") "#!/bin/sh\necho swarm\n")
      (doseq [pack-name ["two-pack" "four-pack" "six-pack"]]
        (let [pack (fs/path packs pack-name)]
          (write-file (fs/path pack "swarm") "#!/bin/sh\necho swarm\n")
          (write-file (fs/path pack "swarmforge/swarmforge.conf") "window specifier grok master\n")
          (write-file (fs/path pack "swarmforge/roles/specifier.prompt") "specifier\n")))
      (let [compose (fn []
                      (run {:dir host
                            :env {"SWARMFORGE_BASE_DIR" (str base)
                                  "SWARMFORGE_PACKS_DIR" (str packs)
                                  "SWARMFORGE_SKIP_BRIDGE" "1"}}
                           (str (fs/path repo-root "get-swarm-forge"))
                           "project-manager"))]
        (is (zero? (:exit (compose))) "the first composition failed")
        (is (= "LAYER-DEFAULT-LOCAL\n" (slurp (str local-file)))
            "a fresh forge did not get the layer's default")
        (write-file local-file "WHAT-THIS-FORGE-ADDS\n")
        (is (zero? (:exit (compose))) "the second composition failed")
        (is (= "WHAT-THIS-FORGE-ADDS\n" (slurp (str local-file)))
            "the second composition overwrote this forge's own words"))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree packs)))))

(deftest a-batch-of-panels-names-the-tab-it-splits-into
  ;; Given kitty's remote control, where --next-to is ignored unless the window
  ;; it names is in the tab the launch was told to use, and that tab defaults to
  ;; the active one rather than to the OS window a batch's first panel opened
  ;; When the layer's kitty adapter places a panel beside a sibling of its own
  ;; batch
  ;; Then it names the sibling's tab as well as the sibling, so a project's
  ;; panels land together instead of in whichever window was focused - which is
  ;; how the rest of a batch ended up in the lieutenant's window, measured
  ;; 2026-09-28
  (let [adapter (slurp (str (fs/path scripts-dir "terminal-adapters" "kitty.sh")))]
    (is (str/includes? adapter "--match \"window_id:$sibling_id\"")
        "kitty ignores --next-to outside the launch's tab; the sibling's tab must be named")
    (is (str/includes? adapter "--next-to \"id:$sibling_id\"")
        "the panel must still split beside its sibling, not merely in its tab")))

(deftest six-pack-carries-the-ignore-lines-its-build-needs
  ;; Given a pack whose language writes build output beside its source
  ;; When the layer's copy of that pack's ignore lines is read
  ;; Then the lines a project needs before its first build are in the file
  (let [file (fs/path repo-root "swarmforge" "packs" "six-pack" "gitignore")]
    (is (fs/exists? file) (str "missing " file))
    (let [lines (set (str/split-lines (slurp (str file))))]
      (doseq [line [".idea/" "build/" ".gradle/" ".kotlin/" "local.properties" "tmp/"]]
        (is (contains? lines line) (str "six-pack gitignore lacks " line))))))

(deftest the-lieutenant-is-told-where-this-forges-own-rules-live
  ;; Given the shared lieutenant instructions
  ;; When the prompt is read
  ;; Then it names the file this forge's own additions live in, which is what the
  ;; read-and-follow-it handover follows
  (let [prompt (slurp (str (fs/path repo-root "swarmforge" "roles" "lieutenant.prompt")))]
    (is (str/includes? prompt "swarmforge/roles/local-lieutenant.prompt"))))

(deftest get-swarm-forge-installs-the-bridges-tools
  ;; Given a forge this fork composes, and a bridge to build it from
  ;; When the composition runs
  ;; Then the build is laid out where the adapter looks, the adapter lands in the
  ;; forge's own scripts, and the tools and the rules are installed from that tree
  (let [host (tmp-dir)
        base (tmp-dir)
        packs (tmp-dir)
        bridge (tmp-dir)]
    (try
      (write-file (fs/path host "README.md") "host-readme\n")
      (doseq [name ["swarmforge.sh" "handoffd.bb" "done_with_current.sh"
                    "route_card.sh" "route_card.bb"
                    "install-agent-credentials.sh" "doorbell.bb"]]
        (write-file (fs/path base "swarmforge/scripts" name) (str name "\n")))
      (write-file (fs/path base "swarmforge/scripts/route_card.sh")
                  "CURRENT-ROUTE-SH\n")
      (write-file (fs/path base "swarmforge/scripts/route_card.bb")
                  "CURRENT-ROUTE-BB\n")
      (write-file (fs/path base "swarmforge/scripts/doorbell.bb")
                  "CURRENT-DOORBELL\n")
      (write-file (fs/path base "swarmforge/constitution.prompt") "MAIN\n")
      (write-file (fs/path base "swarmforge/roles/lieutenant.prompt") "LIEUTENANT\n")
      (write-file (fs/path base "swarmforge/swarmforge.conf") "# Lieutenant grok\n")
      (doseq [name ["engineering.prompt" "workflow.prompt" "handoffs.prompt"]]
        (write-file (fs/path base "swarmforge/constitution/articles" name) (str name "\n")))
      (fs/create-dirs (fs/path base "swarmforge/launchers/forge-root"))
      (fs/copy (fs/path repo-root "swarmforge/launchers/forge-root/swarm")
               (fs/path base "swarmforge/launchers/forge-root/swarm"))
      (doseq [pack-name ["two-pack" "four-pack" "six-pack"]]
        (let [pack (fs/path packs pack-name)]
          (write-file (fs/path pack "swarm") "#!/bin/sh\necho swarm\n")
          (write-file (fs/path pack "swarmforge/swarmforge.conf") "window specifier grok master\n")
          (write-file (fs/path pack "swarmforge/constitution.prompt") "PACK\n")
          (write-file (fs/path pack "swarmforge/roles/specifier.prompt") "specifier\n")))
      ;; A bridge standing in for the real one: it builds the two installers and
      ;; the adapter runs them, recording what each was handed.
      (write-file (fs/path bridge "scripts/build.sh")
                  (str "#!/bin/sh\nset -eu\n"
                       "case \" $GOFLAGS \" in\n"
                       "  *\" -buildvcs=false \"*) ;;\n"
                       "  *) echo 'missing -buildvcs=false' >&2; exit 9 ;;\n"
                       "esac\n"
                       "mkdir -p build/acceptance/bin\n"
                       "cp -R installers/. build/acceptance/bin/\n"
                       "chmod +x build/acceptance/bin/*\n"))
      (write-file (fs/path bridge "scripts/matrix-bridge.sh")
                  (str "#!/bin/sh\nset -eu\n"
                       "case \"$1\" in\n"
                       "  install-kit) \"$MATRIX_BRIDGE_KIT_BINARY\" --kit \"$MATRIX_BRIDGE_KIT\" ;;\n"
                       "  install-rules) \"$MATRIX_BRIDGE_RULES_BINARY\" --rules \"$MATRIX_BRIDGE_RULES\" ;;\n"
                       "esac\n"))
      (write-file (fs/path bridge "installers/install-kit")
                  (str "#!/bin/sh\n"
                       "mkdir -p \"$MATRIX_BRIDGE_FORGE_ROOT/.swarmforge\"\n"
                       "cp \"$MATRIX_BRIDGE_KIT/route_card.sh\" \"$MATRIX_BRIDGE_FORGE_ROOT/swarmforge/scripts/route_card.sh\"\n"
                       "cp \"$MATRIX_BRIDGE_KIT/route_card.bb\" \"$MATRIX_BRIDGE_FORGE_ROOT/swarmforge/scripts/route_card.bb\"\n"
                       "printf 'OLD-BRIDGE-DOORBELL\\n' > \"$MATRIX_BRIDGE_FORGE_ROOT/swarmforge/scripts/doorbell.bb\"\n"
                       "echo \"kit $MATRIX_BRIDGE_KIT\" >> \"$MATRIX_BRIDGE_FORGE_ROOT/.swarmforge/bridge-record\"\n"))
      (write-file (fs/path bridge "installers/install-rules")
                  (str "#!/bin/sh\n"
                       "mkdir -p \"$MATRIX_BRIDGE_FORGE_ROOT/.swarmforge\"\n"
                       "echo \"rules $MATRIX_BRIDGE_RULES\" >> \"$MATRIX_BRIDGE_FORGE_ROOT/.swarmforge/bridge-record\"\n"))
      (write-file (fs/path bridge "swarmforge/scripts/kit-marker.sh") "the tools\n")
      (write-file (fs/path bridge "swarmforge/scripts/route_card.sh")
                  "OLD-BRIDGE-ROUTE-SH\n")
      (write-file (fs/path bridge "swarmforge/scripts/route_card.bb")
                  "OLD-BRIDGE-ROUTE-BB\n")
      (write-file (fs/path bridge "rules/stopping-without-finishing.md") "the rules\n")
      (run {:dir bridge} "chmod" "+x"
           "scripts/build.sh" "scripts/matrix-bridge.sh"
           "installers/install-kit" "installers/install-rules")
      (let [result (run {:dir host
                         :ok? false
                         :env {"SWARMFORGE_BASE_DIR" (str base)
                               "SWARMFORGE_PACKS_DIR" (str packs)
                               "SWARMFORGE_BRIDGE_DIR" (str bridge)}}
                        (str (fs/path repo-root "get-swarm-forge"))
                        "project-manager")
            record (fs/path host ".swarmforge/bridge-record")]
        (is (zero? (:exit result)) (:err result))
        (is (fs/directory? (fs/path host "projects/forgelet-bridge/build/acceptance/bin")))
        (is (fs/directory? (fs/path host "projects/forgelet-bridge/rules")))
        (is (fs/executable? (fs/path host "swarmforge/scripts/matrix-bridge.sh")))
        (is (= "CURRENT-ROUTE-SH\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/route_card.sh")))))
        (is (= "CURRENT-ROUTE-BB\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/route_card.bb")))))
        (is (= "CURRENT-DOORBELL\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/doorbell.bb")))))
        (is (fs/exists? record))
        (let [lines (str/split-lines (slurp (str record)))]
          (is (= 2 (count lines)))
          ;; The kit comes from the freshly fetched bridge under this directory's
          ;; own tmp/, not from the forge's projects/forgelet-bridge - and that
          ;; scratch is gone again, because the compose succeeded.
          (is (str/includes? (first lines)
                             (str host "/tmp/swarmforge-compose-")))
          (is (str/includes? (first lines) "/forgelet-bridge/swarmforge/scripts"))
          (is (str/includes? (second lines)
                             (str host "/tmp/swarmforge-compose-")))
          (is (str/includes? (second lines) "/forgelet-bridge/rules"))
          (is (not (str/includes? (first lines) (str host "/projects/"))))
          (is (empty? (fs/glob host "tmp/swarmforge-compose-*")))))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree packs)
        (fs/delete-tree bridge)))))

(deftest get-swarm-forge-copies-only-swarmforge-owned-paths
  (let [host (tmp-dir)
        base (tmp-dir)
        packs (tmp-dir)]
    (try
      (write-file (fs/path host "README.md") "host-readme\n")
      (write-file (fs/path host "bb.edn") "{:paths [\"test\"]}\n")
      (write-file (fs/path host "test/keep.clj") "keep\n")
      (write-file (fs/path host "swarmforge/scripts/matrix-bridge.sh")
                  "BRIDGE-INSTALLED-ADAPTER\n")
      (write-file (fs/path host ".swarmforge/matrix-bridge.json")
                  "{\"state_dir\":\"bridge-state\"}\n")
      (write-file (fs/path host "projects/forgelet-bridge/build/acceptance/bin/forgelet-bridge")
                  "bridge binary\n")
      ;; A forge's own skill, and the layer's copy of one it already has: the
      ;; layer's files are replaced, and a skill the layer does not carry is not.
      (write-file (fs/path host "swarmforge/skills/a-forges-own/SKILL.md") "OWN\n")
      (write-file (fs/path host "swarmforge/skills/forge-requests-by-issue/SKILL.md") "STALE\n")
      (doseq [name ["swarmforge.sh" "handoffd.bb" "done_with_current.sh"
                    "route_card.sh" "route_card.bb"
                    "install-agent-credentials.sh"]]
        (write-file (fs/path base "swarmforge/scripts" name) (str name "\n")))
      (write-file (fs/path base "swarmforge/skills/forge-requests-by-issue/SKILL.md") "LAYER-SKILL\n")
      (write-file
       (fs/path base "swarmforge/skills/convert-pack-project-to-single-agent/SKILL.md")
       "CONVERSION-SKILL\n")
      (write-file (fs/path base "swarmforge/skills/operator-chat/SKILL.md")
                  "OPERATOR-CHAT-SKILL\n")
      (write-file (fs/path base "swarmforge/packs/six-pack/gitignore") "build/\n.idea/\n")
      (write-file (fs/path base "swarmforge/packs/gitignore") ".DS_Store\n")
      (write-file (fs/path base "swarmforge/packs/six-pack/language.conf") "Kotlin\n")
      (write-file (fs/path base "swarm") "#!/bin/sh\necho swarm\n")
      (write-file (fs/path base "swarmforge/constitution.prompt") "MAIN-CONSTITUTION\n")
      (write-file (fs/path base "swarmforge/roles/lieutenant.prompt") "LAYER-LIEUTENANT\n")
      (write-file (fs/path base "swarmforge/roles/local-lieutenant.prompt") "LAYER-DEFAULT-LOCAL\n")
      (write-file (fs/path base "swarmforge/swarmforge.conf") "# Lieutenant grok\n")
      (write-file (fs/path base "swarmforge/constitution/articles/engineering.prompt") "MAIN-ENGINEERING\n")
      (write-file (fs/path base "swarmforge/constitution/articles/workflow.prompt") "MAIN-WORKFLOW\n")
      (write-file (fs/path base "swarmforge/constitution/articles/handoffs.prompt") "MAIN-HANDOFFS\n")
      (write-file (fs/path base "swarmforge/constitution/articles/privacy.prompt") "MAIN-PRIVACY\n")
      (fs/create-dirs (fs/path base "swarmforge/launchers/forge-root"))
      (fs/copy (fs/path repo-root "swarmforge/launchers/forge-root/swarm")
               (fs/path base "swarmforge/launchers/forge-root/swarm"))
      (doseq [pack-name ["two-pack" "four-pack" "six-pack"]]
        (let [pack (fs/path packs pack-name)]
          (write-file (fs/path pack "swarm") "#!/bin/sh\necho swarm\n")
          ;; A pack that carries the answer, and one that does not: two-pack keeps
          ;; none, so the assertion below still says something.
          (when (not= pack-name "two-pack")
            (write-file (fs/path pack "language.conf")
                        (if (= pack-name "six-pack") "Kotlin\n" "Go\n")))
          (write-file (fs/path pack "README.md") "pack-readme\n")
          (write-file (fs/path pack "bb.edn") "pack-bb\n")
          (write-file (fs/path pack "swarmforge/swarmforge.conf")
                      "window specifier grok master\n")
          (write-file (fs/path pack "swarmforge/constitution.prompt") "PACK-CONSTITUTION\n")
          (write-file (fs/path pack "swarmforge/roles/specifier.prompt") "specifier\n")
          (write-file (fs/path pack "swarmforge/constitution/articles/engineering.prompt") "PACK-STALE-ENGINEERING\n")
          (write-file (fs/path pack "swarmforge/constitution/articles/privacy.prompt") "PACK-STALE-PRIVACY\n")
          (write-file (fs/path pack "swarmforge/constitution/articles/project.prompt") "PACK-PROJECT\n")
          (write-file (fs/path pack "swarmforge/constitution/articles/local-workflow.prompt") "PACK-LOCAL-WORKFLOW\n")))
      (let [result (run {:dir host
                         :env {"SWARMFORGE_BASE_DIR" (str base)
                               "SWARMFORGE_PACKS_DIR" (str packs)
                               ;; The bridge step builds a real bridge; this test is
                               ;; about which files the composition owns.
                               "SWARMFORGE_SKIP_BRIDGE" "1"}}
                        (str (fs/path repo-root "get-swarm-forge"))
                        "project-manager")]
        (is (zero? (:exit result)) (:err result))
        (is (= "host-readme\n" (slurp (str (fs/path host "README.md")))))
        (is (= "{:paths [\"test\"]}\n" (slurp (str (fs/path host "bb.edn")))))
        (is (= "keep\n" (slurp (str (fs/path host "test/keep.clj")))))
        (is (= "BRIDGE-INSTALLED-ADAPTER\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/matrix-bridge.sh")))))
        (is (= "{\"state_dir\":\"bridge-state\"}\n"
               (slurp (str (fs/path host
                                    ".swarmforge/matrix-bridge.json")))))
        (is (= "bridge binary\n"
               (slurp (str (fs/path
                             host
                             "projects/forgelet-bridge/build/acceptance/bin/forgelet-bridge")))))
        (is (= "MAIN-ENGINEERING\n" (slurp (str (fs/path host "swarmforge/constitution/articles/engineering.prompt")))))
        (is (= "MAIN-WORKFLOW\n" (slurp (str (fs/path host "swarmforge/constitution/articles/workflow.prompt")))))
        (is (= "MAIN-HANDOFFS\n" (slurp (str (fs/path host "swarmforge/constitution/articles/handoffs.prompt")))))
        (is (= "MAIN-PRIVACY\n" (slurp (str (fs/path host "swarmforge/constitution/articles/privacy.prompt")))))
        (is (= "MAIN-CONSTITUTION\n" (slurp (str (fs/path host "swarmforge/constitution.prompt")))))
        (is (fs/exists? (fs/path host "swarmforge/roles/lieutenant.prompt")))
        (is (= "LAYER-LIEUTENANT\n"
               (slurp (str (fs/path host "swarmforge/roles/lieutenant.prompt")))))
        (is (= "LAYER-DEFAULT-LOCAL\n"
               (slurp (str (fs/path host "swarmforge/roles/local-lieutenant.prompt")))))
        (is (fs/exists? (fs/path host "swarmforge/swarmforge.conf")))
        (is (not (fs/exists? (fs/path host "swarmforge/roles/specifier.prompt"))))
        (is (not (fs/exists? (fs/path host "swarmforge/constitution/articles/project.prompt"))))
        (is (= "PACK-PROJECT\n" (slurp (str (fs/path host "packs/two-pack/swarmforge/constitution/articles/project.prompt")))))
        (is (= "PACK-LOCAL-WORKFLOW\n" (slurp (str (fs/path host "packs/four-pack/swarmforge/constitution/articles/local-workflow.prompt")))))
        ;; The shared articles are the layer's, so a pack that carries one of its
        ;; own does not put it in the packs tree either.
        (is (not (fs/exists? (fs/path host "packs/six-pack/swarmforge/constitution/articles/privacy.prompt"))))
        (is (fs/directory? (fs/path host "projects")))
        (is (fs/exists? (fs/path host "packs/six-pack/swarmforge/swarmforge.conf")))
        ;; A pack's own lines come first, then the ones every pack's projects
        ;; get; a pack that carries no list of its own still gets the second.
        (is (= "build/\n.idea/\n.DS_Store\n"
               (slurp (str (fs/path host "packs/six-pack/gitignore")))))
        (is (= ".DS_Store\n"
               (slurp (str (fs/path host "packs/two-pack/gitignore")))))
        (is (= ".DS_Store\n"
               (slurp (str (fs/path host "packs/four-pack/gitignore")))))
        ;; A language is the project's to declare: a pack carrying one of its own does
        ;; not put it in the forge's packs either, where a project could be seeded from it.
        (is (not (fs/exists? (fs/path host "packs/six-pack/language.conf"))))
        (is (not (fs/exists? (fs/path host "packs/two-pack/language.conf"))))
        ;; The layer's skills arrive, replacing what a forge held of the same name,
        ;; and a skill of the forge's own is left where it is.
        (is (= "LAYER-SKILL\n"
               (slurp (str (fs/path host "swarmforge/skills/forge-requests-by-issue/SKILL.md")))))
        (is (= "CONVERSION-SKILL\n"
               (slurp (str (fs/path host "swarmforge/skills/convert-pack-project-to-single-agent/SKILL.md")))))
        (is (fs/regular-file?
             (fs/path host "swarmforge/skills/operator-chat/SKILL.md")))
        (is (= "OWN\n" (slurp (str (fs/path host "swarmforge/skills/a-forges-own/SKILL.md")))))
        (is (= "../../swarmforge/skills/forge-requests-by-issue"
               (str/trim (:out (sh/sh "readlink"
                                      (str (fs/path host ".agents/skills/forge-requests-by-issue")))))))
        (is (= "../../swarmforge/skills/convert-pack-project-to-single-agent"
               (str/trim (:out (sh/sh "readlink"
                                      (str (fs/path host ".agents/skills/convert-pack-project-to-single-agent")))))))
        (is (= "../../swarmforge/skills/operator-chat"
               (str/trim (:out (sh/sh "readlink"
                                      (str (fs/path host ".agents/skills/operator-chat")))))))
        (is (not (fs/exists? (fs/path host ".agents/skills/a-forges-own"))))
        (is (= "route_card.sh\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/route_card.sh")))))
        (is (= "route_card.bb\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/route_card.bb")))))
        (is (= "install-agent-credentials.sh\n"
               (slurp (str (fs/path host
                                    "swarmforge/scripts/install-agent-credentials.sh")))))
        (is (fs/exists? (fs/path host "swarm"))))
      (finally
        (fs/delete-tree host)
        (fs/delete-tree base)
        (fs/delete-tree packs)))))
(deftest the-java-row-names-the-method-java-projects-run
  ;; Given the shared engineering article, which every forge takes from this layer
  ;; When its Java rules are read
  ;; Then they name the Maven profiles and PIT through Maven, and send nobody to
  ;; mutate4java or away from Maven for tests - the two statements that had come to
  ;; contradict what this family's Java projects actually run
  (let [article (slurp (str (fs/path scripts-dir ".." "constitution" "articles"
                                   "engineering.prompt")))]
    (is (str/includes? article "## Java Gate Tasks"))
    (is (str/includes? article "## Java Releases"))
    (is (str/includes? article "release_preflight.sh"))
    (is (str/includes? article "`-Pwith-mutation-tests`"))
    (is (str/includes? article "PIT through the project's Maven profiles"))
    (is (not (str/includes? article "mutation `github.com/unclebob/mutate4java`")))
    (is (not (str/includes? article "avoid using Maven to run tests")))
    ;; Java stays a choice, not a mandate: the article still carries every language.
    (doseq [row ["  - Go:" "  - Clojure:" "  - Java:" "  - Kotlin:"]]
      (is (str/includes? article row) (str "the tool table lost " row)))))

(deftest release-preflight-refuses-what-a-release-must-not-start-with
  ;; Given a Maven project that is ready to release, and the ways one is not
  ;; When the preflight runs
  ;; Then it says READY with the numbers the card gave it, and refuses - naming the
  ;; reason - for a dirty tree, a taken tag, a release version the pom disagrees with,
  ;; a next development version that is not a snapshot, and a dependency on a
  ;; SNAPSHOT this project does not build. The last is the one that shipped once:
  ;; versions:set does not look at the dependency graph, so nothing else would say.
  (let [root (tmp-dir)
        pom (fs/path root "pom.xml")
        preflight (str (fs/path scripts-dir "release_preflight.sh"))
        with-dep (str "<project>\n<modelVersion>4.0.0</modelVersion>\n"
                      "<groupId>com.example</groupId><artifactId>demo</artifactId>\n"
                      "<version>1.1.0-SNAPSHOT</version>\n<dependencies>\n"
                      "<dependency><groupId>com.example</groupId><artifactId>widget</artifactId>"
                      "<version>1.1.0-SNAPSHOT</version></dependency>\n</dependencies>\n</project>\n")
        without-dep (str "<project>\n<modelVersion>4.0.0</modelVersion>\n"
                         "<groupId>com.example</groupId><artifactId>demo</artifactId>\n"
                         "<version>1.1.0-SNAPSHOT</version>\n"
                         ;; A release tags what the pom's own SCM block points at,
                         ;; and mvn release:prepare refuses before it does anything
                         ;; without one - so a fixture called "ready to release"
                         ;; carries it. This project has no release.conf, so release
                         ;; publishing wiring is not asked of it.
                         "<scm><connection>scm:git:https://github.com/example/demo.git</connection></scm>\n"
                         "<profiles><profile><id>with-release-tests</id>"
                         "<properties><skipTests>false</skipTests></properties></profile></profiles>\n"
                         "</project>\n")
        text (fn [result] (str (:out result) (:err result)))]
    (try
      (init-repo! root)
      (write-file pom with-dep)
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "the project")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "com.example:widget:1.1.0-SNAPSHOT")
            "the project's own snapshot dependency has to be named"))
      (write-file pom without-dep)
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "a released dependency")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (zero? (:exit result)) (text result))
        (is (str/includes? (text result) "READY"))
        (is (str/includes? (text result) "-DreleaseVersion=1.1.0"))
        (is (str/includes? (text result) "-DdevelopmentVersion=1.1.1-SNAPSHOT")))
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "2.0.0" "2.0.1-SNAPSHOT")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "the two must be the same version")))
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "does not end in -SNAPSHOT")))
      (run {:dir root} "git" "tag" "v1.1.0")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "tag v1.1.0 already exists")))
      (run {:dir root} "git" "tag" "-d" "v1.1.0")
      (spit (str pom) (str (slurp (str pom)) "<!-- uncommitted -->\n"))
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "not clean")))
      (run {:dir root} "git" "checkout" "--" "pom.xml")
      (finally
        (fs/delete-tree root)))))

(deftest a-finding-is-raised-before-a-card-is-handed-on
  ;; The article every role reads: a finding the card's wording forbids fixing is raised - as a
  ;; clarification or as a non-terminal handback - and not merely written into the task note.
  ;; Recording it and passing the card on is what the saibill forge saw four times, the last of
  ;; them leaving two real defects in a card that then closed (sgo/forgelet-forge#2).
  (let [article (slurp (str (fs/path scripts-dir ".." "constitution" "articles"
                                   "handoffs.prompt")))]
    (is (str/includes? article "not raising it"))
    (is (str/includes? article "`non-terminal: true` handback"))
    (is (str/includes? article "new scope is still a new card"))))

(deftest release-preflight-will-not-say-ready-with-the-snapshot-check-unchecked
  ;; Given a Maven project that is otherwise ready to release, and a Maven that cannot run the
  ;; resolved-dependency check
  ;; When the preflight runs
  ;; Then it does not print a bare READY and its exit status says so, distinct from both a pass
  ;; and a refusal. This is the failure of 2026-10-16 in saibill-sgo, where READY printed beside
  ;; "NOT CHECKED - mvn dependency:list did not run (WARNING: sun.misc.Unsafe...)" - the one
  ;; check the tool exists for, reporting as passed while nothing had looked.
  (let [root (tmp-dir)
        pom (fs/path root "pom.xml")
        fake-bin (tmp-dir)
        preflight (str (fs/path scripts-dir "release_preflight.sh"))
        text (fn [result] (str (:out result) (:err result)))]
    (try
      (init-repo! root)
      ;; The release plugin is pinned so the preflight does not ask the network for the newest
      ;; one while the check under test is failing; a pinned plugin is a state it reports.
      (write-file pom (str "<project>\n<modelVersion>4.0.0</modelVersion>\n"
                           "<groupId>com.example</groupId><artifactId>demo</artifactId>\n"
                           "<version>1.1.0-SNAPSHOT</version>\n"
                           "<scm><connection>scm:git:https://github.com/example/demo.git</connection></scm>\n"
                           "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>"
                           "<artifactId>maven-release-plugin</artifactId><version>3.1.1</version>"
                           "</plugin></plugins></build>\n"
                           "<profiles><profile><id>with-release-tests</id>"
                           "<properties><skipTests>false</skipTests></properties></profile></profiles>\n"
                           "</project>\n"))
      ;; A Maven that fails the way a real one does, and that is the point: its [ERROR] goes to
      ;; **stdout** and stderr carries only the JVM warning. An earlier fixture wrote both to stderr,
      ;; so a helper reading stderr passed the test and named a warning on the real thing (#8).
      (let [fake-mvn (fs/path fake-bin "mvn")]
        (write-file fake-mvn (str "#!/bin/sh\n"
                                  "echo '[ERROR] Failed to execute goal on project demo: Could not resolve dependencies'\n"
                                  "echo 'WARNING: sun.misc.Unsafe::objectFieldOffset has been called' >&2\n"
                                  "exit 1\n"))
        (run {:dir fake-bin} "chmod" "+x" (str fake-mvn)))
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "the project")
      (let [result (run {:dir root :ok? false
                         :env {"PATH" (str fake-bin ":" (System/getenv "PATH"))}}
                        preflight "1.1.0" "1.1.1-SNAPSHOT")]
        (is (= 2 (:exit result)) (text result))
        (is (str/includes? (text result) "NOT READY"))
        (is (str/includes? (text result) "the snapshot-dependency check did not run"))
        (is (str/includes? (text result) "Could not resolve dependencies")
            "the reason has to be Maven's own, not the JVM warning that followed it")
        (is (not (str/includes? (text result) "release preflight: READY"))))
      (finally
        (fs/delete-tree root)
        (fs/delete-tree fake-bin)))))

(deftest release-preflight-refuses-a-release-that-is-not-wired
  ;; Given a project whose numbers are all in order - clean tree, a -SNAPSHOT at
  ;; HEAD, a free tag, no foreign snapshot dependency - with a release target and
  ;; nothing behind it that can reach the target
  ;; When the preflight runs
  ;; Then it refuses for the wiring and not for the numbers: mvn release:prepare
  ;; cannot tag without <scm>, release:perform has nowhere to deploy without a
  ;; distributionManagement repository, and the release step has no token helper
  ;; to run. All three were silent before this: every number checked out, so the
  ;; tool said READY and the release stopped at its own first command.
  (let [root (tmp-dir)
        pom (fs/path root "pom.xml")
        preflight (str (fs/path scripts-dir "release_preflight.sh"))
        text (fn [result] (str (:out result) (:err result)))
        bare (str "<project>\n<modelVersion>4.0.0</modelVersion>\n"
                  "<groupId>com.example</groupId><artifactId>demo</artifactId>\n"
                  "<version>1.1.0-SNAPSHOT</version>\n</project>\n")
        wired (str "<project>\n<modelVersion>4.0.0</modelVersion>\n"
                   "<groupId>com.example</groupId><artifactId>demo</artifactId>\n"
                   "<version>1.1.0-SNAPSHOT</version>\n"
                   "<scm><developerConnection>scm:git:git@github.com:example/demo.git</developerConnection></scm>\n"
                   "<distributionManagement><repository><id>github</id>"
                   "<url>https://maven.pkg.github.com/example/demo</url></repository></distributionManagement>\n"
                   "<profiles><profile><id>with-release-tests</id>"
                   "<properties><skipTests>false</skipTests></properties></profile></profiles>\n"
                   "</project>\n")]
    (try
      (init-repo! root)
      (write-file pom bare)
      (write-file (fs/path root "swarmforge" "release.conf") "github-packages\n")
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "the project")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (not= 0 (:exit result)))
        (is (str/includes? (text result) "NO <scm> BLOCK"))
        (is (str/includes? (text result) "NO <distributionManagement> REPOSITORY"))
        (is (str/includes? (text result) "no token helper"))
        (is (str/includes? (text result) (str "NO " "with-release-tests" " PROFILE"))))
      ;; The same project, wired, passes and says what it found
      (write-file pom wired)
      (write-file (fs/path root "scripts" "github-packages-token.sh") "echo token\n")
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "the wiring")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (zero? (:exit result)) (text result))
        (is (str/includes? (text result) "READY"))
        (is (str/includes? (text result) "scm scm:git:git@github.com:example/demo.git"))
        (is (str/includes? (text result) "github -> https://maven.pkg.github.com/example/demo"))
        (is (str/includes? (text result) "scripts/github-packages-token.sh"))
        (is (str/includes? (text result) "-Darguments=\"-Pwith-release-tests\"")
            "the gate has to reach the plugin's forked clean verify, which inherits no -P")
        (is (str/includes? (text result) "release:perform -DlocalCheckout=true -Darguments=\"-DskipTests\"")
            "perform needs the local checkout while the tag is local, and skips the suite prepare ran")
        (is (str/includes? (text result) "UNPINNED")
            "an unpinned release plugin is warned about rather than refused")
        (is (str/includes? (text result) "warning: the release plugin is not pinned")))
      ;; Pinning the plugin settles the warning and changes nothing else
      (write-file pom (str/replace wired "</project>"
                                   (str "<build><pluginManagement><plugins><plugin>"
                                        "<groupId>org.apache.maven.plugins</groupId>"
                                        "<artifactId>maven-release-plugin</artifactId>"
                                        "<version>3.3.1</version></plugin></plugins></pluginManagement></build>"
                                        "</project>\n")))
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "the pin")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (zero? (:exit result)) (text result))
        (is (str/includes? (text result) "3.3.1 (pinned in the pom)"))
        (is (not (str/includes? (text result) "warning:")) "a pinned plugin warns about nothing"))
      ;; A project that ships nowhere is not asked for release wiring
      (fs/delete-if-exists (fs/path root "swarmforge" "release.conf"))
      (run {:dir root} "git" "add" "-A")
      (run {:dir root} "git" "commit" "-q" "-m" "no deploy target")
      (let [result (run {:dir root :ok? false} preflight "--no-maven" "1.1.0" "1.1.1-SNAPSHOT")]
        (is (zero? (:exit result)) (text result))
        (is (str/includes? (text result) "no target in swarmforge/release.conf")))
      (finally
        (fs/delete-tree root)))))

(deftest a-pane-at-a-shell-where-an-agent-should-be-is-a-dead-agent
  ;; A role's session outlives its agent: the agent exits, the pane falls back
  ;; to a shell, and every check the forge had still passes the session. What
  ;; tells the two apart is what the pane is running, so that is what is tested
  ;; here - without a session, because the decision is about one command.
  (let [answer (fn [agent pane]
                 (str/trim (:out (run {:dir repo-root} (script "swarmforge.bb")
                                      "--test-dead-agent" agent pane))))]
    (is (= "true" (answer "codex" "zsh"))
        "the shell a dead agent leaves behind is a dead agent")
    (is (= "true" (answer "claude" "bash")))
    (is (= "false" (answer "codex" "codex")) "the agent itself is working")
    (is (= "false" (answer "codex" "java"))
        "a tool the agent is running is work, not a death")
    (is (= "false" (answer "codex" ""))
        "a pane that is not there is not a dead agent")))

(deftest a-project-that-is-not-running-has-no-dead-agents
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf") "window coder codex master\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (let [result (run {:dir root} (script "swarmforge.bb") "--restart-dead-roles" (str root))]
        (is (str/includes? (:out result) "Agents of"))
        (is (str/includes? (:out result)
                           "no session - a project that is not running is not a dead agent"))
        (is (str/includes? (:out result) "0 agents started again."))
        (let [explicit (run {:dir root :ok? false}
                            (script "swarmforge.bb")
                            "--restart-role" (str root) "coder")]
          (is (not (zero? (:exit explicit))))
          (is (str/includes? (str (:err explicit) (:out explicit))
                             "no session exists to restart"))))
      (finally
        (fs/delete-tree root)))))

(deftest restarting-a-role-that-is-not-there-names-the-roles-there-are
  (let [root (tmp-dir)]
    (try
      (write-file (fs/path root "swarmforge/constitution.prompt") "Read articles.\n")
      (write-file (fs/path root "swarmforge/swarmforge.conf") "window coder codex master\n")
      (write-file (fs/path root "swarmforge/roles/coder.prompt") "coder\n")
      (let [result (run {:dir root :ok? false} (script "swarmforge.bb")
                        "--restart-role" (str root) "nosuchrole")]
        (is (pos? (:exit result)))
        (is (str/includes? (:err result) "no such role"))
        (is (str/includes? (:err result) "Known roles: coder")))
      (finally
        (fs/delete-tree root)))))
