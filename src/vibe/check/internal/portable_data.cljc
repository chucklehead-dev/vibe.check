(ns vibe.check.internal.portable-data
  "Bounded validation and sizing of portable EDN-shaped data.

  Ported from jolt-hegel's hegel.internal.portable-data and the encoder of
  hegel.internal.portable-edn, which stay as they are there. Callers supply
  their limits and an `(fn [path reason] ...)` failure policy that must throw,
  so this mechanic imposes no public error namespace."
  (:require [clojure.string :as str]))

(def limits
  "The limits jolt-hegel uses for replay bundles and stateful journals."
  {:max-text-chars 262144
   :max-depth 32
   :max-nodes 8192
   :max-string-chars 8192})

(defn- code-unit [c]
  #?(:cljs (.charCodeAt c 0)
     :default (int c)))

(defn text-size
  "Count UTF-16 code units consistently, including on codepoint-indexed Jolt."
  [text]
  (reduce (fn [size c] (+ size (if (> (code-unit c) 65535) 2 1))) 0 text))

(defn utf-8-size
  "The number of octets `text` occupies in UTF-8, on every host. A surrogate
  pair (a host that indexes UTF-16 code units) counts as one 4-octet code
  point; a lone surrogate counts as the 3-octet replacement character."
  [text]
  (loop [i 0 size 0]
    (if (>= i (count text))
      size
      (let [u (code-unit (nth text i))]
        (cond
          (< u 0x80) (recur (inc i) (+ size 1))
          (< u 0x800) (recur (inc i) (+ size 2))
          (and (<= 0xD800 u 0xDBFF) (< (inc i) (count text))
               (<= 0xDC00 (code-unit (nth text (inc i))) 0xDFFF))
          (recur (+ i 2) (+ size 4))
          (< u 0x10000) (recur (inc i) (+ size 3))
          :else (recur (inc i) (+ size 4)))))))

(def ^:private min-int64 -9223372036854775808)
(def ^:private max-uint64 #?(:cljs 18446744073709551615 :default 18446744073709551615N))

(defn- record-value? [value]
  #?(:jank (do value false)
     :default (record? value)))

(defn- finite-floating? [value]
  #?(:cljs (and (number? value) (not (integer? value)) (js/isFinite value))
     :default (and (or (double? value) (float? value))
                   (= value value)
                   (not= value ##Inf)
                   (not= value ##-Inf))))

(defn- portable-scalar? [value]
  (or (nil? value)
      (true? value)
      (false? value)
      (string? value)
      (keyword? value)
      (and (integer? value) (<= min-int64 value max-uint64))
      (finite-floating? value)))

(defn- consume-node! [path depth nodes limits invalid!]
  (when (> depth (:max-depth limits))
    (invalid! path :max-depth))
  (let [nodes (inc nodes)]
    (when (> nodes (:max-nodes limits))
      (invalid! path :max-nodes))
    nodes))

(defn- consume-text! [path text-chars value limits invalid!]
  (when (> (count value) (:max-string-chars limits))
    (invalid! path :max-string-chars))
  (let [length (text-size value)
        text-chars (+ text-chars length)]
    (when (str/includes? value "\u0000")
      (invalid! path :nul-string))
    (when (> length (:max-string-chars limits))
      (invalid! path :max-string-chars))
    (when (> text-chars (:max-text-chars limits))
      (invalid! path :max-text-chars))
    text-chars))

(defn validated-node-count
  "Validate a portable value and return the number of nodes it occupies."
  [value limits invalid!]
  (loop [frames (list [:value [] value 0])
         nodes 0
         text-chars 0]
    (if-let [[kind path item depth index] (first frames)]
      (let [frames (next frames)]
        (case kind
          :value
          (let [nodes (consume-node! path depth nodes limits invalid!)]
            (cond
              (record-value? item) (invalid! path :opaque-value)
              (map? item)
              (recur (conj frames [:map path (seq item) (inc depth) 0])
                     nodes text-chars)

              (vector? item)
              (recur (conj frames [:vector path item (inc depth) 0])
                     nodes text-chars)

              (string? item)
              (recur frames nodes
                     (consume-text! path text-chars item limits invalid!))

              (keyword? item)
              ;; Keywords are serialized as text too.
              (recur frames nodes
                     (consume-text! path text-chars (str item) limits invalid!))

              (portable-scalar? item)
              (recur frames nodes text-chars)

              :else
              (invalid! path :opaque-value)))

          :map
          (if-let [entry (first item)]
            (let [[key value] entry
                  entry-path (conj path :entry index)]
              (recur (list* [:value (conj entry-path :key) key depth]
                            [:value (conj entry-path :value) value depth]
                            [:map path (next item) depth (inc index)]
                            frames)
                     nodes text-chars))
            (recur frames nodes text-chars))

          :vector
          (if (< index (count item))
            (recur (list* [:value (conj path index) (nth item index) depth]
                          [:vector path item depth (inc index)]
                          frames)
                   nodes text-chars)
            (recur frames nodes text-chars))))
      nodes)))

(defn validate!
  "Iteratively validate portable maps, vectors, and scalar data. Lists, sets,
  lazy seqs, records, and opaque host values are rejected."
  [value limits invalid!]
  (validated-node-count value limits invalid!)
  value)

(defn canonical
  "A copy of validated portable data built afresh, so no map, vector or key
  carries metadata (which can hold any host object) from the original."
  [value]
  (cond
    (map? value) (into {} (map (fn [[k v]] [(canonical k) (canonical v)])) value)
    (vector? value) (into [] (map canonical) value)
    :else value))

(defn- scalar-text [value]
  (binding [*print-meta* false *print-readably* true
            *print-length* nil *print-level* nil]
    (pr-str #?(:cljs value :default (if (float? value) (double value) value)))))

(defn encode
  "Encode validated portable data as EDN text, bounded by :max-text-chars.
  Its size in UTF-8 is what journals budget. Maps are written in the host's
  iteration order, which does not change the size."
  [value limits invalid!]
  (validate! value limits invalid!)
  ;; `pending` is a stack: a list, never a lazy concatenation, which would nest
  ;; once per collection and overflow the stack within :max-nodes.
  (loop [pending (list [:value value]) fragments [] length 0]
    (if-let [[kind value] (first pending)]
      (let [pending (rest pending)
            push (fn [items] (into pending (rseq items)))]
        (cond
          (= kind :text)
          (let [length (+ length (text-size value))]
            (when (> length (:max-text-chars limits))
              (invalid! [] :max-text-chars))
            (recur pending (conj fragments value) length))

          (map? value)
          (recur (push (-> [[:text "{"]]
                           (into (mapcat (fn [[k v]]
                                           [[:value k] [:text " "]
                                            [:value v] [:text " "]]))
                                 value)
                           (conj [:text "}"])))
                 fragments length)

          (vector? value)
          (recur (push (-> [[:text "["]]
                           (into (mapcat (fn [v] [[:value v] [:text " "]])) value)
                           (conj [:text "]"])))
                 fragments length)

          :else
          (recur (conj pending [:text (scalar-text value)]) fragments length)))
      (str/join fragments))))
