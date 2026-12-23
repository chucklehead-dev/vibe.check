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
  #?(:cljs (:require-macros [vibe.check.property]))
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
    :async?    true when the body may return a promise; adds :async-trial to
               :requires (ClojureScript hosts, run with vibe.check/check-async)
    :revision  optional string; bump it when a function in a generator or the
               property body changes meaning without a structural change"
  [{:keys [id bindings requires revision async?] :or {requires #{}}} f]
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
  (when-not (or (nil? async?) (boolean? async?))
    (usage! "property :async? must be a boolean" {:async? async?}))
  (cond-> {:vibe.check/property property-version
           :id id
           :bindings bindings
           :requires (cond-> requires async? (conj :async-trial))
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
    ;; Compiled ClojureScript has no run-time resolve; its macros infer
    ;; through the compiler instead (see cljs-var-requires).
    #?(:org.babashka/nbb (let [v (host/try-catch-all (resolve sym) _ nil)]
                           (when (var? v) v))
       :cljs nil
       :default (let [v (host/try-catch-all (resolve sym) _ nil)]
                  (when (var? v) v)))))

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

#?(:clj
   (defn- cljs-var-requires
     "The :vibe.check/requires of the ClojureScript var `sym` names, from the
     ClojureScript compiler's analysis: compiled ClojureScript expands macros
     in Clojure on the JVM, where its vars are not Clojure vars."
     [env sym]
     (when-let [resolve-cljs (host/try-catch-all
                               (requiring-resolve 'cljs.analyzer.api/resolve) _ nil)]
       (get (:meta (host/try-catch-all (resolve-cljs env sym) _ nil)) requires-key))))

(defn- infer-in-macro
  "infer-requires for a macro expanding `form`, with `bound` names in scope
  beside the macro's own locals. `env` is the macro's &env: a ClojureScript
  compiler's environment (it has :ns) or a map of Clojure (or nbb) locals."
  [env bound form]
  (if (contains? env :ns)
    #?(:clj (let [locals (into (set (keys (:locals env))) bound)]
              (into #{}
                    (comp (distinct)
                          (remove locals)
                          (mapcat #(cljs-var-requires env %)))
                    (form-symbols form)))
       :default #{})
    (infer-requires (into (set (keys env)) bound) form)))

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
    (let [inferred (infer-in-macro &env syms (vec body))]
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
  (let [inferred (infer-in-macro &env [name] (vec fdecl))]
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

#?(:cljs
   (defn- new-async-local [^js hooks]
     (when-let [ctor (some-> hooks .-AsyncLocalStorage)] (new ctor))))

#?(:cljs
   (defonce ^:private async-local
     ;; A binding of *trial* ends at an async body's first await. Where the
     ;; host has AsyncLocalStorage (Node, and so nbb, Bun and Deno), each
     ;; asynchronous trial runs in its own async context, so trial operations
     ;; after an await find it and code the body did not start does not. The
     ;; store is {:ctx trial-context :live? (atom true)}; :live? turns false
     ;; when the trial settles, so work the body leaves running is cut off.
     ;; Found synchronously through process.getBuiltinModule (Node 20.16+),
     ;; else by a dynamic import that `async-local-ready` waits for. The core
     ;; does not import a Node module statically, so it still loads in
     ;; browsers, which have neither.
     (atom (some-> js/globalThis .-process .-getBuiltinModule
                   (.call js/process "node:async_hooks")
                   new-async-local))))

#?(:cljs
   (defonce ^:private async-local-loaded
     (if (or @async-local (nil? (some-> js/globalThis .-process)))
       (js/Promise.resolve nil)
       (-> (js/Promise.resolve nil)
           (.then (fn [_] ((js/Function. "s" "return import(s)") "node:async_hooks")))
           (.then (fn [hooks] (when-not @async-local (reset! async-local (new-async-local hooks)))))
           (.catch (fn [_] nil))))))

#?(:cljs
   (defn async-local-ready
     "A promise that settles once it is known whether this host has
     AsyncLocalStorage. vibe.check.engine/check-async waits for it."
     ^js []
     async-local-loaded))

#?(:cljs
   (defonce ^:private async-trial
     ;; Without AsyncLocalStorage: the context of the one asynchronous trial
     ;; allowed in flight. Any code that runs while it awaits can see it.
     (atom nil)))

#?(:cljs
   (defn async-trials-isolated?
     "True when asynchronous trials run in their own async contexts, so runs
     may overlap or nest. Otherwise one may be in flight at a time."
     []
     (some? @async-local)))

