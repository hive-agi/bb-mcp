(ns bb-mcp.tools.hive.compact
  "Per-session compact tool schemas.

   A consolidated hive tool advertises the union of every subcommand's
   parameters (the code tool: 197 properties, 42 KB of JSON). A client that
   fetches tool schemas on demand pays that whole union the first time it
   touches the tool, and re-reads it on every later turn. Under
   BB_MCP_TOOL_SCHEMA=compact this head advertises only the tool's CORE
   parameters, the ones its own tool-def declares, keeps the schema open, and
   says in the description where the per-command ones are listed. Routing is
   untouched: every parameter is still forwarded and still accepted."
  (:require [clojure.string]))

(def modes
  "Recognised values of BB_MCP_TOOL_SCHEMA."
  #{"full" "compact" "lean"})

(defn mode
  "\"full\" or \"compact\" from an environment value; unset or unknown reads
   compact. Compact is the default since the carto lab gate (2026-10-01, haiku,
   12 trials per arm): tokens -43%, wall time -49%, pass rate 9/12 against
   11/12, a gap inside noise. full stays one variable away for any client
   that needs the whole union up front."
  [env-value]
  (if (contains? modes env-value) env-value "compact"))

(defn compact?
  "True when `env-value` selects the compact mode."
  [env-value]
  (= "compact" (mode env-value)))

(defn lean?
  "True when `env-value` selects the lean mode: compact, and a tool's own
   per-command parameters dropped too. Opt-in until a lab gate shows it
   keeps the pass rate."
  [env-value]
  (= "lean" (mode env-value)))

(def ^:private code-edit-properties
  "Parameters a strict MCP client must see to invoke carto editing through code.
   Other tools retain the small core-only projection. A key absent from the
   full upstream schema is never invented here."
  #{"scope" "directory" "file" "qn" "address" "content" "new-body"
    "ops" "after" "before" "position" "target-ns" "target-file"
    "source-ns" "source-qns" "moved-qns" "new-ns" "new-name"
    "new-as" "symbol" "ns" "as" "refer" "op" "class"
    "target-line" "target-col" "start-line" "end-line"
    "start-col" "end-col" "new-text" "line-range" "byte-range"
    "preview?" "dry-run?" "verify-load?" "rollback-on-load-fail?"
    "skip-verify?" "allow-ns-spec-loss?" "allowed-new-edges"
    "allowed-removed-edges" "allowed-missing-requires" "qns"
    "target-alias" "remove-source-if-unused?"})

(def ^:private max-named-chars
  "Longest `Not listed:` sentence a compact hint carries; past it the names
   are cut with `...` and `<command> help` names the rest."
  300)

(defn- owners
  "The commands a property description tags as its owners, `[search, fetch]
   Max results` -> [\"search\" \"fetch\"]; [\"other\"] when untagged."
  [prop]
  (if-let [[_ tag] (re-find #"^\s*\[([^\]]+)\]" (str (:description prop)))]
    (mapv clojure.string/trim (clojure.string/split tag #","))
    ["other"]))

(defn- dropped-names-text
  "DROPPED property names of FULL-PROPS grouped by the command their
   description tags, `search (categories, scrape_results); scrape (url)`,
   capped at `max-named-chars`."
  [full-props dropped]
  (let [by-cmd (reduce (fn [acc k]
                         (reduce #(update %1 %2 (fnil conj (sorted-set)) (name k))
                                 acc (owners (get full-props k))))
                       (sorted-map) dropped)
        s      (clojure.string/join "; " (for [[cmd ps] by-cmd]
                                           (str cmd " (" (clojure.string/join ", " ps) ")")))]
    (if (> (count s) max-named-chars) (str (subs s 0 max-named-chars) "...") s)))

(defn- hint
  "The description suffix for a compacted tool NAME that dropped DROPPED
   parameters of FULL-PROPS: how many, their names per command, and where
   one command's params are documented. Only `code` carries carto commands,
   so only its hint names `carto describe`."
  [name full-props dropped]
  (str " Compact schema: only the shared parameters are listed here; each command"
       " also accepts its own (" (count dropped) " more). command='help' lists the commands,"
       " command='<command> help' one command's params"
       (if (= "code" name)
         "; for a carto command, command='carto describe' of='<command>' returns its :params."
         ".")
       " Not listed: " (dropped-names-text full-props dropped) "."))

(defn compact-tool
  "TOOL with :schema reduced to CORE-SCHEMA's properties, open to further
   properties, and a description that says where the per-command ones live.
   For code, keep carto edit properties visible to schema-bound MCP clients.
   TOOL unchanged when no core schema is known or nothing would be dropped."
  [{:keys [name schema description] :as tool} core-schema]
  (let [full-props (or (:properties schema) {})
        core-keys  (set (keys (:properties core-schema)))
        visible    (if (= "code" name)
                     (into core-keys code-edit-properties)
                     core-keys)
        dropped    (remove visible (keys full-props))]
    (if (or (nil? core-schema) (empty? dropped))
      tool
      (assoc tool
             :schema (assoc schema
                            :properties (select-keys full-props visible)
                            :additionalProperties true)
             :description (str description (hint name full-props dropped))))))

(defn lean-tool
  "TOOL compacted past its core: of the core parameters (all of them when no
   core schema is known, as for an addon tool) only `command`, the required
   ones and the SHARED ones stay listed. A parameter whose description tags
   the commands it belongs to, `[search, fetch] ...`, is per-command: it is
   dropped from the listing, named in the hint, and still accepted, the
   schema staying open. For code the carto edit parameters stay listed.
   TOOL unchanged when nothing would be dropped."
  [{:keys [name schema] :as tool} core-schema]
  (let [full-props (or (:properties schema) {})
        required   (set (:required schema))
        base       (keys (if core-schema (:properties core-schema) full-props))
        listed?    (fn [k] (or (= "command" k)
                               (contains? required k)
                               (and (= "code" name) (contains? code-edit-properties k))
                               (= ["other"] (owners (get full-props k)))))]
    (compact-tool tool {:properties (into {} (for [k base
                                                    :when (and (contains? full-props k) (listed? k))]
                                                [k (get full-props k)]))})))
