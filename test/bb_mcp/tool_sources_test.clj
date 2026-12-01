(ns bb-mcp.tool-sources-test
  "The public tool-source seam: the registry itself, then what a head does
   with a registered source (list, lookup, guard, capabilities, and telling
   the client the list changed)."
  (:require [clojure.test :refer [deftest testing is use-fixtures]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [bb-mcp.core :as core]
            [bb-mcp.protocol :as proto]
            [bb-mcp.sense.receptor :as receptor]
            [bb-mcp.tool :as tool]
            [bb-mcp.tool-sources :as sources]))

(def ^:private test-ids [::a ::b ::c ::ext])

(use-fixtures :each
  (fn [run]
    (try (run)
         (finally (run! sources/unregister! test-ids)))))

(defn- a-tool [name]
  (tool/native-tool {:name name :description name :schema {:type "object" :properties {}}}
                    (fn [_] {:result name :error? false})))

(def ^:private ta (a-tool "ext_a"))
(def ^:private tb (a-tool "ext_b"))

;; the registry

(deftest nothing-is-registered-by-default
  (is (false? (sources/registered?)))
  (is (= [] (sources/sources)))
  (is (= [] (sources/guarded-sources))))

(deftest a-registered-source-is-listed-until-it-is-removed
  (let [f (constantly [ta])]
    (is (= ::a (sources/register! ::a f)))
    (is (true? (sources/registered?)))
    (is (= [f] (sources/sources)))
    (is (true? (sources/unregister! ::a)))
    (is (false? (sources/unregister! ::a)) "removing it again finds nothing")
    (is (= [] (sources/sources)))))

(deftest registering-an-id-again-replaces-its-source
  (let [f (constantly [ta]) g (constantly [tb])]
    (sources/register! ::a f)
    (sources/register! ::a g)
    (is (= [g] (sources/sources)))))

(deftest sources-come-by-order-then-by-registration
  (let [f (constantly [ta]) g (constantly [tb]) h (constantly [])]
    (sources/register! ::a f)
    (sources/register! ::b g {:order 10})
    (sources/register! ::c h)
    (is (= [g f h] (sources/sources)))))

(deftest only-a-guarded-source-is-judged-by-this-head
  (let [f (constantly [ta]) g (constantly [tb])]
    (sources/register! ::a f)
    (sources/register! ::b g {:guarded? true})
    (is (= [g] (sources/guarded-sources)))))

(deftest a-source-must-be-callable
  (is (thrown? Exception (sources/register! ::a "not a fn")))
  (is (false? (sources/registered?))))

(deftest every-change-is-announced-until-the-listener-leaves
  (let [heard (atom 0)
        key (sources/on-change! (Object.) #(swap! heard inc))]
    (try
      (sources/register! ::a (constantly [ta]))
      (sources/notify-list-changed!)
      (sources/unregister! ::a)
      (is (= 3 @heard))
      (sources/unregister! ::a)
      (is (= 3 @heard) "removing nothing changes nothing")
      (finally (sources/off-change! key)))
    (sources/notify-list-changed!)
    (is (= 3 @heard))))

(deftest a-listener-that-throws-does-not-silence-the-others
  (let [heard (atom 0)
        bad (sources/on-change! (Object.) #(throw (ex-info "closed" {})))
        good (sources/on-change! (Object.) #(swap! heard inc))]
    (try
      (sources/notify-list-changed!)
      (is (= 1 @heard))
      (finally (sources/off-change! bad) (sources/off-change! good)))))

;; extensions

(deftest extension-names-are-comma-separated-and-trimmed
  (is (= [] (sources/extension-names nil)))
  (is (= [] (sources/extension-names "")))
  (is (= [] (sources/extension-names " , ,")))
  (is (= ["a.b/init"] (sources/extension-names "a.b/init")))
  (is (= ["a.b/init" "c.d/start!"] (sources/extension-names " a.b/init ,, c.d/start! ,"))))

(def ^:private loaded (atom []))

(defn init-ok! [] (swap! loaded conj :ok) (sources/register! ::ext (constantly [ta])))
(defn init-boom! [] (throw (ex-info "boom" {})))

(deftest a-failing-extension-is-logged-and-the-rest-still-load
  (reset! loaded [])
  (let [log (atom [])
        names (sources/load-extensions!
               (str "bb-mcp.tool-sources-test/init-boom!,"
                    "no.such.namespace/init,"
                    "bb-mcp.tool-sources-test/init-ok!")
               #(swap! log conj %))]
    (is (= ["bb-mcp.tool-sources-test/init-ok!"] names))
    (is (= [:ok] @loaded))
    (is (true? (sources/registered?)))
    (is (= 2 (count @log)))
    (is (str/includes? (first @log) "init-boom!"))
    (is (str/includes? (first @log) "boom"))
    (is (str/includes? (second @log) "no.such.namespace/init"))))

(deftest no-extensions-named-loads-nothing
  (is (= [] (sources/load-extensions! nil (fn [_] (throw (ex-info "no log expected" {})))))))

;; what a head does with a registered source

(defn- tool-names [] (set (map tool/tool-name (core/get-tools))))

(deftest a-registered-tool-is-listed-and-found
  (is (not (contains? (tool-names) "ext_a")))
  (sources/register! ::a (constantly [ta]))
  (is (contains? (tool-names) "ext_a"))
  (is (= ta (core/find-tool "ext_a")))
  (sources/unregister! ::a)
  (is (nil? (core/find-tool "ext_a"))))

(deftest a-source-is-asked-on-every-listing
  (let [tools (atom [ta])]
    (sources/register! ::a #(deref tools))
    (is (contains? (tool-names) "ext_a"))
    (reset! tools [tb])
    (is (contains? (tool-names) "ext_b"))
    (is (not (contains? (tool-names) "ext_a")))))

(deftest a-built-in-name-wins-over-a-registered-one
  (let [built-in (core/find-tool "bash")]
    (is (some? built-in))
    (sources/register! ::a (constantly [(a-tool "bash") ta]))
    (is (identical? built-in (core/find-tool "bash")))
    (is (= 1 (count (filter #(= "bash" (tool/tool-name %)) (core/get-tools)))))
    (is (contains? (tool-names) "ext_a") "its other tools are still added")))

(deftest only-a-guarded-extension-tool-is-judged-here
  (sources/register! ::a (constantly [ta]))
  (sources/register! ::b (constantly [tb (a-tool "bash")]) {:guarded? true})
  (is (true? (#'core/judged-here? "bash")) "a native tool always is")
  (is (false? (#'core/judged-here? "ext_a")))
  (is (true? (#'core/judged-here? "ext_b")))
  (is (false? (#'core/judged-here? "nope"))))

(defn- run-script
  "Drive run-server over `script` in memory; the messages it wrote. A fn in
   the script is called between two reads, as an extension acting while the
   server runs."
  [script]
  (let [inbox  (atom script)
        outbox (atom [])
        t      (reify proto/Transport
                 (read-msg [_]
                   (loop []
                     (when-let [m (first @inbox)]
                       (swap! inbox rest)
                       (if (fn? m) (do (m) (recur)) m))))
                 (write-msg [_ m] (swap! outbox conj m)))]
    (core/run-server t {:select-receptor (fn [_init] (receptor/null-receptor))})
    @outbox))

(def ^:private initialize
  {:jsonrpc "2.0" :id 1 :method "initialize" :params {:protocolVersion "2025-11-25"}})

(defn- listen [id wanted]
  {:jsonrpc "2.0" :id id :method "subscriptions/listen"
   :params {:notifications wanted
            :_meta {proto/protocol-version-key "2026-07-28"}}})

(def ^:private ping {:jsonrpc "2.0" :id 99 :method "ping"})

(deftest with-a-source-registered-the-client-is-told-of-every-change
  (sources/register! ::a (constantly [ta]))
  (let [[init ack & more] (run-script [initialize
                                       (listen 9 {:toolsListChanged true
                                                  :promptsListChanged true})
                                       sources/notify-list-changed!
                                       ping])]
    (is (true? (get-in init [:result :capabilities :tools :listChanged])))
    (is (= {:toolsListChanged true} (get-in ack [:params :notifications]))
        "only what this server can send is granted")
    (is (= [(proto/tools-list-changed)
            (proto/tools-list-changed 9)
            (proto/json-rpc-response 99 {})]
           more)
        "the handshake session and the subscription each hear once")))

(deftest a-subscription-that-did-not-ask-is-not-told
  (sources/register! ::a (constantly [ta]))
  (let [[ack & more] (run-script [(listen 9 {:promptsListChanged true})
                                  sources/notify-list-changed!
                                  ping])]
    (is (= {} (get-in ack [:params :notifications])))
    (is (= [(proto/json-rpc-response 99 {})] more))))

(defn- cancel [id]
  {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId id}})

(deftest a-cancelled-subscription-is-told-nothing-more
  (sources/register! ::a (constantly [ta]))
  (let [[_ack-9 _ack-b & more] (run-script [(listen 9 {:toolsListChanged true})
                                            (listen "b" {:toolsListChanged true})
                                            (cancel 9)
                                            sources/notify-list-changed!
                                            (cancel "never-listened")
                                            sources/notify-list-changed!
                                            ping])]
    (is (= [(proto/tools-list-changed "b")
            (proto/tools-list-changed "b")
            (proto/json-rpc-response 99 {})]
           more)
        "the subscription still open hears each change; the cancelled one hears none")))

(defn told
  "Subject: the subscription ids a tool-list change reaches after `events`,
   each [:listen id granted?] (an acknowledgement sent) or [:cancel id]."
  [events]
  (let [after (reduce (fn [listening [kind id granted?]]
                        (case kind
                          :listen (#'core/listening-after
                                   listening
                                   (proto/subscription-acknowledged
                                    id (if granted? {:toolsListChanged true} {})))
                          :cancel (#'core/listening-without listening id)))
                      @#'core/nobody-listening
                      events)]
    {:events events
     :told (mapv #(get-in % [:params :_meta proto/subscription-id-key])
                 (#'core/list-changed-notifications after))}))

(defn- told-oracle
  "The same rule over a plain set: a granted listen opens, a cancel closes."
  [events]
  (vec (sort (reduce (fn [open [kind id granted?]]
                       (cond (= :cancel kind) (disj open id)
                             granted? (conj open id)
                             :else open))
                     #{}
                     events))))

(def ^:private gen-subscription-event
  (gen/one-of
   [(gen/tuple (gen/return :listen) (gen/choose 1 5) gen/boolean)
    (gen/tuple (gen/return :cancel) (gen/choose 1 5))]))

(deftrifecta subscriptions-told
  #'told
  {:golden-path "test/golden/subscriptions-told.edn"
   :cases {:nobody []
           :one-granted [[:listen 1 true]]
           :one-not-granted [[:listen 1 false]]
           :cancelled [[:listen 1 true] [:cancel 1]]
           :another-stays [[:listen 1 true] [:listen 2 true] [:cancel 1]]
           :cancel-of-a-stranger [[:listen 1 true] [:cancel 3]]
           :cancel-before-listen [[:cancel 1] [:listen 1 true]]
           :listen-again [[:listen 1 true] [:cancel 1] [:listen 1 true]]}
   :gen (gen/vector gen-subscription-event 0 12)
   :pred (fn [{:keys [events told]}] (= told (told-oracle events)))
   :mutations [["a-cancel-is-ignored"
                (fn [events]
                  (assoc (told (vec (remove #(= :cancel (first %)) events))) :events events))]
               ["a-cancel-closes-every-subscription"
                (fn [events]
                  (assoc (told (vec (drop (inc (or (last (keep-indexed
                                                          (fn [i e] (when (= :cancel (first e)) i))
                                                          events))
                                                   -1))
                                          events)))
                         :events events))]
               ["an-ungranted-listen-is-told"
                (fn [events]
                  (assoc (told (mapv (fn [[kind id]] (if (= :listen kind) [kind id true] [kind id]))
                                     events))
                         :events events))]]})

(deftest with-nothing-registered-nobody-was-promised-and-nobody-is-told
  (let [[init ack & more] (run-script [initialize
                                       (listen 9 {:toolsListChanged true})
                                       #(sources/register! ::a (constantly [ta]))
                                       ping])]
    (is (false? (get-in init [:result :capabilities :tools :listChanged])))
    (is (= {} (get-in ack [:params :notifications])))
    (is (= [(proto/json-rpc-response 99 {})] more))))

(deftest a-finished-server-stops-listening
  (sources/register! ::a (constantly [ta]))
  (let [written (atom 0)
        t (reify proto/Transport
            (read-msg [_] nil)
            (write-msg [_ _] (swap! written inc)))]
    (core/run-server t {:select-receptor (fn [_init] (receptor/null-receptor))})
    (sources/notify-list-changed!)
    (is (zero? @written))))
