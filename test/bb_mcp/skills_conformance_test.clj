(ns bb-mcp.skills-conformance-test
  "propolis' Agent Skills conformance cases (propolis/skills/conformance.edn,
   read from the propolis jar) against what bb-mcp serves, on every runtime
   bb-mcp runs on: a case propolis finds valid is served, a case with an
   error is skipped, and the one error bb-mcp tolerates (fields outside the
   spec, see bb-mcp.skills/tolerated) is served with a warning. Also: the
   skills/* methods are served in every revision a session can agree."
  (:require [bb-mcp.core :as core]
            [bb-mcp.protocol :as proto]
            [bb-mcp.skills :as skills]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [propolis.mcp.methods :as methods]
            [propolis.skills.spec :as spec]))

(def ^:private conformance-path "propolis/skills/conformance.edn")

(def ^:private vendored-path
  "A copy of the propolis jar's conformance.edn. cljw unpacks only the
   source files of a jar and has no io/resource, so it reads this copy; on
   bb `the-vendored-copy-is-the-jar's` holds it equal to the jar's."
  "test/golden/propolis-skills-conformance.edn")

(defn- jar-text
  "The text of the conformance cases in the propolis jar, nil on a runtime
   that cannot reach jar resources."
  []
  (some-> (try (io/resource conformance-path) (catch Exception _ nil)) slurp))

(def ^:private conformance
  (delay (edn/read-string (or (jar-text) (slurp vendored-path)))))

(deftest the-vendored-copy-is-the-jar's
  (when-let [jar (jar-text)]
    (is (= jar (slurp vendored-path))
        "after a propolis bump: unzip -p <jar> propolis/skills/conformance.edn > test/golden/propolis-skills-conformance.edn")))

(defn- runnable? [{:keys [requires]}]
  (every? {"nfkc" (not= :none spec/nfkc-strategy)} requires))

(defn- served?
  "True when bb-mcp serves a skill whose error codes are `codes`."
  [codes]
  (every? #(or (skills/tolerated %) (not= :error (spec/codes %))) codes))

(defonce ^:private case-root
  (delay (io/file (or (System/getenv "TMPDIR") "/tmp")
                  (str "bb-mcp-skills-conformance-" (System/currentTimeMillis)))))

(defn- load-case
  "bb-mcp.skills/load-skill of the case's SKILL.md written under its own
   root, in a directory named as the case says."
  [{:keys [id dir skill-md]}]
  (let [root (io/file @case-root id)
        f (io/file root dir "SKILL.md")]
    (io/make-parents f)
    (spit f skill-md)
    (skills/load-skill (io/file root dir) (.getCanonicalPath root))))

(deftest the-propolis-cases-are-read-from-the-jar
  (is (= 1 (:version @conformance)))
  (is (< 20 (count (:cases @conformance)))))

(deftest the-propolis-cases-decide-what-is-served
  (doseq [{:keys [id codes dir] :as c} (:cases @conformance)
          :when (runnable? c)
          ;; a directory name that is no skill:// path segment is refused
          ;; before the frontmatter is read (bb-mcp's serving rule)
          :when (skills/segment-ok? dir)]
    (let [{:keys [entry error warnings]} (load-case c)]
      (testing id
        ;; An NFKC-only name differs from its directory, and SEP-2640 wants
        ;; the uri's last segment equal to the name: not served.
        (if (and (served? codes) (not (some #{"nfkc"} (:requires c))))
          (do (is (nil? error))
              (is (= (str "skill://" dir "/SKILL.md") (:uri entry))))
          (do (is (string? error))
              (is (nil? entry))))
        (when (some #{:frontmatter/unexpected-fields} codes)
          (is (some #(str/starts-with? % "Unexpected fields in frontmatter") warnings)))))))

(deftest the-propolis-error-messages-are-the-logged-reasons
  (doseq [{:keys [id codes problems messages dir] :as c} (:cases @conformance)
          :when (and (runnable? c) (= :exact messages) (not (served? codes))
                     (skills/segment-ok? dir)
                     (not-any? #{"frontmatter/missing" "frontmatter/unclosed"
                                 "frontmatter/not-a-mapping"}
                               (map #(subs (str %) 1) codes)))]
    (is (= (str/join "; " problems) (:error (load-case c))) id)))

;; ── the skills/* methods in every revision ───────────────────────────────────

(deftest skills-methods-are-never-dropped
  (doseq [r proto/supported-revisions m ["skills/list" "skills/get"]]
    (is (false? (methods/dropped-in? r m)) [r m])))

(deftest skills-are-served-in-a-2025-session
  (let [cat (skills/build [] (fn [_]))]
    (binding [skills/*catalog* (constantly cat)]
      (doseq [r (remove #{"2026-07-28"} proto/supported-revisions)
              method ["skills/list" "skills/get"]]
        (let [response (core/handle-request {:jsonrpc "2.0" :id 1 :method method
                                             :params {:uri "skill://none/SKILL.md"}
                                             :session/revision r})]
          (testing [r method]
            (is (not= -32601 (get-in response [:error :code])))
            (if (= "skills/list" method)
              (is (= [] (get-in response [:result :skills])))
              (is (= -32602 (get-in response [:error :code]))))))))))

(deftest skills-are-served-to-a-2026-request
  (binding [skills/*catalog* (constantly (skills/build [] (fn [_])))]
    (let [response (core/handle-request
                    {:jsonrpc "2.0" :id 1 :method "skills/list"
                     :params {:_meta {(keyword proto/protocol-version-key) "2026-07-28"}}})]
      (is (= [] (get-in response [:result :skills]))))
    (is (= -32601 (get-in (core/handle-request
                           {:jsonrpc "2.0" :id 2 :method "initialize"
                            :params {:_meta {(keyword proto/protocol-version-key) "2026-07-28"}}})
                          [:error :code]))
        "a core method the revision dropped is still not found")))
