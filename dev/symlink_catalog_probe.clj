(ns symlink-catalog-probe
  "Probe: the catalog over a root with symlinks out and a loop.
   Run: bb -cp src dev/symlink_catalog_probe.clj | cljw -A:cljw dev/symlink_catalog_probe.clj"
  (:require [bb-mcp.skills :as skills]))

(def root "/tmp/symprobe2/root")
(let [t0 (System/currentTimeMillis)
      cat (skills/build [root] println)]
  (println "ms" (- (System/currentTimeMillis) t0))
  (doseq [{:keys [uri resources]} (:skills cat)]
    (println uri (mapv :uri resources)))
  (println "read passwd" (try (skills/read-content cat "skill://sk/passwd") (catch Exception e (ex-message e))))
  (println "read md" (some-> (skills/read-content cat "skill://sk/SKILL.md") :text count)))
(println "checkout" (#'skills/checkout-dir))
(println "roots" (skills/roots))
