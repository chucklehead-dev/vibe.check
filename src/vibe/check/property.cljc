(ns vibe.check.property
  "Property construction, the trial evaluation context, and control signals.

  Alias it as `prop`: `(prop/for-all {:id \"...\"} [x (gen/integer 0 9)] ...)`.

  A property receives one argument: a map from keyword binding names to
  generated values. Trial-context operations (draw!, target!, event!, observe!,
  assume!, and any engine-specific operation an adapter defines) go through the
  engine that runs the trial; each one needs a capability, so that an incapable
  engine can refuse the property before any trial runs.

  Requirements are declared in one uniform way: a var's metadata under
  :vibe.check/requires names the capabilities that calling it needs. The core
  operations carry it, adapters put it on their own operations, and helpers get
  it from `defhelper` or by hand. `for-all` reads it at macro time: it resolves
  every symbol in its body and fills in :requires from what those vars declare.
  An explicit :requires replaces the inferred set."
  (:require [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.result :as result]))

(def property-version 1)

(defn- usage! [message data]
  (throw (ex-info message (assoc data :type ::invalid-property))))

(defn property
  "Build a property map.

  opts:
    :id        stable origin string; required for native replay identity
    :bindings  vector of [keyword description] pairs, drawn in order
    :requires  set of trial capabilities the body needs
    :revision  optional string; bump it when a function in a generator or the
               property body changes meaning without a structural change"
  [{:keys [id bindings requires revision] :or {requires #{}}} f]
  (when-not (and (string? id) (seq id)) (usage! "property :id must be a non-empty string" {:id id}))
  (when-not (fn? f) (usage! "property body must be a function" {}))
  (when-not (and (vector? bindings) (every? #(and (vector? %) (= 2 (count %))) bindings))
    (usage! "property :bindings must be a vector of [keyword generator] pairs" {:bindings bindings}))
  (doseq [[k d] bindings]
    (when-not (keyword? k) (usage! "binding names must be keywords" {:binding k}))
    (when-not (gen/generator? d) (usage! "binding value must be a generator description" {:binding k})))
  (when-not (apply distinct? (cons ::sentinel (map first bindings)))
    (usage! "binding names must be distinct" {:bindings (mapv first bindings)}))
  (when-not (and (set? requires) (every? result/capability? requires))
    (usage! "property :requires must be a set of capabilities: core ones or qualified engine-specific keywords"
            {:requires requires :known result/capabilities}))
  (when-not (or (nil? revision) (string? revision))
    (usage! "property :revision must be a string" {:revision revision}))
  (cond-> {:vibe.check/property property-version
           :id id
           :bindings bindings
           :requires requires
           :fn f}
    revision (assoc :revision revision)))

;; ---------------------------------------------------------------------------
;; Requirement inference

(def requires-key
  "Var metadata key naming the capabilities that calling the var needs."
  :vibe.check/requires)

(defn- form-symbols
  "Every symbol in `form` outside quoted forms, in order, with repeats."
  [form]
  (cond
    (symbol? form) [form]
    (and (seq? form) (= 'quote (first form))) []
    (coll? form) (mapcat form-symbols form)
    :else []))

(defn- resolve-var [locals sym]
  (when-not (contains? locals sym)
    (let [v (host/try-catch-all (resolve sym) _ nil)]
      (when (var? v) v))))

(defn infer-requires
  "The capabilities that `form` needs, from the :vibe.check/requires metadata
  of every var its symbols resolve to in *ns* (at macro time, the namespace
  being compiled). `locals` is a
  set or map (such as a macro's &env) of local names that shadow vars.

  This is static and conservative in one direction only: a symbol that names a
  declaring var counts wherever it appears (a call, a function passed as a
  value, an untaken branch). It cannot see a gated operation reached through a
  value it does not name: a function from a map or an argument, `resolve`, a
  plain helper with no metadata, or a macro that introduces the call in its
  expansion. The runtime backstop covers those."
  ([form] (infer-requires #{} form))
  ([locals form]
   (into #{}
         (comp (distinct)
               (keep #(resolve-var locals %))
               (mapcat #(get (meta %) requires-key)))
         (form-symbols form))))

(defn- macro-locals
  "Local names visible to a macro, or nil when inference cannot run: on
  ClojureScript the macro runs in Clojure and cannot resolve cljs vars."
  [env]
  (when-not (contains? env :ns)
    (set (keys env))))

(defn with-requires
  "Property options with `inferred` as :requires unless the author declared
  :requires, which then replaces inference. Called by `for-all` expansions."
  [opts inferred]
  (if (contains? opts :requires) opts (assoc opts :requires inferred)))

(defmacro for-all
  "Familiar binding syntax over `property`.

    (for-all {:id \"codec/roundtrip\"} [user user-gen] (= user (decode (encode user))))

  Binding symbols become keyword keys of the binding map the body receives.
  :requires is inferred from the body (see `infer-requires`); give it in opts
  to replace the inferred set."
  [opts bindings & body]
  (when-not (and (vector? bindings) (even? (count bindings)))
    (throw (ex-info "for-all requires an even binding vector" {:type ::invalid-property})))
  (let [pairs (partition 2 bindings)
        syms (mapv first pairs)]
    (doseq [s syms]
      (when-not (simple-symbol? s)
        (throw (ex-info "for-all binds simple symbols" {:type ::invalid-property :binding s}))))
    (let [inferred (if-let [locals (macro-locals &env)]
                     (infer-requires (into locals syms) (vec body))
                     #{})]
      `(property (assoc (with-requires ~opts ~inferred)
                        :bindings ~(mapv (fn [[s g]] [(keyword s) g]) pairs))
                 (fn [{:keys ~syms}] ~@body)))))

(defmacro defhelper
  "`defn` for a function meant to be called inside a property body. Its
  :vibe.check/requires metadata is inferred from its own body, so properties
  and other helpers that call it inherit what it needs:

    (defhelper draw-keys [n] (vec (repeatedly n #(draw! (gen/integer 0 9)))))
    ;; (meta #'draw-keys) => {:vibe.check/requires #{:draw-during-trial} ...}

  :vibe.check/requires given on the name or in the attr-map replaces the
  inferred set, as an explicit :requires does on a property."
  [name & fdecl]
  (let [inferred (if-let [locals (macro-locals &env)]
                   (infer-requires (conj locals name) (vec fdecl))
                   #{})]
    `(defn ~(if (contains? (meta name) requires-key)
              name
              (vary-meta name assoc requires-key inferred))
       ~@fdecl)))

;; ---------------------------------------------------------------------------
;; Control signals. They are ex-info values with a reserved :type so every
;; runner can recognise them; none of them is ever a property failure.

(defn unsupported-signal [capability operation]
  (ex-info (str "operation " operation " needs capability " capability)
           {:type ::unsupported :capability capability :operation operation}))

(defn unsupported-signal? [e] (= ::unsupported (:type (ex-data e))))

(defn discard-signal [] (ex-info "trial discarded by assume!" {:type ::discard}))
(defn discard-signal? [e] (= ::discard (:type (ex-data e))))

(defn usage-error?
  "True for a usage error: a broken test definition such as invalid options
  to a trace or history check. It ends the run as :error, never :fail."
  [e]
  (true? (:vibe.check/usage-error? (ex-data e))))

(defn inconclusive?
  "True for an inconclusive check, such as a history search that ran out of
  budget. It says nothing about the property, so it ends the run as :error."
  [e]
  (true? (:vibe.check/inconclusive? (ex-data e))))

(defn stop-signal?
  "True when `e` must end the whole run without becoming a verdict: an
  unsupported operation, a broken or foreign generator description, a usage
  error or an inconclusive check. Engines turn it into a run result with
  vibe.check.engine/stop-result."
  [e]
  (or (unsupported-signal? e)
      (gen/invalid-generator? e)
      (gen/unsupported-generator? e)
      (usage-error? e)
      (inconclusive? e)))

;; ---------------------------------------------------------------------------
;; Trial context

(def ^:dynamic *trial*
  "Bound while a property body runs:
  {:engine id :ops {op-capability fn} :used atom :propagate? fn}."
  nil)

(defn- current-trial [operation]
  (or *trial*
      (throw (ex-info (str operation " called outside a property trial")
                      {:type ::no-trial :operation operation}))))

(defn trial-op!
  "Run the trial operation that `capability` names on the current engine, or
  throw the unsupported control signal when the engine has none. `operation` is
  the operation's symbol for reports. Adapters build engine-specific
  operations on this and declare the capability in the var's metadata:

    (defn span! {:vibe.check/requires #{:hegel/span}} [label f]
      (prop/trial-op! :hegel/span 'span! label f))"
  [capability operation & args]
  (let [{:keys [ops used]} (current-trial operation)]
    (swap! used conj capability)
    (if-let [f (get ops capability)]
      (apply f args)
      (throw (unsupported-signal capability operation)))))

(defn draw!
  "Draw from a generator description in the middle of a trial."
  {:vibe.check/requires #{:draw-during-trial}}
  ([g] (draw! g nil))
  ([g label]
   (when-not (gen/generator? g)
     (throw (ex-info "draw! needs a generator description" {:type ::invalid-property})))
   (trial-op! :draw-during-trial 'draw! g label)))

(defn assume!
  "Discard this trial unless condition is truthy. Every engine offers :assume,
  so it needs no declaration and carries no requirement."
  [condition]
  (trial-op! :assume 'assume! (boolean condition)))

(defn target!
  {:vibe.check/requires #{:target}}
  ([score] (target! score ""))
  ([score label] (trial-op! :target 'target! score label)))

(defn event! {:vibe.check/requires #{:events}} [label] (trial-op! :events 'event! label))

(defn observe! {:vibe.check/requires #{:observations}} [value label]
  (trial-op! :observations 'observe! value label))

(defn control-signal?
  "True when `e` is control flow that a callback running inside a property
  body (a trace rule, a history model) must let through unchanged rather than
  report as its own failure: a stop signal, a discard, or a signal the running
  engine owns (its :propagate? predicate, such as Hegel's native assumption)."
  [e]
  (boolean
   (or (stop-signal? e)
       (discard-signal? e)
       (when-let [propagate? (:propagate? *trial*)] (propagate? e)))))

(defn require-capability!
  "Assert inside a body that the running engine offers capability."
  [capability]
  (let [{:keys [ops capabilities]} (current-trial 'require-capability!)]
    (when-not (or (contains? ops capability) (contains? capabilities capability))
      (throw (unsupported-signal capability 'require-capability!)))))

;; ---------------------------------------------------------------------------
;; Evaluation

(defn thrown-cause [e]
  {:kind :thrown
   :type (str (type e))
   :message (ex-message e)
   :data (ex-data e)})

(defn evaluate-trial
  "Run the property body once against `bindings` with the engine's trial
  operations. Returns a trial outcome map. Unsupported-capability signals and
  any error for which `propagate?` is true are rethrown, so engines keep their
  own control flow (overrun, native assumptions)."
  [prop bindings {:keys [engine ops capabilities used propagate?]
                  :or {propagate? (constantly false)}}]
  (binding [*trial* {:engine engine :ops ops :capabilities capabilities :used used
                     :propagate? propagate?}]
    (host/try-catch-all
      (if ((:fn prop) bindings)
        {:outcome :pass :bindings bindings}
        {:outcome :fail :bindings bindings :cause {:kind :falsified}})
      e
      (cond
          ;; Refusals, broken descriptions, usage errors and inconclusive
          ;; checks are not verdicts; the engine ends the run with them.
          (stop-signal? e) (throw e)
          (discard-signal? e) {:outcome :discard :bindings bindings :discard :assumption}
          (propagate? e) (throw e)
          :else {:outcome :fail :bindings bindings :cause (thrown-cause e)}))))

(defn replay-example
  "Portable replay: re-run a concrete example against the property, with no
  engine. assume! is honoured; target!, event! and observe! are accepted and
  ignored because they cannot change a verdict; draw! is unsupported because a
  concrete example records no mid-trial choices."
  [prop {:keys [bindings]}]
  (let [used (atom #{})]
    (host/try-catch-all
      (evaluate-trial prop bindings
                      {:engine :portable
                       :used used
                       :ops {:assume (fn [c] (when-not c (throw (discard-signal))))
                             :target (fn [& _] nil)
                             :events (fn [& _] nil)
                             :observations (fn [& _] nil)}})
      e
      (if (unsupported-signal? e)
        {:outcome :unsupported :capability (:capability (ex-data e))}
        (throw e)))))
