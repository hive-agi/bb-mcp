(ns bb-mcp.skills.frontmatter
  "SKILL.md frontmatter: split the YAML block from the body and read it.

   ClojureWasm, the default runtime, has no YAML library, so this reads the
   subset of YAML that skill frontmatter uses, and REFUSES everything else
   rather than guessing: a host re-parses SKILL.md with a real YAML parser
   and compares it field by field with the entry (SEP-2640), so a value read
   differently here would fail that check on the host.

   Read: block mappings, block sequences (of scalars or of mappings), flow
   sequences of scalars, the empty flow mapping {}, plain, single- and
   double-quoted scalars, literal (|) and folded (>) block scalars with a
   chomping indicator, and comments. Plain scalars resolve by the YAML 1.2
   core schema (null, booleans, integers, floats; anything else a string).
   Keys are strings. Refused, with the line number: tabs in indentation,
   anchors, aliases, tags, flow mappings, nested flow collections, a plain
   scalar holding ': ' (quote it), duplicate keys. Pure."
  (:require [clojure.string :as str]))

(defn- fail [n msg]
  (throw (ex-info (str "frontmatter line " n ": " msg) {:line n})))

(defn- after-value
  "Throw unless `rest`, what follows a complete value on its line, is
   blank or a comment."
  [n rest]
  (let [r (str/triml rest)]
    (when-not (or (= "" r) (and (str/starts-with? r "#") (not= r rest)))
      (fail n (str "unexpected text after a value: " (pr-str r))))))

(def ^:private escapes
  {\\ "\\" \" "\"" \/ "/" \n "\n" \t "\t" \r "\r" \b "\b" \f "\f" \0 "\u0000"})

