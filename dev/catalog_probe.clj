(ns catalog-probe
  "Probe: bb-mcp.skills catalog over the default roots.
   Run: bb -cp src dev/catalog_probe.clj | cljw -A:cljw dev/catalog_probe.clj"
  (:require [bb-mcp.skills :as skills]))

(println "roots" (skills/roots))
(let [t0 (System/currentTimeMillis)
      cat (skills/catalog)]
  (println "built ms" (- (System/currentTimeMillis) t0))
  (doseq [{:keys [uri resources]} (:skills cat)]
    (println uri (count resources) (:digest (first resources)) (:size (first resources))))
  (println "get" (keys (skills/get-result (:skills cat) {:uri "skill://hive/SKILL.md"})))
  (println "miss" (skills/get-result (:skills cat) {:uri "skill://nope/SKILL.md"}))
  (println "read" (some-> (skills/read-content cat "skill://guards/SKILL.md") :text count))
  (println "page" (binding [skills/*page-size* 3]
                    (let [p (skills/list-result (:skills cat) {})]
                      [(count (:skills p)) (:nextCursor p)])))
  (println "b64" (skills/base64 (.getBytes "Man" "UTF-8")) (skills/base64 (.getBytes "Ma" "UTF-8"))))
