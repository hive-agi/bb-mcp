(ns bb-mcp.core
  "Main entry point for bb-mcp - lightweight MCP server in babashka."
  (:require [bb-mcp.protocol :as proto]
            [bb-mcp.tools.bash.remote :as remote-bash]
            [bb-mcp.tools.bash.spec :as bash-spec]
            [bb-mcp.tools.nrepl :as nrepl]
            [bb-mcp.tools.hive :as hive]
            [clojure.string :as str]
            [bb-mcp.tool :as tool]
            [bb-mcp.tool-sources :as tool-sources]
            [bb-mcp.host.port :as hp]
            [bb-mcp.guard :as guard]
            [bb-mcp.piggyback :as piggyback]
            [bb-mcp.sense.receptor :as receptor]
            [bb-mcp.async :as async]
            [bb-mcp.resources :as resources]
            [bb-mcp.skills :as skills]
            [bb-mcp.inflight :as inflight]
            [bb-mcp.tools.always-load :as always-load]
            [bb-mcp.tools.route-map :as route-map]
            [bb-mcp.prompts :as prompts]
            [propolis.core.errors :as errors]
            [propolis.mcp.methods :as methods]
            [propolis.mcp.revisions :as revisions]
            [propolis.mcp.results :as results]
            [propolis.skills.ports :as skill-ports]))

;; Tool call logging — tail -f /tmp/bb-mcp.log to see MCP traffic
(defn log-user
  "The user the tool-call log is named for: the first non-blank of
   `candidates` (in production the user.name property, then USER, then
   LOGNAME), else \"unknown\". Pure. The property alone is not enough: the
   ClojureWasm runtime answers it blank, which named the log
   /tmp/bb-mcp-.log and made every user on a host share one file."
  [candidates]
  (or (first (remove str/blank? candidates)) "unknown"))

(def ^:private log-file
  (str "/tmp/bb-mcp-"
       (log-user [(System/getProperty "user.name")
                  (System/getenv "USER")
                  (System/getenv "LOGNAME")])
       ".log"))

(def ^:private log-lock
  "Calls answer from concurrent workers; one entry is appended at a time."
  (Object.))

(defn- log-tool-call
  "Append tool call request + response to log file for debugging."
  [tool-name args response elapsed-ms & [caller]]
  (try
    (let [response-text (get-in response [:result :content 0 :text])
          is-error? (get-in response [:result :isError])
          truncated (when response-text
                      (if (> (count response-text) 2000)
                        (str (subs response-text 0 2000) "\n... [truncated, " (count response-text) " chars total]")
                        response-text))
          entry (str "─── " (java.time.LocalDateTime/now) " ───\n"
                     "TOOL: " tool-name
                     (when is-error? " [ERROR]")
                     " (" elapsed-ms "ms)\n"
                     (when caller (str "CALLER: " caller "\n"))
                     "ARGS: " (hp/json-encode args) "\n"
                     "RESP: " (or truncated "<nil>") "\n\n")]
      (locking log-lock (spit log-file entry :append true)))
    (catch Exception _ nil)))

;; Agent context injection - auto-add agent_id from env var for attribution

(def ^:private instance-id
  "Stable ID for this bb-mcp session, from the host seam.

   Why it must be stable: each Claude Code window spawns bb-mcp as a child
   process. When bb-mcp restarts (e.g. tool refresh) the id must not change,
   or cursor positions are lost and every dynamic tool re-reads from
   timestamp 0."
  (hp/session-id))

(defn- getenv [k]
  (System/getenv k))

(defn- get-agent-id
  "Get agent ID from BB_MCP_AGENT_ID/BB_MCP_CLIENT_ID, CLAUDE_SWARM_SLAVE_ID, or nil if not set."
  []
  (or (getenv "BB_MCP_AGENT_ID")
      (getenv "BB_MCP_CLIENT_ID")
      (getenv "CLAUDE_SWARM_SLAVE_ID")))

(defn caller-id
  "The id this session calls the hive as: `<agent-id>:<instance>`, or
   `coordinator:<instance>` for a session that is not a ling. Pure. It is
   stamped on every request as `_caller_id`, hive-mcp records it as the
   parent of every ling this session spawns, and the sixth-sense receptor
   uses it as its default parent and its drain consumer id."
  [agent-id instance]
  (str (or agent-id "coordinator") ":" instance))

(defn with-caller-credential
  "`args` carrying `credential` as `_caller_credential`. Pure.

   The credential is the signed spawn credential the hive minted for this
   process; it is opaque here, never parsed, logged or printed. Whatever the
   model put under `_caller_credential` is dropped: the environment is the
   only source. A nil or blank credential leaves the key absent."
  [args credential]
  (if (str/blank? credential)
    (dissoc args :_caller_credential)
    (assoc args :_caller_credential credential)))

