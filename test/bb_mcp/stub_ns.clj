(ns bb-mcp.stub-ns
  "Stub namespaces for tests that evaluate forms written for the hive JVM.")

(def missing-namespace-is-file-not-found?
  "True when this runtime reports a namespace it cannot find as
   java.io.FileNotFoundException, as the hive JVM does. The host forms catch
   that class to tell a host without an optional namespace from a broken
   one, so only such a runtime can execute their legacy-host branch."
  (try (require 'bb-mcp.no-such-namespace)
       false
       (catch java.io.FileNotFoundException _as-the-jvm-does true)
       (catch Exception _some-other-error false)))

(defn without-jvm-missing-namespace
  "Say, by name, that `what` was not exercised on this runtime."
  [what]
  (println "NOTE" what "not run: this runtime does not raise"
           "java.io.FileNotFoundException for a missing namespace"))

(defn forget!
  "Remove the stub namespace `n`. A runtime without remove-ns (cljw) has
   the namespace's vars unmapped instead, so nothing resolves in it."
  [n]
  (if-let [remove! (resolve 'remove-ns)]
    (remove! n)
    (when-let [found (find-ns n)]
      (doseq [sym (keys (ns-interns found))] (ns-unmap found sym)))))
