(ns bb-mcp.cljw-suite-test
  "The verdicts of the cljw suite runner: what a suite's outcome means, and
   when a whole run is green. The rule under test is that a portable suite
   the runtime cannot load is a failure, never a quiet skip."
  (:require [bb-mcp.cljw-suite :as cljw-suite]
            [bb-mcp.suites :as suites]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]))

(defn suite-verdict
  "Subject: the verdict of one suite outcome, beside its inputs."
  [host? outcome]
  {:host? host? :outcome outcome :verdict (cljw-suite/verdict host? outcome)})

(defn- verdict-oracle
  "The verdict table written out case by case."
  [host? {:keys [loaded? fail error]}]
  (if loaded?
    (if (= [0 0] [fail error]) :passed :failed)
    (if host? :skipped :unloadable)))

(def ^:private gen-outcome
  (gen/one-of
   [(gen/fmap (fn [why] {:loaded? false :why why}) gen/string-alphanumeric)
    (gen/fmap (fn [[pass fail error]]
                {:loaded? true :test (+ pass fail error) :pass pass :fail fail :error error})
              (gen/tuple gen/nat
                         (gen/frequency [[3 (gen/return 0)] [1 gen/nat]])
                         (gen/frequency [[3 (gen/return 0)] [1 gen/nat]])))]))

(def ^:private passed {:loaded? true :test 3 :pass 9 :fail 0 :error 0})
(def ^:private unloaded {:loaded? false :why "Unable to resolve symbol: 'remove-ns'"})

(deftrifecta suite-verdict-table
  #'suite-verdict
  {:golden-path "test/golden/cljw-suite-verdict.edn"
   :apply? true
   :cases {:portable-passed [false passed]
           :host-passed [true passed]
           :portable-failed [false (assoc passed :pass 8 :fail 1)]
           :portable-errored [false (assoc passed :pass 8 :error 1)]
           :host-failed [true (assoc passed :pass 8 :fail 1)]
           :empty-suite [false {:loaded? true :test 0 :pass 0 :fail 0 :error 0}]
           :portable-unloadable [false unloaded]
           :host-unloadable [true unloaded]}
   :gen (gen/tuple gen/boolean gen-outcome)
   :pred (fn [{:keys [host? outcome verdict]}]
           (= verdict (verdict-oracle host? outcome)))
   :mutations [["an-unloadable-portable-suite-is-skipped"
                (fn [host? outcome]
                  (suite-verdict (or host? (not (:loaded? outcome))) outcome))]
               ["errors-are-not-failures"
                (fn [host? outcome]
                  (suite-verdict host? (cond-> outcome (:loaded? outcome) (assoc :error 0))))]
               ["a-host-suite-never-fails"
                (fn [host? outcome]
                  (cond-> (suite-verdict host? outcome)
                    (and host? (:loaded? outcome)) (assoc :verdict :passed)))]
               ["everything-passes"
                (fn [host? outcome]
                  {:host? host? :outcome outcome :verdict :passed})]]})

(defn run-is-green
  "Subject: whether a run with these verdicts, in order, is green."
  [verdicts]
  {:verdicts verdicts
   :green? (cljw-suite/green? (mapv (fn [v] {:verdict v}) verdicts))})

(deftrifecta green-run
  #'run-is-green
  {:golden-path "test/golden/cljw-suite-green.edn"
   :cases {:nothing-ran []
           :all-passed [:passed :passed]
           :passed-and-skipped [:passed :skipped :skipped]
           :one-failed [:passed :failed :passed]
           :one-unloadable [:passed :unloadable]
           :only-skipped [:skipped]}
   :gen (gen/vector (gen/elements [:passed :failed :skipped :unloadable]) 0 12)
   :pred (fn [{:keys [verdicts green?]}]
           (= green? (every? #{:passed :skipped} verdicts)))
   :mutations [["unloadable-is-green"
                (fn [verdicts]
                  (run-is-green (vec (remove #{:unloadable} verdicts))))]
               ["only-the-last-suite-counts"
                (fn [verdicts]
                  (assoc (run-is-green (vec (take-last 1 verdicts))) :verdicts verdicts))]
               ["always-green"
                (fn [verdicts] {:verdicts verdicts :green? true})]]})

(deftest a-run-covers-the-suites-it-was-asked-for
  (testing "no name selects every suite, portable ones first"
    (is (= (into (mapv #(vector false %) suites/portable)
                 (map #(vector true %))
                 suites/host)
           (cljw-suite/selection []))))
  (testing "names select those suites, each with its kind, in list order"
    (is (= [[false 'bb-mcp.tool-test] [true 'bb-mcp.tools.bash-test]]
           (cljw-suite/selection ["bb-mcp.tools.bash-test" "bb-mcp.tool-test"]))))
  (testing "a name that is no suite is reported, and nothing is selected"
    (is (= {:unknown ['bb-mcp.no-such-test]}
           (cljw-suite/selection ["bb-mcp.tool-test" "bb-mcp.no-such-test"])))))

(deftest every-suite-is-named-once
  (testing "a suite is portable or a host suite, never both, and listed once"
    (let [all (into suites/portable suites/host)]
      (is (= (count all) (count (distinct all))))
      (is (every? symbol? all))))
  (testing "this suite is in the list it guards"
    (is (some #{'bb-mcp.cljw-suite-test} suites/portable))))
