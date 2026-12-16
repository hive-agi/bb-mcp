(ns bb-mcp.tools.hive.dynamic
  "Dynamic tool loading from hive-mcp.

   This module fetches tool specs from hive-mcp at startup and creates
   forwarding handlers, eliminating the need for manual tool maintenance.

   Flow:
   1. Query hive-mcp for all tool specs via nREPL
   2. Transform specs from hive-mcp format to bb-mcp format
   3. Create forwarding handlers that delegate to hive-mcp
   4. Cache tools in atom for session lifetime"
  (:require [bb-mcp.tools.nrepl :as nrepl]
            [clojure.edn :as edn]
            [bb-mcp.tool :as tool]
            [bb-mcp.tools.hive.compact :as compact]))

(defonce ^:private tool-cache (atom nil))

(def ^:private valid-key-re #"^[a-zA-Z0-9_.-]{1,64}$")

(defn- sanitize-key
  "Replace chars that violate Anthropic's property-key regex with '_'.
   Truncate to 64. Ensures the result matches ^[a-zA-Z0-9_.-]{1,64}$."
  [k]
  (let [s (name k)
        cleaned (clojure.string/replace s #"[^a-zA-Z0-9_.-]" "_")
        truncated (subs cleaned 0 (min 64 (count cleaned)))]
    (if (re-matches valid-key-re truncated) truncated "_")))

(defn- build-key-rename
  "Return {sanitized-string -> original-keyword} for property keys that
   need renaming. Keys already valid are omitted."
  [properties]
  (into {}
        (keep (fn [[k _]]
                (let [n (name k)]
                  (when-not (re-matches valid-key-re n)
                    [(sanitize-key k) (keyword n)]))))
        properties))

(defn- sanitize-schema
  "Rewrite schema so all top-level property keys are API-valid.
   Returns [schema' rename-map] where rename-map is sanitized->original."
  [schema]
  (let [props (:properties schema)
        rename (build-key-rename props)]
    (if (empty? rename)
      [schema {}]
      (let [reverse-rename (into {} (map (fn [[san orig]] [(keyword (name orig)) san]) rename))
            props' (into {} (map (fn [[k v]]
                                   [(keyword (get reverse-rename (keyword (name k)) (name k))) v])
                                 props))
            req' (some->> (:required schema)
                          (mapv #(get reverse-rename (keyword (name %)) (name %))))]
        [(cond-> (assoc schema :properties props')
           req' (assoc :required req'))
         rename]))))

(defn- fetch-hive-tools-raw
  "Query hive-mcp for all tool specs via nREPL.
   Returns raw tool data or nil on failure.

   hive-mcp tools are flat: {:name, :description, :inputSchema, :handler}
   We extract just the spec fields (not handler). :core-schema is the tool's
   own pre-extension inputSchema (registry/get-consolidated-tools), which the
   compact schema mode advertises in place of the merged one."
  [{:keys [port timeout-ms] :or {port (nrepl/hive-port) timeout-ms 10000}}]
  (let [code (pr-str
              '(pr-str
                (let [core (into {}
                                 (map (juxt :name :inputSchema))
                                 ((requiring-resolve
                                   'hive-mcp.tools.registry/get-consolidated-tools)))]
                  (mapv (fn [t]
                          {:name (:name t)
                           :description (:description t)
                           :schema (:inputSchema t)
                           :deprecated (boolean (:deprecated t))
                           :title (:title t)
                           :annotations (:annotations t)
                           :output-schema (:outputSchema t)
                           :core-schema (get core (:name t))})
                        ((requiring-resolve
                          'hive-mcp.tools.registry/get-advertised-tools))))))]
    (try
      (let [result (nrepl/eval-code {:port port
                                     :code code
                                     :timeout-ms timeout-ms})]
        (when-not (:error? result)
          ;; Result is double-quoted: nREPL returns pr-str of our pr-str
          ;; First read unwraps the outer quotes, second reads the EDN
          (-> (:result result)
              edn/read-string   ; unwrap outer quotes
              edn/read-string))) ; parse EDN vector
      (catch Exception e
        (binding [*out* *err*]
          (println "[dynamic] Failed to fetch tools:" (ex-message e)))
        nil))))

(def ^:private long-running-tool-patterns
  "Tool name patterns that require extended timeouts.
   Wave dispatch, validated wave, and delegate operations can run for minutes
   as they orchestrate multiple drone executions via OpenRouter."
  #{"dispatch_drone_wave" "dispatch_validated_wave" "delegate"
    "delegate_drone" "swarm_dispatch"})

(def ^:private read-grace-ms
  "Headroom added to a call's own `timeout_ms` for the nREPL read deadline.
   A hive handler that waits its full `timeout_ms` (swarm collect, ss wait)
   answers right at that deadline; a socket read that ends at the same moment
   wins the race and reports \"Read timed out\" instead of the handler's answer.
   The read is held this much longer, so the handler's answer always arrives."
  15000)

(defn- tool-timeout-ms
  "Determine appropriate timeout for a tool based on its name.
   A call that names `timeout_ms` gets that long plus `read-grace-ms`, so its
   nREPL read outlives the handler's own wait at `timeout_ms`.
   Long-running tools (waves, delegation) and every call without a
   `timeout_ms` get 10 minutes.

   CLARITY-I: Inputs are guarded — match timeout to expected execution time."
  [tool-name explicit-timeout-ms]
  (or (when (number? explicit-timeout-ms)
        (+ (long explicit-timeout-ms) read-grace-ms))
      (when (contains? long-running-tool-patterns tool-name)
        600000)
      600000))

(defn- get-agent-id
  "Get agent ID from env var (set by swarm) or default to 'coordinator'."
  []
  (or (System/getenv "CLAUDE_SWARM_SLAVE_ID") "coordinator"))

(defn forwarded-result
  "What a forwarding handler returns for `parsed`, the value the host form
   answered: a string (the joined text blocks), or a map of
   :bb-mcp.forward/text and :bb-mcp.forward/structured when the hive handler
   also gave a structuredContent. Pure.

   The text is always the :result; it carries the piggyback blocks. The
   structured value is passed on as :structured only when `structured?` (the
   tool declares an outputSchema) and the call did not fail."
  [parsed error? structured?]
  (if (and (map? parsed) (contains? parsed :bb-mcp.forward/text))
    (cond-> {:result (:bb-mcp.forward/text parsed) :error? error?}
      (and structured? (not error?))
      (assoc :structured (:bb-mcp.forward/structured parsed)))
    {:result parsed :error? error?}))

(defn- make-forwarding-handler
  "Create a handler that forwards calls to hive-mcp via nREPL.
   Uses the WRAPPED handler from server-context-atom to get piggyback messages.
   Respects existing agent_id from args (injected by core.clj from env var).
   `structured?` true passes the hive handler's structuredContent on (see
   `forwarded-result`); it defaults to false."
  [tool-name key-rename & [structured?]]
  (fn [args]
    (let [;; Reverse-rename sanitized property keys back to originals hive-mcp expects.
          args (if (empty? key-rename)
                 args
                 (reduce-kv (fn [m san orig-kw]
                              (let [san-kw (keyword san)]
                                (if (contains? m san-kw)
                                  (-> m (dissoc san-kw) (assoc orig-kw (get m san-kw)))
                                  m)))
                            args
                            key-rename))
          ;; nREPL port is always hive-mcp's port, never from tool args.
          ;; Tool args :port belongs to the handler (e.g., CIDER connect target port).
          nrepl-port (nrepl/hive-port)
          ;; Respect existing agent_id, fallback to env var or 'coordinator' for piggyback cursor
          agent-id (or (:agent_id args) (get-agent-id))
          ;; Inject the session's pwd as _caller_cwd so hive-mcp resolves the
          ;; caller's project scope (HCR). BB_MCP_CALLER_CWD carries the
          ;; invocation pwd captured by start-bb-mcp.sh before its cd; user.dir
          ;; is bb-mcp's own script dir after that cd, and BB_MCP_PROJECT_DIR
          ;; may be pinned by a registration arg — both are last resorts.
          ;; Only injects when caller did not already supply one (e.g. via SDK).
          caller-cwd (or (:_caller_cwd args)
                         (System/getenv "BB_MCP_CALLER_CWD")
                         (System/getenv "BB_MCP_PROJECT_DIR")
                         (System/getProperty "user.dir"))
          ;; Keep all args intact, only resolve agent_id for per-agent piggyback cursor
          hive-args (-> args
                        (assoc :agent_id agent-id)
                        (assoc :_caller_cwd caller-cwd))
          ;; Call through server's wrapped handler (not raw tools/tools handler)
          ;; This ensures make-tool wrapper runs and piggyback is attached.
          ;;
          ;; Result extraction handles THREE response formats:
          ;; 1. Wrapped: {:content [{:type "text" :text "..."}]} — from make-tool middleware
          ;; 2. Raw map: {:type "text" :text "..."} — from error responses
          ;; 3. Raw vector: [{:type "text" :text "..."} ...] — from handlers without middleware
          ;; All text blocks are concatenated to preserve multi-block responses (e.g. catchup).
          code (pr-str
                `(let [;; requiring-resolve, not resolve: a failed host reload can
                       ;; leave this namespace unloaded, and resolve would answer nil.
                       ctx-var# (requiring-resolve '~'hive-mcp.server.core/server-context-atom)
                       ctx# (some-> ctx-var# deref deref)
                       _# (when-not ctx# (throw (ex-info "hive-mcp server context is not loaded" {:tool ~tool-name})))
                       handler# (get-in @(:tools ctx#) [~tool-name :handler])
                       _# (when-not handler# (throw (ex-info (str "hive-mcp has no handler for tool " ~tool-name) {:tool ~tool-name})))
                       result# (handler# ~hive-args)
                       texts# (cond
                                ;; Wrapped format: {:content [{:type "text" :text "..."}]}
                                (and (map? result#) (:content result#))
                                (mapv :text (:content result#))
                                ;; Raw vector: [{:type "text" :text "..."} ...]
                                (sequential? result#)
                                (mapv :text result#)
                                ;; Single map: {:type "text" :text "..."}
                                (map? result#)
                                [(:text result#)]
                                ;; Fallback
                                :else
                                [(pr-str result#)])
                       text# (clojure.string/join "\n\n" (remove nil? texts#))
                       structured# (when (map? result#) (:structuredContent result#))]
                   ;; The text alone, as before, unless the handler also gave
                   ;; a structured value; `forwarded-result` reads both shapes.
                   (if (some? structured#)
                     {:bb-mcp.forward/text text# :bb-mcp.forward/structured structured#}
                     text#)))]
      (let [resp (nrepl/eval-code {:port nrepl-port
                                   :code code
                                   :timeout-ms (tool-timeout-ms tool-name (:timeout_ms args))})
            ;; CLARITY-Y: Don't parse error responses through edn/read-string.
            ;; Error strings like "nREPL connection failed: Read timed out" get
            ;; corrupted by edn parsing into bare symbols like "nREPL".
            parsed (if (:error? resp)
                     (:result resp)
                     (try (edn/read-string (:result resp)) (catch Exception _ (:result resp))))]
        (binding [*out* *err*]
          (println "[dynamic] has-markers:" (clojure.string/includes? (str parsed) "HIVEMIND")))
        (forwarded-result parsed (:error? resp) structured?)))))

(defn- transform-tool
  "Transform a hive-mcp tool spec into a ForwardingTool.

   Under BB_MCP_TOOL_SCHEMA=compact the advertised schema is first reduced to
   the tool's core parameters (compact/compact-tool); forwarding is unchanged."
  [{:keys [name description schema deprecated core-schema title annotations output-schema]}]
  (let [base-schema (or schema {:type "object" :properties {} :required []})
        advertised  (cond-> {:name name :schema base-schema :description description}
                      (compact/compact? (System/getenv "BB_MCP_TOOL_SCHEMA"))
                      (compact/compact-tool core-schema)
                      (compact/lean? (System/getenv "BB_MCP_TOOL_SCHEMA"))
                      (compact/lean-tool core-schema))
        [schema' rename] (sanitize-schema (:schema advertised))]
    (when (seq rename)
      (binding [*out* *err*]
        (println "[dynamic] sanitized property keys for" name "->" rename)))
    ;; title, annotations and output-schema are carried only when hive-mcp
    ;; declares them; proto/tool-definition sends each on the revisions that
    ;; have the field.
    (tool/forwarding-tool (cond-> {:name name
                                   :description (:description advertised)
                                   :schema schema'}
                            title (assoc :title title)
                            annotations (assoc :annotations annotations)
                            output-schema (assoc :output-schema output-schema))
                          (make-forwarding-handler name rename (some? output-schema))
                          deprecated)))

(defn- log-stderr [& args]
  "Log to stderr (stdout reserved for JSON-RPC)."
  (binding [*out* *err*]
    (apply println args)))

(defn load-dynamic-tools!
  "Fetch tools from hive-mcp and cache them.
   Returns true on success, false on failure. `:port` defaults to
   `nrepl/hive-port`, the port every forwarded call dials."
  [& {:keys [port timeout-ms] :or {timeout-ms 10000}}]
  (let [port (or port (nrepl/hive-port))]
    (log-stderr "[dynamic] Loading tools from hive-mcp on port" port)
    (if-let [raw-tools (fetch-hive-tools-raw {:port port :timeout-ms timeout-ms})]
      (let [tools (mapv transform-tool raw-tools)]
        (reset! tool-cache tools)
        (log-stderr "[dynamic] Loaded" (count tools) "tools from hive-mcp")
        true)
      (do
        (log-stderr "[dynamic] Failed to load tools, using static fallback")
        false))))

(defn get-tools
  "Get cached dynamic tools. Returns nil if not loaded."
  []
  @tool-cache)

(defn tools-loaded?
  "Check if dynamic tools have been loaded."
  []
  (some? @tool-cache))

(defn clear-cache!
  "Clear the tool cache (for testing/reload)."
  []
  (reset! tool-cache nil))

;; Empty tools vector - actual tools are dynamically loaded
(def tools [])
