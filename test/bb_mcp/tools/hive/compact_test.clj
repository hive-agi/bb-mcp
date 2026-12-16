(ns bb-mcp.tools.hive.compact-test
  "The compact schema mode is a pure projection of two schemas, so it is
   pinned without a hive-mcp: what is kept, what is dropped, what stays open,
   and when the tool is returned untouched."
  (:require [clojure.test :refer [deftest is testing]]
            [bb-mcp.tools.hive.compact :as compact]))

(def ^:private full
  {:name "code"
   :description "Code intelligence."
   :schema {:type "object"
            :properties {"command" {:type "string"}
                         "file"    {:type "string"}
                         "qn"      {:type "string"}
                         "new-body" {:type "string"}}
            :required ["command"]}})

(def ^:private core
  {:type "object"
   :properties {"command" {:type "string"} "file" {:type "string"}}
   :required ["command"]})

(deftest mode-reads-the-environment-value
  (testing "compact is the default"
    (is (= "compact" (compact/mode nil)))
    (is (= "compact" (compact/mode "")))
    (is (= "compact" (compact/mode "sometimes")))
    (is (compact/compact? nil)))
  (testing "full is an explicit opt-out"
    (is (= "full" (compact/mode "full")))
    (is (not (compact/compact? "full"))))
  (is (= "compact" (compact/mode "compact")))
  (is (compact/compact? "compact")))

(deftest compact-tool-keeps-core-drops-the-rest-and-stays-open
  (let [t (compact/compact-tool (assoc full :name "other") core)]
    (testing "core properties survive, extension properties go"
      (is (= #{"command" "file"} (set (keys (get-in t [:schema :properties]))))))
    (testing "the schema stays open so the dropped parameters are still accepted"
      (is (true? (get-in t [:schema :additionalProperties]))))
    (testing "required and type are untouched"
      (is (= ["command"] (get-in t [:schema :required])))
      (is (= "object" (get-in t [:schema :type]))))
    (testing "the description says how many were dropped and where to find them"
      (is (.contains ^String (:description t) "(2 more)"))
      (is (.contains ^String (:description t) "command='help'"))
      (is (.startsWith ^String (:description t) "Code intelligence.")))
    (testing "only the code tool's hint names carto describe"
      (is (not (.contains ^String (:description t) "carto")))
      (is (.contains ^String (:description (compact/compact-tool
                                            (assoc-in full [:schema :properties "limit"] {:type "integer"})
                                            core))
                     "command='carto describe' of='<command>' returns its :params")))))

(deftest compact-hint-names-the-dropped-params-per-command
  (let [web  {:name "web" :description "Web."
              :schema {:type "object"
                       :properties {"command"        {:type "string"}
                                    "query"          {:type "string" :description "[search] Query"}
                                    "categories"     {:type "array" :description "[search] Narrow"}
                                    "scrape_results" {:type "boolean" :description "[search] Scrape"}
                                    "url"            {:type "string" :description "[fetch, scrape] URL"}
                                    "extra"          {:type "string" :description "untagged"}}}}
        core {:type "object" :properties {"command" {:type "string"} "query" {:type "string"}}}
        d    (:description (compact/compact-tool web core))]
    (is (.contains ^String d "command='<command> help' one command's params"))
    (is (.endsWith ^String d
                   " Not listed: fetch (url); other (extra); scrape (url); search (categories, scrape_results)."))
    (testing "a long list is capped"
      (let [many (into {"command" {:type "string"}}
                       (for [i (range 80)] [(str "param_number_" i) {:description "[cmd] p"}]))
            d    (:description (compact/compact-tool {:name "big" :description "B." :schema {:properties many}}
                                                     {:properties {"command" {:type "string"}}}))]
        (is (.endsWith ^String d "..."))
        (is (< (count d) 700))))))

(deftest compact-tool-is-identity-when-nothing-would-change
  (testing "no core schema known"
    (is (= full (compact/compact-tool full nil))))
  (testing "nothing to drop"
    (is (= full (compact/compact-tool full (:schema full)))))
  (testing "a tool with no properties at all"
    (let [bare {:name "bash" :description "b" :schema {:type "object" :properties {}}}]
      (is (= bare (compact/compact-tool bare core))))))

(deftest lean-mode-is-opt-in-and-exclusive
  (is (= "lean" (compact/mode "lean")))
  (is (compact/lean? "lean"))
  (is (not (compact/compact? "lean")))
  (is (not (compact/lean? nil)))
  (is (not (compact/lean? "compact"))))

(deftest lean-tool-lists-only-shared-required-and-command
  (let [swarm {:name "swarm" :description "Swarm."
               :schema {:type "object"
                        :properties {"command" {:type "string"}
                                     "agent_id" {:type "string" :description "Agent id"}
                                     "preset" {:type "string" :description "[spawn] Preset"}
                                     "message" {:type "string" :description "[shout, dispatch] Text"}
                                     "ext" {:type "string" :description "[ext] From an addon"}}
                        :required ["command"]}}
        core  {:properties {"command" {:type "string"} "agent_id" {:type "string"}
                            "preset" {:type "string"} "message" {:type "string"}}}
        t     (compact/lean-tool swarm core)]
    (testing "per-command core params go; shared and command stay"
      (is (= #{"command" "agent_id"} (set (keys (get-in t [:schema :properties]))))))
    (testing "still open, so every dropped param is accepted"
      (is (true? (get-in t [:schema :additionalProperties]))))
    (testing "the hint names every dropped param under its command"
      (is (.contains ^String (:description t) "(3 more)"))
      (is (.endsWith ^String (:description t)
                     " Not listed: dispatch (message); ext (ext); shout (message); spawn (preset).")))
    (testing "required params stay listed even when tagged"
      (let [t2 (compact/lean-tool (assoc-in swarm [:schema :required] ["command" "preset"]) core)]
        (is (contains? (get-in t2 [:schema :properties]) "preset"))))))

(deftest lean-tool-compacts-an-addon-tool-with-no-core-schema
  (let [addon {:name "compose" :description "Compose."
               :schema {:type "object"
                        :properties {"command" {:type "string"}
                                     "section" {:type "string" :description "[up, down] Section"}
                                     "directory" {:type "string" :description "Project dir"}}}}
        t     (compact/lean-tool addon nil)]
    (is (= #{"command" "directory"} (set (keys (get-in t [:schema :properties])))))
    (testing "compact mode leaves the same tool untouched"
      (is (= addon (compact/compact-tool addon nil))))))

(deftest lean-tool-keeps-carto-edit-params-on-code-and-is-identity-when-all-shared
  (let [code {:name "code" :description "Code."
              :schema {:type "object"
                       :properties {"command" {:type "string"}
                                    "qn" {:type "string" :description "[carto] qn"}
                                    "lang" {:type "string" :description "[analysis] Language"}}}}
        t    (compact/lean-tool code nil)]
    (is (= #{"command" "qn"} (set (keys (get-in t [:schema :properties]))))))
  (is (= full (compact/lean-tool full (:schema full)))))
