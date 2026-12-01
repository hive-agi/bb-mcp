(ns bb-mcp.async-test
  "Native tools (bash, clojure_eval) queue on async:true instead of holding
   the agent loop, and their results ride out on a later call."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [bb-mcp.async :as async]
            [bb-mcp.core :as core]
            [bb-mcp.guard :as guard]
            [bb-mcp.tool :as tool]))

(use-fixtures :each
  (fn [test-fn]
    (binding [async/*mailbox* (async/mailbox)]
      (test-fn))))

(def ^:private caller-a "coordinator:aaaa0001")
(def ^:private caller-b "coordinator:bbbb0002")

(defn- await-idle [ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond
        (empty? (async/running-ids)) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/yield) (recur))))))

(defn- await-drain
  "Drain until a result arrives or the bound passes; a condition wait, not a
   fixed sleep."
  [ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [block (async/drain! caller-a)]
        (if (or (seq block) (> (System/currentTimeMillis) deadline))
          block
          (do (Thread/yield) (recur)))))))

(defn- block-results [block]
  (some-> block
      (str/split #"---TOOLRESULT---\n")
      second
      (str/split #"\n---/TOOLRESULT---")
      first
      edn/read-string
      :results))


(defn- delivery-scenario [project [finished running :as input]]
  (let [entries (mapv (fn [id caller]
                        {:task-id (str "task-" id) :caller-id caller :tool "bash"
                         :status :completed :result (str "result-" id)})
                      (range) finished)
        running (into {} (map-indexed vector running))]
    {:input input
     :report (project caller-a {:finished entries :running running})}))

(defn- project-delivery [input]
  (delivery-scenario async/delivery input))

(defn- matches-delivery-contract?
  [{[finished running] :input
    {:keys [results delivered] active :running} :report}]
  (let [task-ids (keep-indexed #(when (= caller-a %2) (str "task-" %1)) finished)]
    (and (= task-ids (map :task-id results))
         (= delivered (count task-ids))
         (= active (get (frequencies running) caller-a 0))
         (every? #(= #{:task-id :tool :status :result} (set (keys %))) results))))

(deftrifecta caller-delivery
  #'project-delivery
  {:golden-path "test/golden/async-delivery.edn"
   :cases {:empty [[] []]
           :interleaved [[caller-a caller-b caller-a] [caller-b caller-a caller-b]]
           :other-caller [[caller-b] [caller-b]]}
   :gen (let [owners (gen/vector (gen/elements [caller-a caller-b]) 0 12)]
          (gen/tuple owners owners))
   :pred matches-delivery-contract?
   :mutations [["drain-all-owners"
                (partial delivery-scenario
                         (fn [caller state]
                           (async/delivery caller
                                           (update state :finished
                                                   #(mapv (fn [entry] (assoc entry :caller-id caller)) %)))))]
               ["count-all-running"
                (partial delivery-scenario
                         (fn [caller state]
                           (assoc (async/delivery caller state) :running (count (:running state)))))]
               ["reverse-completion-order"
                (partial delivery-scenario
                         (fn [caller state]
                           (async/delivery caller (update state :finished rseq))))]]})

(deftest completed-tasks-stay-with-their-callers
  (async/submit! caller-a "bash" (fn [] {:result "A" :error? false}))
  (async/submit! caller-b "bash" (fn [] {:result "B" :error? false}))
  (is (await-idle 5000))
  (let [drains [(future (async/drain! caller-a))
                (future (async/drain! caller-a))]
        claimed (mapv #(deref % 5000 nil) drains)
        blocks (filter seq claimed)]
    (is (every? string? claimed))
    (is (= 1 (count blocks)))
    (is (= ["A"] (mapv :result (mapcat block-results blocks)))))
  (is (= ["B"] (mapv :result (block-results (async/drain! caller-b)))))
  (is (= "" (async/drain! caller-b))))

(deftest requested?-reads-the-flag
  (is (true? (async/requested? {:async true})))
  (is (true? (async/requested? {"async" "true"})))
  (is (false? (async/requested? {:async false})))
  (is (false? (async/requested? {})))
  (is (false? (async/requested? "oops")) "non-map arguments are not a request"))

(deftest with-async-property-declares-once
  (let [spec {:name "x" :schema {:type "object" :properties {:a {:type "string"}}}}]
    (is (= "boolean" (get-in (async/with-async-property spec) [:schema :properties :async :type])))
    (let [own (assoc-in spec [:schema :properties :async] {:type "boolean" :description "own"})]
      (is (= own (async/with-async-property own)) "a tool's own async wins"))))

(deftest submit-acks-at-once-and-delivers-once
  (let [release (promise)
        t0      (System/currentTimeMillis)
        ack     (async/submit! caller-a "bash" (fn [] (deref release 5000 nil)
                                        {:result "done" :error? false}))]
    (is (< (- (System/currentTimeMillis) t0) 1000) "the ack does not wait for the work")
    (is (:queued (edn/read-string ack)))
    (is (= "" (async/drain! caller-a)) "nothing to deliver while the work runs")
    (deliver release true)
    (let [[r] (block-results (await-drain 5000))]
      (is (= "done" (:result r)))
      (is (= :completed (:status r))))
    (is (= "" (async/drain! caller-a)) "a result is delivered once")))

(deftest a-throwing-task-still-reports
  (async/submit! caller-a "bash" (fn [] (throw (Error. "died"))))
  (let [[r] (block-results (await-drain 5000))]
    (is (= :error (:status r)))
    (is (str/includes? (:result r) "died"))))

(defn- slow-native [release]
  (tool/native-tool (async/with-async-property {:name "slow" :schema {:type "object" :properties {}}})
                    (fn [_] (deref release 5000 nil) {:result "slow-done" :error? false})))

(deftest a-native-call-with-async-returns-an-ack
  (let [release (promise)]
    (with-redefs [core/get-tools          (constantly [(slow-native release)])
                  core/native-tool-names  #{"slow"}
                  guard/decide            (fn [& _] {:guard/verdict :allow})]
      (binding [core/*drain-fn* (constantly "")]
        (let [t0   (System/currentTimeMillis)
              resp (core/handle-method {:method "tools/call" :id 1
                                        :params {:name "slow" :arguments {:async true}}})
              text (get-in resp [:result :content 0 :text])]
          (is (< (- (System/currentTimeMillis) t0) 2000) "the loop is released at once")
          (is (str/includes? text ":queued true"))
          (deliver release true)
          (is (await-idle 5000))
          (let [reply (core/handle-method {:method "tools/call" :id 2
                                           :params {:name "slow" :arguments {}}})
                [r] (block-results (get-in reply [:result :content 0 :text]))]
            (is (= "slow-done" (:result r)))))))))

(deftest the-next-call-carries-the-result
  (let [release (promise)]
    (with-redefs [core/get-tools         (constantly [(slow-native release)
                                                      (tool/native-tool {:name "fast"}
                                                                        (fn [_] {:result "f" :error? false}))])
                  core/native-tool-names #{"slow" "fast"}
                  guard/decide           (fn [& _] {:guard/verdict :allow})]
      (binding [core/*drain-fn* (constantly "")]
        (let [ack (get-in (core/handle-method {:method "tools/call" :id 1
                                               :params {:name "slow" :arguments {:async true}}})
                          [:result :content 0 :text])]
          (is (not (str/includes? ack "slow-done")) "held on `release`, so not in the ack"))
        (deliver release true)
        ;; wait on the task finishing, not on a clock
        (is (await-idle 5000))
        (let [text (get-in (core/handle-method {:method "tools/call" :id 2
                                                :params {:name "fast" :arguments {}}})
                           [:result :content 0 :text])]
          (is (str/starts-with? text "f"))
          (is (str/includes? text "---TOOLRESULT---"))
          (is (str/includes? text "slow-done")))))))

(deftest a-denied-async-call-never-starts
  (let [ran? (atom false)]
    (with-redefs [core/get-tools         (constantly [(tool/native-tool {:name "risky"}
                                                                        (fn [_] (reset! ran? true)
                                                                          {:result "x" :error? false}))])
                  core/native-tool-names #{"risky"}
                  guard/decide           (fn [& _] {:guard/verdict :deny :guard/reason "no"})]
      (binding [core/*drain-fn* (constantly "")]
        (let [resp (core/handle-method {:method "tools/call" :id 1
                                        :params {:name "risky" :arguments {:async true}}})]
          (is (true? (get-in resp [:result :isError])))
          (is (empty? (async/running-ids)))
          (is (false? @ran?)))))))

(deftest a-forwarded-call-keeps-async-for-hive-mcp
  (testing "hive-mcp queues forwarded calls itself; this head must pass the flag through"
    (let [seen (atom nil)]
      (with-redefs [core/get-tools (constantly [(tool/forwarding-tool {:name "project"}
                                                                      (fn [a] (reset! seen a)
                                                                        {:result "ack" :error? false})
                                                                      false)])]
        (core/handle-method {:method "tools/call" :id 1
                             :params {:name "project" :arguments {:async true}}})
        (is (true? (:async @seen)))))))

(deftest the-guard-judges-an-async-call-as-made
  (testing "async is stripped for the tool, but the guard must see it (friction 20261023190623-74f0be6e)"
    (let [seen-guard (atom nil)
          seen-tool  (atom nil)
          release    (promise)]
      (with-redefs [core/get-tools         (constantly [(tool/native-tool {:name "bash"}
                                                                          (fn [a] (reset! seen-tool a)
                                                                            (deliver release true)
                                                                            {:result "ok" :error? false}))])
                    core/native-tool-names #{"bash"}
                    guard/decide           (fn [_ args] (reset! seen-guard args) {:guard/verdict :allow})]
        (binding [core/*drain-fn* (constantly "")]
          (core/handle-method {:method "tools/call" :id 1
                               :params {:name "bash" :arguments {:command "true" :timeout_ms 960000 :async true}}})
          (deref release 5000 nil)
          ;; `release` fires inside the tool, before the task buffers its
          ;; result; wait for the task to finish so the fixture's drain takes
          ;; it and it cannot leak into the next test's block.
          (is (await-idle 5000))
          (is (true? (:async @seen-guard)))
          (is (= 960000 (:timeout_ms @seen-guard)))
          (is (not (contains? @seen-tool :async))))))))
