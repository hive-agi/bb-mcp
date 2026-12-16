(ns sha-probe
  "Probe: bb-mcp.skills.sha256 against the FIPS vectors and the spec example.
   Run: cljw -cp src dev/sha_probe.clj, or bb -cp src dev/sha_probe.clj."
  (:require [bb-mcp.skills.sha256 :as sha]))

(defn utf8 [s] (.getBytes s "UTF-8"))

(doseq [[label input want]
        [["empty" "" "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"]
         ["abc" "abc" "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"]
         ["448-bit" "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
          "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"]
         ["spec invoice.md" "# Invoice\n\nCustomer:\nAmount:\n"
          "61f4ea6d2c75fde1b4977219e7e3107d491c3c26aefb6686e84d6281c088d9ee"]]]
  (let [got (sha/hex (utf8 input))]
    (println (if (= got want) "OK  " "FAIL") label got)))

(let [big (byte-array (repeat 100000 (byte 97)))
      t0 (System/currentTimeMillis)]
  (sha/hex big)
  (println "100KB ms" (- (System/currentTimeMillis) t0)))
