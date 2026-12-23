(ns vibe.check.gen
  "Generator values: engine-independent structural descriptions.

  A generator is a structural description: a vector whose head names the
  combinator. Each engine compiles descriptions into its own generators and may
  refuse one it cannot implement faithfully. Function-valued arguments (fmap,
  bind, such-that) are carried as-is; their shrinking and distribution are not
  portable, only their domain."
  (:refer-clojure :exclude [boolean double vector set hash-map]))

(def heads
  "Every description head v0.1 knows, with the argument shape it needs."
  #{:integer :boolean :double :string :elements :just :one-of :tuple :vector
    :set :hash-map :map-of :recursive :fmap :bind :such-that :native})

(defn generator? [x] (and (vector? x) (contains? heads (first x))))

(defn integer [lo hi] [:integer lo hi])
(def boolean [:boolean])
(defn double
  "Doubles in [:min, :max]. Values are finite unless the options allow more:
  `:infinity? true` admits an infinity on each unbounded side, and
  `:nan? true` admits NaN when neither bound is given."
  ([] (double {}))
  ([opts] [:double opts]))
(defn string
  "Strings of `:min-size` to `:max-size` code points, each in
  [`:min-codepoint`, `:max-codepoint`] (default the whole Unicode range).
  Surrogate code points (U+D800 to U+DFFF) are never generated, so every
  value is valid text on every host."
  ([] (string {}))
  ([opts] [:string opts]))
(defn elements [values] [:elements (vec values)])
(defn just [value] [:just value])
(defn one-of
  "A value from one of a non-empty collection of descriptions."
  [gens] [:one-of (vec gens)])
(defn optional
  "nil or a value from g."
  [g] (one-of [(just nil) g]))
(defn tuple [& gens] (into [:tuple] gens))
(defn vector
  ([g] (vector g {}))
  ([g opts] [:vector g opts]))
(defn set
  ([g] (set g {}))
  ([g opts] [:set g opts]))
(defn hash-map
  "Fixed keys, one generator per key."
  [m] [:hash-map m])
(defn map-of
  "Maps of `:min-size` to `:max-size` entries with keys from `kg` and values
  from `vg`. The key domain must hold at least `:min-size` distinct keys."
  ([kg vg] (map-of kg vg {}))
  ([kg vg opts] [:map-of kg vg opts]))
(defn recursive
  "Tree-shaped values. `branch-fn` takes a description that stands for a
  subtree and returns the description of one branch built from it; `leaf`
  describes the values at the bottom. `branch-fn` must be pure: it is called
  with `leaf` to check the branch before a run, and again by engines. Every value nests at most `:max-depth`
  branches (default 32). `:max-leaves` (default 100) bounds the leaves
  exactly on engines that count them (Hegel); others keep trees small in
  their own way and may exceed it slightly."
  ([leaf branch-fn] (recursive leaf branch-fn {}))
  ([leaf branch-fn opts] [:recursive leaf branch-fn opts]))
(defn fmap [f g] [:fmap f g])
(defn bind
  "Draw from g, then from the description returned by (f value)."
  [g f] [:bind g f])
(defn such-that [pred g] [:such-that pred g])
(defn native
  "An engine-specific generator. Only the engine with this id can compile it."
  [engine-id native-gen] [:native engine-id native-gen])

(defn unsupported!
  "Signal from a compiler that it cannot implement `description` faithfully."
  [engine-id description reason]
  (throw (ex-info (str "engine " engine-id " cannot compile " (first description))
                  {:type ::unsupported-generator
                   :engine engine-id
                   :generator description
                   :reason reason})))

(defn invalid!
  [description reason]
  (throw (ex-info (str "invalid generator description: " reason)
                  {:type ::invalid-generator :generator description :reason reason})))

(def ^:private size-option-keys #{:min-size :max-size})

(defn- size-options! [d opts]
  (when-not (map? opts) (invalid! d :size-options-map-required))
  (when-let [unknown (seq (remove size-option-keys (keys opts)))]
    (invalid! d {:unknown-options (vec unknown)}))
  (doseq [k size-option-keys :when (contains? opts k)]
    (let [v (get opts k)]
      (when-not (and (integer? v) (not (neg? v))) (invalid! d {:option k :non-negative-integer-required v}))))
  (let [{:keys [min-size max-size]} opts]
    (when (and min-size max-size (> min-size max-size))
      (invalid! d :size-bounds))))

(defn- options! [d opts allowed]
  (when-not (map? opts) (invalid! d :options-map-required))
  (when-let [unknown (seq (remove allowed (keys opts)))]
    (invalid! d {:unknown-options (vec unknown)})))

(defn- non-negative-integer? [v] (and (integer? v) (not (neg? v))))

(defn- finite-number? [v]
  (and (number? v) #?(:cljs (js/isFinite v)
                      :default (not (or (Double/isNaN (clojure.core/double v))
                                        (Double/isInfinite (clojure.core/double v)))))))

