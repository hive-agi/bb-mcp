(ns bb-mcp.skills-wire-test
  "Pins the wire bytes of skills/list, skills/get and resources/read of
   skill:// URIs: each response, encoded by this runtime's JSON codec, must
   equal test/golden/skills-wire.edn character for character. Recorded on
   bb-mcp's own implementation before the skills spec and the SEP-2640
   contracts moved to propolis, so the move cannot change what a client
   reads.

   The fixture is ASCII only, so both codecs (cheshire on bb, data.json on
   cljw) write the same text. alpha carries a field outside the Agent
   Skills spec (`primer`): it is served today and must stay served.

   Regenerate only on purpose: delete the golden file and run the suite on
   bb; the first run writes it."
  (:require [bb-mcp.core :as core]
            [bb-mcp.host.port :as hp]
            [bb-mcp.skills :as skills]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private golden-path "test/golden/skills-wire.edn")

(def ^:private alpha-md
  "---\nname: alpha\ndescription: Alpha does a thing. Use when testing.\nlicense: MIT\nprimer: served as written\nmetadata:\n  author: hive\n  version: \"1.0\"\n---\n\n# Alpha\n\nSee references/GUIDE.md.\n")

(defn- write-fixture!
  "A skill root under `dir`: alpha (with a reference and an extra
   frontmatter field) and beta. Returns the root path."
  [dir]
  (let [root (io/file dir "skills")]
    (io/make-parents (io/file root "alpha" "references" "GUIDE.md"))
    (spit (io/file root "alpha" "SKILL.md") alpha-md)
    (spit (io/file root "alpha" "references" "GUIDE.md") "# Guide\n\nPlain text.\n")
    (io/make-parents (io/file root "beta" "SKILL.md"))
    (spit (io/file root "beta" "SKILL.md")
          "---\nname: beta\ndescription: 'Beta: quoted, with a colon.'\n---\nBeta.\n")
    (.getPath root)))

(defonce ^:private catalog
  (delay
    (skills/build [(write-fixture! (io/file (or (System/getenv "TMPDIR") "/tmp")
                                            (str "bb-mcp-skills-wire-" (System/currentTimeMillis))))]
                  (fn [_]))))

(def ^:private requests
  "case -> [page-size request]."
  (sorted-map
   :list [50 {:jsonrpc "2.0" :id 1 :method "skills/list" :params {}}]
   :list-page-1 [1 {:jsonrpc "2.0" :id 2 :method "skills/list"}]
   :list-page-2 [1 {:jsonrpc "2.0" :id 3 :method "skills/list" :params {:cursor "skills:1"}}]
   :list-bad-cursor [50 {:jsonrpc "2.0" :id 4 :method "skills/list" :params {:cursor "bogus"}}]
   :list-past-end [50 {:jsonrpc "2.0" :id 5 :method "skills/list" :params {:cursor "skills:9"}}]
   :get [50 {:jsonrpc "2.0" :id 6 :method "skills/get" :params {:uri "skill://alpha/SKILL.md"}}]
   :get-unknown [50 {:jsonrpc "2.0" :id 7 :method "skills/get" :params {:uri "skill://missing/SKILL.md"}}]
   :get-nil [50 {:jsonrpc "2.0" :id 8 :method "skills/get" :params {}}]
   :read-skill-md [50 {:jsonrpc "2.0" :id 9 :method "resources/read"
                       :params {:uri "skill://alpha/SKILL.md"}}]
   :read-reference [50 {:jsonrpc "2.0" :id 10 :method "resources/read"
                        :params {:uri "skill://alpha/references/GUIDE.md"}}]
   :read-unserved [50 {:jsonrpc "2.0" :id 11 :method "resources/read"
                       :params {:uri "skill://alpha/missing.md"}}]))

(defn wire
  "The JSON text of the response to each case in `requests`, against the
   fixture catalog."
  []
  (into (sorted-map)
        (map (fn [[k [page-size request]]]
               [k (binding [skills/*catalog* (constantly @catalog)
                            skills/*page-size* page-size]
                    (hp/json-encode (core/handle-method request)))]))
        requests))

(defn- comparable
  "`text` as the golden is compared with it. bb (cheshire) is compared
   byte for byte. cljw's data.json codec, unchanged by the skills move,
   writes `/` as the equivalent JSON escape `\\/`; that one escape is undone
   there and every other byte must match."
  [text]
  (if (= 'bb-mcp.host.cljw (hp/adapter-ns)) (str/replace text "\\/" "/") text))

(deftest the-skills-wire-output-is-pinned
  (let [now (update-vals (wire) comparable)
        f (io/file golden-path)]
    (when-not (.exists f)
      (spit f (with-out-str (prn now)))
      (println "wrote" golden-path))
    (let [golden (edn/read-string (slurp f))]
      (is (= (set (keys golden)) (set (keys now))) "every case is pinned")
      (doseq [[k text] golden]
        (testing (name k)
          (is (= text (get now k))))))))

(deftest a-skill-with-a-field-outside-the-spec-is-still-served
  (is (= ["skill://alpha/SKILL.md" "skill://beta/SKILL.md"] (mapv :uri (:skills @catalog))))
  (is (= "served as written" (get-in @catalog [:by-uri "skill://alpha/SKILL.md" :frontmatter "primer"]))))
