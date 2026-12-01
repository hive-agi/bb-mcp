(ns bb-mcp.protocol-test
  "Content-Length counts BYTES (UTF-8), not characters."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [bb-mcp.protocol :as protocol]
            [bb-mcp.wire.utf8 :as utf8]))

(defn- framed
  "`body` with a Content-Length header of its UTF-8 byte count."
  [body]
  (str "Content-Length: " (utf8/byte-length body) "\r\n\r\n" body))

(deftest utf8-byte-length
  (is (= 1 (utf8/byte-length "a")))
  (is (= 2 (utf8/byte-length "é")))
  (is (= 3 (utf8/byte-length "€")))
  (is (= 4 (utf8/byte-length "😀")))
  (is (= 10 (utf8/byte-length "aé€😀"))))

(deftest a-multi-byte-body-with-content-length-parses
  (let [body "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ação €😀\"}"]
    (testing "the body is read whole"
      (is (= "ação €😀"
             (:method (with-in-str (framed body) (protocol/read-message))))))
    (testing "and the next message is not eaten"
      (is (= [1 2]
             (with-in-str (str (framed body)
                               (framed "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"x\"}"))
               [(:id (protocol/read-message)) (:id (protocol/read-message))]))))
    (testing "an ASCII body reads as before"
      (is (= 3 (:id (with-in-str (framed "{\"id\":3}") (protocol/read-message))))))))

(defn resolved-version
  "Subject: the server version for what the launcher exported and what the
   VERSION file holds, beside both inputs."
  [launcher version-file]
  {:launcher launcher
   :version-file version-file
   :version (protocol/version-from launcher version-file)})

(defn- stated
  "`s` trimmed, nil when it says nothing."
  [s]
  (some-> s str str/trim not-empty))

(def ^:private gen-version-source
  (gen/one-of
   [(gen/elements [nil "" " " "\n" "1.4.0\n" "1.4.2" " 1.4.2+dev.g5a7afff\n" "unknown"])
    (gen/fmap (fn [[a b c pad]] (str pad a "." b "." c pad))
              (gen/tuple gen/nat gen/nat gen/nat (gen/elements ["" " " "\n"])))
    gen/string-alphanumeric]))

(deftrifecta server-version
  #'resolved-version
  {:golden-path "test/golden/server-version.edn"
   :apply? true
   :cases {:launcher-wins ["1.4.2" "1.4.0\n"]
           :launcher-is-trimmed [" 1.4.2+dev.g5a7afff\n" nil]
           :version-file-alone [nil "1.4.0\n"]
           :blank-launcher-yields ["  " "1.4.0"]
           :empty-launcher-yields ["" "1.4.0\n"]
           :neither [nil nil]
           :both-blank ["" " \n"]}
   :gen (gen/tuple gen-version-source gen-version-source)
   :pred (fn [{:keys [launcher version-file version]}]
           (and (string? version)
                (not (str/blank? version))
                (= version (str/trim version))
                (= version (or (stated launcher) (stated version-file) "unknown"))))
   :mutations [["version-file-first"
                (fn [launcher version-file]
                  (resolved-version version-file launcher))]
               ["launcher-only"
                (fn [launcher version-file]
                  (assoc (resolved-version launcher nil) :version-file version-file))]
               ["untrimmed"
                (fn [launcher version-file]
                  {:launcher launcher :version-file version-file
                   :version (or (not-empty launcher) (not-empty version-file) "unknown")})]
               ["the-old-literal"
                (fn [launcher version-file]
                  {:launcher launcher :version-file version-file :version "0.1.0"})]]})

(deftest initialize-and-discover-answer-the-same-running-version
  (let [version protocol/server-version
        info-of (fn [response] (get-in response [:result :serverInfo]))]
    (is (not= "0.1.0" version))
    (is (not= "unknown" version) "the suite runs from a checkout, which has a VERSION file")
    (is (= version (:version (info-of (protocol/initialize-response 1)))))
    (is (= {:name protocol/server-name :version version}
           (get-in (protocol/discover-response 1)
                   [:result :_meta protocol/server-info-key])))))
