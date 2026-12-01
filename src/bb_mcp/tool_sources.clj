(ns bb-mcp.tool-sources
  "The public seam for adding tools to a bb-mcp head.

   A tool source is a zero-arg fn returning a seq of `bb-mcp.tool/Tool`. It
   is called on every tools/list and every tool lookup, so its list is live:
   a source may answer differently from one call to the next.

   The built-in sources (the native tools, then the tools forwarded to
   hive-mcp) always come first and their names win: a registered source can
   add a tool, never replace one.

   An extension registers its source from an init fn named in
   BB_MCP_EXTENSIONS (`load-extensions!`), which runs before the server
   reads its first message. Everything here is additive: with nothing
   registered a head behaves exactly as it did without this namespace."
  (:require [clojure.string :as str]))

(defonce ^:private registry
  ;; id -> {:source fn :order n :guarded? bool :seq n}
  (atom {}))

(defonce ^:private listeners
  ;; key -> zero-arg fn, called after the set of tools may have changed
  (atom {}))

(defonce ^:private registrations (atom 0))

(def default-order
  "The order of a source registered without one. Lower orders come first."
  100)

(defn notify-list-changed!
  "Tell every running server that the tool list may have changed, so each
   tells its client (notifications/tools/list_changed). A source whose own
   list changes between calls calls this; `register!` and `unregister!` call
   it themselves. A listener that throws is skipped: one closed session must
   not stop the others from hearing."
  []
  (doseq [[_ f] @listeners]
    (try (f) (catch Throwable _a-closed-session-cannot-hear nil)))
  nil)

(defn register!
  "Register `source-fn` (a zero-arg fn returning a seq of Tool) under `id`,
   replacing any source already registered under it. `opts`:
     :order     where it comes among the registered sources (default
                `default-order`; lower first; ties keep registration order);
     :guarded?  true when this head must judge and piggyback the source's
                tools itself, as it does its native ones. Leave it false for
                tools that reach hive-mcp's own dispatch gate.
   Returns `id`."
  ([id source-fn] (register! id source-fn {}))
  ([id source-fn {:keys [order guarded?]}]
   (when-not (ifn? source-fn)
     (throw (ex-info "A tool source must be a zero-arg fn" {:id id})))
   (swap! registry assoc id {:source source-fn
                             :order (or order default-order)
                             :guarded? (boolean guarded?)
                             :seq (swap! registrations inc)})
   (notify-list-changed!)
   id))

(defn unregister!
  "Remove the source registered under `id`. Returns true when there was one."
  [id]
  (let [had? (contains? @registry id)]
    (swap! registry dissoc id)
    (when had? (notify-list-changed!))
    had?))

(defn- ordered
  "The registered entries, by :order then by registration."
  []
  (sort-by (juxt :order :seq) (vals @registry)))

(defn sources
  "The registered source fns, in order."
  []
  (mapv :source (ordered)))

(defn registered?
  "True when any source is registered."
  []
  (boolean (seq @registry)))

(defn guarded-sources
  "The registered source fns whose tools this head judges itself, in order."
  []
  (into [] (comp (filter :guarded?) (map :source)) (ordered)))

(defn on-change!
  "Call zero-arg `f` whenever the tool list may have changed, until
   `(off-change! key)`. Returns `key`."
  [key f]
  (swap! listeners assoc key f)
  key)

(defn off-change!
  "Stop the listener registered under `key`."
  [key]
  (swap! listeners dissoc key)
  nil)

(defn extension-names
  "The init fn names in a BB_MCP_EXTENSIONS value: comma-separated
   `ns/init-fn` entries, trimmed, blanks dropped. Pure."
  [value]
  (let [comma? #(= \, %)]
    (into []
          (comp (remove #(comma? (first %)))
                (map #(str/trim (apply str %)))
                (remove str/blank?))
          (partition-by comma? (or value "")))))

(defn load-extensions!
  "Resolve and call each init fn named in `value` (see `extension-names`),
   in order. An init fn takes no arguments and registers its sources.
   `log-fn` receives one line per failure. A name that does not resolve, or
   an init fn that throws, is logged and skipped: an extension must never
   stop the server from starting. Returns the names that loaded."
  [value log-fn]
  (into []
        (filter (fn [name]
                  (try
                    (if-let [init (requiring-resolve (symbol name))]
                      (do (init) true)
                      (do (log-fn (str "extension " name " did not resolve; skipped"))
                          false))
                    (catch Throwable t
                      (log-fn (str "extension " name " failed: "
                                   (or (ex-message t) (.getName (class t)))
                                   "; skipped"))
                      false))))
        (extension-names value)))
