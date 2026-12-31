(ns bb-mcp.protocol
  "MCP JSON-RPC protocol implementation for babashka.
   Handles stdio communication with Claude."
  (:require [bb-mcp.host.port :as hp]
            [bb-mcp.wire.utf8 :as utf8]
            [clojure.string :as str]
            [propolis.core.jsonrpc :as jsonrpc]
            [propolis.core.errors :as errors]
            [propolis.mcp.revisions :as revisions]
            [propolis.mcp.results :as results]
            [propolis.mcp.skills :as skills]))

;; MCP protocol revisions
(def supported-revisions
  "The revisions this server answers, newest first. Two eras share the list
   (see `revisions/era`):
   - handshake (legacy) revisions are agreed once, by `initialize`:
     `revisions/negotiate` gives a client the one it asked for when it is
     listed here, else the first legacy one;
   - 2026-07-28 (modern) has no handshake: a request names it in
     `params._meta` and is answered on its own, whatever the session agreed.
   2025-03-26 obliges a server to accept JSON-RPC batches; `read-message`
   reads one, and `bb-mcp.core/run-server` answers it."
  ["2026-07-28" "2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"])

(def protocol-version-key
  "The `params._meta` key a 2026-07-28 request carries its revision under."
  "io.modelcontextprotocol/protocolVersion")

(def server-info-key
  "The `_meta` key a server/discover result carries the server's info under."
  "io.modelcontextprotocol/serverInfo")

(def subscription-id-key
  "The `_meta` key that ties a message to a subscriptions/listen request."
  "io.modelcontextprotocol/subscriptionId")

(defn meta-value
  "The value under the string `key` in a request's `_meta`, whether the
   decoder kept its keys as strings or made them keywords; nil when absent or
   when `meta` is not a map. Pure."
  [meta key]
  (when (map? meta)
    (some (fn [[k v]]
            (when (= key (if (keyword? k) (subs (str k) 1) k)) v))
          meta)))

(def protocol-version
  "The revision of a session that named none: an initialize without a
   protocolVersion, or a request that arrives before any initialize."
  "2024-11-05")
(def server-name "bb-mcp")
(defn version-from
  "The server version: `launcher`, what start-bb-mcp.sh resolved from the
   release tags (BB_MCP_VERSION), else `version-file`, the text of the
   VERSION file, else \"unknown\". Blank counts as absent. Pure."
  [launcher version-file]
  (or (some-> launcher str str/trim not-empty)
      (some-> version-file str str/trim not-empty)
      "unknown"))

(defn- version-file-text
  "The text of ./VERSION, nil when it cannot be read."
  []
  (try (slurp "VERSION")
       (catch Exception _no-version-file nil)))

(def server-version
  "The version sent as serverInfo.version, read once at load."
  (version-from (System/getenv "BB_MCP_VERSION") (version-file-text)))

;; JSON-RPC helpers
(defn json-rpc-response [id result]
  (jsonrpc/result id result))

(defn json-rpc-error [id code-or-kind message & [data]]
  (let [tables (merge errors/jsonrpc-errors errors/mcp-errors)
        kind (if (keyword? code-or-kind)
               code-or-kind
               (some (fn [[error-kind entry]]
                       (when (= code-or-kind (:code entry)) error-kind))
                     tables))]
    (when-not kind
      (throw (ex-info "Unsupported JSON-RPC error code" {:code code-or-kind})))
    (let [error (cond-> (errors/error kind {:message message})
                  (some? data) (assoc :data data))]
      (errors/->jsonrpc id error))))

;; MCP message types
(def base-capabilities
  "What every bb-mcp session advertises."
  {:tools {:listChanged false}
   :resources {:listChanged false}
   :prompts {:listChanged false}})

(def served-capabilities
  "`base-capabilities` plus the MCP extensions this server implements:
   io.modelcontextprotocol/skills (SEP-2640, see `bb-mcp.skills`), which
   requires the resources capability declared beside it."
  (assoc base-capabilities :extensions (skills/capability)))

;; Every builder below takes the session's agreed `revision` last; without it
;; the result is shaped for `protocol-version`.

