(ns bb-mcp.prompts-test
  "MCP prompts (prompts/list, prompts/get) and the instructions preamble that
   points at them."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-mcp.core :as core]
            [bb-mcp.prompts :as prompts]
            [bb-mcp.protocol :as proto]
            [bb-mcp.sense.receptor :as receptor]
            [bb-mcp.tools.route-map :as route-map]
            [propolis.mcp.revisions :as revisions]))

(deftest the-three-prompts-are-offered
  (is (= ["hive-start" "hive-catchup" "hive-wrap"] (prompts/names)))
  (testing "each descriptor carries a name, a description and its arguments"
    (doseq [d (prompts/descriptors)]
      (is (string? (:name d)))
      (is (not (str/blank? (:description d))))
      (is (vector? (:arguments d)))
      (doseq [a (:arguments d)]
        (is (string? (:name a)))
        (is (string? (:description a)))
        (is (boolean? (:required a))))))
  (testing "a descriptor carries nothing of the rendering"
    (is (every? #(= #{:name :description :arguments} (set (keys %)))
                (prompts/descriptors)))))

(deftest prompts-list-is-answered-with-the-descriptors
  (with-redefs [core/get-tools (constantly [])]
    (let [result (:result (core/handle-method {:method "prompts/list" :id 1}))]
      (is (= (prompts/descriptors) (:prompts result)))
      (is (= 3 (count (:prompts result)))))))

(deftest prompts-get-renders-each-prompt
  (doseq [name (prompts/names)]
    (testing name
      (let [result (:result (core/handle-method {:method "prompts/get" :id 2
                                                 :params {:name name}}))]
        (is (string? (:description result)))
        (is (= 1 (count (:messages result))))
        (let [m (first (:messages result))]
          (is (= "user" (:role m)))
          (is (= "text" (get-in m [:content :type])))
          (is (not (str/blank? (get-in m [:content :text]))))
          (is (<= (count (get-in m [:content :text])) prompts/max-text-chars)
              "a prompt stays short and points at the skills"))
        (is (str/includes? (get-in result [:messages 0 :content :text]) "skill://")
            "every prompt names the skill for the longer form")))))

(deftest hive-start-names-the-way-in
  (let [text (get-in (core/handle-method {:method "prompts/get" :id 1
                                          :params {:name "hive-start"}})
                     [:result :messages 0 :content :text])]
    (is (str/includes? text "workflow catchup"))
    (is (str/includes? text "config doctor"))
    (is (str/includes? text "workflow wrap"))
    (is (str/includes? text "kanban"))
    (is (str/includes? text "memory")
        "the tour names the three verbs a session runs on")))

(deftest hive-catchup-takes-a-directory
  (testing "no argument: the tour names a placeholder repo"
    (is (str/includes?
         (get-in (core/handle-method {:method "prompts/get" :id 1
                                      :params {:name "hive-catchup"}})
                 [:result :messages 0 :content :text])
         "workflow catchup")))
  (testing "the directory argument reaches the text, string or keyword keyed"
    (doseq [args [{:directory "/tmp/repo"} {"directory" "/tmp/repo"}]]
      (testing (pr-str args)
        (is (str/includes?
             (get-in (core/handle-method {:method "prompts/get" :id 1
                                          :params {:name "hive-catchup" :arguments args}})
                     [:result :messages 0 :content :text])
             "directory=/tmp/repo")))))
  (testing "a blank directory is no directory"
    (is (str/includes?
         (get-in (core/handle-method {:method "prompts/get" :id 1
                                      :params {:name "hive-catchup"
                                               :arguments {:directory "  "}}})
                 [:result :messages 0 :content :text])
         "directory=<repo"))))

(deftest prompts-get-refuses-what-it-cannot-render
  (testing "an unknown prompt is an invalid-params error naming the known ones"
    (let [error (:error (core/handle-method {:method "prompts/get" :id 3
                                             :params {:name "nope"}}))]
      (is (= -32602 (:code error)))
      (is (str/includes? (:message error) "Unknown prompt: nope"))
      (is (= (prompts/names) (get-in error [:data :known])))))
  (testing "a missing name is invalid params too, not an internal error"
    (is (= -32602 (get-in (core/handle-method {:method "prompts/get" :id 4 :params {}})
                          [:error :code]))))
  (testing "a required argument that is absent is refused"
    (with-redefs [prompts/prompts
                  [{:name "needs-arg" :description "d"
                    :arguments [{:name "directory" :description "d" :required true}]
                    :messages (fn [{:keys [directory]}] (str directory))}]]
      (is (= :missing-argument (:error (prompts/render "needs-arg" nil))))
      (is (= :missing-argument (:error (prompts/render "needs-arg" {:directory "   "}))))
      (is (nil? (:error (prompts/render "needs-arg" {:directory "/tmp"}))))))
  (testing "no prompt in the shipped catalogue has a required argument"
    (is (every? (fn [prompt] (not-any? :required (:arguments prompt))) prompts/prompts))))