(def ^:private caller-cwd
  "Working directory of the Claude Code session (the project being worked on).
   Prefers BB_MCP_CALLER_CWD (the invocation pwd captured by start-bb-mcp.sh
   before any cd — the user's actual session cwd) over BB_MCP_PROJECT_DIR
   (which a registration arg may pin to a fixed path, e.g. hive-mcp) over
   user.dir (always bb-mcp's own script directory after 'cd $SCRIPT_DIR')."
  (or (System/getenv "BB_MCP_CALLER_CWD")
      (System/getenv "BB_MCP_PROJECT_DIR")
      (System/getProperty "user.dir")))

;; Client thread identity: a per-call session token from the request envelope

(def ^:private thread-id-pattern
  #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn thread-token
  "The session token of the client thread a `tools/call` names in its
   `params._meta`, or nil. Pure.

   One Codex app-server hosts several threads behind ONE process, so this
   process's own token (the client pid) is the same for all of them, and their
   lings, inbox routing and Sixth Sense cursors crossed. Codex stamps the
   calling thread's id on every MCP tool call as `_meta.threadId` (codex-rs
   core/src/mcp_tool_call.rs, with_mcp_tool_call_ids_meta). The model cannot
   write it: it is on the request envelope, never in the arguments.

   The token is the id's LAST eight hex digits. hive-dsl's session-id-shape?
   accepts eight lowercase hex digits and no '-'. A Codex thread id is a
   UUIDv7: its first digits are a timestamp, which threads started together
   share, and its last are random.

   Anything but a lowercase UUID string answers nil: a missing or malformed
   stamp is never guessed from."
  [meta]
  (let [id (when (map? meta)
             (or (get meta :threadId) (get meta "threadId")))]
    (when (and (string? id) (re-matches thread-id-pattern id))
      (subs id (- (count id) 8)))))

(defn thread-stamp-applies?
  "True when a client thread stamp may stand in for this process's session
   token: only when that token is the process-id fallback. `source` is
   BB_MCP_SESSION_SOURCE as start-bb-mcp.sh exports it (env: the caller set
   BB_MCP_SESSION_ID; claude: a Claude Code session record; pid: neither) and
   `session-id` is BB_MCP_SESSION_ID. An explicit id and a Claude session id
   both outrank the stamp, so those sessions are identified as before. With no
   launcher (no source), an id in the environment is an explicit one. Pure."
  [source session-id]
  (if (str/blank? source)
    (str/blank? session-id)
    (= "pid" source)))

(def ^:private thread-stamp?
  "Whether a `_meta.threadId` replaces the process session token for a call
   (see `thread-stamp-applies?`). Redefined by tests."
  (thread-stamp-applies? (System/getenv "BB_MCP_SESSION_SOURCE")
                         (System/getenv "BB_MCP_SESSION_ID")))

(defn- call-session-token
  "The session token for one `tools/call` with envelope `meta`: the calling
   thread's when it is stamped and may apply, else this process's."
  [meta]
  (or (when thread-stamp? (thread-token meta)) instance-id))

(defn- inject-agent-context
  "Inject agent context from CLAUDE_SWARM_SLAVE_ID env var.

   Injects FOUR fields:
   - _caller_id: ALWAYS injected — identifies the MCP session/caller.
     Uses instance-id (PPID-based) for per-session cursor isolation.
     Never conflicts with user-specified agent_id (dispatch target).
   - _caller_credential: the HIVE_AGENT_CREDENTIAL the hive minted for
     this process, when set and non-blank; absent otherwise. Never taken
     from args (see with-caller-credential).
   - _caller_cwd: ALWAYS injected — bb-mcp's working directory.
     Ensures hive-mcp resolves project-id from the caller's cwd,
     not from the JVM's user.dir (which differs in multiplexer setup).
   - agent_id: only injected when args lack it (backward compat).
     For dispatch-type tools, user sets agent_id to the target,
     so bb-mcp must NOT overwrite it."
  ;; `session-token` is the call's own (see call-session-token); without it,
  ;; this process's instance-id.
  ([args] (inject-agent-context args instance-id))
  ([args session-token]
   (let [agent-id (get-agent-id)
         caller (caller-id agent-id (or session-token instance-id))]
     (cond-> (-> args
                 (assoc :_caller_id caller)
                 (with-caller-credential (getenv "HIVE_AGENT_CREDENTIAL")))
       ;; Inject cwd when args don't already have a directory
       (not (:directory args))
       (assoc :_caller_cwd caller-cwd)
       ;; Inject agent_id from env var when not already set
       (and agent-id (not (:agent_id args)))
       (assoc :agent_id agent-id)))))

;; Native bb-mcp tools (bootstrapping essentials only)
;; File tools (read_file, file_write, glob_files, grep) are now loaded
;; dynamically from basic-tools-mcp IAddon via hive-mcp.
(defn- local-bash
  "`bb-mcp.tools.bash/execute`, or nil when this runtime cannot spawn.

   Resolved rather than required: that namespace names babashka.process at load
   time, so a hard require would take the whole server down on a runtime that
   has no process surface at all."
  []
  (try (requiring-resolve 'bb-mcp.tools.bash/execute)
       (catch Exception _ nil)))

(defn- bash-tool
  "The bash tool, wired to whichever executor this runtime can offer.

   A runtime without a subprocess still SERVES it: `bb-mcp.tools.bash.remote`
   hands the command to the hive-mcp JVM over the nREPL socket this head
   already holds, so `tools/list` is the same on every runtime and a client
   never has to ask which head it reached."
  []
  (let [execute (or (local-bash) remote-bash/execute)]
    (tool/native-tool bash-spec/tool-spec
                      (fn [args] (bash-spec/format-result (execute args))))))

(def ^:private native-tools
  (into [] (comp (remove nil?)
                 ;; Every native tool may run in the background, so every one
                 ;; declares `async`: an undeclared param never arrives.
                 (map #(tool/native-tool (async/with-async-property (tool/tool-spec %))
                                         (:handler %))))
        [(bash-tool)
         (tool/native-tool nrepl/tool-spec nrepl/execute)]))

(def ^:private native-tool-names
  "Names of the tools this head serves in its OWN process.

   These never reach hive-mcp's tool-dispatch gate, so this process is the only
   place they can be judged."
  (into #{} (map tool/tool-name) native-tools))

(def ^:private built-in-sources
  "The tool providers every head has, in order; each a zero-arg fn returning
   a seq of Tool. Extensions add theirs through `bb-mcp.tool-sources`."
  [(constantly native-tools) hive/get-tools])

(defn get-tools
  "All tools from every source, in order: the built-in sources, then the
   ones registered with `bb-mcp.tool-sources`. A name is served once, by the
   first source that has it, so a registered source can add a tool but never
   replace a built-in one."
  ([] (get-tools (into built-in-sources (tool-sources/sources))))
  ([sources]
   (first
    (reduce (fn [[tools seen :as acc] t]
              (let [n (tool/tool-name t)]
                (if (contains? seen n)
                  acc
                  [(conj tools t) (conj seen n)])))
            [[] #{}]
            (mapcat #(%) sources)))))

(defn- judged-here?
  "True when this head must judge, queue and piggyback a call to `name`
   itself: a native tool, or one from a source registered as :guarded?.
   Neither reaches hive-mcp's dispatch gate."
  [name]
  (or (contains? native-tool-names name)
      (and (not (some #(= name (tool/tool-name %)) (mapcat #(%) built-in-sources)))
           (boolean (some #(= name (tool/tool-name %))
                          (mapcat #(%) (tool-sources/guarded-sources)))))))

(defn find-tool [name]
  (first (filter #(= name (tool/tool-name %)) (get-tools))))

(def ^:dynamic *tool-ceiling-ms*
  "Hard ceiling on a single tool call. `BB_MCP_TOOL_TIMEOUT_MS` overrides it."
  (or (some-> (System/getenv "BB_MCP_TOOL_TIMEOUT_MS") parse-long) 900000))

(defn- invoke-safely
  "Enrich `arguments`, invoke tool `t`, folding any thrown exception into
  {:result :error?}.

  A call that outlives `*tool-ceiling-ms*` is ABANDONED rather than waited on:
  each call holds one of run-server's bounded workers (and, on a runtime with
  no pool, the read loop itself), so a tool that never returns would hold it
  forever. The abandoned work carries on in its own thread; only this
  server's attention is reclaimed."
  [t arguments & [session-token]]
  (let [work (future
               (try
                 (tool/invoke t (inject-agent-context arguments session-token))
                 (catch Exception e {:result (str "Error: " (ex-message e)) :error? true})))
        outcome (deref work *tool-ceiling-ms* ::ceiling)]
    (if (= ::ceiling outcome)
      {:result (str "Error: the tool did not return within " *tool-ceiling-ms*
                    "ms and was abandoned so the server stays responsive. "
                    "It may still be running; check for side effects before retrying.")
       :error? true}
      outcome)))

(def ^:dynamic *drain-fn*
  "(fn [tool-name args] -> text) giving the piggyback blocks a native tool's
   response carries. Rebound by tests; `BB_MCP_NATIVE_PIGGYBACK=0` turns it
   off."
  (if (= "0" (System/getenv "BB_MCP_NATIVE_PIGGYBACK"))
    (constantly "")
    piggyback/drain))

(defn- judged-invoke
  "The guard's verdict applied to one native call."
  [t name arguments & [session-token]]
  (let [decision (guard/decide name (inject-agent-context arguments session-token))]
    (cond
      (guard/denied? decision)
      {:result (guard/refusal-text name decision) :error? true}

      (guard/warned? decision)
      (let [{:keys [result error?]} (invoke-safely t arguments session-token)]
        {:result (str result "\n\n" (guard/warning-text decision))
         :error? error?})

      :else (invoke-safely t arguments session-token))))

(defn- async-invoke
  "The guard's verdict applied to one native call, then the call QUEUED.

   The guard runs first, on the caller's thread, so a denied call is refused
   in-band and never started; it judges the call as made, `async: true` put
   back (the tool never sees it). An allowed call returns its ack at once."
  [t name arguments & [session-token]]
  (let [context (inject-agent-context (assoc arguments :async true) session-token)
        decision (guard/decide name context)]
    (if (guard/denied? decision)
      {:result (guard/refusal-text name decision) :error? true}
      {:result (cond-> (async/submit! (:_caller_id context) name
                                     #(invoke-safely t arguments session-token))
                 (guard/warned? decision) (str "\n\n" (guard/warning-text decision)))
       :error? false})))

(defn- guarded-invoke
  "Invoke `t`, gated and piggybacked when this head serves the tool itself.

   A forwarded tool is judged by hive-mcp's own dispatch gate and gets its
   piggyback blocks from hive-mcp's middleware; doing either here as well
   would double-count it. Only the native tools, which reach neither, are
   judged and drained here. The same holds for `async`: hive-mcp queues a
   forwarded call itself, so only a native call is queued here.

     :deny: short-circuits; the tool never runs.
     :warn: the tool runs and the advisory is appended.
     else:  proceeds, gap or not.

   Blocks are appended on every outcome, a refusal included, as hive-mcp does."
  [t name arguments & [session-token]]
  (if-not (judged-here? name)
    (invoke-safely t arguments session-token)
    (let [background? (async/requested? arguments)
          arguments   (async/strip arguments)
          outcome     (if background?
                        (async-invoke t name arguments session-token)
                        (judged-invoke t name arguments session-token))]
      (update outcome :result
              #(piggyback/append (str %) (*drain-fn* name (inject-agent-context arguments session-token)))))))

(defn- call-tool
  "Resolve, invoke, log, and build the tools/call response for `name`.
   A tool whose outcome carries :structured (a structured value beside its
   text :result) has it sent as structuredContent where the revision has it.
   `opts`: :revision shapes the result (default `proto/protocol-version`);
   :session-token is the token the call is made as (default this process's
   `instance-id`; see `call-session-token`)."
  ([id name arguments] (call-tool id name arguments {}))
  ([id name arguments {:keys [revision session-token]
                       :or {revision proto/protocol-version
                            session-token instance-id}}]
   (let [t0 (System/currentTimeMillis)
         caller (caller-id (get-agent-id) session-token)]
     (if-let [t (find-tool name)]
       (let [{:keys [result error? structured]} (guarded-invoke t name arguments session-token)
             result (piggyback/append (str result) (async/drain! caller))
             response (proto/tool-call-response id result error? revision structured)]
         (log-tool-call name arguments response (- (System/currentTimeMillis) t0) caller)
         response)
       (proto/json-rpc-error id :jsonrpc/method-not-found (str "Unknown tool: " name))))))

;; Protocol revision: agreed by initialize, carried through the session

(defn- agreed-revision
  "The revision an initialize request with `params` agrees: the one the client
   asked for when this server answers it, else the server's newest; an error
   value when none can be agreed. A request naming none is taken to ask for
   `proto/protocol-version`."
  [params]
  (revisions/negotiate proto/supported-revisions :initialize
                       (or (:protocolVersion params) proto/protocol-version)))

(defn- next-revision
  "The session revision after `msg`: the one an initialize agrees, else
   `current`. A negotiation that fails leaves `current` in force."
  [current msg]
  (let [agreed (when (= "initialize" (:method msg))
                 (agreed-revision (:params msg)))]
    (if (or (nil? agreed) (errors/error? agreed)) current agreed)))

(defn- session-revision
  "The revision `msg`'s session agreed, or `proto/protocol-version` for a
   message handled outside a session (a direct call, as tests make)."
  [msg]
  (or (:session/revision msg) proto/protocol-version))

(defn- session-capabilities
  "What a session advertises beyond `proto/base-capabilities`: what its
   receptor adds (`capabilities`), and tools.listChanged once an extension
   has registered a tool source, since that list can change while the
   session runs. With none registered the list is fixed and nothing is
   added."
  [capabilities]
  (cond-> (or capabilities {})
    (tool-sources/registered?) (assoc-in [:tools :listChanged] true)))

;; Message handlers
(defmulti handle-method :method)

(defmethod handle-method "initialize"
  [{:keys [id params] :session/keys [capabilities]}]
  (let [negotiated (agreed-revision params)]
    (if (errors/error? negotiated)
      (errors/->jsonrpc id negotiated)
      (proto/initialize-response id (session-capabilities capabilities)
                                 (route-map/from-env (->> (get-tools) (remove tool/deprecated?) (map tool/tool-spec)))
                                 negotiated))))

(defmethod handle-method "initialized" [_]
  nil) ;; Notification, no response

(defmethod handle-method "tools/list" [{:keys [id] :as msg}]
  (proto/tools-list-response
   id
   (always-load/marked (->> (get-tools) (remove tool/deprecated?) (map tool/tool-spec)))
   (session-revision msg)))

(defmethod handle-method "tools/call" [{:keys [id params] :as msg}]
  ;; The envelope (`params._meta`) is read here and nowhere else: identity
  ;; never comes from `:arguments`, which the model writes.
  (call-tool id (:name params) (:arguments params)
             {:revision (session-revision msg)
              :session-token (call-session-token (:_meta params))}))

(defmethod handle-method "ping" [{:keys [id]}]
  (proto/ping-response id))

(defmethod handle-method "server/discover"
  [{:keys [id] :session/keys [capabilities]}]
  ;; 2026-07-28's stand-in for initialize: the same capabilities and the same
  ;; tool route map, with the revisions this server answers.
  (proto/discover-response id (session-capabilities capabilities)
                           (route-map/from-env (->> (get-tools) (remove tool/deprecated?) (map tool/tool-spec)))))

(defn- granted-subscription
  "The part of a subscriptions/listen filter `requested` this server will
   send: toolsListChanged, and only when it was asked for and an extension
   has registered a tool source (else the tool list is fixed). Prompts and
   resources never change here, so they are never granted. Pure but for the
   registry read."
  [requested]
  (if (and (tool-sources/registered?)
           (true? (proto/meta-value requested "toolsListChanged")))
    {:toolsListChanged true}
    {}))

(defmethod handle-method "subscriptions/listen" [{:keys [id params]}]
  ;; 2026-07-28 delivers list_changed on a subscription a client opens with
  ;; this request. The acknowledgement names what is granted (see
  ;; `granted-subscription`; often nothing) and the subscription stays open
  ;; until input ends: `run-server` records it from the acknowledgement it
  ;; sent and writes later changes to it. Its result is only ever sent when
  ;; a server closes a subscription, which this one never does.
  (when (some? id)
    (proto/subscription-acknowledged id (granted-subscription (:notifications params)))))

(defmethod handle-method "resources/list" [{:keys [id] :as msg}]
  (try
    (proto/resources-list-response id (resources/list-resources resources/*source*)
                                   (session-revision msg))
    (catch Exception e
      (proto/json-rpc-error id :jsonrpc/internal-error (str "Resource source unavailable: " (ex-message e))))))

(defn- skills-answer
  "The response to a skills/ request: `(answer skills params)` over the
   entries the skill source lists, its {:error {:code :message :data}} as a
   JSON-RPC error, and a source that cannot list (an error value from
   propolis.skills.ports/list-skills) as -32603. The results carry the
   2026-07-28 fields (resultType, ttlMs, cacheScope) in every revision: the
   extension is specified against that revision and its schema requires
   them."
  [id params answer]
  (let [listed (skill-ports/list-skills (skills/source))]
    (if (errors/error? listed)
      (proto/json-rpc-error id :jsonrpc/internal-error (:message listed))
      (let [result (answer listed (or params {}))]
        (if-let [{:keys [code message data]} (:error result)]
          (proto/json-rpc-error id code message data)
          (proto/json-rpc-response id result))))))

(defmethod handle-method "skills/list" [{:keys [id params]}]
  (skills-answer id params skills/list-result))

(defmethod handle-method "skills/get" [{:keys [id params]}]
  (skills-answer id params skills/get-result))

(defn- read-skill-file
  "The resources/read response for skill:// `uri`, read through the skill
   source: the content, -32602 for a file the source does not list
   (SEP-2640, whatever the session's revision), -32603 for one it cannot
   read or that changed since it was listed."
  [id uri revision]
  (let [content (skill-ports/read-skill-file (skills/source) uri)]
    (cond
      (errors/error? content)
      (proto/json-rpc-error id :jsonrpc/internal-error (str "Resource read failed: " (:message content)))
      (nil? content)
      (proto/json-rpc-error id :jsonrpc/invalid-params (str "No skill file is served at " uri) {:uri uri})
      :else (proto/resources-read-response id content revision))))

(defmethod handle-method "resources/read" [{:keys [id params] :as msg}]
  (let [uri (:uri params)
        revision (session-revision msg)]
    (cond
      (not (and (string? uri) (not (str/blank? uri))))
      (proto/json-rpc-error id :jsonrpc/invalid-params "Resource URI must be a non-blank string")
      (skills/skill-uri? uri) (read-skill-file id uri revision)
      :else
      (try
        (if-let [content (resources/read-resource resources/*source* uri)]
          (proto/resources-read-response id content revision)
          (errors/->jsonrpc id (assoc (results/resource-not-found revision uri)
                                      :message (str "Resource not found: " uri))))
        (catch Exception e
          (proto/json-rpc-error id :jsonrpc/internal-error (str "Resource read failed: " (ex-message e))))))))

(defmethod handle-method "prompts/list" [{:keys [id] :as msg}]
  (proto/prompts-list-response id (prompts/descriptors) (session-revision msg)))

(defmethod handle-method "prompts/get" [{:keys [id params] :as msg}]
  (let [rendered (prompts/render (:name params) (:arguments params))]
    (if (:error rendered)
      (proto/json-rpc-error id :jsonrpc/invalid-params (:message rendered) (:data rendered))
      (proto/prompt-get-response id rendered (session-revision msg)))))

(defn- method-not-found [id method]
  (when (some? id)
    (proto/json-rpc-error id :jsonrpc/method-not-found (str "Method not found: " method))))

(defmethod handle-method :default [{:keys [id method]}]
  (method-not-found id method)) ;; nil for an unknown notification: ignored

;; 2026-07-28: no handshake, each request names its own revision

(defn- request-revision
  "The revision `msg` itself asks to be answered in, for a 2026-07-28
   request: one naming a protocol version in its `params._meta`. nil for a
   request that names none (a handshake-era one, answered in the session's
   revision); an error value (-32022, naming the revisions served) for a
   version this server does not answer that way. A handshake revision named
   here is refused too: those are agreed by initialize."
  [msg]
  (when-let [requested (proto/meta-value (get-in msg [:params :_meta])
                                         proto/protocol-version-key)]
    (revisions/negotiate proto/supported-revisions :meta requested)))

(defn handle-request
  "Answer `msg` in the revision it belongs to: its own when it names one in
   `params._meta` (2026-07-28, see `request-revision`), else its session's.
   A request naming a revision this server does not answer gets the
   unsupported-version error; a notification that does is dropped, since a
   notification is never answered."
  [{:keys [id method] :as msg}]
  (let [agreed (request-revision msg)]
    (cond
      (nil? agreed) (handle-method msg)
      (errors/error? agreed) (when (some? id) (errors/->jsonrpc id agreed))
      ;; propolis: initialize and ping in 2026-07-28; never an extension
      ;; method (skills/*), which is agreed per capability.
      (methods/dropped-in? agreed method) (method-not-found id method)
      :else (handle-method (assoc msg :session/revision agreed)))))

;; Main loop

(defn- env-receptor
  "The receptor for the session `init-request` opens, from that request and
   this process's environment and caller id (channels are opt-in: see
   receptor/select).

   The caller id here is the PROCESS's, never a client thread's (see
   `call-session-token`), and that is deliberate. A receptor belongs to a
   session, opened once by initialize, and writes channel events to its one
   transport; a channel event has no field naming a thread, so one receptor
   cannot deliver to several threads behind one process, and a thread id is
   not known at initialize anyway. The clients that stamp threads (Codex)
   do not declare channels, and the one that declares channels (Claude Code)
   is one session per process and never uses the stamp. A client that did
   both would get channel events for lings parented to the process id only;
   lings its threads spawn still reach it through piggyback blocks, which
   are keyed per call."
  [init-request]
  (receptor/select (into {} (System/getenv)) init-request
                   (caller-id (get-agent-id) instance-id)))

(defn- in-session
  "`msg` as the session with receptor `r` and agreed `revision` sees it:
   carrying the capabilities the receptor adds and the protocol revision, for
   the methods whose answer depends on the session."
  [r revision msg]
  (assoc msg
         :session/capabilities (receptor/capabilities r)
         :session/revision revision))

(defn- open-session
  "The receptor for a new session opened by `init-request`. The previous
   session's receptor `r` is disarmed FIRST, so a repeated initialize never
   leaves two pollers running."
  [r select-receptor init-request]
  (receptor/disarm! r)
  (select-receptor init-request))

(defn- answer-safely
  "Answer a request; exceptions become a JSON-RPC internal error."
  [msg]
  (try
    (handle-request msg)
    (catch Throwable t
      (binding [*out* *err*]
        (println (str "bb-mcp: " (:method msg) " failed: "
                      (.getName (class t)) ": " (ex-message t))))
      (when (some? (:id msg))
        (proto/json-rpc-error (:id msg) :jsonrpc/internal-error
                              (str "Internal error: " (.getName (class t))
                                   (when-let [m (ex-message t)] (str ": " m))))))))

(defn- batch-answer
  "What a JSON-RPC batch `msgs` is answered with: the responses to its
   requests, in order, as one batch; nil when it held only notifications (a
   batch of those is not answered); one invalid-request error for an empty
   batch or an entry that is not a message. `in-session` puts the session on
   each entry. A batch is answered inline and whole, as 2025-03-26 defines
   it, so its calls do not run on the worker pool; an initialize inside one
   is answered but does not open a session (that revision forbids it there)."
  [in-session msgs]
  (if (and (seq msgs) (every? map? msgs))
    (not-empty (into [] (keep #(answer-safely (in-session %))) msgs))
    (proto/json-rpc-error nil :jsonrpc/invalid-request
                          "A batch must be a non-empty array of JSON-RPC messages")))

(def ^:private default-workers
  "Concurrent `tools/call` workers. `BB_MCP_WORKERS` overrides it; 0 runs
   every call inline on the read loop."
  (or (some-> (System/getenv "BB_MCP_WORKERS") parse-long) 16))

(def ^:private default-drain-ms
  "How long input's end waits for in-flight calls to answer.
   `BB_MCP_DRAIN_MS` overrides it."
  (or (some-> (System/getenv "BB_MCP_DRAIN_MS") parse-long) 30000))

(defn- call-failed
  "The response for a `tools/call` whose worker threw past `call-tool`."
  [id ^Throwable e]
  (proto/json-rpc-error id :jsonrpc/internal-error
                        (str "Internal error: "
                             (or (ex-message e) (.getName (class e))))))

(defn- concurrent-call?
  "True for a message answered from a worker rather than inline: a
   `tools/call` REQUEST (it has an id). Everything else, the handshake,
   `tools/list`, resources and every notification, stays inline and ordered."
  [msg]
  (and (= "tools/call" (:method msg)) (contains? msg :id)))

(defn- cancelled-id
  "The request id a `notifications/cancelled` names, or nil."
  [msg]
  (when (= "notifications/cancelled" (:method msg))
    (get-in msg [:params :requestId])))

;; Who hears that the tool list changed

(def ^:private nobody-listening
  "A connection no client has yet asked to be told on."
  {:handshake? false :subscriptions #{}})

(defn- listening-after
  "Who hears a tool-list change once `response` has been sent, given who
   did (`listening`). Pure. Read from what was SENT, so a client is told
   only what it was promised:
   - an initialize result advertising tools.listChanged makes the handshake
     session a listener (a later one without it stops that);
   - a subscription acknowledgement granting toolsListChanged adds that
     subscription (2026-07-28)."
  [listening response]
  (cond
    (some? (get-in response [:result :protocolVersion]))
    (assoc listening :handshake?
           (true? (get-in response [:result :capabilities :tools :listChanged])))

    (and (= proto/subscription-acknowledged-method (:method response))
         (true? (get-in response [:params :notifications :toolsListChanged])))
    (update listening :subscriptions conj
            (get-in response [:params :_meta proto/subscription-id-key]))

    :else listening))

(defn- listening-without
  "`listening` once the request `id` was cancelled: a 2026-07-28 client
   closes a subscription by cancelling its subscriptions/listen request, and
   is told nothing on it afterwards. Any other id changes nothing. Pure."
  [listening id]
  (update listening :subscriptions disj id))

(defn- list-changed-notifications
  "The notifications a tool-list change sends to `listening`: one bare for
   the handshake session, one per granted subscription. Pure."
  [{:keys [handshake? subscriptions]}]
  (into (if handshake? [(proto/tools-list-changed)] [])
        (map proto/tools-list-changed)
        (sort subscriptions)))

(defn run-server
  "Read, dispatch, and write MCP messages over `transport` until input ends.

   The loop only READS in order. Each `tools/call` runs on its own worker
   from a bounded pool (`:workers`, default 16) and is answered from there,
   so one slow tool no longer holds every later call behind it; responses
   carry their request id, so out-of-order answers are valid JSON-RPC. The
   handshake, `tools/list`, resources and notifications are handled inline,
   in arrival order. A `notifications/cancelled` suppresses the named call's
   response and interrupts its worker. When input ends, in-flight calls get
   `:drain-ms` (default 30 s) to answer; the rest are abandoned unanswered.
   `:workers 0`, or a runtime that cannot make threads, runs every call
   inline, as before.

   The session's protocol revision is agreed by `initialize` (the one the
   client asked for when `proto/supported-revisions` lists it, else the
   newest listed) and rides on every later message as `:session/revision`,
   so each result is shaped for it. Before any initialize it is
   `proto/protocol-version`. A 2026-07-28 request has no handshake: it names
   its revision itself and is answered in it, whatever the session agreed
   (see `handle-request`), so one connection serves both eras. A JSON-RPC
   batch (2025-03-26) is answered inline as one batch (see `batch-answer`).

   When a tool source is registered or removed, or says its list changed
   (`bb-mcp.tool-sources`), the client is told, where it was promised: the
   handshake session that was advertised tools.listChanged, and each
   2026-07-28 subscription granted toolsListChanged (`listening-after`),
   until the client cancels that subscription (`listening-without`).

   The session's Receptor is chosen when `initialize` arrives (via
   `:select-receptor`, a fn of the initialize request; default: from that
   request and the environment) after disarming the one before, and armed on
   the first message AFTER it, i.e. once the handshake is done, so no channel
   event can precede the initialize result. It is disarmed when input ends.
   Every write, response or notification, goes through one serialised
   transport: one lock per whole message, never interleaved. A request
   handled inline whose handling throws is answered with an error (see
   `answer-safely`), and a worker call that throws with `call-failed`;
   either way the loop reads the next message."
  ([] (run-server (proto/stdio-transport)))
  ([transport] (run-server transport {}))
  ([transport {:keys [select-receptor workers drain-ms]
               :or {select-receptor env-receptor
                    workers default-workers
                    drain-ms default-drain-ms}}]
   (let [t    (proto/serialized transport)
         p    (when (pos? workers) (inflight/pool workers))
         send #(proto/write-msg t %)
         listening (atom nobody-listening)
         listener (tool-sources/on-change!
                   (Object.)
                   #(run! send (list-changed-notifications @listening)))]
     (loop [r (receptor/null-receptor)
            revision proto/protocol-version]
       (if-let [msg (proto/read-msg t)]
         (let [initialize? (= "initialize" (:method msg))
               r (if initialize? (open-session r select-receptor msg) r)
               revision (next-revision revision msg)
               msg' (if (map? msg) (in-session r revision msg) msg)]
           (cond
             (sequential? msg)
             (when-let [answer (batch-answer #(in-session r revision %) msg)]
               (send answer))

             (and p (concurrent-call? msg))
             (inflight/submit! p (:id msg)
                               #(handle-request msg')
                               #(call-failed (:id msg) %)
                               send)

             (some? (cancelled-id msg))
             (do (swap! listening listening-without (cancelled-id msg))
                 (when p (inflight/cancel! p (cancelled-id msg))))

             :else
             (when-let [response (answer-safely msg')]
               (send response)
               (swap! listening listening-after response)))
           (when-not initialize? (receptor/arm! r t))
           (recur r revision))
         (do
           (tool-sources/off-change! listener)
           (when p
             (let [{:keys [abandoned]} (inflight/drain! p drain-ms)]
               (when (seq abandoned)
                 (binding [*out* *err*]
                   (println (str "bb-mcp: input ended; abandoned " (count abandoned)
                                 " call(s) still running after " drain-ms "ms: "
                                 (pr-str abandoned)))))))
           (receptor/disarm! r)))))))

(defn- warn-unless-nrepl-reachable!
  "Print a startup hint to stderr when no nREPL answers on the hive-mcp
  host's port, `nrepl/hive-port`, the one forwarded tools and bash dial.
  The hive-mcp JVM is started by its own launcher, never by this process."
  []
  (let [port (nrepl/hive-port)]
    (when-not (try
                (hp/close! (hp/open {:port port :timeout-ms 1000}))
                true
                (catch Exception _ false))
      (binding [*out* *err*]
        (println (str "bb-mcp: no hive-mcp nREPL on port " port
                      " — start it with the `hive-mcp` launcher."
                      " Until then only native tools are available."))))))

(defn- warn-where-bash-runs!
  "State the executor when bash is NOT this process's own subprocess, so a
  command that lands in another process is a stated fact rather than a
  surprise in a stack trace. The port named is the one bash dials,
  `nrepl/hive-port`."
  []
  (when-not (local-bash)
    (binding [*out* *err*]
      (println (str "bb-mcp: no subprocess surface on this runtime ("
                    (hp/adapter-ns) ") — bash runs in the hive-mcp JVM, "
                    "over the nREPL socket on port " (nrepl/hive-port) ".")))))

(defn- start-release-notice!
  "Tell the user, on stderr, when a newer bb-mcp release exists.

  Everything, loading the namespaces included, happens on a daemon thread,
  so the MCP handshake never waits for it. It is resolved rather than
  required: it needs babashka.process, which a runtime without a subprocess
  surface (cljw) lacks. For that runtime start-bb-mcp.sh runs `bb-mcp notice`
  beside it and sets BB_MCP_RELEASE_NOTICE=launcher, so it is said once.
  BB_MCP_NO_UPDATE_CHECK=1 turns it off."
  []
  (when-not (System/getenv "BB_MCP_RELEASE_NOTICE")
    (try
      (doto (Thread. ^Runnable
                     (fn []
                       (try
                         ((requiring-resolve 'bb-mcp.update.io/notify!)
                          ((requiring-resolve 'bb-mcp.update.io/system))
                          ((requiring-resolve 'bb-mcp.setup/checkout-dir)))
                         ;; A release notice must never break the server.
                         (catch Exception _no-notice nil))))
        (.setDaemon true)
        (.start))
      ;; No threads on this runtime: no notice, the server runs as before.
      (catch Exception _no-threads nil))))

(defn -main [& _args]
  (warn-unless-nrepl-reachable!)
  (warn-where-bash-runs!)
  (start-release-notice!)
  (hive/init!)
  ;; Extensions register their tool sources before the first message is
  ;; read, so initialize already advertises what they add.
  (tool-sources/load-extensions!
   (System/getenv "BB_MCP_EXTENSIONS")
   #(binding [*out* *err*] (println (str "bb-mcp: " %))))
  (run-server)
  ;; Input has ended and the in-flight calls were drained (or abandoned).
  ;; Exit explicitly: an abandoned worker or a tool's own thread must not
  ;; keep this process alive after its client has gone (observed on cljw,
  ;; whose runtime may not end while threads it started are still live).
  (System/exit 0))

;; For REPL development
(comment
  (run-server))