(defn- double-options! [d opts]
  (options! d opts #{:min :max :nan? :infinity?})
  (doseq [k [:min :max] :when (some? (get opts k))]
    (when-not (finite-number? (get opts k)) (invalid! d {:option k :finite-number-required (get opts k)})))
  (doseq [k [:nan? :infinity?] :when (contains? opts k)]
    (when-not (boolean? (get opts k)) (invalid! d {:option k :boolean-required (get opts k)})))
  (let [{:keys [min max nan? infinity?]} opts]
    (when (and (some? min) (some? max) (> min max)) (invalid! d :double-bounds))
    (when (and nan? (or (some? min) (some? max))) (invalid! d :nan-with-bounds))
    (when (and infinity? (some? min) (some? max)) (invalid! d :infinity-with-both-bounds))))

(def max-codepoint
  "The largest Unicode code point."
  0x10FFFF)

(defn surrogate? [cp] (<= 0xD800 cp 0xDFFF))

(defn- string-options! [d opts]
  (size-options! d (select-keys opts size-option-keys))
  (options! d opts #{:min-size :max-size :min-codepoint :max-codepoint})
  (doseq [k [:min-codepoint :max-codepoint] :when (contains? opts k)]
    (let [v (get opts k)]
      (when-not (and (integer? v) (<= 0 v max-codepoint))
        (invalid! d {:option k :codepoint-required v}))))
  (let [lo (get opts :min-codepoint 0) hi (get opts :max-codepoint max-codepoint)]
    (when (> lo hi) (invalid! d :codepoint-bounds))
    ;; Surrogates are never generated, so a range of surrogates alone holds
    ;; no character. Engines refuse an empty alphabet, so refuse it here.
    (when (and (<= 0xD800 lo) (<= hi 0xDFFF))
      (invalid! d :only-surrogate-codepoints))))

(defn- recursive-options! [d opts]
  (options! d opts #{:max-depth :max-leaves})
  (when (contains? opts :max-depth)
    (when-not (non-negative-integer? (:max-depth opts))
      (invalid! d {:option :max-depth :non-negative-integer-required (:max-depth opts)})))
  ;; Every tree has at least one leaf.
  (when (contains? opts :max-leaves)
    (when-not (and (integer? (:max-leaves opts)) (pos? (:max-leaves opts)))
      (invalid! d {:option :max-leaves :positive-integer-required (:max-leaves opts)}))))

(defn- arity! [d n]
  (when-not (= n (count (rest d))) (invalid! d {:arity-required n})))

(defn check-node!
  "Validate one description node's own arguments, not its children. Children
  are validated when the walk reaches them."
  [d]
  (when-not (generator? d) (invalid! d :unknown-head))
  (let [[head & args] d]
    (case head
      :integer (do (arity! d 2)
                   (let [[lo hi] args]
                     (when-not (and (integer? lo) (integer? hi) (<= lo hi))
                       (invalid! d :integer-bounds))))
      :boolean (arity! d 0)
      :double (do (arity! d 1) (double-options! d (first args)))
      :string (do (arity! d 1) (string-options! d (first args)))
      :elements (do (arity! d 1)
                    (when-not (and (sequential? (first args)) (seq (first args)))
                      (invalid! d :non-empty-elements-required)))
      :just (arity! d 1)
      :one-of (do (arity! d 1)
                  (when-not (and (vector? (first args)) (seq (first args)))
                    (invalid! d :non-empty-generators-required)))
      :tuple nil
      (:vector :set) (do (arity! d 2) (size-options! d (second args)))
      :hash-map (do (arity! d 1)
                    (when-not (map? (first args)) (invalid! d :map-of-generators-required)))
      :map-of (do (arity! d 3) (size-options! d (nth args 2)))
      :recursive (do (arity! d 3)
                     (when-not (fn? (second args)) (invalid! d :function-required))
                     (recursive-options! d (nth args 2)))
      (:fmap :such-that) (do (arity! d 2)
                             (when-not (fn? (first args)) (invalid! d :function-required)))
      :bind (do (arity! d 2)
                (when-not (fn? (second args)) (invalid! d :function-required)))
      :native (do (arity! d 2)
                  (when-not (keyword? (first args)) (invalid! d :engine-id-required)))))
  d)

(defn children
  "The child descriptions of a node that are known before generation."
  [[head & args]]
  (case head
    :one-of (first args)
    :tuple args
    (:vector :set) [(first args)]
    :hash-map (vals (first args))
    :map-of [(first args) (second args)]
    :recursive [(first args)]
    (:fmap :such-that) [(second args)]
    :bind [(first args)]
    []))

(defn- sample-branch
  "One branch of a :recursive description. A leaf is the smallest subtree, so
  the branch over it is a description in its own right."
  [[_ leaf branch-fn]]
  (branch-fn leaf))

(defn check-description!
  "Validate a whole description tree, a :recursive description's branch
  included. A bind result is only known during generation; compile-with
  validates it when it is produced."
  [d]
  (check-node! d)
  (doseq [child (children d)] (check-description! child))
  (when (= :recursive (first d)) (check-description! (sample-branch d)))
  d)

(defn native-compiler
  "The :native compiler for an engine: it returns the wrapped generator when
  the description names `engine-id`, and refuses any other engine's native
  generator with reason :foreign-native-generator."
  [engine-id]
  (fn [[_ owner native-gen :as d] _]
    (if (= engine-id owner)
      native-gen
      (unsupported! engine-id d :foreign-native-generator))))

(def default-recursion
  "The :recursive options an engine applies when a description omits them."
  {:max-depth 32 :max-leaves 100})

(defn codepoint-range
  "The number of non-surrogate code points in a :string description's range,
  and a function from an index below that number to its code point, for
  engines that build strings from integers."
  [opts]
  (let [lo (get opts :min-codepoint 0)
        hi (get opts :max-codepoint max-codepoint)
        below-surrogates (max 0 (- (min hi 0xD7FF) lo -1))
        above-start (max lo 0xE000)
        above-surrogates (max 0 (- hi above-start -1))]
    [(+ below-surrogates above-surrogates)
     (fn [i] (if (< i below-surrogates)
               (+ lo i)
               (+ above-start (- i below-surrogates))))]))

(defn codepoints->string
  "The string of a sequence of non-surrogate code points, on every host."
  [cps]
  #?(:cljs (apply js/String.fromCodePoint cps)
     :jolt (apply str (map char cps))
     :default (let [sb (StringBuilder.)]
                (doseq [cp cps] (.appendCodePoint sb (int cp)))
                (str sb))))

(defn string->codepoints
  "The code points of a string, on every host."
  [s]
  #?(:cljs (mapv #(.codePointAt % 0) (js/Array.from s))
     :jolt (mapv int s)
     :default (vec (.toArray (.codePoints ^String s)))))

(defn invalid-generator? [e] (= ::invalid-generator (:type (ex-data e))))
(defn unsupported-generator? [e] (= ::unsupported-generator (:type (ex-data e))))

(defn- check-results
  "`d` with the function that produces further descriptions, if it has one,
  validating each description it returns."
  [d]
  (case (first d)
    :bind (update d 2 #(comp check-description! %))
    :recursive (update d 2 #(comp check-description! %))
    d))

(defn compile-with
  "Walk a description with an engine's compilers. `compilers` maps a head to
  (fn [description compile-child] engine-generator). The whole tree is
  validated before any compiler runs, so a malformed child never reaches an
  engine as an ordinary exception. Descriptions that `bind` and `recursive`
  functions return are validated once each, as they are produced.

  A :recursive branch is also compiled here once, so a branch the engine
  refuses is refused before the run even if the engine compiles branches
  while it generates."
  [engine-id compilers description]
  (check-description! description)
  (letfn [(walk [d]
            (if-let [f (get compilers (first d))]
              (do (when (= :recursive (first d)) (walk (sample-branch d)))
                  (f (check-results d) walk))
              (unsupported! engine-id d :no-compiler)))]
    (walk description)))

(defn structure
  "Description with functions and native generators replaced by placeholders, for
  fingerprints. Changing a function body does not change the structure: bump
  the property's :revision instead."
  [d]
  (cond
    (fn? d) :vibe.check/fn
    (and (vector? d) (= :native (first d))) [:native (second d) :vibe.check/native]
    (vector? d) (mapv structure d)
    (map? d) (into {} (map (fn [[k v]] [k (structure v)])) d)
    :else d))