(defn initialize-response
  "The initialize result, answering `revision` as the agreed protocolVersion."
  ([id] (initialize-response id {}))
  ([id extra-capabilities] (initialize-response id extra-capabilities nil))
  ([id extra-capabilities instructions]
   (initialize-response id extra-capabilities instructions protocol-version))
  ([id extra-capabilities instructions revision]
   (json-rpc-response
    id
    (results/initialize-result
     revision
     (merge-with merge served-capabilities extra-capabilities)
     {:name server-name :version server-version}
     instructions))))

(defn discover-response
  "The server/discover result (2026-07-28): the revisions this server
   answers, its capabilities, and its instructions. It stands where the
   initialize result stands in a handshake revision."
  ([id] (discover-response id {} nil))
  ([id extra-capabilities instructions]
   (json-rpc-response
    id
    (assoc (results/discover-result
            supported-revisions
            (merge-with merge served-capabilities extra-capabilities)
            {:instructions instructions})
           :_meta {server-info-key {:name server-name :version server-version}}))))

(defn tool-definition
  "One tool spec as `revision`'s tools/list carries it. Pure.

   Every revision has name, description and inputSchema. A spec may also
   carry :title, :annotations (the ToolAnnotations hints) and :output-schema;
   each is sent only on a revision whose schema defines the field, so an
   older client never sees a key it does not know. A spec with :always-load?
   true carries the client hint."
  [revision {:keys [name description schema always-load? title annotations output-schema]}]
  (cond-> {:name name :description description :inputSchema schema}
    (and title (revisions/feature? revision :title)) (assoc :title title)
    (and annotations (revisions/feature? revision :tool-annotations)) (assoc :annotations annotations)
    (and output-schema (revisions/feature? revision :output-schema)) (assoc :outputSchema output-schema)
    always-load? (assoc :_meta {"anthropic/alwaysLoad" true})))

