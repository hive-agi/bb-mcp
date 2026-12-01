(ns bb-mcp.async
  "Background execution for the tools this head serves itself.

   A process keeps a bounded, in-memory mailbox. A completed result goes to
   the caller that submitted the task, including when several Codex threads
   share the bridge. Forwarded tools keep hive-mcp's own async delivery."
  (:require [clojure.string :as str]))

(def ^:private max-buffered
  "Process-wide limit on completed results waiting for their callers."
  100)

(defn mailbox
  "An empty mailbox for native tasks and their completed results."
  []
  (atom {:running {} :finished []}))

(defonce ^:dynamic *mailbox* (mailbox))

(defn delivery
  "The TOOLRESULT data visible to `caller` in one mailbox snapshot.
   Results retain completion order and the tool's original wire fields."
  [caller {:keys [running finished]}]
  (let [results (into [] (comp (filter #(= caller (:caller-id %)))
                               (map #(dissoc % :caller-id))) finished)]
    {:results results
     :delivered (count results)
     :running (count (filter #(= caller %) (vals running)))}))

(defn- complete [state task-id entry]
  (-> state
      (update :running dissoc task-id)
      (update :finished #(vec (take-last max-buffered (conj % entry))))))

(defn submit!
  "Run `work` (a 0-arg fn returning {:result str :error? bool}) in the
   background. The caller named here can receive its result once."
  [caller tool work]
  (let [mailbox *mailbox*
        task-id (str "btask-" (random-uuid))]
    (swap! mailbox assoc-in [:running task-id] caller)
    (future
      (let [{:keys [result error?]}
            (try (work)
                 (catch Throwable t
                   {:result (str "Error: " (.getName (class t)) ": " (ex-message t))
                    :error? true}))]
        (swap! mailbox complete task-id
               {:task-id task-id :tool tool :caller-id caller
                :status (if error? :error :completed)
                :result result})))
    (pr-str {:queued true :task-id task-id :tool tool :durable false})))

(defn running-ids
  "Task ids started and not yet finished."
  []
  (set (keys (:running @*mailbox*))))

(defn drain!
  "Claim this caller's finished results as a TOOLRESULT block, or return an
   empty string if none are waiting. Concurrent drains share one claim."
  [caller]
  (let [[before _]
        (swap-vals! *mailbox* update :finished
                    #(into [] (remove (fn [entry] (= caller (:caller-id entry)))) %))
        {:keys [results] :as envelope} (delivery caller before)]
    (if (empty? results)
      ""
      (str "\n\n---TOOLRESULT---\n"
           (pr-str envelope)
           "\n---/TOOLRESULT---"))))

(def schema-property
  "The `async` property a native tool advertises. An MCP client forwards only
   declared params, so without it the flag never arrives."
  {:type "boolean"
   :description (str "Set true to run in the background so the call does not "
                     "block the agent loop. Returns {:queued true :task-id ...} "
                     "at once; the result arrives in a ---TOOLRESULT--- block "
                     "on a later hive call.")})

(defn with-async-property
  "`spec` with `async` declared in its schema, unless it declares one already."
  [spec]
  (update-in spec [:schema :properties]
             #(if (or (contains? % :async) (contains? % "async"))
                %
                (assoc % :async schema-property))))

(defn requested?
  "True when the call arguments ask for background execution."
  [args]
  (let [v (when (map? args) (or (get args :async) (get args "async")))]
    (or (true? v) (and (string? v) (= "true" (str/lower-case v))))))

(defn strip
  "`args` without the async flag, which addresses this head, not the tool."
  [args]
  (if (map? args) (dissoc args :async "async") args))
