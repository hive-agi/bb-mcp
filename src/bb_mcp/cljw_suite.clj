(ns bb-mcp.cljw-suite
  "Runs the test suites on the cljw runtime: `bb test:cljw`, which is
   `cljw -A:cljw:cljw-test -m bb-mcp.cljw-suite`.

   bb-mcp.test-runner requires every suite up front, so one suite cljw cannot
   load stops the whole run. Here each suite is loaded on its own and gets a
   verdict (see `verdict`), printed by name: nothing is dropped silently."
  (:require [bb-mcp.suites :as suites]
            [clojure.string :as str]
            [clojure.test :as test]))

(defn- first-line [s]
  (first (str/split-lines (str s))))

(defn- load-suite
  "{:suite s :loaded? true}, or {:suite s :loaded? false :why <first line>}."
  [suite]
  (try (require suite)
       {:suite suite :loaded? true}
       (catch Exception e
         {:suite suite :loaded? false :why (first-line (ex-message e))})))

(defn- run-suite
  "The clojure.test summary of `suite`; a run that throws counts as one error."
  [suite]
  (try (select-keys (test/run-tests suite) [:test :pass :fail :error])
       (catch Exception e
         {:test 0 :pass 0 :fail 0 :error 1 :why (first-line (ex-message e))})))

(defn verdict
  "What one suite's outcome means. Pure.
     :passed      it loaded and every assertion held
     :failed      it loaded and an assertion failed or errored
     :skipped     a host suite this runtime cannot load
     :unloadable  a portable suite this runtime cannot load"
  [host? {:keys [loaded? fail error]}]
  (cond
    (and (not loaded?) host?) :skipped
    (not loaded?) :unloadable
    (and (zero? fail) (zero? error)) :passed
    :else :failed))

(defn- outcome [host? suite]
  (let [loaded (load-suite suite)
        ran (if (:loaded? loaded) (merge loaded (run-suite suite)) loaded)]
    (assoc ran :verdict (verdict host? ran))))

(defn- report-line [{:keys [suite why test pass fail error] :as o}]
  (case (:verdict o)
    :skipped (str "SKIP " suite ": this runtime cannot serve its host primitive: " why)
    :unloadable (str "UNLOADABLE " suite ": " why)
    (str (if (= :passed (:verdict o)) "PASS " "FAIL ") suite
         ": " test " tests, " pass " passed, " fail " failed, " error " errors"
         (when why (str ": " why)))))

(defn green?
  "True when no suite failed and no portable suite was unloadable. Pure."
  [outcomes]
  (not-any? #{:failed :unloadable} (map :verdict outcomes)))

(defn selection
  "The [host? suite] pairs a run covers: every suite when `names` is empty,
   else the named ones in list order. {:unknown [...]} when a name is in
   neither list. Pure."
  [names]
  (let [all (into (mapv #(vector false %) suites/portable)
                  (map #(vector true %))
                  suites/host)
        wanted (set (map symbol names))
        unknown (remove (set (map second all)) wanted)]
    (cond
      (seq unknown) {:unknown (vec (sort unknown))}
      (empty? wanted) all
      :else (filterv #(wanted (second %)) all))))

(defn- run-selection
  "Run the [host? suite] `pairs`, print each verdict and the totals; the
   exit status."
  [pairs]
  (let [outcomes (mapv (fn [[host? suite]] (outcome host? suite)) pairs)
        total (fn [k] (reduce + (keep k outcomes)))]
    (println)
    (doseq [o outcomes] (println (report-line o)))
    (println)
    (println "Ran" (total :test) "tests containing"
             (+ (total :pass) (total :fail) (total :error)) "assertions on cljw.")
    (println (total :fail) "failures," (total :error) "errors,"
             (count (filter #(= :unloadable (:verdict %)) outcomes)) "unloadable,"
             (count (filter #(= :skipped (:verdict %)) outcomes)) "skipped.")
    (if (green? outcomes) 0 1)))

(defn -main
  "No argument runs every suite; suite names run those; --list prints the
   suite names, one per line. Exits 0 when green, 1 when not, 2 on a name
   that is no suite."
  [& args]
  (if (= ["--list"] (vec args))
    (do (doseq [[_ suite] (selection [])] (println suite))
        (System/exit 0))
    (let [pairs (selection args)]
      (if (map? pairs)
        (do (println "no such suite:" (str/join ", " (:unknown pairs)))
            (System/exit 2))
        (System/exit (run-selection pairs))))))
