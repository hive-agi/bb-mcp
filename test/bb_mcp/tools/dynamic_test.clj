(ns bb-mcp.tools.dynamic-test
  "Tests for dynamic tool loading from hive-mcp."
  (:require [clojure.test :refer :all]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [bb-mcp.protocol :as proto]
            [bb-mcp.stub-ns :as stub-ns]
            [bb-mcp.tools.hive :as hive]
            [bb-mcp.tools.hive.dynamic :as dynamic]
            [bb-mcp.tools.nrepl :as nrepl]))

;; =============================================================================
;; Unit Tests - Transform Functions (no hive-mcp required)
;; =============================================================================

(deftest transform-tool-test
  (testing "Transform hive-mcp spec to bb-mcp format"
    (let [hive-spec {:name "test_tool"
                     :description "A test tool"
                     :schema {:type "object"
                              :properties {:foo {:type "string"}}
                              :required ["foo"]}}
          result (#'dynamic/transform-tool hive-spec)]
      (is (map? result) "Result should be a map")
      (is (contains? result :spec) "Result should have :spec")
      (is (contains? result :handler) "Result should have :handler")
      (is (fn? (:handler result)) "Handler should be a function")
      (is (= "test_tool" (get-in result [:spec :name])))
      (is (= "A test tool" (get-in result [:spec :description])))
      (is (= {:type "object"
              :properties {:foo {:type "string"}}
              :required ["foo"]}
             (get-in result [:spec :schema]))))))

(deftest transform-tool-preserves-code-edit-params-test
  (let [spec {:name "code" :description "Code intelligence"
              :schema {:type "object" :required ["command"]
                       :properties {"command" {:type "string"}
                                    "scope" {:type "string"}
                                    "qn" {:type "string"}
                                    "new-body" {:type "string"}
                                    "unrelated" {:type "string"}}}
              :core-schema {:type "object" :required ["command"]
                            :properties {"command" {:type "string"}}}}
        result (#'dynamic/transform-tool spec)
        properties (get-in result [:spec :schema :properties])]
    (is (every? #(contains? properties %) ["command" "scope" "qn" "new-body"]))
    (is (not (contains? properties "unrelated")))))

(deftest transform-tool-missing-schema-test
  (testing "Transform handles missing schema"
    (let [hive-spec {:name "minimal_tool"
                     :description "Minimal tool"
                     :schema nil}
          result (#'dynamic/transform-tool hive-spec)]
      (is (= {:type "object" :properties {} :required []}
             (get-in result [:spec :schema]))
          "Missing schema should get default empty schema"))))

;; =============================================================================
;; Unit Tests - Cache Functions (no hive-mcp required)
;; =============================================================================

(deftest cache-lifecycle-test
  (testing "Cache lifecycle"
    ;; Start clean
    (dynamic/clear-cache!)
    (is (nil? (dynamic/get-tools)) "Cache should be nil initially")
    (is (false? (dynamic/tools-loaded?)) "tools-loaded? should be false")

    ;; After clearing, still nil
    (dynamic/clear-cache!)
    (is (nil? (dynamic/get-tools)) "Cache should still be nil after clear")))

;; =============================================================================
;; Unit Tests - Forwarding Handler (no hive-mcp required)
;; =============================================================================

(deftest make-forwarding-handler-test
  (testing "Forwarding handler is created correctly"
    (let [handler (#'dynamic/make-forwarding-handler "test_tool" {})]
      (is (fn? handler) "Should return a function"))))

(deftest tool-timeout-ms-grace-over-a-named-timeout
  (let [call #'dynamic/tool-timeout-ms
        grace (ns-resolve 'bb-mcp.tools.hive.dynamic 'read-grace-ms)]
    (testing "the grace is a named def with a docstring"
      (is (some? grace) "read-grace-ms exists")
      (is (string? (:doc (meta grace))) "it documents why")
      (is (number? (var-get grace)) "the grace is a number of ms")
      (is (pos? (var-get grace)) "the grace is positive"))
    (testing "a call that names timeout_ms reads past the handler's own wait"
      (is (= (+ 60000 (var-get grace)) (call "swarm" 60000)))
      (is (= (+ 100000 (var-get grace)) (call "ss" 100000)))
      (is (> (call "swarm" 60000) 60000)
          "the nREPL read outlives the handler's wait at timeout_ms"))
    (testing "no timeout_ms keeps the ten-minute default"
      (is (= 600000 (call "plain_tool" nil)))
      (is (= 600000 (call "delegate" nil)))
      (is (= 600000 (call "swarm_dispatch" nil))))))

;; =============================================================================
;; Structured results of forwarded tools (no hive-mcp required)
;; =============================================================================

(defn forwarded
  "Subject: what a forwarding handler returns for a host answer, beside the
   inputs that decide it."
  [parsed error? structured?]
  {:parsed parsed :error? error? :structured? structured?
   :returned (dynamic/forwarded-result parsed error? structured?)})

(defn- host-answer
  "The host form's answer for a handler that gave `text` and `structured`."
  [text structured]
  {:bb-mcp.forward/text text :bb-mcp.forward/structured structured})

(defn- forwarded-oracle
  "The rule written out: the text is always the result; a structured value
   crosses only for a tool that declares an output schema, on success."
  [parsed error? structured?]
  (let [both? (and (map? parsed) (contains? parsed :bb-mcp.forward/text))]
    (merge {:result (if both? (:bb-mcp.forward/text parsed) parsed) :error? error?}
           (when (and both? structured? (not error?))
             {:structured (:bb-mcp.forward/structured parsed)}))))

(def ^:private gen-host-answer
  (gen/one-of
   [gen/string-alphanumeric
    (gen/return "ok\n\n---HIVEMIND---\n[]\n---/HIVEMIND---")
    (gen/fmap (fn [[text n]] (host-answer text {:count n}))
              (gen/tuple gen/string-alphanumeric gen/nat))
    (gen/fmap (fn [n] {:count n}) gen/nat)]))

(deftrifecta forwarded-structured-result
  #'forwarded
  {:golden-path "test/golden/forwarded-result.edn"
   :apply? true
   :cases {:text-only ["done" false false]
           :text-only-for-a-schema-tool ["done" false true]
           :text-with-piggyback ["done\n\n---HIVEMIND---\n[]\n---/HIVEMIND---" false true]
           :structured-for-a-schema-tool [(host-answer "{\"count\":2}" {:count 2}) false true]
           :structured-without-a-schema [(host-answer "{\"count\":2}" {:count 2}) false false]
           :structured-on-a-failed-call [(host-answer "boom" {:count 2}) true true]
           :an-error-string ["nREPL connection failed: Read timed out" true true]
           :a-map-that-is-not-a-host-answer [{:count 2} false true]}
   :gen (gen/tuple gen-host-answer gen/boolean gen/boolean)
   :pred (fn [{:keys [parsed error? structured? returned]}]
           (= returned (forwarded-oracle parsed error? structured?)))
   :mutations [["structured-for-every-tool"
                (fn [parsed error? structured?]
                  (assoc (forwarded parsed error? true) :structured? structured?))]
               ["structured-on-a-failed-call"
                (fn [parsed error? structured?]
                  (assoc (forwarded parsed false structured?)
                         :error? error?
                         :returned (assoc (dynamic/forwarded-result parsed false structured?)
                                          :error? error?)))]
               ["the-structured-value-replaces-the-text"
                (fn [parsed error? structured?]
                  (update (forwarded parsed error? structured?) :returned
                          (fn [r] (cond-> r (contains? r :structured)
                                          (assoc :result (pr-str (:structured r)))))))]
               ["the-host-answer-map-leaks-as-text"
                (fn [parsed error? structured?]
                  {:parsed parsed :error? error? :structured? structured?
                   :returned {:result parsed :error? error?}})]]})

(def ^:private server-ns 'hive-mcp.server.core)

(defn- with-stub-hive
  "Run `f` against a stub hive-mcp server context whose tools are `handlers`
   ({name handler-fn}), with nREPL evaluation done in this process."
  [handlers f]
  (try
    (create-ns server-ns)
    (intern server-ns 'server-context-atom
            (atom {:tools (atom (into {} (map (fn [[n h]] [n {:handler h}])) handlers))}))
    (with-redefs [nrepl/eval-code (fn [{:keys [code]}]
                                    {:result (pr-str (load-string code)) :error? false})]
      (f))
    (finally (stub-ns/forget! server-ns))))

(def ^:private counted
  {:content [{:type "text" :text "{\"count\":2}"}
             {:type "text" :text "---HIVEMIND---\n[]\n---/HIVEMIND---"}]
   :structuredContent {:count 2}})

(defn- forwarded-tool [name output-schema]
  (#'dynamic/transform-tool
   (cond-> {:name name :description name
            :schema {:type "object" :properties {}}}
     output-schema (assoc :output-schema output-schema))))

(deftest a-forwarded-tool-returns-its-structured-value-end-to-end
  (let [schema {:type "object" :properties {:count {:type "integer"}}}
        text "{\"count\":2}\n\n---HIVEMIND---\n[]\n---/HIVEMIND---"]
    (with-stub-hive {"counted" (fn [_] counted)
                     "plain" (fn [_] counted)
                     "texty" (fn [_] {:content [{:type "text" :text "just text"}]})}
      (fn []
        (testing "a tool that declares an output schema passes the value on, text intact"
          (is (= {:result text :error? false :structured {:count 2}}
                 ((:handler (forwarded-tool "counted" schema)) {}))))
        (testing "a tool without one sends the text alone"
          (is (= {:result text :error? false}
                 ((:handler (forwarded-tool "plain" nil)) {}))))
        (testing "a handler that gave no structured value answers as before"
          (is (= {:result "just text" :error? false}
                 ((:handler (forwarded-tool "texty" schema)) {}))))
        (testing "the wire result carries both, and the piggyback stays in the text"
          (let [{:keys [result error? structured]} ((:handler (forwarded-tool "counted" schema)) {})
                wire (:result (proto/tool-call-response 1 result error? "2025-06-18" structured))]
            (is (= {:count 2} (:structuredContent wire)))
            (is (= text (get-in wire [:content 0 :text])))
            (is (nil? (:structuredContent
                       (:result (proto/tool-call-response 1 result error? "2024-11-05" structured))))
                "a revision without the field never sees it")))))))

;; =============================================================================
;; Integration Tests - Dynamic Loading (requires hive-mcp on port 7910)
;; =============================================================================

(defn hive-mcp-available?
  "Check if hive-mcp nREPL is available."
  []
  (try
    (dynamic/clear-cache!)
    (hive/init!)
    (dynamic/tools-loaded?)
    (catch Exception _ false)))

(deftest dynamic-loading-integration-test
  (when (hive-mcp-available?)
    (testing "Dynamic tool loading from hive-mcp"
      (let [tools (hive/get-tools)]
        (is (> (count tools) 10)
            "Should load tools from hive-mcp")

        (testing "All tools have required structure"
          (doseq [tool tools]
            (is (map? tool) "Tool must be a map")
            (is (contains? tool :spec) "Missing :spec")
            (is (contains? tool :handler) "Missing :handler")
            (is (fn? (:handler tool)) "Handler must be function")))

        (testing "All specs have required keys"
          (doseq [{:keys [spec]} tools]
            (is (string? (:name spec)) "Missing :name")
            (is (string? (:description spec)) "Missing :description")
            (is (map? (:schema spec)) "Missing :schema")))

        (testing "No duplicate tool names"
          (let [names (map #(get-in % [:spec :name]) tools)
                freq (frequencies names)
                dups (filter #(> (val %) 1) freq)]
            (is (empty? dups)
                (str "Duplicate tools: " (keys dups)))))))))

(deftest empty-tools-when-not-initialized-test
  (testing "get-tools returns empty when not initialized"
    (dynamic/clear-cache!)
    (is (= [] (hive/get-tools))
        "Should return empty vector when cache is nil")))
