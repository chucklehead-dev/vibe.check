(ns vibe.check.internal.event-id
  "Canonical scalar ordering for operation ids, shared by trace rules."
  (:refer-clojure :exclude [key]))

(defn key
  "A sortable text key for a portable scalar operation id, or nil for any
  other value. Integers sort before strings, keywords and symbols; within a
  kind, ids sort by their printed spelling, not numerically."
  [operation-id]
  (cond
    (integer? operation-id) (str "0:" operation-id)
    (string? operation-id) (str "1:" (pr-str operation-id))
    (keyword? operation-id) (str "2:" (pr-str operation-id))
    (symbol? operation-id) (str "3:" (pr-str operation-id))
    :else nil))
