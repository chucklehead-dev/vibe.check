(ns vibe.check.malli
  "Malli schemas as vibe.check generators.

    (require '[vibe.check.malli :as vm])

    (prop/for-all {:id \"user/roundtrip\"} [u (vm/generator User)]
      (= u (decode (encode u))))

  `generator` turns a schema into an ordinary vibe.check generator
  description, so any engine runs it: test.check, Hegel or hegel-clj, on every
  host where Malli runs. Each engine shrinks the value with its own
  shrinking. Only a bounded subset of Malli is supported, and every value is
  generated from the schema's structure, never filtered: a schema outside the
  subset is refused when `generator` is called, not discovered during a run.

  Malli is not a dependency of the vibe.check core. This module depends on
  `metosin/malli`."
  (:require [malli.core :as m]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]))

(def ^:private default-config
  {:default-max-size 100 :max-depth 32 :max-leaves 100})

(def ^:private generated-value-origin "vibe.check.malli/generated-value")

(def ^:private int-min
  "The smallest integer every engine draws on this host: 64-bit, or the safe
  integers on JavaScript hosts."
  #?(:cljs (- (dec (Math/pow 2 53))) :default -9223372036854775808))

(def ^:private int-max
  #?(:cljs (dec (Math/pow 2 53)) :default 9223372036854775807))

(def ^:private double-max 1.7976931348623157E308)

(def ^:private size-max
  "The largest size bound. Sizes are counts of real values, so bounds past
  this are configuration mistakes rather than meaningful limits."
  int-max)

(defn- adapter-error [type message form path data]
  (throw (ex-info message (merge {:type type :path path :form form} data))))

(defn- unsupported-schema! [form path ast message]
  (adapter-error ::unsupported-schema message form path {:schema-type (:type ast)}))

(defn- unsupported-property! [form path property value]
  (adapter-error ::unsupported-property (str "unsupported Malli property " property)
                 form (conj path :properties property)
                 {:property property :value value}))

(defn- validate-properties! [form path properties allowed]
  (doseq [[property value] properties]
    (when-not (contains? allowed property)
      (unsupported-property! form path property value)))
  properties)

(defn- size? [value]
  (and (integer? value) (<= 0 value size-max)))

(defn- size-bounds [form path properties fallback-max]
  (validate-properties! form path properties #{:min :max})
  (let [minimum (if (contains? properties :min) (:min properties) 0)
        maximum (if (contains? properties :max)
                  (:max properties)
                  (when (integer? minimum) (max minimum fallback-max)))]
    (when-not (and (size? minimum) (size? maximum) (<= minimum maximum))
      (adapter-error ::invalid-property
                     "Malli size bounds must be non-negative integers with min <= max"
                     form path {:min minimum :max maximum}))
    {:min-size minimum :max-size maximum}))

(defn- numeric-bounds [form path properties integer-bounds?]
  (validate-properties! form path properties #{:min :max})
  (let [[default-min default-max] (if integer-bounds? [int-min int-max] [(- double-max) double-max])
        minimum (if (contains? properties :min) (:min properties) default-min)
        maximum (if (contains? properties :max) (:max properties) default-max)
        valid-bound? (if integer-bounds?
                       #(and (integer? %) (<= int-min % int-max))
                       #(and (number? %) (<= (- double-max) % double-max)))]
    (when-not (and (valid-bound? minimum) (valid-bound? maximum) (<= minimum maximum))
      (adapter-error ::invalid-property
                     (if integer-bounds?
                       "Malli integer bounds must be integers every engine can draw, with min <= max"
                       "Malli double bounds must be finite numbers with min <= max")
                     form path {:min minimum :max maximum}))
    [minimum maximum]))

(declare ast-generator)

(defn- children-generators [form path ast config refs]
  (mapv (fn [index child] (ast-generator form (conj path :children index) child config refs))
        (range)
        (:children ast)))

(defn- map-generator [form path ast config refs]
  (let [properties (validate-properties! form path (:properties ast) #{:closed})]
    (when-not (true? (:closed properties))
      (unsupported-schema! form path ast "only closed Malli maps are supported"))
    (let [entries (sort-by (fn [[_ entry]] (:order entry)) (:keys ast))
          entry-generators
          (mapv
           (fn [[k {:keys [properties value]}]]
             (when (= k ::m/default)
               (unsupported-schema! form (conj path :keys k) ast
                                    "default Malli map entries are not supported"))
             (let [entry-path (conj path :keys k)
                   optional (:optional (validate-properties! form entry-path properties #{:optional}))
                   _ (when-not (or (nil? optional) (boolean? optional))
                       (adapter-error ::invalid-property "Malli map entry :optional must be boolean"
                                      form (conj entry-path :properties :optional)
                                      {:property :optional :value optional}))
                   present (gen/fmap (fn [v] [true k v])
                                     (ast-generator form (conj entry-path :value) value config refs))]
               (if optional
                 (gen/one-of [(gen/just [false k nil]) present])
                 present)))
           entries)]
      (gen/fmap (fn [generated]
                  (reduce (fn [result [present? k v]] (if present? (assoc result k v) result))
                          {}
                          generated))
                (apply gen/tuple entry-generators)))))

(defn- ast-generator [form path ast {:keys [default-max-size] :as config} refs]
  ;; Malli lifts :registry out of :properties into the AST node. A recursive
  ;; root is handled before this walk, so a registry anywhere else is refused
  ;; rather than silently dropped. A reference reports its own problem.
  (let [properties (:properties ast)
        type (:type ast)]
    (when (and (not= :ref type) (contains? ast :registry))
      (unsupported-property! form path :registry (:registry ast)))
    (case type
      :nil (do (validate-properties! form path properties #{})
               (gen/just nil))
      :boolean (do (validate-properties! form path properties #{})
                   gen/boolean)
      :int (let [[lo hi] (numeric-bounds form path properties true)]
             (gen/integer lo hi))
      :double (let [[lo hi] (numeric-bounds form path properties false)]
                (gen/double {:min lo :max hi}))
      ;; Malli on the JVM measures strings in UTF-16 code units, and other
      ;; hosts in code points. Restricting to the Basic Multilingual Plane
      ;; makes the two agree, so a schema means the same on every host.
      :string (gen/string (assoc (size-bounds form path properties default-max-size)
                                 :max-codepoint 0xFFFF))
      := (do (validate-properties! form path properties #{})
             (gen/just (:value ast)))
      :enum (do (validate-properties! form path properties #{})
                (gen/elements (:values ast)))
      :maybe (do (validate-properties! form path properties #{})
                 (gen/optional (ast-generator form (conj path :child) (:child ast) config refs)))
      :or (do (validate-properties! form path properties #{})
              (gen/one-of (children-generators form path ast config refs)))
      :tuple (do (validate-properties! form path properties #{})
                 (apply gen/tuple (children-generators form path ast config refs)))
      (:vector :sequential)
      (gen/vector (ast-generator form (conj path :child) (:child ast) config refs)
                  (size-bounds form path properties default-max-size))
      :set (gen/set (ast-generator form (conj path :child) (:child ast) config refs)
                    (size-bounds form path properties default-max-size))
      :map-of (let [bounds (size-bounds form path properties default-max-size)]
                (gen/map-of (ast-generator form (conj path :key) (:key ast) config refs)
                            (ast-generator form (conj path :value) (:value ast) config refs)
                            bounds))
      :map (map-generator form path ast config refs)
      :ref (if (and (not (contains? ast :registry)) (contains? refs (:value ast)))
             (get refs (:value ast))
             (unsupported-schema! form path ast "only the active self-reference is supported"))
      (unsupported-schema! form path ast (str "unsupported Malli schema type " type)))))

(defn- contains-ref? [ast reference]
  (boolean
   (or (and (= :ref (:type ast)) (= reference (:value ast)))
       (some #(contains-ref? % reference) (:children ast))
       (some-> (:child ast) (contains-ref? reference))
       (some-> (:key ast) (contains-ref? reference))
       (let [v (:value ast)] (and (map? v) (contains-ref? v reference)))
       (some (fn [[_ entry]] (contains-ref? (:value entry) reference)) (:keys ast)))))

(defn- recursive-root [form ast]
  (let [[registry reference]
        (case (:type ast)
          :ref (do (validate-properties! form [] (:properties ast) #{})
                   [(:registry ast) (:value ast)])
          :schema (let [child (:child ast)]
                    (when (= :ref (:type child))
                      (validate-properties! form [] (:properties ast) #{})
                      (validate-properties! form [:child] (:properties child) #{})
                      [(:registry ast) (:value child)]))
          nil)]
    (when registry
      (when-not (= #{reference} (set (keys registry)))
        (unsupported-schema! form [:registry] ast
                             "recursive Malli schemas require exactly one registry entry"))
      (let [definition (get registry reference)]
        (when-not (= :or (:type definition))
          (unsupported-schema! form [:registry reference] ast
                               "recursive Malli schemas require an :or definition at the root"))
        {:reference reference :definition definition :path [:registry reference]}))))

(defn- recursive-generator [form {:keys [reference definition path]} {:keys [max-depth max-leaves] :as config}]
  (validate-properties! form path (:properties definition) #{})
  (let [branches (map-indexed vector (:children definition))
        recursive-branches (filter (fn [[_ b]] (contains-ref? b reference)) branches)
        leaf-branches (remove (fn [[_ b]] (contains-ref? b reference)) branches)]
    (when (empty? leaf-branches)
      (unsupported-schema! form path definition
                           "recursive Malli schemas require at least one nonrecursive :or branch"))
    (when (empty? recursive-branches)
      (unsupported-schema! form path definition
                           "recursive Malli schemas require at least one self-referencing :or branch"))
    (let [compile-branches (fn [indexed refs]
                             (gen/one-of (mapv (fn [[i b]] (ast-generator form (conj path :children i) b config refs))
                                               indexed)))
          ;; Compile the branches once against a placeholder, so a schema
          ;; problem in a recursive branch is reported now, not mid-run.
          _ (compile-branches recursive-branches {reference (gen/just nil)})]
      (gen/recursive (compile-branches leaf-branches {})
                     (fn [subtree] (compile-branches recursive-branches {reference subtree}))
                     {:max-depth max-depth :max-leaves max-leaves}))))

(defn- normalize-config [form config]
  (when-not (map? config)
    (adapter-error ::invalid-config "Malli adapter config must be a map" form [:config] {:config config}))
  (doseq [[k v] config]
    (when-not (contains? default-config k)
      (adapter-error ::invalid-config (str "unsupported Malli adapter config " k)
                     form [:config k] {:config config :key k :value v})))
  (let [config (merge default-config config)]
    (doseq [[k v] config]
      (when-not (size? v)
        (adapter-error ::invalid-config (str "Malli adapter " k " must be a non-negative integer")
                       form [:config k] {:config config :key k :value v})))
    (when (zero? (:max-leaves config))
      (adapter-error ::invalid-config "Malli adapter :max-leaves must be positive: every tree has a leaf"
                     form [:config :max-leaves] {:config config :key :max-leaves :value 0}))
    config))

(defn generator
  "A vibe.check generator description for a supported Malli schema.

  Supported schemas are `:nil`, `:boolean`, `:int`, `:double`, `:string`,
  `:=`, `:enum`, `:maybe`, `:or`, `:tuple`, `:vector`, `:sequential`, `:set`,
  `:map-of` and closed explicit `:map` schemas. `:min` and `:max` bound
  scalars and collections; strings hold Basic Multilingual Plane characters.
  Collections and strings without `:max` use `:default-max-size` (100). A
  recursive schema may use one self-referencing registry entry whose
  definition is an `:or` with both base and recursive branches; `:max-depth`
  (32) bounds its nesting and `:max-leaves` (100) its leaves on engines that
  count them.

  Other references, mutual recursion, regex schemas, predicates, functions,
  classes, transforms, custom generator properties, open maps and default map
  entries are refused with an ex-info whose `:type` is
  `:vibe.check.malli/unsupported-schema` or `::unsupported-property`, and
  whose `:path` locates the problem in the schema's AST. Every generated
  value is checked against the schema; a value that fails throws with
  `:vibe.check/origin \"vibe.check.malli/generated-value\"`."
  ([schema] (generator schema {}))
  ([schema config]
   (let [compiled (host/try-catch-all
                   (m/schema schema)
                   error
                   (adapter-error ::invalid-schema "invalid Malli schema" schema [] {:cause error}))
         form (m/form compiled)
         config (normalize-config form config)
         ast (m/ast compiled)
         valid? (m/validator compiled)
         recursive (recursive-root form ast)
         description (if recursive
                       (recursive-generator form recursive config)
                       (ast-generator form [] ast config {}))]
     (gen/fmap (fn [value]
                 (when-not (valid? value)
                   (adapter-error ::invalid-generated-value "Malli adapter generated an invalid value"
                                  form [] {:vibe.check/origin generated-value-origin :value value}))
                 value)
               description))))
