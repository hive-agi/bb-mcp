(ns bb-mcp.core-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [bb-mcp.core :as core]
            [bb-mcp.tool :as tool]
            [bb-mcp.protocol :as proto]
            [bb-mcp.resources :as resources]
            [bb-mcp.sense.receptor :as receptor]
            [malli.core :as m]
            [propolis.mcp.schema :as mcp-schema]))

(def ^:private t1 (tool/native-tool {:name "t1"} (fn [_] {:result "1" :error? false})))
(def ^:private t2 (tool/native-tool {:name "t2"} (fn [_] {:result "2" :error? false})))

(deftest get-agent-id-prefers-generic-client-env
  (testing "Dirge can identify its bb-mcp session without pretending to be a Claude swarm slave"
    (with-redefs [core/getenv (fn [k]
                                (case k
                                  "BB_MCP_CLIENT_ID" "dirge"
                                  "CLAUDE_SWARM_SLAVE_ID" "claude-slave"
                                  nil))]
      (is (= "dirge" (#'core/get-agent-id))))))

;; ── caller credential: carried from HIVE_AGENT_CREDENTIAL, never from args ───

(deftest with-caller-credential-carries-the-credential
  (testing "a set credential is added unchanged"
    (is (= {:command "ls" :_caller_credential "opaque.cred-1"}
           (core/with-caller-credential {:command "ls"} "opaque.cred-1"))))
  (testing "a model-supplied credential is overwritten by the environment's"
    (is (= "opaque.cred-1"
           (:_caller_credential
            (core/with-caller-credential {:_caller_credential "forged"} "opaque.cred-1"))))))

(deftest with-caller-credential-absent-when-unset-or-blank
  (doseq [credential [nil "" "   "]]
    (testing (str "credential " (pr-str credential) " leaves the key absent")
      (is (= {:command "ls"}
             (core/with-caller-credential {:command "ls"} credential)))
      (testing "and drops a model-supplied one"
        (is (not (contains? (core/with-caller-credential
                              {:command "ls" :_caller_credential "forged"}
                              credential)
                            :_caller_credential)))))))

(deftest inject-agent-context-reads-the-credential-from-the-environment
  (let [env-with (fn [credential]
                   (fn [k] (when (= k "HIVE_AGENT_CREDENTIAL") credential)))]
    (testing "set: stamped beside _caller_id"
      (with-redefs [core/getenv (env-with "opaque.cred-1")]
        (let [out (#'core/inject-agent-context {:_caller_credential "forged"})]
          (is (= "opaque.cred-1" (:_caller_credential out)))
          (is (string? (:_caller_id out))))))
    (testing "unset: no key, the rest as before"
      (with-redefs [core/getenv (env-with nil)]
        (is (not (contains? (#'core/inject-agent-context {:_caller_credential "forged"})
                            :_caller_credential)))))))

(deftest inject-agent-context-overwrites-a-model-supplied-caller-id
  (testing "the stamped _caller_id wins over one the model put in args"
    (with-redefs [core/getenv (constantly nil)]
      (let [out (#'core/inject-agent-context {:_caller_id "coordinator:forged"})]
        (is (not= "coordinator:forged" (:_caller_id out)))
        (is (str/starts-with? (:_caller_id out) "coordinator:"))))))

;; ── toolsource: get-tools aggregates over an ordered source list ──────────────

(deftest get-tools-composition-test
  (testing "tools are aggregated across sources in order (native-first preserved)"
    (is (= [t1 t2]
           (core/get-tools [(constantly [t1]) (constantly [t2])])))))

(deftest get-tools-empty-source-test
  (testing "a source yielding no tools contributes nothing"
    (is (= [t1]
           (core/get-tools [(constantly []) (constantly [t1])])))))

;; ── handle-method: destratified tools/call (invoke-safely + call-tool) ────────

(deftest invoke-safely-test
  (testing "a well-behaved handler passes through unchanged"
    (is (= {:result "ok" :error? false}
           (#'core/invoke-safely
            (tool/native-tool {:name "x"} (fn [_] {:result "ok" :error? false}))
            {}))))
  (testing "a thrown exception folds into the {:result :error?} channel"
    (is (= {:result "Error: boom" :error? true}
           (#'core/invoke-safely
            (tool/native-tool {:name "x"} (fn [_] (throw (ex-info "boom" {}))))
            {})))))

(deftest invoke-safely-abandons-a-tool-that-never-returns
  (testing "the loop is single-threaded, so one stuck tool must not hold it"
    (let [t0 (System/currentTimeMillis)
          {:keys [result error?]}
          (binding [core/*tool-ceiling-ms* 250]
            (#'core/invoke-safely
             (tool/native-tool {:name "stuck"}
                               (fn [_] (Thread/sleep 30000) {:result "never" :error? false}))
             {}))
          elapsed (- (System/currentTimeMillis) t0)]
      (is (true? error?))
      (is (str/includes? result "abandoned"))
      (is (< elapsed 5000) "returned on the ceiling, not on the tool"))))

(deftest call-tool-happy-test
  (testing "resolve -> invoke -> build response for a found tool"
    (with-redefs [core/get-tools
                  (constantly [(tool/native-tool {:name "echo"}
                                                 (fn [a] {:result (:x a) :error? false}))])]
      (is (= {:jsonrpc "2.0"
              :id 7
              :result {:content [{:type "text" :text "1"}]}}
             (#'core/call-tool 7 "echo" {:x 1}))))))

(deftest call-tool-throwing-test
  (testing "a throwing handler yields an isError response starting with Error:"
    (with-redefs [core/get-tools
                  (constantly [(tool/native-tool {:name "boom"}
                                                 (fn [_] (throw (ex-info "boom" {}))))])]
      (let [resp (#'core/call-tool 5 "boom" {})]
        (is (true? (get-in resp [:result :isError])))
        (is (str/starts-with? (get-in resp [:result :content 0 :text]) "Error: "))))))

(deftest unknown-tool-test
  (testing "an unresolved tool uses the JSON-RPC method-not-found error table"
    (with-redefs [core/get-tools (constantly [])]
      (is (= (proto/json-rpc-error 9 :jsonrpc/method-not-found "Unknown tool: nope")
             (core/handle-method {:method "tools/call" :id 9 :params {:name "nope"}}))))))

(deftest dispatch-default-test
  (testing "known method dispatches; an id-less unknown notification is ignored"
    (is (= (proto/json-rpc-response 3 {:prompts []})
           (core/handle-method {:method "prompts/list" :id 3})))
    (is (nil? (core/handle-method {:method "whatever"})))))

;; ── transport: run-server drives an injected Transport (no stdio, no hive) ─────

(deftest run-server-loop-test
  (testing "read -> dispatch -> write loop over an in-memory transport, ignoring id-less notifications"
    (let [inbox  (atom [{:jsonrpc "2.0" :id 1 :method "initialize"}
                        {:jsonrpc "2.0" :id 2 :method "prompts/list"}
                        {:jsonrpc "2.0" :method "notifications/x"}])
          outbox (atom [])
          t      (reify proto/Transport
                   (read-msg [_]
                     (when (seq @inbox)
                       (let [m (first @inbox)] (swap! inbox rest) m)))
                   (write-msg [_ m] (swap! outbox conj m)))]
      (core/run-server t {:select-receptor (fn [_init] (receptor/null-receptor))})
      (let [[init prompts :as sent] @outbox]
        (is (= 2 (count sent)))
        (is (= (proto/initialize-response 1) (update init :result dissoc :instructions)))
        (is (string? (get-in init [:result :instructions])) "the tool route map rides on initialize")
        (is (= (proto/json-rpc-response 2 {:prompts []}) prompts))))))

(defn- run-messages
  "Drive run-server over `msgs` in memory; the responses it wrote."
  [msgs]
  (let [inbox  (atom msgs)
        outbox (atom [])
        t      (reify proto/Transport
                 (read-msg [_]
                   (when (seq @inbox)
                     (let [m (first @inbox)] (swap! inbox rest) m)))
                 (write-msg [_ m] (swap! outbox conj m)))]
    (core/run-server t {:select-receptor (fn [_init] (receptor/null-receptor))})
    @outbox))

(deftest run-server-survives-any-throwable-from-one-request
  (doseq [[label thrown] [["a real StackOverflowError"
                           (fn [] (letfn [(deep [n] (inc (deep n)))] (deep 0)))]
                          ["an AssertionError" #(assert false "broken invariant")]
                          ["an exception" #(throw (ex-info "boom" {}))]
                          ["a bare Throwable" #(throw (Throwable. "odd"))]]]
    (testing label
      (defmethod core/handle-method "test/explode" [_] (thrown))
      (try
        (let [out (run-messages [{:jsonrpc "2.0" :id 1 :method "test/explode"}
                                 {:jsonrpc "2.0" :method "test/explode"}
                                 {:jsonrpc "2.0" :id 2 :method "prompts/list"}])]
          (is (= 2 (count out)) "one error for the request, none for the notification")
          (is (= 1 (:id (first out))))
          (is (= -32603 (get-in (first out) [:error :code])))
          (is (= (proto/json-rpc-response 2 {:prompts []}) (second out))
              "the next request is still answered"))
        (finally (remove-method core/handle-method "test/explode"))))))

(deftest a-huge-resource-uri-is-answered-and-the-server-goes-on
  (let [huge (apply str "workflow://a" (repeat 50000 "/a"))
        out  (run-messages [{:jsonrpc "2.0" :id 1 :method "resources/read" :params {:uri huge}}
                            {:jsonrpc "2.0" :id 2 :method "prompts/list"}])]
    (is (= [1 2] (mapv :id out)))
    (is (= -32002 (get-in (first out) [:error :code])) "refused before the host, as not found")
    (is (= (proto/json-rpc-response 2 {:prompts []}) (second out)))))

(deftest stdio-transport-roundtrip-test
  (testing "StdioTransport reads a newline-delimited message and writes JSON + newline"
    (is (= {:method "initialized"}
           (with-in-str "{\"method\":\"initialized\"}\n"
             (proto/read-msg (proto/stdio-transport)))))
    (is (= "{\"a\":1}"
           (str/trim (with-out-str
                       (proto/write-msg (proto/stdio-transport) {:a 1})))))))

(deftest malformed-arguments-test
  (testing "an unknown tool with non-map arguments yields a clean -32601, no crash"
    (with-redefs [core/get-tools (constantly [])]
      (is (= (proto/json-rpc-error 1 -32601 "Unknown tool: nope")
             (core/handle-method {:method "tools/call" :id 1
                                  :params {:name "nope" :arguments "oops"}})))))
  (testing "a found tool with non-map arguments folds the assoc failure into an isError response"
    (with-redefs [core/get-tools
                  (constantly [(tool/native-tool {:name "echo"}
                                                 (fn [a] {:result (:x a) :error? false}))])]
      (is (true? (get-in (core/handle-method {:method "tools/call" :id 2
                                              :params {:name "echo" :arguments "oops"}})
                         [:result :isError]))))))

(deftest mcp-wire-results-conform-to-propolis-schemas
  (let [revision proto/protocol-version
        initialize (proto/initialize-response 1)
        tools-list (proto/tools-list-response 2 [{:name "echo"
                                                  :description "Echo input"
                                                  :schema {:type "object" :properties {}}}])
        tool-call (proto/tool-call-response 3 "hello" false)]
    (testing "initialize response result conforms"
      (is (m/validate (mcp-schema/schema-for :initialize-result revision)
                      (:result initialize))))
    (testing "tools/list response result conforms"
      (is (m/validate (mcp-schema/schema-for :list-tools-result revision)
                      (:result tools-list))))
    (testing "tools/call response result conforms"
      (is (m/validate (mcp-schema/schema-for :call-tool-result revision)
                      (:result tool-call))))))

(deftest protocol-error-values-use-propolis-errors
  (testing "the reserved method-not-found code is owned by propolis"
    (is (= {:jsonrpc "2.0" :id 9
            :error {:code -32601 :message "Unknown tool: nope"}}
           (proto/json-rpc-error 9 :jsonrpc/method-not-found "Unknown tool: nope"))))
  (testing "legacy resource-not-found preserves bb-mcp wire text"
    ;; An injected source that knows no resource: the default source asks a
    ;; live host, which a test run may not have.
    (let [response (binding [resources/*source*
                             (reify resources/ResourceSource
                               (list-resources [_] [])
                               (read-resource [_ _] nil))]
                     (core/handle-method {:method "resources/read" :id 4
                                          :params {:uri "workflow://missing"}}))]
      (is (= -32002 (get-in response [:error :code])))
      (is (= "Resource not found: workflow://missing" (get-in response [:error :message]))))))

;; protocol revision: agreed by initialize, carried through the session

(defn- initialize-with
  "An initialize request asking for protocol `version`."
  [version]
  {:jsonrpc "2.0" :id 1 :method "initialize" :params {:protocolVersion version}})

(defn- answered-version [request]
  (get-in (core/handle-method request) [:result :protocolVersion]))

(deftest initialize-answers-the-revision-the-client-asked-for
  (doseq [revision proto/supported-revisions]
    (testing revision
      (is (= revision (answered-version (initialize-with revision)))))))

(deftest initialize-answers-the-newest-revision-for-one-it-does-not-serve
  (doseq [requested ["2025-03-26" "2026-07-28" "1999-01-01"]]
    (testing requested
      (is (= (first proto/supported-revisions)
             (answered-version (initialize-with requested)))))))

(deftest initialize-without-a-version-answers-the-default
  (is (= proto/protocol-version
         (answered-version {:jsonrpc "2.0" :id 1 :method "initialize"}))))

(deftest supported-revisions-are-newest-first-and-all-handshake-revisions
  (is (= (reverse (sort proto/supported-revisions)) proto/supported-revisions))
  (is (some #{proto/protocol-version} proto/supported-revisions))
  (is (every? #(m/validate (mcp-schema/schema-for :initialize-result %)
                           (:result (proto/initialize-response 1 {} nil %)))
              proto/supported-revisions)))

(deftest the-agreed-revision-rides-on-every-later-message
  (defmethod core/handle-method "test/revision" [{:keys [id] :session/keys [revision]}]
    (proto/json-rpc-response id {:revision revision}))
  (try
    (let [out (run-messages [{:jsonrpc "2.0" :id 1 :method "test/revision"}
                             (assoc (initialize-with "2025-06-18") :id 2)
                             {:jsonrpc "2.0" :id 3 :method "test/revision"}])]
      (is (= [1 2 3] (mapv :id out)))
      (is (= proto/protocol-version (get-in (nth out 0) [:result :revision]))
          "before any initialize: the default")
      (is (= "2025-06-18" (get-in (nth out 1) [:result :protocolVersion])))
      (is (= "2025-06-18" (get-in (nth out 2) [:result :revision]))
          "after it: the agreed one"))
    (finally (remove-method core/handle-method "test/revision"))))

(deftest wire-results-conform-on-every-supported-revision
  (doseq [revision proto/supported-revisions]
    (testing revision
      (is (m/validate (mcp-schema/schema-for :list-tools-result revision)
                      (:result (proto/tools-list-response
                                2 [{:name "echo"
                                    :description "Echo input"
                                    :schema {:type "object" :properties {}}}]
                                revision))))
      (is (m/validate (mcp-schema/schema-for :call-tool-result revision)
                      (:result (proto/tool-call-response 3 "hello" false revision)))))))

;; client thread identity: the tools/call envelope names the calling thread

;; Two UUIDv7-shaped thread ids that SHARE their first eight hex digits, as
;; threads started within the same minute do.
(def ^:private thread-a "01a19a3b-7c4d-7e2f-9a10-1111aaaa0001")
(def ^:private thread-b "01a19a3b-9f8e-7a1b-8c2d-2222bbbb0002")

(deftest thread-token-is-the-last-eight-hex-of-a-thread-id
  (is (= "aaaa0001" (core/thread-token {:threadId thread-a})))
  (is (= "bbbb0002" (core/thread-token {"threadId" thread-b}))
      "a string key reads the same")
  (testing "two ids sharing their first eight hex stay distinct"
    (is (= (subs thread-a 0 8) (subs thread-b 0 8)))
    (is (not= (core/thread-token {:threadId thread-a})
              (core/thread-token {:threadId thread-b})))))

(deftest thread-token-refuses-anything-but-a-lowercase-uuid
  (doseq [meta [nil {} "not-a-map" [:threadId thread-a]
                {:threadId nil} {:threadId 42} {:threadId ""} {:threadId "   "}
                {:threadId "01a19a3b"}
                {:threadId (str thread-a " ")}
                {:threadId (str/upper-case thread-a)}
                {:threadId (str/replace thread-a "-" "")}
                {:thread_id thread-a} {:sessionId thread-a}]]
    (testing (pr-str meta)
      (is (nil? (core/thread-token meta))))))

(deftest thread-stamp-applies-only-over-the-pid-fallback
  (is (true? (core/thread-stamp-applies? "pid" "1904350")))
  (is (false? (core/thread-stamp-applies? "claude" "3f9a0c1e")))
  (is (false? (core/thread-stamp-applies? "env" "deadbeef")))
  (testing "with no launcher, an id in the environment is an explicit one"
    (is (false? (core/thread-stamp-applies? nil "deadbeef")))
    (is (true? (core/thread-stamp-applies? nil nil)))))

(defn- callers-seen
  "Caller IDs returned by a probe tool for requests on one MCP connection,
   in request order."
  [stamp? calls]
  (let [probe (tool/native-tool {:name "probe"}
                                (fn [args] {:result (:_caller_id args) :error? false}))
        requests (map-indexed
                  (fn [index extra]
                    {:jsonrpc "2.0" :id (inc index) :method "tools/call"
                     :params (merge {:name "probe" :arguments {}} extra)})
                  calls)]
    (with-redefs [core/get-tools (constantly [probe])
                  core/getenv (constantly nil)
                  core/thread-stamp? stamp?]
      (->> (run-messages (into [{:jsonrpc "2.0" :id 0 :method "initialize"}
                               {:jsonrpc "2.0" :method "notifications/initialized"}]
                              requests))
           (remove #(= 0 (:id %)))
           (sort-by :id)
           (mapv #(get-in % [:result :content 0 :text]))))))

(defn- caller-seen [stamp? extra]
  (first (callers-seen stamp? [extra])))

(deftest two-threads-behind-one-process-are-two-callers
  (let [a {:_meta {:threadId thread-a}}
        b {:_meta {:threadId thread-b}}
        process-caller (caller-seen true {})]
    (is (str/starts-with? process-caller "coordinator:"))
    (is (= ["coordinator:aaaa0001" "coordinator:bbbb0002" process-caller
            "coordinator:aaaa0001"]
           (callers-seen true [a b {} a])))))

(deftest a-call-without-a-usable-stamp-is-made-as-the-process
  (let [own (caller-seen true {})]
    (is (str/starts-with? own "coordinator:"))
    (doseq [extra [{:_meta {}}
                   {:_meta {:callId "call-1"}}
                   {:_meta {:threadId "not-a-uuid"}}
                   {:_meta "not-a-map"}]]
      (testing (pr-str extra)
        (is (= own (caller-seen true extra)))))))

(deftest an-explicit-or-claude-session-outranks-the-stamp
  (is (= (caller-seen false {})
         (caller-seen false {:_meta {:threadId thread-a}}))))

(deftest a-thread-id-in-the-arguments-is-never-identity
  (is (= (caller-seen true {})
         (caller-seen true {:arguments {:threadId thread-a
                                        :_meta {:threadId thread-a}
                                        :_caller_id "coordinator:forged"}}))))