(deftest prompts-list-and-get-shape-for-every-served-revision
  (doseq [revision proto/supported-revisions]
    (testing revision
      (let [listed (:result (proto/prompts-list-response 1 (prompts/descriptors) revision))
            got    (:result (proto/prompt-get-response 2 (prompts/render "hive-start" nil) revision))
            modern? (= :modern (revisions/era revision))]
        (is (= (mapv :name (prompts/descriptors)) (mapv :name (:prompts listed))))
        (is (= ["user"] (mapv :role (:messages got))))
        (is (= (when modern? "complete") (:resultType listed)))
        (is (= (when modern? "complete") (:resultType got)))))))

(deftest a-modern-prompts-request-is-answered-in-its-revision
  (let [result (:result (core/handle-request
                         {:jsonrpc "2.0" :id 1 :method "prompts/list"
                          :params {:_meta {proto/protocol-version-key "2026-07-28"}}}))]
    (is (= "complete" (:resultType result)))
    (is (= 0 (:ttlMs result))))
  (is (nil? (:resultType (:result (core/handle-request
                                   {:jsonrpc "2.0" :id 1 :method "prompts/list"}))))
      "a handshake session gets no modern fields"))

(deftest a-session-advertises-the-prompts-capability
  (doseq [response [(core/handle-method {:method "initialize" :id 1
                                         :params {:protocolVersion "2025-11-25"}})
                    (core/handle-method {:method "server/discover" :id 1})]]
    (is (= {:listChanged false} (get-in response [:result :capabilities :prompts]))))
  (testing "the base capabilities still carry tools and resources"
    (is (= {:listChanged false} (:tools proto/base-capabilities)))
    (is (= {:listChanged false} (:resources proto/base-capabilities)))))

(deftest prompts-are-served-over-the-transport-in-order
  (let [inbox  (atom [{:jsonrpc "2.0" :id 1 :method "prompts/list"}
                      {:jsonrpc "2.0" :id 2 :method "prompts/get"
                       :params {:name "hive-wrap"}}])
        outbox (atom [])
        t      (reify proto/Transport
                 (read-msg [_]
                   (when (seq @inbox)
                     (let [m (first @inbox)] (swap! inbox rest) m)))
                 (write-msg [_ m] (swap! outbox conj m)))]
    (core/run-server t {:select-receptor (fn [_init] (receptor/null-receptor))})
    (is (= [1 2] (mapv :id @outbox)))
    (is (= 3 (count (get-in (first @outbox) [:result :prompts]))))
    (is (= "user" (get-in (second @outbox) [:result :messages 0 :role])))))

;; the instructions preamble points at the way in

(deftest instructions-open-with-the-preamble
  (let [text (route-map/instructions [{:name "cloak" :description "Sealing."}])]
    (is (str/starts-with? text route-map/preamble)
        "the instructions are the first text a new agent reads: they say how to begin")
    (is (str/includes? text "hive-start"))
    (is (str/includes? text "workflow catchup"))
    (is (str/includes? text "ToolSearch")
        "and that schemas may be deferred")
    (is (str/includes? text route-map/header) "the tool map follows the preamble")
    (is (str/includes? text "\n- cloak: Sealing."))
    (is (nil? (route-map/instructions [])) "no tools, no instructions")))

(deftest the-preamble-is-three-to-five-lines
  (let [lines (str/split-lines route-map/preamble)]
    (is (<= 3 (count lines) 5))
    (is (< (count route-map/preamble) 400) "it stays short before the tool map")))

(deftest the-instructions-reach-the-wire-with-the-preamble
  (with-redefs [core/get-tools (constantly [{:name "alkali" :description "Alkali tool."
                                             :schema {}}])
                route-map/from-env (fn [_] (route-map/instructions
                                            [{:name "alkali" :description "Alkali tool."}]))]
    (let [text (get-in (core/handle-method {:method "initialize" :id 1
                                            :params {:protocolVersion "2025-11-25"}})
                       [:result :instructions])]
      (is (str/starts-with? text route-map/preamble)))))

(deftest off-still-turns-the-instructions-off
  (is (not (route-map/enabled? "off")))
  (is (not (route-map/enabled? " OFF ")))
  (is (route-map/enabled? nil))
  (is (route-map/enabled? "on"))
  (testing "from-env turns them off when the environment says off"
    (with-redefs [route-map/env-value (constantly "off")]
      (is (nil? (route-map/from-env [{:name "x" :description "y"}]))
          "BB_MCP_INSTRUCTIONS=off sends no instructions field at all"))))
