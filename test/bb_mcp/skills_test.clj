(ns bb-mcp.skills-test
  "The skills extension (io.modelcontextprotocol/skills, SEP-2640): skills/list,
   skills/get, resources/read of skill:// URIs, digests over raw bytes,
   pagination, the unknown-URI error, frontmatter validation, and the wire
   shape against the ext-skills beta JSON Schema (vendored subset in
   test/golden/ext-skills-beta-schema.json). No hive-mcp needed: the
   skills are fixture directories this suite writes under a temp root."
  (:require [bb-mcp.core :as core]
            [bb-mcp.host.port :as hp]
            [bb-mcp.skills :as skills]
            [bb-mcp.skills.frontmatter :as fm]
            [bb-mcp.skills.sha256 :as sha256]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ── fixtures ────────────────────────────────────────────────────────────────

(def ^:private alpha-md
  "---\nname: alpha\ndescription: Alpha does a thing. Use when testing.\nlicense: MIT\nmetadata:\n  author: hive\n  version: \"1.0\"\n---\n\n# Alpha\n\nSee references/GUIDE.md.\n")

(def ^:private binary-bytes
  "Not UTF-8: served as a blob, digested as these exact bytes."
  [0 -1 -2 10 -128 127])

(defn- spit-bytes
  "Write the raw bytes `bs` to `f`; true when written. cljw's output stream
   takes strings only, so there the binary fixture is not written and the
   blob assertions are skipped (reading and serving bytes is unaffected)."
  [f bs]
  (io/make-parents f)
  (try (with-open [o (io/output-stream f)] (.write o (byte-array bs))) true
       (catch Exception _ (io/delete-file f true) false)))

(def ^:private binary-written? (atom false))

(defn- write-fixture!
  "A skill root under `dir`: alpha (with a reference and a binary asset),
   beta, an invalid one (name/dir mismatch), one with broken YAML, and a
   plain directory without SKILL.md. Returns the root path."
  [dir]
  (let [root (io/file dir "skills")]
    (io/make-parents (io/file root "alpha" "SKILL.md"))
    (spit (io/file root "alpha" "SKILL.md") alpha-md)
    (io/make-parents (io/file root "alpha" "references" "GUIDE.md"))
    (spit (io/file root "alpha" "references" "GUIDE.md") "# Guide\n\nCafé ☕\n")
    (reset! binary-written? (spit-bytes (io/file root "alpha" "assets" "blob.bin") binary-bytes))
    (spit (io/file root "alpha" ".hidden") "never served\n")
    (io/make-parents (io/file root "beta" "SKILL.md"))
    (spit (io/file root "beta" "SKILL.md")
          "---\nname: beta\ndescription: 'Beta: quoted, with a colon.'\n---\nBeta.\n")
    (io/make-parents (io/file root "gamma" "SKILL.md"))
    (spit (io/file root "gamma" "SKILL.md") "---\nname: not-gamma\ndescription: Mismatch.\n---\n")
    (io/make-parents (io/file root "delta" "SKILL.md"))
    (spit (io/file root "delta" "SKILL.md") "---\nname: delta\ndescription: broken: yaml\n---\n")
    (io/make-parents (io/file root "notes" "README.md"))
    (spit (io/file root "notes" "README.md") "no skill here\n")
    (.getPath root)))

(defonce ^:private fixture-root
  (delay
    (let [tmp (io/file (or (System/getenv "TMPDIR") "/tmp")
                       (str "bb-mcp-skills-test-" (System/currentTimeMillis)))]
      (write-fixture! tmp))))

(defn- fixture-catalog
  "The catalog of the fixture root, and the lines its build logged."
  []
  (let [logged (atom [])]
    {:catalog (skills/build [@fixture-root] #(swap! logged conj %))
     :logged @logged}))

(defn- dispatch
  "One request through core with the fixture catalog served."
  [request]
  (let [{:keys [catalog]} (fixture-catalog)]
    (binding [skills/*catalog* (constantly catalog)]
      (core/handle-method request))))

;; ── the ext-skills JSON Schema, checked over the JSON the wire carries ─────

(def ^:private schema
  (delay (hp/json-decode (slurp "test/golden/ext-skills-beta-schema.json"))))

(defn- json-type? [t v]
  (case t
    "object" (map? v)
    "array" (sequential? v)
    "string" (string? v)
    "integer" (integer? v)
    "number" (number? v)
    "boolean" (boolean? v)
    "null" (nil? v)))

(defn- schema-errors
  "Paths where JSON value `v` breaks JSON Schema `s` (the keywords the
   ext-skills $defs use). Keys of `v` are keywords, as the codec decodes."
  [s v path]
  (let [defs (:$defs @schema)
        s (if-let [ref (:$ref s)]
            (get defs (keyword (last (str/split ref #"/"))))
            s)
        t (:type s)]
    (concat
     (when (and t (not (if (sequential? t) (some #(json-type? % v) t) (json-type? t v))))
       [[path :type t]])
     (when (and (contains? s :const) (not= (:const s) v)) [[path :const]])
     (when (and (:enum s) (not (some #{v} (:enum s)))) [[path :enum]])
     (when (and (:minimum s) (number? v) (< v (:minimum s))) [[path :minimum]])
     (when (map? v)
       (concat
        (for [k (:required s) :when (not (contains? v (keyword k)))] [path :required k])
        (mapcat (fn [[k sub]] (when (contains? v k) (schema-errors sub (get v k) (conj path k))))
                (:properties s))))
     (when (and (sequential? v) (:items s))
       (mapcat #(schema-errors (:items s) %1 (conj path %2)) v (range)))
     (when-let [alts (:anyOf s)]
       (when (every? seq (map #(schema-errors % v path) alts)) [[path :anyOf]])))))

(defn- conforms?
  "True when `value`, sent through the JSON codec and back, validates
   against the ext-skills definition `def-name`."
  [def-name value]
  (let [wire (hp/json-decode (hp/json-encode value))
        errs (schema-errors {:$ref (str "#/$defs/" def-name)} wire [])]
    (when (seq errs) (println "schema errors" def-name (vec errs)))
    (empty? errs)))

;; ── digests over raw bytes ───────────────────────────────────────────────────

(defn- utf8 [s] (.getBytes ^String s "UTF-8"))

(deftest sha256-matches-the-published-vectors
  (is (= "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" (sha256/hex (utf8 ""))))
  (is (= "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" (sha256/hex (utf8 "abc"))))
  (is (= "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
         (sha256/hex (utf8 "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))))
  (testing "blocks of 55, 56 and 64 bytes pad across the boundary"
    (is (= "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318"
           (sha256/hex (utf8 (apply str (repeat 55 \a))))))
    (is (= "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a"
           (sha256/hex (utf8 (apply str (repeat 56 \a))))))
    (is (= "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb"
           (sha256/hex (utf8 (apply str (repeat 64 \a))))))))

(deftest digests-cover-the-raw-bytes-as-the-spec-example-shows
  (testing "the SEP-2640 example file: 29 bytes, its published digest"
    (let [bs (utf8 "# Invoice\n\nCustomer:\nAmount:\n")]
      (is (= 29 (alength bs)))
      (is (= "sha256:61f4ea6d2c75fde1b4977219e7e3107d491c3c26aefb6686e84d6281c088d9ee"
             (skills/digest bs)))))
  (testing "a multi-byte character counts as its UTF-8 bytes, signed or not"
    (is (= (sha256/hex (utf8 "é")) (sha256/hex [0xc3 0xa9]) (sha256/hex [-61 -87]))))
  (testing "every manifest entry is the digest and size of the file's bytes on disk"
    (let [{:keys [catalog]} (fixture-catalog)]
      (doseq [{:keys [resources]} (:skills catalog)
              {:keys [uri digest size]} resources
              :let [path (subs uri (count skills/scheme))
                    bs (skills/read-bytes (io/file @fixture-root path))]]
        (is (= (alength bs) size) uri)
        (is (= (skills/digest bs) digest) uri)
        (is (re-matches #"sha256:[0-9a-f]{64}" digest) uri)))))

;; ── frontmatter and validation ───────────────────────────────────────────────

(deftest frontmatter-is-read-verbatim
  (is (= {"name" "alpha" "description" "Alpha does a thing. Use when testing." "license" "MIT"
          "metadata" {"author" "hive" "version" "1.0"}}
         (:frontmatter (fm/read-skill-md alpha-md))))
  (is (= {"a" ["x" "y"] "b" "folded text" "c" "kept\nlines\n" "d" nil "e" 3 "f" true}
         (fm/parse-yaml "a: [x, y]\nb: >-\n  folded\n  text\nc: |\n  kept\n  lines\nd:\ne: 3\nf: true"))))

(deftest yaml-outside-the-subset-is-refused-not-guessed
  (doseq [y ["description: broken: yaml" "a: &anchor 1" "a: *alias" "a: !tag 1"
             "a: {b: 1}" "a: 1\na: 2" "a: [[1]]" "- a"]]
    (is (thrown? clojure.lang.ExceptionInfo (fm/parse-yaml y)) y))
  (is (thrown? clojure.lang.ExceptionInfo (fm/read-skill-md "no frontmatter")))
  (is (thrown? clojure.lang.ExceptionInfo (fm/read-skill-md "---\nname: x\n"))))

(deftest validation-follows-the-agent-skills-rules
  (let [ok {"name" "pdf-processing" "description" "Does PDFs."}]
    (is (= [] (skills/validation-errors ok "pdf-processing")))
    (doseq [[label fm dir] [["uppercase" (assoc ok "name" "PDF") "PDF"]
                            ["leading hyphen" (assoc ok "name" "-pdf") "-pdf"]
                            ["double hyphen" (assoc ok "name" "pdf--x") "pdf--x"]
                            ["too long" (assoc ok "name" (apply str (repeat 65 \a)))
                             (apply str (repeat 65 \a))]
                            ["dir mismatch" ok "other"]
                            ["no description" (dissoc ok "description") "pdf-processing"]
                            ["blank description" (assoc ok "description" " ") "pdf-processing"]
                            ["long description" (assoc ok "description" (apply str (repeat 1025 \d)))
                             "pdf-processing"]
                            ["long compatibility" (assoc ok "compatibility" (apply str (repeat 501 \c)))
                             "pdf-processing"]
                            ["metadata not a map" (assoc ok "metadata" "x") "pdf-processing"]]]
      (is (seq (skills/validation-errors fm dir)) label)))
  (is (= ["primer"] (skills/extra-fields {"name" "a" "description" "b" "primer" "p"}))))

(deftest invalid-skills-are-skipped-and-logged
  (let [{:keys [catalog logged]} (fixture-catalog)]
    (is (= ["skill://alpha/SKILL.md" "skill://beta/SKILL.md"] (mapv :uri (:skills catalog))))
    (is (some #(and (str/includes? % "gamma") (str/includes? % "must match skill name")) logged))
    (is (some #(and (str/includes? % "delta") (str/includes? % "skipped")) logged))
    (is (some #(and (str/includes? % "notes") (str/includes? % "missing SKILL.md")) logged))
    (is (some #(str/includes? % ".hidden") logged) "a left-out file is named")))

;; ── skills/list ──────────────────────────────────────────────────────────────

(deftest skills-list-carries-complete-entries
  (let [{:keys [result] :as response} (dispatch {:jsonrpc "2.0" :id 1 :method "skills/list" :params {}})
        alpha (first (:skills result))]
    (is (conforms? "ListSkillsResult" result))
    (is (= {:resultType "complete" :ttlMs 0 :cacheScope "private"}
           (select-keys result [:resultType :ttlMs :cacheScope])))
    (is (nil? (:nextCursor result)) "one page holds the fixture")
    (is (= 1 (:id response)))
    (testing "frontmatter verbatim, the last path segment equal to its name"
      (is (= "skill://alpha/SKILL.md" (:uri alpha)))
      (is (= (:frontmatter (fm/read-skill-md alpha-md)) (:frontmatter alpha)))
      (is (= (get-in alpha [:frontmatter "name"])
             (second (re-find #"^skill://(?:.*/)?([^/]+)/SKILL\.md$" (:uri alpha))))))
    (testing "the manifest is complete: SKILL.md and every servable file, once each"
      (is (= (cond-> ["skill://alpha/SKILL.md"]
               @binary-written? (conj "skill://alpha/assets/blob.bin")
               true (conj "skill://alpha/references/GUIDE.md"))
             (sort (map :uri (:resources alpha)))))
      (is (some #(= (:uri alpha) (:uri %)) (:resources alpha))))))

(deftest skills-list-pages-without-splitting-an-entry
  (binding [skills/*page-size* 1]
    (let [page1 (:result (dispatch {:jsonrpc "2.0" :id 1 :method "skills/list"}))
          page2 (:result (dispatch {:jsonrpc "2.0" :id 2 :method "skills/list"
                                    :params {:cursor (:nextCursor page1)}}))]
      (is (= ["skill://alpha/SKILL.md"] (mapv :uri (:skills page1))))
      (is (string? (:nextCursor page1)))
      (is (= ["skill://beta/SKILL.md"] (mapv :uri (:skills page2))))
      (is (nil? (:nextCursor page2)) "the last page names no next cursor")
      (is (= (get-in (fixture-catalog) [:catalog :skills 0])
             (first (:skills page1)))
          "an entry is never split")
      (is (conforms? "ListSkillsResult" page1))
      (is (conforms? "ListSkillsResult" page2))))
  (testing "a cursor this server did not issue is invalid params"
    (doseq [cursor ["bogus" "skills:-1" "skills:999" 7]]
      (let [response (dispatch {:jsonrpc "2.0" :id 3 :method "skills/list" :params {:cursor cursor}})]
        (is (= -32602 (get-in response [:error :code])) (pr-str cursor))
        (is (conforms? "JSONRPCErrorResponse" response))))))

;; ── skills/get ───────────────────────────────────────────────────────────────

(deftest skills-get-answers-the-same-entry-as-the-listing
  (let [listed (first (:skills (:result (dispatch {:jsonrpc "2.0" :id 1 :method "skills/list"}))))
        {:keys [result]} (dispatch {:jsonrpc "2.0" :id 2 :method "skills/get"
                                    :params {:uri "skill://alpha/SKILL.md"}})]
    (is (conforms? "GetSkillResult" result))
    (is (= listed (:skill result)))
    (is (= "complete" (:resultType result)))
    (is (nil? (:nextCursor result)))))

(deftest skills-get-of-an-unknown-uri-is-invalid-params
  (doseq [uri ["skill://missing/SKILL.md" "skill://gamma/SKILL.md" "skill://alpha/references/GUIDE.md"
               "skill://alpha" "workflow://demo" "" nil]]
    (let [response (dispatch {:jsonrpc "2.0" :id 9 :method "skills/get" :params {:uri uri}})]
      (is (= -32602 (get-in response [:error :code])) (pr-str uri))
      (is (conforms? "JSONRPCErrorResponse" response) (pr-str uri)))))

(deftest a-catalog-that-cannot-be-built-is-internal-error
  (binding [skills/*catalog* (fn [] (throw (ex-info "disk gone" {})))]
    (doseq [method ["skills/list" "skills/get"]]
      (is (= -32603 (get-in (core/handle-method {:jsonrpc "2.0" :id 1 :method method
                                                  :params {:uri "skill://alpha/SKILL.md"}})
                            [:error :code]))
          method))))

;; ── resources/read and resources/list of skill:// URIs ───────────────────────

(defn- base64-decode
  "Bytes of a standard base64 string, for checking blobs."
  [s]
  (let [alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        vals (keep #(str/index-of alphabet (str %)) s)
        pad (count (filter #(= \= %) s))]
    (->> (partition 4 4 [0 0 0 0] vals)
         (mapcat (fn [[a b c d]]
                   (let [n (+ (bit-shift-left a 18) (bit-shift-left b 12) (bit-shift-left c 6) d)]
                     [(bit-and (bit-shift-right n 16) 0xff)
                      (bit-and (bit-shift-right n 8) 0xff)
                      (bit-and n 0xff)])))
         (drop-last pad)
         vec)))

(deftest resources-read-serves-every-listed-file-byte-for-byte
  (let [entry (:skill (:result (dispatch {:jsonrpc "2.0" :id 1 :method "skills/get"
                                          :params {:uri "skill://alpha/SKILL.md"}})))]
    (doseq [{:keys [uri digest size]} (:resources entry)]
      (let [content (get-in (dispatch {:jsonrpc "2.0" :id 2 :method "resources/read"
                                       :params {:uri uri}})
                            [:result :contents 0])
            bs (if (:text content)
                 (vec (utf8 (:text content)))
                 (base64-decode (:blob content)))]
        (is (= uri (:uri content)) uri)
        (is (= size (count bs)) uri)
        (is (= digest (str "sha256:" (sha256/hex bs))) uri)))
    (testing "SKILL.md is markdown text, the binary file a blob"
      (let [read (fn [uri] (get-in (dispatch {:jsonrpc "2.0" :id 3 :method "resources/read"
                                              :params {:uri uri}})
                                   [:result :contents 0]))]
        (is (= "text/markdown" (:mimeType (read "skill://alpha/SKILL.md"))))
        (is (= alpha-md (:text (read "skill://alpha/SKILL.md"))))
        (when @binary-written?
          (is (= (mapv #(bit-and % 0xff) binary-bytes)
                 (base64-decode (:blob (read "skill://alpha/assets/blob.bin"))))))))))

(deftest base64-matches-rfc-4648
  (doseq [[in out] [["" ""] ["f" "Zg=="] ["fo" "Zm8="] ["foo" "Zm9v"] ["foob" "Zm9vYg=="]
                    ["fooba" "Zm9vYmE="] ["foobar" "Zm9vYmFy"]]]
    (is (= out (skills/base64 (utf8 in))) in))
  (is (= "AP/+CoB/" (skills/base64 binary-bytes)) "signed bytes encode as their unsigned values")
  (is (nil? (skills/utf8-text (byte-array binary-bytes))) "invalid UTF-8 is a blob, never text"))

(deftest utf8-is-validated-strictly
  (doseq [s ["" "abc" "Café ☕" "a😀"]]
    (is (skills/valid-utf8? (utf8 s)) s)
    (is (= s (skills/utf8-text (utf8 s))) s))
  (doseq [[label bs] [["lone continuation" [0x80]] ["overlong" [0xc0 0xaf]]
                      ["truncated" [0xe2 0x82]] ["surrogate" [0xed 0xa0 0x80]]
                      ["beyond U+10FFFF" [0xf4 0x90 0x80 0x80]] ["0xff" [0xff]]]]
    (is (not (skills/valid-utf8? bs)) label)))

(deftest resources-read-of-an-unserved-skill-file-is-invalid-params
  (doseq [uri ["skill://alpha/.hidden" "skill://alpha/missing.md" "skill://gamma/SKILL.md"
               "skill://alpha/../beta/SKILL.md" "skill://alpha"]]
    (let [response (dispatch {:jsonrpc "2.0" :id 4 :method "resources/read" :params {:uri uri}})]
      (is (= -32602 (get-in response [:error :code])) uri)
      (is (conforms? "JSONRPCErrorResponse" response) uri))))

;; ── capabilities and roots ───────────────────────────────────────────────────

(deftest the-extension-and-resources-are-declared
  (doseq [request [{:jsonrpc "2.0" :id 1 :method "initialize" :params {:protocolVersion "2025-11-25"}}
                   {:jsonrpc "2.0" :id 2 :method "server/discover"}]]
    (let [capabilities (get-in (core/handle-method request) [:result :capabilities])]
      (is (= {} (get-in capabilities [:extensions "io.modelcontextprotocol/skills"])) (:method request))
      (is (map? (:resources capabilities)) (:method request)))))

(deftest roots-come-from-the-environment-else-the-default-packs
  (is (= ["/a" "/b"] (skills/configured-roots {"BB_MCP_SKILL_ROOTS" "/a: /b:"} ["/d"])))
  (is (= [] (skills/configured-roots {"BB_MCP_SKILL_ROOTS" ""} ["/d"])) "set and empty serves none")
  (is (= ["/d"] (skills/configured-roots {} ["/d"])))
  (is (= ["/x/hive-mcp/resources/hive-mcp/skills" "/x/hive-mcp-cli/internal/skill/guides"]
         (skills/default-roots {} "/x/bb-mcp" (constantly true))))
  (is (= ["/h/resources/hive-mcp/skills"]
         (skills/default-roots {"HIVE_MCP_DIR" "/h"} "/x/bb-mcp"
                               #(str/starts-with? % "/h")))
      "an absent pack is left out"))

(deftest an-earlier-root-wins-a-name-collision
  (let [logged (atom [])
        cat (skills/build [@fixture-root @fixture-root] #(swap! logged conj %))]
    (is (= 2 (count (:skills cat))))
    (is (some #(str/includes? % "already served from an earlier root") @logged))))

(deftest a-contributed-root-is-served-and-withdrawn
  (try
    (skills/register-root! ::fixture @fixture-root)
    (is (some #{@fixture-root} (skills/roots)))
    (finally (skills/unregister-root! ::fixture)))
  (is (not (some #{@fixture-root} (skills/roots)))))

;; ── symlinks, loops and limits ───────────────────────────────────────────────

(defn- ln-s!
  "Make symlink `link` -> `target` with ln (neither runtime's file API
   creates one on both). Returns true when the link exists."
  [target link]
  (let [run (or (try (resolve 'cljw.process/run) (catch Exception _ nil))
                (fn [argv]
                  (let [p (.waitFor (.start (ProcessBuilder. ^java.util.List argv)))]
                    {:exit p})))]
    (zero? (:exit (run ["ln" "-s" target link])))))

(defonce ^:private symlink-root
  (delay
    (let [base (str (or (System/getenv "TMPDIR") "/tmp") "/bb-mcp-skills-links-" (System/currentTimeMillis))
          root (str base "/root")
          out (str base "/outside")]
      (io/make-parents (io/file root "sk" "refs" "g.md"))
      (spit (io/file root "sk" "SKILL.md") "---\nname: sk\ndescription: Links.\n---\nBody\n")
      (spit (io/file root "sk" "refs" "g.md") "guide\n")
      (io/make-parents (io/file out "secret.md"))
      (spit (io/file out "secret.md") "outside the skill\n")
      (io/make-parents (io/file out "esc" "SKILL.md"))
      (spit (io/file out "esc" "SKILL.md") "---\nname: esc\ndescription: Outside the root.\n---\n")
      (ln-s! "/etc/passwd" (str root "/sk/passwd"))
      (ln-s! out (str root "/sk/ext"))
      (ln-s! "." (str root "/sk/a"))
      (ln-s! "." (str root "/sk/b"))
      (ln-s! "../.." (str root "/sk/refs/up"))
      (ln-s! (str out "/esc") (str root "/esc"))
      root)))

(deftest symlinks-never-lead-out-of-a-skill
  (let [logged (atom [])
        cat (skills/build [@symlink-root] #(swap! logged conj %))
        sk (get-in cat [:by-uri "skill://sk/SKILL.md"])]
    (is (= ["skill://sk/SKILL.md" "skill://sk/refs/g.md"] (mapv :uri (:resources sk)))
        "passwd -> /etc/passwd, ext -> outside, and the loops are absent from the manifest")
    (is (nil? (get-in cat [:by-uri "skill://esc/SKILL.md"])) "a skill dir linked outside the root is not served")
    (is (some #(str/includes? % "outside its root") @logged))
    (binding [skills/*catalog* (constantly cat)]
      (doseq [uri ["skill://sk/passwd" "skill://sk/ext/secret.md" "skill://sk/a/SKILL.md"
                   "skill://sk/refs/up/sk/SKILL.md" "skill://esc/SKILL.md"]]
        (let [response (core/handle-method {:jsonrpc "2.0" :id 1 :method "resources/read"
                                            :params {:uri uri}})]
          (is (= -32602 (get-in response [:error :code])) uri)
          (is (nil? (:result response)) uri))))))

(deftest a-symlink-loop-finishes-fast
  (let [t0 (System/currentTimeMillis)
        cat (skills/build [@symlink-root] (fn [_]))]
    (is (< (- (System/currentTimeMillis) t0) 10000))
    (is (= 2 (count (:resources (get-in cat [:by-uri "skill://sk/SKILL.md"])))))))

(deftest a-skill-over-the-limits-is-skipped-before-reading
  (let [dir (str (or (System/getenv "TMPDIR") "/tmp") "/bb-mcp-skills-big-" (System/currentTimeMillis))
        logged (atom [])]
    (spit (io/file (doto (io/file dir "many") .mkdirs) "SKILL.md")
          "---\nname: many\ndescription: Too many files.\n---\n")
    (doseq [i (range (inc skills/max-files))]
      (spit (io/file dir "many" (str "f" i ".md")) "x"))
    (is (empty? (:skills (skills/build [dir] #(swap! logged conj %)))))
    (is (some #(str/includes? % "file limit") @logged))))

(deftest block-scalar-chomping-matches-yaml
  (is (= "x\n\n" (get (fm/parse-yaml "a: |+\n  x\n\n") "a")) "keep at the end of the document")
  (is (= "x\n\n\n" (get (fm/parse-yaml "a: |+\n  x\n\n\nb: 1") "a")) "keep before a key")
  (is (= "x\n" (get (fm/parse-yaml "a: |\n  x\n\n") "a")) "clip")
  (is (= "x" (get (fm/parse-yaml "a: |-\n  x\n\n") "a")) "strip")
  (is (= "x y\n\n" (get (fm/parse-yaml "a: >+\n  x\n  y\n\nb: 1") "a")) "folded keep"))

(deftest the-checkout-comes-from-the-source-file
  (is (= "/src/bb-mcp" (.getPath (skills/checkout-from-source "/src/bb-mcp/src/bb_mcp/skills.clj"))))
  (is (nil? (skills/checkout-from-source "jar:file:/x.jar!/bb_mcp/skills.clj")))
  (is (nil? (skills/checkout-from-source nil))))

(deftest a-file-changed-after-listing-is-not-served
  (let [dir (str (or (System/getenv "TMPDIR") "/tmp") "/bb-mcp-skills-stale-" (System/currentTimeMillis))
        f (io/file dir "st" "SKILL.md")]
    (io/make-parents f)
    (spit f "---\nname: st\ndescription: Stale.\n---\none\n")
    (let [cat (skills/build [dir] (fn [_]))]
      (is (= "---\nname: st\ndescription: Stale.\n---\none\n"
             (:text (skills/read-content cat "skill://st/SKILL.md"))))
      (spit f "---\nname: st\ndescription: Stale.\n---\ntwo\n")
      (binding [skills/*catalog* (constantly cat)]
        (is (= -32603 (get-in (core/handle-method {:jsonrpc "2.0" :id 1 :method "resources/read"
                                                   :params {:uri "skill://st/SKILL.md"}})
                              [:error :code]))
            "bytes that no longer match the manifest digest are never sent")))))
