(ns bb-mcp.skills
  "Serves Agent Skills over MCP: the io.modelcontextprotocol/skills extension
   (SEP-2640, ext-skills specification/beta).

   A skill root is a directory holding <name>/SKILL.md skill directories.
   Each skill becomes a `Skill` entry: `uri` skill://<name>/SKILL.md, its
   frontmatter verbatim, and a complete manifest of its files, each with the
   SHA-256 digest and the size of its raw bytes. skills/list pages through
   the entries, skills/get answers one by URI, and resources/read serves
   every listed file under skill://.

   Each skill is validated against the agentskills.io frontmatter rules (the
   reference validator, skills-ref) when it is loaded; an invalid one is
   skipped and its reason logged, never served. Roots come from
   BB_MCP_SKILL_ROOTS, else the default packs (`default-roots`), and
   extensions add theirs with `register-root!`. The catalog is built on
   first use and rebuilt only when `reload!` is called.

   Runs on cljw as well as babashka: files are read a byte at a time and
   hashed by `bb-mcp.skills.sha256`, frontmatter is read by
   `bb-mcp.skills.frontmatter`."
  (:require [bb-mcp.skills.frontmatter :as fm]
            [bb-mcp.skills.sha256 :as sha256]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def extension-id
  "The extension identifier servers declare under capabilities.extensions."
  "io.modelcontextprotocol/skills")

(def scheme "skill://")

;; ---------------------------------------------------------------------------
;; Validation: the agentskills.io rules, as the skills-ref validator applies them

(def allowed-fields
  "The frontmatter fields the Agent Skills specification defines."
  #{"name" "description" "license" "allowed-tools" "metadata" "compatibility"})

(def max-name 64)
(def max-description 1024)
(def max-compatibility 500)

(defn- name-errors [name dir-name]
  (cond
    (not (and (string? name) (not (str/blank? name))))
    ["field 'name' must be a non-empty string"]

    :else
    (cond-> []
      (> (count name) max-name)
      (conj (str "name '" name "' exceeds " max-name " characters"))
      (not (re-matches #"[a-z0-9-]+" name))
      (conj (str "name '" name "' may only hold lowercase letters, digits and hyphens"))
      (or (str/starts-with? name "-") (str/ends-with? name "-"))
      (conj "name cannot start or end with a hyphen")
      (str/includes? name "--")
      (conj "name cannot contain consecutive hyphens")
      (not= name dir-name)
      (conj (str "directory name '" dir-name "' must match skill name '" name "'")))))

(defn validation-errors
  "The reasons frontmatter map `fm` (string keys) of the skill in directory
   `dir-name` breaks the Agent Skills specification; empty when it is valid.
   The same checks as skills-ref's validator, except that extra fields are
   only warned about (see `extra-fields`): the frontmatter is served
   verbatim and the MCP extension passes every field through. Pure."
  [fm dir-name]
  (let [{:strs [name description compatibility metadata]} fm]
    (cond-> []
      (not (contains? fm "name")) (conj "missing required field: name")
      (contains? fm "name") (into (name-errors name dir-name))
      (not (contains? fm "description")) (conj "missing required field: description")
      (and (contains? fm "description")
           (not (and (string? description) (not (str/blank? description)))))
      (conj "field 'description' must be a non-empty string")
      (and (string? description) (> (count description) max-description))
      (conj (str "description exceeds " max-description " characters"))
      (and (contains? fm "compatibility") (not (string? compatibility)))
      (conj "field 'compatibility' must be a string")
      (and (string? compatibility) (> (count compatibility) max-compatibility))
      (conj (str "compatibility exceeds " max-compatibility " characters"))
      (and (contains? fm "metadata") (not (map? metadata)))
      (conj "field 'metadata' must be a mapping"))))

(defn extra-fields
  "Frontmatter keys of `fm` the Agent Skills specification does not define,
   sorted. Pure."
  [fm]
  (vec (sort (remove allowed-fields (keys fm)))))

;; ---------------------------------------------------------------------------
;; Files: raw bytes, digests, content

(def max-files
  "Resources per skill a conforming host must accept (SEP-2640 Limits)."
  512)

(def max-bytes
  "Total file size per skill a conforming host must accept: 16 MiB."
  16777216)

(def ^:private segment
  "A path segment this server serves under skill://: visible ASCII without
   percent, backslash, slash or URI delimiters, not made of dots alone, not
   hidden. A file whose path has another segment is left out of the skill
   (and logged), so the manifest is always exactly what is served."
  #"[A-Za-z0-9_][A-Za-z0-9._~+=,@!$&'()-]*")

(defn segment-ok? [s]
  (boolean (and (string? s) (re-matches segment s) (not (re-matches #"\.+" s)))))

(defn read-bytes
  "The raw bytes of file `f`, read one at a time: cljw's InputStream has no
   bulk read. Boundary I/O."
  [f]
  (with-open [in (io/input-stream f)]
    (loop [acc (transient [])]
      (let [b (.read in)]
        (if (neg? b)
          (byte-array (persistent! acc))
          (recur (conj! acc (unchecked-byte b))))))))

(defn digest
  "`sha256:<64 lowercase hex>` of `bs`, as SEP-2640 formats it. Pure."
  [bs]
  (str "sha256:" (sha256/hex bs)))

(def ^:private b64
  "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")

(defn base64
  "Standard base64 (RFC 4648, padded) of the bytes `bs`. Pure: neither
   runtime's codec is reachable from both."
  [bs]
  (let [v (mapv #(bit-and (long %) 0xff) bs)]
    (apply str
           (mapcat (fn [chunk]
                     (let [[a b c] (concat chunk [0 0])
                           n (bit-or (bit-or (bit-shift-left a 16) (bit-shift-left b 8)) c)
                           chars (map #(nth b64 (bit-and (unsigned-bit-shift-right n %) 63))
                                      [18 12 6 0])]
                       (concat (take (inc (count chunk)) chars)
                               (repeat (- 3 (count chunk)) \=))))
                   (partition-all 3 v)))))

(defn valid-utf8?
  "True when the bytes `bs` are well-formed UTF-8 (RFC 3629: shortest form,
   no surrogates, at most U+10FFFF). Checked here because the runtimes
   disagree: the JVM replaces bad bytes, cljw keeps them. Pure."
  [bs]
  (let [v (mapv #(bit-and (long %) 0xff) bs)
        n (count v)
        cont? (fn [i] (and (< i n) (= 0x80 (bit-and (nth v i) 0xc0))))]
    (loop [i 0]
      (if (>= i n)
        true
        (let [b (nth v i)
              [len lo hi] (cond
                            (< b 0x80) [1]
                            (<= 0xc2 b 0xdf) [2 0x80 0xbf]
                            (= b 0xe0) [3 0xa0 0xbf]
                            (= b 0xed) [3 0x80 0x9f]
                            (<= 0xe1 b 0xef) [3 0x80 0xbf]
                            (= b 0xf0) [4 0x90 0xbf]
                            (<= 0xf1 b 0xf3) [4 0x80 0xbf]
                            (= b 0xf4) [4 0x80 0x8f]
                            :else [0])]
          (cond
            (zero? len) false
            (= 1 len) (recur (inc i))
            (not (and (< (inc i) n) (<= lo (nth v (inc i)) hi))) false
            (not (every? cont? (range (+ i 2) (+ i len)))) false
            :else (recur (+ i len))))))))

(defn utf8-text
  "The bytes `bs` as a string when they are well-formed UTF-8, else nil
   (they are then served as a blob). Pure."
  [bs]
  (when (valid-utf8? bs)
    (String. ^bytes (byte-array bs) "UTF-8")))

(def ^:private mime-types
  {"md" "text/markdown" "markdown" "text/markdown" "txt" "text/plain"
   "json" "application/json" "yaml" "application/yaml" "yml" "application/yaml"
   "edn" "application/edn" "clj" "text/x-clojure" "cljc" "text/x-clojure"
   "py" "text/x-python" "sh" "text/x-shellscript" "js" "text/javascript"
   "html" "text/html" "csv" "text/csv" "xml" "application/xml"
   "png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif"
   "svg" "image/svg+xml" "pdf" "application/pdf"})

(defn mime-type
  "The MIME type served for a file named `file-name`. Pure."
  [file-name]
  (let [ext (some-> (re-find #"\.([A-Za-z0-9]+)$" file-name) second str/lower-case)]
    (get mime-types ext "application/octet-stream")))

(def max-depth
  "Deepest directory level read inside a skill. With the canonical-path
   check below a symlink loop cannot recur; this bounds a real deep tree."
  16)

(defn- realpath-runner
  "cljw.process/run when this runtime has it (cljw), else nil."
  []
  (try (resolve 'cljw.process/run) (catch Exception _ nil)))

(defn- cljw? []
  (try (some? (resolve 'cljw.net/connect)) (catch Exception _ false)))

(defn canonical-paths
  "{path canonical-path} for `paths`, every symlink resolved. The JVM's
   File.getCanonicalPath resolves them; cljw's does not, so there the
   paths go through one `realpath -m -z` call. On a cljw that cannot run it
   this throws rather than answer unresolved paths. Boundary I/O."
  [paths]
  (let [paths (vec paths)]
    (cond
      (empty? paths) {}
      (realpath-runner)
      (let [{:keys [exit out err]} ((realpath-runner) (into ["realpath" "-m" "-z" "--"] paths))
            outs (when (zero? exit) (vec (remove empty? (str/split (str out) #"\u0000"))))]
        (when-not (= (count paths) (count outs))
          (throw (ex-info (str "realpath failed: " (str/trim (str err))) {:paths paths})))
        (zipmap paths outs))
      (cljw?) (throw (ex-info "this cljw cannot resolve symlinks (no cljw.process/run)" {}))
      :else (zipmap paths (map #(.getCanonicalPath (io/file %)) paths)))))

(defn- under?
  "True when canonical path `p` lies strictly inside canonical directory `dir`."
  [dir p]
  (str/starts-with? p (str dir "/")))

(defn- files-under
  "{:files [[relative-path canonical-path] ...] :skipped [...]} of the regular
   files inside skill directory `dir` (canonical path `canon`), sorted by
   relative path, or {:error reason}. An entry whose canonical path is not
   strictly inside `canon` (a symlink out of the skill, or back to a parent,
   as a loop `a -> .` is) is left out and listed under :skipped, so nothing
   outside the skill is ever served. The walk stops with an error past
   `max-depth` levels or `max-files` files; sizes come from File.length, so
   no byte is read here."
  [dir canon]
  (loop [todo [[[] dir]] files [] skipped [] seen #{canon}]
    (if-let [[[segs d] & more] (seq todo)]
      (let [children (sort-by #(.getName %) (or (.listFiles d) []))
            {ok true bad false} (group-by #(segment-ok? (.getName %)) children)
            canon-of (canonical-paths (map #(.getPath %) ok))
            rel #(str/join "/" (conj segs (.getName %)))
            inside (filter #(let [c (canon-of (.getPath %))] (and (under? canon c) (not (seen c)))) ok)
            outside (remove (set inside) ok)
            dirs (filter #(.isDirectory %) inside)
            regular (filter #(.isFile %) inside)
            files (into files (map (fn [c] [(rel c) (canon-of (.getPath c))])) regular)]
        (cond
          (> (count files) max-files)
          {:error (str "more than " max-files " files exceed the " max-files "-file limit")}
          (and (seq dirs) (>= (count segs) max-depth))
          {:error (str "directories nested deeper than " max-depth " levels")}
          :else
          (recur (into (vec more) (map (fn [c] [(conj segs (.getName c)) c])) dirs)
                 files
                 (-> skipped (into (map rel) bad) (into (map rel) outside))
                 (into seen (map #(canon-of (.getPath %))) dirs))))
      {:files (vec (sort-by first files)) :skipped skipped})))

;; ---------------------------------------------------------------------------
;; Loading one skill, one root, a catalog

(defn skill-uri
  "The URI of the SKILL.md of the skill at `skill-path`."
  [skill-path]
  (str scheme skill-path "/SKILL.md"))

(defn load-skill
  "{:entry Skill :files {uri {:path :digest :size :mimeType}}} for the skill
   directory `dir` inside the root whose canonical path is `root-canon`, or
   {:error reason}. :warnings lists what was left out or tolerated.

   A skill directory that resolves outside its root (a symlink out) is
   refused, and so is any file that resolves outside the skill. File count
   and total size are checked from the directory listing before a byte is
   read. Only the digests and sizes are kept: each read re-reads the file
   and checks it against them. Boundary I/O (reads the directory)."
  [dir root-canon]
  (let [dir-name (.getName dir)
        canon (get (canonical-paths [(.getPath dir)]) (.getPath dir))
        md (io/file dir "SKILL.md")]
    (cond
      (not (segment-ok? dir-name))
      {:error (str "directory name '" dir-name "' cannot be a skill:// path segment")}

      (not (under? root-canon canon))
      {:error (str "resolves to " canon ", outside its root " root-canon)}

      (not (.isFile md))
      {:error "missing SKILL.md"}

      :else
      (let [{:keys [files skipped error]} (files-under dir canon)
            md-canon (some (fn [[p c]] (when (= "SKILL.md" p) c)) files)
            sizes (when-not error (mapv (fn [[_ c]] (.length (io/file c))) files))
            total (reduce + 0 sizes)]
        (cond
          error {:error error}
          (nil? md-canon) {:error "SKILL.md resolves outside the skill"}
          (> total max-bytes) {:error (str total " bytes exceed the " max-bytes "-byte limit")}
          :else
          (let [md-bytes (read-bytes (io/file md-canon))
                parsed (try {:fm (:frontmatter (fm/read-skill-md (or (utf8-text md-bytes) "")))}
                            (catch Exception e {:error (ex-message e)}))
                errors (when-let [fm (:fm parsed)] (validation-errors fm dir-name))]
            (cond
              (:error parsed) {:error (str "SKILL.md: " (:error parsed))}
              (seq errors) {:error (str/join "; " errors)}
              :else
              (let [frontmatter (:fm parsed)
                    loaded (mapv (fn [[path c]]
                                   (let [bs (if (= "SKILL.md" path) md-bytes (read-bytes (io/file c)))]
                                     {:uri (str scheme dir-name "/" path)
                                      :path c
                                      :digest (digest bs)
                                      :size (alength ^bytes bs)
                                      :mimeType (mime-type path)}))
                                 files)]
                {:entry {:uri (skill-uri dir-name)
                         :frontmatter frontmatter
                         :resources (mapv #(select-keys % [:uri :digest :size]) loaded)}
                 :files (into {} (map (juxt :uri #(dissoc % :uri))) loaded)
                 :warnings (cond-> []
                             (seq (extra-fields frontmatter))
                             (conj (str "fields outside the Agent Skills spec, served as written: "
                                        (str/join ", " (extra-fields frontmatter))))
                             (seq skipped)
                             (conj (str "left out (hidden, not a URI segment, or resolving outside the skill): "
                                        (str/join ", " skipped))))}))))))))

(defn build
  "The catalog of the skill `roots` (directories holding <name>/SKILL.md),
   in order: {:skills [entry ...] sorted by uri, :by-uri {uri entry},
   :files {uri file}}. A skill that fails `load-skill`, or whose name an
   earlier root already serves, is skipped and `log` is told why; so is a
   warning. A root that is not a directory is skipped quietly."
  [roots log]
  (let [acc (reduce
             (fn [acc root]
               (let [rd (io/file root)
                     root-canon (when (.isDirectory rd)
                                  (get (canonical-paths [(.getPath rd)]) (.getPath rd)))]
                 (if-not root-canon
                   acc
                   (reduce
                    (fn [acc d]
                      (let [where (str (.getPath d))
                            {:keys [entry files warnings error]}
                            (try (load-skill d root-canon)
                                 (catch Exception e {:error (str "unreadable: " (ex-message e))}))]
                        (cond
                          error (do (log (str "skill " where " skipped: " error)) acc)
                          (contains? (:by-uri acc) (:uri entry))
                          (do (log (str "skill " where " skipped: " (:uri entry)
                                        " is already served from an earlier root"))
                              acc)
                          :else
                          (do (doseq [w warnings] (log (str "skill " where ": " w)))
                              (-> acc
                                  (assoc-in [:by-uri (:uri entry)] entry)
                                  (update :files merge files))))))
                    acc
                    (sort-by #(.getName %) (filter #(.isDirectory %) (or (.listFiles rd) [])))))))
             {:by-uri {} :files {}}
             roots)]
    (assoc acc :skills (vec (sort-by :uri (vals (:by-uri acc)))))))

;; ---------------------------------------------------------------------------
;; Roots: configured, default, contributed

(def roots-var
  "Env var naming the skill roots, separated by the path separator (`:`).
   Set, it replaces the defaults; set and empty, no skill is served."
  "BB_MCP_SKILL_ROOTS")

(defn default-roots
  "The default packs, whichever exist: the hive-mcp seed pack
   (<hive-mcp>/resources/hive-mcp/skills) and the hive-mcp-cli guides
   (<hive-mcp-cli>/internal/skill/guides). Each checkout is HIVE_MCP_DIR /
   HIVE_MCP_CLI_DIR from `env`, else the sibling of this bb-mcp checkout
   `checkout` (`<parent>/hive-mcp`, `<parent>/hive-mcp-cli`). Pure but for
   the directory test `dir?`."
  [env checkout dir?]
  (let [parent (some-> checkout io/file .getParentFile .getPath)
        home (fn [var sibling]
               (or (not-empty (str/trim (str (get env var))))
                   (when parent (str parent "/" sibling))))]
    (filterv dir?
             (remove nil?
                     [(some-> (home "HIVE_MCP_DIR" "hive-mcp") (str "/resources/hive-mcp/skills"))
                      (some-> (home "HIVE_MCP_CLI_DIR" "hive-mcp-cli") (str "/internal/skill/guides"))]))))

(defn configured-roots
  "The roots from `env`: BB_MCP_SKILL_ROOTS split on `:` when it is set,
   else `defaults`. Pure."
  [env defaults]
  (if-let [v (get env roots-var)]
    (into [] (remove str/blank?) (map str/trim (str/split v #":")))
    (vec defaults)))

(defonce ^:private contributed
  ;; id -> root directory, from extensions
  (atom {}))

(defonce ^:private cache (atom nil))
(def ^:private cache-lock (Object.))

(defn reload!
  "Drop the catalog; the next request rebuilds it from the roots."
  []
  (reset! cache nil)
  nil)

(defn register-root!
  "Serve the skills under directory `root` too, under `id` (replacing any
   root registered under it). For extensions (BB_MCP_EXTENSIONS init fns).
   Configured roots come first and win a name collision. Returns `id`."
  [id root]
  (swap! contributed assoc id (str root))
  (reload!)
  id)

(defn unregister-root!
  "Stop serving the root registered under `id`."
  [id]
  (swap! contributed dissoc id)
  (reload!)
  nil)

(def ^:private source-file
  "This file's path as the loader saw it: absolute on bb, relative to the
   working directory on cljw (whose launcher cds into the checkout)."
  *file*)

(defn checkout-from-source
  "The bb-mcp checkout `source` (this file, src/bb_mcp/skills.clj) lives in,
   or nil when it is not a path ending so. Pure but for the canonicalization."
  [source]
  (let [f (some-> source str not-empty io/file .getAbsoluteFile)]
    (when (and f (str/ends-with? (.getPath f) "src/bb_mcp/skills.clj"))
      (some-> f .getParentFile .getParentFile .getParentFile))))

(defn- checkout-dir
  "The bb-mcp checkout this namespace was loaded from, resolved from its own
   source path, not from the working directory; user.dir only when the
   source path says nothing (loaded from a jar)."
  []
  (let [dir (or (some-> (checkout-from-source source-file) .getPath)
                (System/getProperty "user.dir"))]
    ;; Resolved, so a checkout reached through the ~/.local/share anchor
    ;; finds the packs beside the real checkout.
    (or (try (get (canonical-paths [dir]) dir) (catch Exception _ nil)) dir)))

(defn roots
  "Every root served, in order: the configured ones, then the contributed."
  []
  (let [env (into {} (keep (fn [k] (when-let [v (System/getenv k)] [k v])))
                  [roots-var "HIVE_MCP_DIR" "HIVE_MCP_CLI_DIR"])]
    (into (configured-roots env (default-roots env (checkout-dir) #(.isDirectory (io/file %))))
          (map second (sort-by #(str (first %)) @contributed)))))

(defn- log-stderr [line]
  (binding [*out* *err*] (println (str "bb-mcp: " line))))

(defn catalog
  "The catalog, built from `roots` on first use (see `build`)."
  []
  (or @cache
      (locking cache-lock
        (or @cache (reset! cache (build (roots) log-stderr))))))

(def ^:dynamic *catalog*
  "Fn returning the catalog the handlers serve; bind to a fixed one in tests."
  catalog)

;; ---------------------------------------------------------------------------
;; Answers: skills/list, skills/get, resources/read of skill:// URIs

(def ^:dynamic *page-size*
  "Entries per skills/list page."
  50)

(def cache-fields
  "CacheableResult fields of every skills result. The catalog changes only
   when a root is added or `reload!` runs, but ttlMs 0 keeps a client from
   holding a stale manifest; private, as every list this server sends."
  {:resultType "complete" :ttlMs 0 :cacheScope "private"})

(defn- cursor-offset
  "The offset an opaque `cursor` names, nil for no cursor, :invalid for a
   cursor this server did not issue."
  [cursor]
  (cond
    (nil? cursor) nil
    (and (string? cursor) (re-matches #"skills:[0-9]{1,9}" cursor)) (parse-long (subs cursor 7))
    :else :invalid))

(defn list-result
  "The skills/list result for `params` against catalog `cat`, or
   {:error {:code :message}}. Entries are atomic: a page never splits one."
  [cat params]
  (let [offset (cursor-offset (:cursor params))
        skills (:skills cat)]
    (if (or (= :invalid offset) (and offset (> offset (count skills))))
      {:error {:code -32602 :message (str "Invalid cursor: " (pr-str (:cursor params)))}}
      (let [from (or offset 0)
            to (min (count skills) (+ from *page-size*))]
        (cond-> (assoc cache-fields :skills (subvec skills from to))
          (< to (count skills)) (assoc :nextCursor (str "skills:" to)))))))

(defn get-result
  "The skills/get result for `params` against catalog `cat`, or
   {:error {:code :message}}: -32602 for a URI that names no served skill."
  [cat params]
  (let [uri (:uri params)]
    (if-let [entry (and (string? uri) (get-in cat [:by-uri uri]))]
      (assoc cache-fields :skill entry)
      {:error {:code -32602
               :message (str "No skill is served at " (if (string? uri) uri (pr-str uri)))
               :data {:uri uri}}})))

(defn skill-uri? [uri]
  (and (string? uri) (str/starts-with? uri scheme)))

(defn read-content
  "The resources/read content of the skill file `uri` in catalog `cat`: text
   when its bytes are UTF-8, else a base64 blob; nil when `uri` is not a
   listed file. The file is read again from the canonical path it was listed
   at, and served only when its size and digest still match the manifest;
   a file changed since the catalog was built throws, so the client gets an
   internal error and never bytes its manifest does not describe."
  [cat uri]
  (when-let [{:keys [path digest size mimeType]} (get-in cat [:files uri])]
    (let [bs (read-bytes (io/file path))]
      (when-not (and (= size (alength ^bytes bs)) (= digest (bb-mcp.skills/digest bs)))
        (throw (ex-info (str uri " changed on disk since the catalog was built; reload to serve it")
                        {:uri uri})))
      (if-let [text (utf8-text bs)]
        {:uri uri :mimeType mimeType :text text}
        {:uri uri :mimeType mimeType :blob (base64 bs)}))))

(defn resource-descriptors
  "resources/list descriptors of the SKILL.md of every skill in `cat`, so a
   client without the extension still finds them (SEP-2640 Resource
   Metadata: name and description from the frontmatter)."
  [cat]
  (mapv (fn [{:keys [uri frontmatter]}]
          {:uri uri
           :name (get frontmatter "name")
           :description (get frontmatter "description")
           :mimeType "text/markdown"})
        (:skills cat)))
