(ns bb-mcp.start-script-test
  "start-bb-mcp.sh warns at startup when the nREPL port it took from a
   project's .nrepl-port does not answer. The script is run for real with an
   unknown BB_MCP_RUNTIME, so it stops (exit 2) right after resolving the
   port, before any server starts. Needs a subprocess, so it is a host suite."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private script
  (str (fs/absolutize "start-bb-mcp.sh")))

(defn- run-script
  "Run the start script against PROJECT with EXTRA env; {:exit :err}."
  [project extra]
  (let [r (p/sh {:extra-env (merge {"BB_MCP_RUNTIME" "no-such-runtime"
                                    "BB_MCP_NO_UPDATE_CHECK" "1"}
                                   extra)
                 :continue true}
                "timeout" "20" "bash" script project)]
    {:exit (:exit r) :err (:err r)}))

(defn- free-port
  "A local port nothing listens on: bound once, then released."
  []
  (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

(deftest a-dead-project-nrepl-port-is-reported-at-startup
  (let [project (str (fs/create-temp-dir {:prefix "bb-mcp-port"}))
        port    (free-port)]
    (spit (str (fs/path project ".nrepl-port")) (str port "\n"))
    (let [{:keys [exit err]} (run-script project {"BB_MCP_NREPL_PORT" ""})]
      (is (= 2 exit) "the unknown runtime stops the script after port resolution")
      (is (str/includes? err "does not answer"))
      (is (str/includes? err (str port))))))

(deftest a-live-or-explicit-port-is-not-reported
  (testing "a project port something listens on"
    (with-open [s (java.net.ServerSocket. 0)]
      (let [project (str (fs/create-temp-dir {:prefix "bb-mcp-port"}))]
        (spit (str (fs/path project ".nrepl-port")) (str (.getLocalPort s)))
        (is (not (str/includes? (:err (run-script project {"BB_MCP_NREPL_PORT" ""}))
                                "does not answer"))))))
  (testing "a port given by env is the caller's choice, not a stale file"
    (let [project (str (fs/create-temp-dir {:prefix "bb-mcp-port"}))]
      (spit (str (fs/path project ".nrepl-port")) (str (free-port)))
      (is (not (str/includes? (:err (run-script project {"BB_MCP_NREPL_PORT" "7910"}))
                              "does not answer"))))))

(defn- session-token
  "Run scripts/session-id.sh's claude_session_token for PID against DIR."
  [pid dir]
  (let [r (p/sh {:continue true}
                "bash" "-c" (str ". " (fs/absolutize "scripts/session-id.sh")
                                 " && claude_session_token \"$1\" \"$2\" 0")
                "_" (str pid) (str dir))]
    (str/trim (:out r))))

(deftest the-session-token-follows-the-claude-session-not-the-pid
  ;; kanban 20261111164432-2be7b1e6: one Claude Code session moved from pid
  ;; 2418990 to 512956; its caller id must not change with it.
  (let [dir (str (fs/create-temp-dir {:prefix "claude-sessions"}))]
    (spit (str (fs/path dir "512956.json"))
          "{\"pid\":512956,\"sessionId\":\"a2f8cfa6-f21a-4932-a090-6b8ed142d5f0\",\"kind\":\"bg\"}")
    (spit (str (fs/path dir "2418990.json"))
          "{\"pid\":2418990,\"sessionId\":\"a2f8cfa6-f21a-4932-a090-6b8ed142d5f0\"}")
    (spit (str (fs/path dir "7.json")) "{\"pid\":7,\"sessionId\":\"NOT-HEX\"}")
    (testing "two processes of one session stamp one token"
      (is (= "a2f8cfa6" (session-token 512956 dir)))
      (is (= "a2f8cfa6" (session-token 2418990 dir))))
    (testing "no usable record keeps the pid, as before"
      (is (= "7" (session-token 7 dir)))
      (is (= "424242" (session-token 424242 dir)))
      (is (= "424242" (session-token 424242 (str dir "/missing")))))))

(defn- git!
  "Run git ARGS in DIR with a fixed identity and no signing; trimmed stdout."
  [dir & args]
  (str/trim (:out (apply p/sh {:dir dir :continue true}
                         "git" "-c" "user.name=test" "-c" "user.email=test@example.invalid"
                         "-c" "commit.gpgsign=false" "-c" "tag.gpgsign=false"
                         args))))

(defn- checkout-version
  "Run scripts/version.sh's bb_mcp_checkout_version for DIR."
  [dir]
  (let [r (p/sh {:continue true}
                "bash" "-c" (str ". " (fs/absolutize "scripts/version.sh")
                                 " && bb_mcp_checkout_version \"$1\"")
                "_" (str dir))]
    (str/trim (:out r))))

(defn- released-repo
  "A repository shaped like bb-mcp's: work on staging, each release a merge
   commit on main carrying the tag. Left on staging. Returns its path."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "bb-mcp-version"}))
        commit! (fn [text] (spit (str (fs/path dir "file.txt")) text)
                  (git! dir "add" "file.txt")
                  (git! dir "commit" "-q" "-m" text))
        release! (fn [tag] (git! dir "checkout" "-q" "main")
                   (git! dir "merge" "-q" "--no-ff" "-m" (str "release " tag) "staging")
                   (git! dir "tag" tag)
                   (git! dir "checkout" "-q" "staging"))]
    (git! dir "init" "-q" "-b" "main")
    (commit! "root")
    (git! dir "checkout" "-q" "-b" "staging")
    (commit! "one")
    (release! "v1.2.3")
    (commit! "two")
    (release! "v1.2.4")
    dir))

(deftest the-checkout-version-is-the-newest-release-the-checkout-contains
  ;; kanban 20261201102058-3a00e9fa: release tags sit on main's merge commits,
  ;; which staging does not descend from, so `git describe` answers an old tag.
  (let [dir (released-repo)]
    (testing "staging at the released commit answers the release"
      (is (= "1.2.4" (checkout-version dir))))
    (testing "an uncommitted edit marks it as a development checkout"
      (spit (str (fs/path dir "file.txt")) "edited")
      (is (= (str "1.2.4+dev.g" (subs (git! dir "rev-parse" "HEAD") 0 7))
             (checkout-version dir)))
      (git! dir "checkout" "-q" "--" "file.txt"))
    (testing "a commit after the release does too"
      (spit (str (fs/path dir "file.txt")) "three")
      (git! dir "commit" "-q" "-a" "-m" "three")
      (is (= (str "1.2.4+dev.g" (subs (git! dir "rev-parse" "HEAD") 0 7))
             (checkout-version dir))))
    (testing "a checkout behind the newest release answers the one it holds"
      (git! dir "checkout" "-q" "--detach" "v1.2.3^2")
      (is (= "1.2.3" (checkout-version dir))))))

(deftest outside-a-repository-the-version-file-answers
  (let [dir (str (fs/create-temp-dir {:prefix "bb-mcp-version"}))]
    (testing "no repository and no VERSION file"
      (is (= "unknown" (checkout-version dir))))
    (testing "a VERSION file"
      (spit (str (fs/path dir "VERSION")) "1.4.0\n")
      (is (= "1.4.0" (checkout-version dir))))))
