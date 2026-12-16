(ns bb-mcp.skills.sha256
  "SHA-256 (FIPS 180-4) over raw bytes, in portable Clojure.

   The skills extension (SEP-2640) publishes `sha256:<hex>` digests of each
   file's raw bytes. ClojureWasm, the default runtime, has no
   java.security.MessageDigest, so the digest is computed here with 32-bit
   arithmetic on longs. Pure: bytes in, 64 lowercase hex characters out.")

(def ^:private k
  [0x428a2f98 0x71374491 0xb5c0fbcf 0xe9b5dba5 0x3956c25b 0x59f111f1 0x923f82a4 0xab1c5ed5
   0xd807aa98 0x12835b01 0x243185be 0x550c7dc3 0x72be5d74 0x80deb1fe 0x9bdc06a7 0xc19bf174
   0xe49b69c1 0xefbe4786 0x0fc19dc6 0x240ca1cc 0x2de92c6f 0x4a7484aa 0x5cb0a9dc 0x76f988da
   0x983e5152 0xa831c66d 0xb00327c8 0xbf597fc7 0xc6e00bf3 0xd5a79147 0x06ca6351 0x14292967
   0x27b70a85 0x2e1b2138 0x4d2c6dfc 0x53380d13 0x650a7354 0x766a0abb 0x81c2c92e 0x92722c85
   0xa2bfe8a1 0xa81a664b 0xc24b8b70 0xc76c51a3 0xd192e819 0xd6990624 0xf40e3585 0x106aa070
   0x19a4c116 0x1e376c08 0x2748774c 0x34b0bcb5 0x391c0cb3 0x4ed8aa4a 0x5b9cca4f 0x682e6ff3
   0x748f82ee 0x78a5636f 0x84c87814 0x8cc70208 0x90befffa 0xa4506ceb 0xbef9a3f7 0xc67178f2])

(def ^:private h0
  [0x6a09e667 0xbb67ae85 0x3c6ef372 0xa54ff53a 0x510e527f 0x9b05688c 0x1f83d9ab 0x5be0cd19])

(defn- u32 [x] (bit-and x 0xffffffff))

;; cljw's bit-or and bit-xor take exactly two arguments, so the three- and
;; four-way forms the algorithm needs are spelled with reduce.
(defn- or* [& xs] (reduce bit-or xs))
(defn- xor* [& xs] (reduce bit-xor xs))

(defn- rotr [x n]
  (u32 (bit-or (unsigned-bit-shift-right x n) (bit-shift-left x (- 32 n)))))

(defn- padded
  "The message `bs` (a seq of byte values, signed or unsigned) as unsigned
   ints 0..255, padded to a multiple of 64 bytes with its bit length."
  [bs]
  (let [msg (mapv #(bit-and (long %) 0xff) bs)
        n (count msg)
        zeros (mod (- 55 n) 64)
        bits (* 8 n)]
    (-> msg
        (conj 0x80)
        (into (repeat zeros 0))
        (into (map #(bit-and (unsigned-bit-shift-right bits (* 8 %)) 0xff))
              (range 7 -1 -1)))))

(defn- schedule
  "The 64-word message schedule of the 64-byte block at `offset` of `m`."
  [m offset]
  (let [w (mapv (fn [i]
                  (let [j (+ offset (* 4 i))]
                    (or* (bit-shift-left (nth m j) 24)
                            (bit-shift-left (nth m (+ j 1)) 16)
                            (bit-shift-left (nth m (+ j 2)) 8)
                            (nth m (+ j 3)))))
                (range 16))]
    (loop [w w i 16]
      (if (= i 64)
        w
        (let [w15 (nth w (- i 15))
              w2 (nth w (- i 2))
              s0 (xor* (rotr w15 7) (rotr w15 18) (unsigned-bit-shift-right w15 3))
              s1 (xor* (rotr w2 17) (rotr w2 19) (unsigned-bit-shift-right w2 10))]
          (recur (conj w (u32 (+ (nth w (- i 16)) s0 (nth w (- i 7)) s1))) (inc i)))))))

(defn- compress
  "The hash state `h` after the 64-byte block at `offset` of `m`."
  [h m offset]
  (let [w (schedule m offset)]
    (loop [i 0 a (h 0) b (h 1) c (h 2) d (h 3) e (h 4) f (h 5) g (h 6) hh (h 7)]
      (if (= i 64)
        (mapv #(u32 (+ %1 %2)) h [a b c d e f g hh])
        (let [s1 (xor* (rotr e 6) (rotr e 11) (rotr e 25))
              ch (bit-xor (bit-and e f) (bit-and (bit-xor e 0xffffffff) g))
              t1 (u32 (+ hh s1 ch (nth k i) (nth w i)))
              s0 (xor* (rotr a 2) (rotr a 13) (rotr a 22))
              maj (xor* (bit-and a b) (bit-and a c) (bit-and b c))
              t2 (u32 (+ s0 maj))]
          (recur (inc i) (u32 (+ t1 t2)) a b c (u32 (+ d t1)) e f g))))))

(defn hex
  "Lowercase hex SHA-256 of the bytes `bs` (a byte array or a seq of byte
   values): 64 characters."
  [bs]
  (let [m (padded (seq bs))
        h (reduce #(compress %1 m %2) h0 (range 0 (count m) 64))]
    (apply str (map #(format "%08x" %) h))))