(defn- double-quoted
  "[value rest] for `s` starting with a double quote."
  [n s]
  (loop [i 1 sb []]
    (when (>= i (count s))
      (fail n "unterminated double-quoted scalar (multi-line quoted scalars are not read)"))
    (let [c (nth s i)]
      (cond
        (= c \") [(apply str sb) (subs s (inc i))]
        (not= c \\) (recur (inc i) (conj sb c))
        :else
        (let [e (nth s (inc i) nil)]
          (cond
            (escapes e) (recur (+ i 2) (conj sb (escapes e)))
            (= e \u) (let [h (subs s (min (count s) (+ i 2)) (min (count s) (+ i 6)))
                           cp (when (re-matches #"[0-9a-fA-F]{4}" h) (Long/parseLong h 16))]
                       (when (or (nil? cp) (<= 0xD800 cp 0xDFFF))
                         (fail n "\\u escape must be four hex digits outside the surrogate range"))
                       (recur (+ i 6) (conj sb (str (char cp)))))
            :else (fail n (str "unsupported escape \\" e))))))))

(defn- single-quoted
  "[value rest] for `s` starting with a single quote."
  [n s]
  (loop [i 1 sb []]
    (when (>= i (count s))
      (fail n "unterminated single-quoted scalar (multi-line quoted scalars are not read)"))
    (let [c (nth s i)]
      (cond
        (not= c \') (recur (inc i) (conj sb c))
        (= \' (nth s (inc i) nil)) (recur (+ i 2) (conj sb \'))
        :else [(apply str sb) (subs s (inc i))]))))

(defn- resolve-plain
  "A plain scalar by the YAML 1.2 core schema."
  [n s]
  (cond
    (#{"" "~" "null" "Null" "NULL"} s) nil
    (#{"true" "True" "TRUE"} s) true
    (#{"false" "False" "FALSE"} s) false
    (re-matches #"[-+]?[0-9]+" s) (or (parse-long s) (fail n (str "integer out of range: " s)))
    (re-matches #"0o[0-7]+" s) (Long/parseLong (subs s 2) 8)
    (re-matches #"0x[0-9a-fA-F]+" s) (Long/parseLong (subs s 2) 16)
    (re-matches #"[-+]?(\.[0-9]+|[0-9]+(\.[0-9]*)?)([eE][-+]?[0-9]+)?" s) (parse-double s)
    (re-matches #"[-+]?\.(inf|Inf|INF)|\.(nan|NaN|NAN)" s) (fail n (str s " has no JSON form"))
    :else s))

(defn- plain-text
  "The text of a plain scalar `s` with its comment cut, refusing what a
   plain scalar cannot hold."
  [n s]
  (let [cut (or (str/index-of s " #") (count s))
        t (str/trim (subs s 0 cut))]
    (when (or (str/includes? t ": ") (str/ends-with? t ":"))
      (fail n (str "a plain value cannot contain ': '; quote it: " (pr-str t))))
    (when (some #(str/starts-with? t %) ["&" "*" "!" "%" "@" "`" "? " ": " "- " "{" "}" "]" ","])
      (fail n (str "anchors, aliases, tags, flow mappings and reserved indicators are not read: "
                   (pr-str t))))
    t))

(defn- flow-sequence
  "[vector rest] for `s` starting with `[`: scalars only."
  [n s]
  (loop [s (str/triml (subs s 1)) items []]
    (cond
      (str/starts-with? s "]") [items (subs s 1)]
      (= "" s) (fail n "unterminated flow sequence (multi-line flow sequences are not read)")
      :else
      (let [[v r] (case (first s)
                    \" (double-quoted n s)
                    \' (single-quoted n s)
                    (\[ \{) (fail n "nested flow collections are not read")
                    (let [end (min (or (str/index-of s ",") (count s))
                                   (or (str/index-of s "]") (count s)))]
                      [(resolve-plain n (plain-text n (subs s 0 end))) (subs s end)]))
            r (str/triml r)]
        (cond
          (str/starts-with? r ",") (recur (str/triml (subs r 1)) (conj items v))
          (str/starts-with? r "]") [(conj items v) (subs r 1)]
          :else (fail n "expected , or ] in a flow sequence"))))))

(defn- inline-value
  "{:value v :plain? bool} of the text after `key:` or `- ` on line `n`."
  [n s]
  (let [s (str/trim s)]
    (case (first s)
      nil {:value nil :plain? false}
      \# {:value nil :plain? false}
      \" (let [[v r] (double-quoted n s)] (after-value n r) {:value v :plain? false})
      \' (let [[v r] (single-quoted n s)] (after-value n r) {:value v :plain? false})
      \[ (let [[v r] (flow-sequence n s)] (after-value n r) {:value v :plain? false})
      \{ (if (re-matches #"\{\s*\}(\s+#.*)?" s)
           {:value {} :plain? false}
           (fail n "flow mappings are not read; use a block mapping"))
      {:value (resolve-plain n (plain-text n s)) :plain? true :text (plain-text n s)})))

(defn- line-info
  "{:n :indent :text :blank?} of raw line `raw` numbered `n`. Indentation is
   spaces only: a tab in it is refused, as YAML refuses it."
  [n raw]
  (let [indent (count (take-while #(= \space %) raw))
        text (str/trimr (subs raw indent))]
    (when (and (str/starts-with? text "\t") (not (str/blank? text)))
      (fail n "tabs are not allowed in indentation"))
    {:n n :indent indent :text text
     :blank? (or (str/blank? text) (str/starts-with? text "#"))}))

(defn- next-content
  "Index of the first non-blank, non-comment line of `lines` at or after `i`."
  [lines i]
  (or (first (filter #(not (:blank? (nth lines %))) (range i (count lines))))
      (count lines)))

(defn- seq-item? [text]
  (or (= "-" text) (str/starts-with? text "- ")))

(defn- split-key
  "[key rest] when `text` is a mapping entry `key: rest`, else nil."
  [n text]
  (case (first text)
    (\" \') (let [[k r] (if (= \" (first text)) (double-quoted n text) (single-quoted n text))]
              (when (or (= ":" r) (str/starts-with? r ": "))
                [k (subs r 1)]))
    (when-not (or (seq-item? text) (str/starts-with? text "#"))
      (let [idx (first (filter #(let [nxt (nth text (inc %) nil)]
                                  (and (= \: (nth text %)) (or (nil? nxt) (= \space nxt))))
                               (range (count text))))]
        (when idx
          (let [k (str/trim (subs text 0 idx))]
            (when (some #(str/starts-with? k %) ["? " "&" "*" "!" "[" "{"])
              (fail n (str "complex keys, anchors, aliases and tags are not read: " (pr-str k))))
            (when (seq k) [k (subs text (inc idx))])))))))

(defn- block-scalar
  "[value next-index] of the block scalar whose header `header` (`|` or `>`
   and its indicators) closes the line at index `i`, under a parent node
   indented `parent` spaces."
  [lines i parent header n]
  (let [[_ style c1 digit c2] (or (re-matches #"([|>])([-+]?)([1-9]?)([-+]?)(\s+#.*)?" header)
                                  (fail n (str "bad block scalar header: " (pr-str header))))
        chomp (str c1 c2)
        raws (loop [j (inc i) acc []]
               (if (>= j (count lines))
                 acc
                 (let [{:keys [indent text] :as l} (nth lines j)]
                   (if (or (str/blank? text) (> indent parent))
                     (recur (inc j) (conj acc l))
                     acc))))
        end (+ (inc i) (count raws))
        first-text (first (remove #(str/blank? (:text %)) raws))
        ci (if (seq digit) (+ parent (parse-long digit)) (if first-text (:indent first-text) (inc parent)))
        body (mapv (fn [{:keys [n indent text]}]
                     (cond
                       (str/blank? text) ""
                       (< indent ci) (fail n "a block scalar line is less indented than its first line")
                       (and (= style ">") (> indent ci))
                       (fail n "more-indented lines in a folded scalar are not read; use |")
                       :else (str (apply str (repeat (- indent ci) \space)) text)))
                   raws)
        trailing (count (take-while #(= "" %) (rseq body)))
        content (subvec body 0 (- (count body) trailing))
        text (if (= style "|")
               (str/join "\n" content)
               (reduce (fn [acc line]
                         (cond
                           (= "" line) (str acc "\n")
                           (or (= "" acc) (str/ends-with? acc "\n")) (str acc line)
                           :else (str acc " " line)))
                       "" content))
        value (case chomp
                "-" text
                "+" (str text (when (seq content) "\n") (apply str (repeat trailing "\n")))
                (if (seq content) (str text "\n") ""))]
    [value end]))

(declare node)

(defn- continued
  "[text next-index]: the plain scalar `text` from line index `i`, folded
   with the continuation lines indented more than `parent` that follow it."
  [lines i parent text]
  (loop [j (inc i) acc text breaks 0]
    (let [l (nth lines j nil)]
      (cond
        (nil? l) [acc j]
        (str/blank? (:text l)) (recur (inc j) acc (inc breaks))
        (<= (:indent l) parent) [acc j]
        :else
        (let [t (plain-text (:n l) (:text l))]
          (when (str/starts-with? (:text l) "#")
            (fail (:n l) "a comment cannot continue a plain scalar"))
          (recur (inc j)
                 (str acc (if (pos? breaks) (apply str (repeat breaks "\n")) " ") t)
                 0))))))

(defn- value-at
  "[value next-index] of the value after `key:` or `- ` (text `rest`) on
   line index `i`, owned by a node indented `parent` spaces."
  [lines i parent rest]
  (let [{:keys [n]} (nth lines i)
        r (str/trim rest)]
    (cond
      (or (str/starts-with? r "|") (str/starts-with? r ">"))
      (block-scalar lines i parent r n)

      (or (= "" r) (str/starts-with? r "#"))
      (let [j (next-content lines (inc i))
            l (nth lines j nil)]
        (if (and l (or (> (:indent l) parent)
                       (and (= (:indent l) parent) (seq-item? (:text l)))))
          (node lines j (:indent l))
          [nil (inc i)]))

      :else
      (let [{:keys [value plain? text]} (inline-value n r)]
        (if plain?
          (let [[t j] (continued lines i parent text)]
            [(if (= t text) value (resolve-plain n t)) j])
          [value (inc i)])))))

(defn- mapping
  "[map next-index] of the block mapping whose entries start at line index
   `i`, indented `indent` spaces."
  [lines i indent]
  (loop [i (next-content lines i) m {} order []]
    (let [l (nth lines i nil)]
      (if (or (nil? l) (< (:indent l) indent))
        [(with-meta m {::order order}) i]
        (let [{:keys [n text]} l]
          (when (> (:indent l) indent) (fail n "unexpected indentation"))
          (let [[k rest] (or (split-key n text)
                             (fail n (str "expected `key: value`, got " (pr-str text))))]
            (when (contains? m k) (fail n (str "duplicate key " (pr-str k))))
            (let [[v j] (value-at lines i indent rest)]
              (recur (next-content lines j) (assoc m k v) (conj order k)))))))))

(defn- sequence-node
  "[vector next-index] of the block sequence whose items start at line
   index `i`, indented `indent` spaces."
  [lines i indent]
  (loop [i (next-content lines i) items []]
    (let [l (nth lines i nil)]
      (if (or (nil? l) (< (:indent l) indent) (not (seq-item? (:text l))))
        [items i]
        (let [{:keys [n text]} l
              rest (if (= "-" text) "" (subs text 2))
              inner (+ indent 2 (count (take-while #(= \space %) rest)))
              rest (str/triml rest)]
          (if (split-key n rest)
            ;; `- key: value`: a mapping item whose first entry shares the line.
            (let [lines' (assoc lines i (assoc l :indent inner :text rest))
                  [v j] (mapping lines' i inner)]
              (recur (next-content lines j) (conj items v)))
            (let [[v j] (value-at lines i indent rest)]
              (recur (next-content lines j) (conj items v)))))))))

(defn- node
  "[value next-index] of the block node at line index `i`, indented `indent`."
  [lines i indent]
  (if (seq-item? (:text (nth lines i)))
    (sequence-node lines i indent)
    (mapping lines i indent)))

(defn parse-yaml
  "The frontmatter YAML text `yaml` as a map with string keys, in the subset
   this namespace reads. Line numbers in errors count the opening `---` as
   line 1. Throws ex-info (with :line) on anything outside the subset."
  [yaml]
  (let [raws (str/split (str yaml) #"\n" -1)
        ;; A final newline ends the last line; it does not start an empty
        ;; one. Counting it as a line would add one kept newline to a
        ;; trailing |+ block scalar that YAML does not have.
        raws (if (and (> (count raws) 1) (= "" (peek raws))) (pop raws) raws)
        lines (into [] (map-indexed (fn [i raw] (line-info (+ 2 i) raw))) raws)
        start (next-content lines 0)]
    (if (= start (count lines))
      {}
      (let [l (nth lines start)]
        (when (pos? (:indent l)) (fail (:n l) "the frontmatter mapping must start at column 0"))
        (when (seq-item? (:text l)) (fail (:n l) "the frontmatter must be a mapping"))
        (let [[m j] (mapping lines start 0)]
          (when (< j (count lines))
            (fail (:n (nth lines j)) "unexpected text after the frontmatter mapping"))
          m)))))

(defn split
  "{:yaml text :body text} of a SKILL.md `text`, whose first line must be
   `---` and whose YAML ends at the next line that is `---`. Line numbers in
   later errors count from the opening `---` as line 1. Throws when the
   block is missing or never closed."
  [text]
  (let [lines (str/split (str/replace (str text) "\r\n" "\n") #"\n" -1)]
    (when-not (= "---" (str/trimr (first lines)))
      (throw (ex-info "SKILL.md must start with YAML frontmatter (---)" {:line 1})))
    (let [close (first (keep-indexed (fn [i l] (when (and (pos? i) (= "---" (str/trimr l))) i))
                                     lines))]
      (when-not close
        (throw (ex-info "SKILL.md frontmatter is not closed with ---" {:line 1})))
      {:yaml (str/join "\n" (subvec lines 1 close))
       :body (str/join "\n" (subvec lines (inc close)))})))

(defn read-skill-md
  "{:frontmatter map :body text} of SKILL.md `text`. Throws ex-info on
   missing, unclosed or unreadable frontmatter."
  [text]
  (let [{:keys [yaml body]} (split text)]
    {:frontmatter (parse-yaml yaml) :body body}))
