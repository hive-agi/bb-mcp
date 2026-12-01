(ns bb-mcp.protocol
  "MCP JSON-RPC protocol implementation for babashka.
   Handles stdio communication with Claude."
  (:require [bb-mcp.host.port :as hp]
            [bb-mcp.wire.utf8 :as utf8]
            [clojure.string :as str]
            [propolis.core.jsonrpc :as jsonrpc]
            [propolis.core.errors :as errors]
            [propolis.mcp.revisions :as revisions]
            [propolis.mcp.results :as results]))

;; MCP protocol revisions
(def supported-revisions
  "The revisions this server answers, newest first: `revisions/negotiate`
   gives a client the one it asked for when it is listed here, else the first.
   All are handshake (legacy) revisions. 2025-03-26 is left out: it obliges a
   server to accept JSON-RPC batches, which `read-message` does not read.
   2026-07-28 is left out: it has no initialize handshake."
  ["2025-11-25" "2025-06-18" "2024-11-05"])

(def protocol-version
  "The revision of a session that named none: an initialize without a
   protocolVersion, or a request that arrives before any initialize."
  "2024-11-05")
(def server-name "bb-mcp")
(def server-version "0.1.0")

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
   :resources {:listChanged false}})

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
     (merge-with merge base-capabilities extra-capabilities)
     {:name server-name :version server-version}
     instructions))))

(defn tools-list-response
  "tools/list result. A spec with :always-load? true carries the client hint."
  ([id tools] (tools-list-response id tools protocol-version))
  ([id tools revision]
   (json-rpc-response
    id
    (results/list-tools-result
     revision
     (mapv (fn [{:keys [name description schema always-load?]}]
             (cond-> {:name name :description description :inputSchema schema}
               always-load? (assoc :_meta {"anthropic/alwaysLoad" true})))
           tools)))))

(defn tool-call-response
  ([id result is-error?] (tool-call-response id result is-error? protocol-version))
  ([id result is-error? revision]
   (json-rpc-response
    id
    (results/call-tool-result revision
                              [{:type "text" :text (str result)}]
                              {:error? is-error?}))))

(defn resources-list-response [id resources]
  (json-rpc-response id {:resources resources}))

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
  "Read a JSON-RPC message from stdin.
   Supports both newline-delimited JSON (Claude Code) and Content-Length format."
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

          ;; Try to parse as JSON directly (newline-delimited format)
          (str/starts-with? line "{")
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
  (read-msg  [t]     "Read the next message map, or nil at end of input.")
  (write-msg [t msg] "Write a message map."))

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
