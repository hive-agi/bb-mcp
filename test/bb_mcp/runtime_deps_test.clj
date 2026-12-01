(ns bb-mcp.runtime-deps-test
  "The two runtimes read their library deps from two files: babashka from
   bb.edn, ClojureWasm from the :cljw alias of deps.edn (it never reads
   bb.edn). A library added to one and not the other loads on one runtime
   and takes the server down on the other at its first require, so the two
   declarations are held equal here.

   Run from the repository root, as `bb test` does."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]))

(def ^:private test-only
  "bb.edn libraries only the test suite requires. src/ never names them, so
   the ClojureWasm runtime, which runs src/ alone, does not need them."
  '#{io.github.hive-agi/hive-test})

(defn runtime-deps
  "The libraries src/ may require on babashka: `bb-deps` (the :deps of
   bb.edn) without the `test-only` ones. Pure."
  [bb-deps test-only]
  (apply dissoc bb-deps test-only))

(defn drift
  "What differs between the runtime libraries of babashka (`bb`) and of
   ClojureWasm (`cljw`), each a map of library to coordinate: the libraries
   only one declares, and the ones both declare at different coordinates.
   Empty when they agree. Pure."
  [bb cljw]
  (let [libs (into (set (keys bb)) (keys cljw))]
    (into {}
          (keep (fn [lib]
                  (let [b (get bb lib) c (get cljw lib)]
                    (when (not= b c)
                      [lib {:bb b :cljw c}]))))
          libs)))

(deftest drift-names-what-differs
  (is (= {} (drift '{a/x {:mvn/version "1"}} '{a/x {:mvn/version "1"}})))
  (is (= '{a/y {:bb {:mvn/version "2"} :cljw nil}}
         (drift '{a/x {:mvn/version "1"} a/y {:mvn/version "2"}}
                '{a/x {:mvn/version "1"}})))
  (is (= '{a/x {:bb {:mvn/version "1"} :cljw {:mvn/version "3"}}}
         (drift '{a/x {:mvn/version "1"}} '{a/x {:mvn/version "3"}}))))

(deftest test-only-libraries-are-not-runtime-deps
  (is (= '{a/x 1} (runtime-deps '{a/x 1 t/y 2} '#{t/y}))))

(deftest both-runtimes-declare-the-same-libraries
  (let [bb (runtime-deps (:deps (edn/read-string (slurp "bb.edn"))) test-only)
        cljw (get-in (edn/read-string (slurp "deps.edn")) [:aliases :cljw :extra-deps])]
    (testing "there is something to compare"
      (is (seq bb))
      (is (seq cljw)))
    (is (= {} (drift bb cljw))
        "bb.edn :deps and the deps.edn :cljw alias must list the same libraries at the same versions")))