(defn tools-list-response
  "tools/list result: each spec shaped by `tool-definition`."
  ([id tools] (tools-list-response id tools protocol-version))
  ([id tools revision]
   (json-rpc-response
    id
    (results/list-tools-result revision (mapv #(tool-definition revision %) tools)))))

(defn tool-call-response
  "tools/call result: `result` as one text block. `structured`, when a tool
   gave a structured value, rides beside it as structuredContent on a
   revision that has the field (see `results/call-tool-result`); the text
   block stays, so a client that reads only text loses nothing."
  ([id result is-error?] (tool-call-response id result is-error? protocol-version))
  ([id result is-error? revision] (tool-call-response id result is-error? revision nil))
  ([id result is-error? revision structured]
   (json-rpc-response
    id
    (results/call-tool-result revision
                              [{:type "text" :text (str result)}]
                              {:error? is-error? :structured structured}))))

(defn- complete
  "A result `m` as `revision` carries it: 2026-07-28 marks every result
   complete, and nothing more (a prompt's messages are not a cacheable list)."
  [revision m]
  (cond-> m
    (= :modern (revisions/era revision))
    (assoc :resultType "complete")))

(defn- listed
  "A list result `m` as `revision` carries it: 2026-07-28 marks every result
   complete and every list cacheable; it is sent immediately stale (ttlMs 0)
   and private, since a list may differ by caller."
  [revision m]
  (cond-> (complete revision m)
    (= :modern (revisions/era revision))
    (assoc :ttlMs 0 :cacheScope "private")))

(defn resources-list-response
  ([id resources] (resources-list-response id resources protocol-version))
  ([id resources revision]
   (json-rpc-response id (listed revision {:resources resources}))))

(defn prompts-list-response
  "prompts/list result: the prompt descriptors this server offers, each
   shaped for `revision`."
  ([id] (prompts-list-response id [] protocol-version))
  ([id prompts] (prompts-list-response id prompts protocol-version))
  ([id prompts revision]
   (json-rpc-response id (listed revision {:prompts (vec prompts)}))))

(defn prompt-get-response
  "prompts/get result: the description and the messages a prompt renders to.

   GetPromptResult is a Result, not a CacheableResult (2026-07-28 schema.ts):
   it carries `resultType` there and no `ttlMs`/`cacheScope`."
  ([id result] (prompt-get-response id result protocol-version))
  ([id {:keys [description messages]} revision]
   (json-rpc-response
    id
    (complete revision
              (cond-> {:messages (vec messages)}
                description (assoc :description description))))))

(defn ping-response
  "The ping result: an empty object."
  [id]
  (json-rpc-response id {}))

(def subscription-acknowledged-method
  "notifications/subscriptions/acknowledged")

(defn tools-list-changed
  "The notification that the tool list changed: bare for a handshake
   session, or tied to the subscription `subscription-id` that asked for it
   (2026-07-28)."
  ([] {:jsonrpc "2.0" :method "notifications/tools/list_changed"})
  ([subscription-id]
   (assoc (tools-list-changed)
          :params {:_meta {subscription-id-key subscription-id}})))

(defn subscription-acknowledged
  "The notification that opens the subscription a subscriptions/listen
   request `id` asked for (2026-07-28). `granted` is the part of the
   requested filter this server will send."
  [id granted]
  {:jsonrpc "2.0"
   :method subscription-acknowledged-method
   :params {:notifications granted
            :_meta {subscription-id-key id}}})

(defn resources-read-response
  "MCP resources/read result, shaped by propolis' revision-aware builder."
  ([id content] (resources-read-response id content protocol-version))
  ([id content revision]
   (json-rpc-response id (results/read-resource-result revision [content]))))

;; Stdio communication
(defn read-body
  "Read a body of `n-bytes` UTF-8 bytes from *in*, a character reader:
   characters are taken until their UTF-8 size reaches `n-bytes`, so a
   multi-byte character counts as the bytes it occupies on the wire, as the
   Content-Length header means. Stops early at end of stream."
  [n-bytes]
  (let [sb (StringBuilder.)]
    (loop [left n-bytes]
      (if (pos? left)
        (let [c (.read *in*)]
          (if (neg? c)
            (str sb)
            (do (.append sb (char c))
                (recur (- left (utf8/char-bytes c))))))
        (str sb)))))

(defn read-message
  "Read a JSON-RPC message from stdin: a map, or a vector of maps for a
   batch. Supports both newline-delimited JSON (Claude Code) and
   Content-Length format."
  []
  (try
    (loop []
      (when-let [line (read-line)]
        (cond
          ;; Skip empty lines (between messages)
          (str/blank? line)
          (recur)

          ;; Found Content-Length header (HTTP-style format)
          (str/starts-with? line "Content-Length:")
          (let [content-length (parse-long (str/trim (subs line 16)))]
            ;; Read empty line after header
            (read-line)
            ;; Content-Length counts BYTES: read characters until their
            ;; UTF-8 size reaches it, so a multi-byte body is read whole
            ;; and the next message is not eaten.
            (hp/json-decode (read-body content-length)))

          ;; Try to parse as JSON directly (newline-delimited format). A line
          ;; opening with `[` is a JSON-RPC batch (2025-03-26): it decodes to
          ;; a vector of messages.
          (or (str/starts-with? line "{") (str/starts-with? line "["))
          (hp/json-decode line)

          ;; Unexpected line - skip it
          :else (recur))))
    (catch Exception _
      nil)))

(defn write-message
  "Write a JSON-RPC message to stdout as newline-delimited JSON.
   The line is encoded first and written in ONE print, so a message is never
   half-written when a writer is interrupted between encode and print."
  [msg]
  (let [line (str (hp/json-encode msg) "\n")]
    (print line)
    (flush)))

;; Transport — the effectful message boundary

(defprotocol Transport
  "Reads and writes JSON-RPC messages over a byte boundary."
  (read-msg  [t]     "Read the next message map (a vector of them for a batch), or nil at end of input.")
  (write-msg [t msg] "Write a message map, or a vector of them as one batch."))

(defrecord StdioTransport [out]
  Transport
  (read-msg  [_]     (read-message))
  (write-msg [_ msg] (binding [*out* out] (write-message msg))))

(defn stdio-transport
  "Build a StdioTransport over *in* and the CURRENT *out*. The writer is
   captured here so a write from another thread (the sense receptor) lands on
   the same stream as the server's responses."
  []
  (->StdioTransport *out*))

(defn serialized
  "`transport` with every write under one lock, so concurrent writers (the
   server loop answering requests, the receptor sending notifications) never
   interleave bytes: each message reaches the stream whole, one at a time.
   Reads pass through unlocked; only this server's loop reads."
  [transport]
  (let [lock (Object.)]
    (reify Transport
      (read-msg [_] (read-msg transport))
      (write-msg [_ msg] (locking lock (write-msg transport msg))))))