(defn- trial-or-nil
  "The context of the trial running now, or nil."
  []
  #?(:cljs (or *trial*
               (if-let [^js als @async-local]
                 (when-let [{:keys [ctx live?]} (.getStore als)] (when @live? ctx))
                 @async-trial))
     :default *trial*))

(defn- current-trial [operation]
  (or (trial-or-nil)
      (throw (ex-info (str operation " called outside a property trial")
                      {:type ::no-trial :operation operation}))))

(defn with-trial-ops
  "Call `f` with no arguments while the current trial's operations are
  `overrides` merged over its own. Library code that runs a part of a body
  under its own rules uses it: vibe.check.stateful turns assume! inside a
  rule into a rejection of that rule. `propagate?`, when given, names the
  signals those operations throw, so `control-signal?` lets them through
  code that wraps errors. `f` must not return a promise."
  ([overrides f] (with-trial-ops overrides nil f))
  ([overrides propagate? f]
   (let [ctx (current-trial 'with-trial-ops)
         outer (:propagate? ctx)]
     (binding [*trial* (cond-> (update ctx :ops merge overrides)
                         propagate? (assoc :propagate? (if outer
                                                         (fn [e] (or (propagate? e) (outer e)))
                                                         propagate?)))]
       (f)))))

(defn trial-ops
  "The operations the current trial offers, keyed by capability."
  []
  (:ops (current-trial 'trial-ops)))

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
       (when-let [propagate? (:propagate? (trial-or-nil))] (propagate? e)))))

(defn require-capability!
  "Assert inside a body that the running engine offers capability."
  [capability]
  (let [{:keys [ops capabilities]} (current-trial 'require-capability!)]
    (when-not (or (contains? ops capability) (contains? capabilities capability))
      (throw (unsupported-signal capability 'require-capability!)))))

;; ---------------------------------------------------------------------------
;; Evaluation

(defn- type-name [e]
  ;; cherry loads this namespace at macro time in an interpreter that cannot
  ;; resolve ExceptionInfo, so there ex-info is told apart by its data.
  #?(:cherry (cond (some? (ex-data e)) "cljs.core/ExceptionInfo"
                   (instance? js/Error e) (.-name ^js e)
                   :else (str (type e)))
     :cljs (cond (instance? ExceptionInfo e) "cljs.core/ExceptionInfo"
                 (instance? js/Error e) (.-name ^js e)
                 :else (str (type e)))
     :default (str (type e))))

(defn thrown-cause [e]
  {:kind :thrown
   :type (type-name e)
   :message (ex-message e)
   :data (ex-data e)})

(defn thenable?
  "True when `x` is a promise or other thenable: always false off JavaScript."
  [x]
  #?(:cljs (and (some? x) (fn? (.-then ^js x)))
     :default (and (some? x) false)))

(defn- value-outcome [bindings value]
  (if value
    {:outcome :pass :bindings bindings}
    {:outcome :fail :bindings bindings :cause {:kind :falsified}}))

(defn- thrown-outcome
  "The trial outcome for an error the body raised, or a rethrow of a control
  signal the engine owns."
  [bindings e propagate?]
  (cond
    ;; Refusals, broken descriptions, usage errors and inconclusive checks are
    ;; not verdicts; the engine ends the run with them.
    (stop-signal? e) (throw e)
    (discard-signal? e) {:outcome :discard :bindings bindings :discard :assumption}
    (propagate? e) (throw e)
    :else {:outcome :fail :bindings bindings :cause (thrown-cause e)}))

(defn- unawaited-promise!
  "A body returned a promise to a runner that does not await. Its value is not
  a verdict (a promise is truthy, and a rejection would go unseen), so the run
  ends as :unsupported for :async-trial."
  [used promise]
  ;; Node ends the process on an unhandled rejection; this one is reported as
  ;; :unsupported instead.
  ;; Through .then, which every thenable has; not every one has .catch.
  #?(:cljs (.then ^js promise nil (fn [_] nil)) :default #_:clj-kondo/ignore promise)
  (swap! used conj :async-trial)
  (throw (unsupported-signal :async-trial 'promise)))

(defn evaluate-trial
  "Run the property body once against `bindings` with the engine's trial
  operations. Returns a trial outcome map. Unsupported-capability signals and
  any error for which `propagate?` is true are rethrown, so engines keep their
  own control flow (overrun, native assumptions). A body that returns a promise
  here is unsupported: see `evaluate-trial-async`."
  [prop bindings {:keys [engine ops capabilities used propagate?]
                  :or {propagate? (constantly false)}}]
  (binding [*trial* {:engine engine :ops ops :capabilities capabilities :used used
                     :propagate? propagate?}]
    (host/try-catch-all
      (let [value ((:fn prop) bindings)]
        (if (thenable? value)
          (unawaited-promise! used value)
          (value-outcome bindings value)))
      e
      (thrown-outcome bindings e propagate?))))

#?(:cljs
   (defn evaluate-trial-async
     "Like `evaluate-trial`, but awaits a body that returns a promise: its
     resolved value decides the trial, and a rejection is a thrown failure
     (or a control signal). Returns a promise of the trial outcome, which
     rejects where `evaluate-trial` would throw. Trial operations work before
     and after the body's awaits. See `async-trials-isolated?`: without
     AsyncLocalStorage a second trial while one is in flight is a usage error."
     [prop bindings {:keys [engine ops capabilities used propagate?]
                     :or {propagate? (constantly false)}}]
     (let [ctx {:engine engine :ops ops :capabilities capabilities :used used
                :propagate? propagate?}
           call #(binding [*trial* ctx] ((:fn prop) bindings))
           ^js als @async-local
           store {:ctx ctx :live? (atom true)}
           settle (fn []
                    ;; Once only: a plain return settles before the wrapper
                    ;; promise's handlers run.
                    (when (compare-and-set! (:live? store) true false)
                      (when-not als (reset! async-trial nil))))]
       (when-not als
         (when (some? @async-trial)
           (throw (ex-info "another asynchronous vibe.check trial is in flight; without AsyncLocalStorage only one may run at a time"
                           {:type ::concurrent-async-trial :vibe.check/usage-error? true})))
         (reset! async-trial ctx))
       (-> (js/Promise.
            (fn [resolve reject]
              (try
                (let [^js value (if als (.run als store call) (call))]
                  (if (thenable? value)
                    (do (swap! used conj :async-trial)
                        (.then value resolve reject))
                    ;; A plain return ends the trial now: work it queued,
                    ;; microtasks included, must not see it as live.
                    (do (settle) (resolve value))))
                (catch :default e (settle) (reject e)))))
           (.then (fn [value] (settle) (value-outcome bindings value))
                  (fn [e]
                    (settle)
                    (let [e (host/unwrap-error e)]
                      ;; Reject rather than throw: nbb would wrap an error
                      ;; thrown here, hiding the control signal from the engine.
                      (if (or (stop-signal? e) (propagate? e))
                        (js/Promise.reject e)
                        (thrown-outcome bindings e propagate?)))))))))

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
