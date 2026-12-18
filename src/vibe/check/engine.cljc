(ns vibe.check.engine
  "The coarse engine contract, the shared run driver and native replay.

  An engine is a plain map, not a protocol, so it can be built on any host.
  It describes the engine as it runs on the current host: one backend can offer
  different capabilities on different hosts (or with different configuration),
  so adapters compute :capabilities when the engine value is built rather than
  per backend. Run results record the host under [:engine :host].


    {:id            keyword
     :version       string or nil
     :capabilities  set of capabilities (vibe.check.result)
     :compile       (fn [description] engine-generator)  ; may refuse
     :run           (fn [prop compiled opts] run-result)  ; after preflight
     :run-async     (fn [prop compiled opts] promise-of-run-result)
                    ; optional, JavaScript hosts; offered with :async-trial
     :replay-native (fn [prop reference opts] replay-result) ; optional}

  `check` owns preflight: it validates :requires against :capabilities and
  compiles every binding before the engine's :run is called. `check-async` does
  the same and then calls :run-async."
  (:require [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.identity :as identity]
            [vibe.check.property :as property]
            [vibe.check.result :as result]))

(defn capabilities [engine] (:capabilities engine))

(defn supports? [engine capability] (contains? (:capabilities engine) capability))

(defn base-result
  "Fields every run result carries."
  [engine prop]
  {:vibe.check/result result/result-version
   :engine {:id (:id engine) :version (:version engine) :host (host/runtime)}
   :property (identity/of prop)
   :requires (:requires prop)
   :capabilities-used #{}
   :counts {:requested 0 :trials 0 :passed 0 :discarded 0}
   :discards :none})

(defn unsupported-result [engine prop phase capabilities & {:as extra}]
  (assoc (base-result engine prop)
         :status :unsupported
         :unsupported (merge {:phase phase :capabilities (set capabilities)} extra)))

(defn error-result [engine prop phase message data]
  (assoc (base-result engine prop)
         :status :error
         :error {:phase phase :message message :data data}))

(defn compile-bindings
  "Compile every binding, or return the refusal as a run result."
  [engine prop]
  (host/try-catch-all
    {:compiled (mapv (fn [[k d]] [k ((:compile engine) d)]) (:bindings prop))}
    e
    (let [data (ex-data e)]
        (case (:type data)
          ::gen/unsupported-generator
          {:result (assoc (base-result engine prop)
                          :status :unsupported
                          :unsupported {:phase :compile
                                        :capabilities #{}
                                        :generator (gen/structure (:generator data))
                                        :reason (:reason data)})}
          ::gen/invalid-generator
          {:result (error-result engine prop :compile (ex-message e)
                                 {:generator (gen/structure (:generator data))
                                  :reason (:reason data)})}
          ;; Validation should stop malformed input first; anything an
          ;; engine's compiler still throws is reported, not propagated.
          {:result (error-result engine prop :compile (or (ex-message e) (str (type e)))
                                 {:reason :compiler-exception})}))))

(defn generation-result
  "Run result for a generator problem found while generating: a bind result
  or a description passed to draw!. Returns nil for any other error."
  [engine prop e]
  (let [data (ex-data e)]
    (cond
      (gen/invalid-generator? e)
      (error-result engine prop :compile (ex-message e)
                    {:generator (gen/structure (:generator data))
                     :reason (:reason data)
                     :during :generation})

      (gen/unsupported-generator? e)
      (assoc (base-result engine prop)
             :status :unsupported
             :unsupported {:phase :compile :capabilities #{}
                           :generator (gen/structure (:generator data))
                           :reason (:reason data)}))))

(defn stop-result
  "Run result for a stop signal (vibe.check.property/stop-signal?) that ended
  a run: :unsupported for an undeclared operation or a foreign generator,
  :error for a broken generator, a usage error or an inconclusive check.
  Returns nil for any other error."
  [engine prop e]
  (let [data (ex-data e)]
    (cond
      (property/unsupported-signal? e)
      (assoc (base-result engine prop)
             :status :unsupported
             :unsupported {:phase :trial
                           :capabilities #{(:capability data)}
                           :operation (:operation data)})

      (or (gen/invalid-generator? e) (gen/unsupported-generator? e))
      (generation-result engine prop e)

      (or (property/usage-error? e) (property/inconclusive? e))
      (error-result engine prop :run (or (ex-message e) "run stopped")
                    (cond-> {:reason (if (property/usage-error? e) :usage :inconclusive)
                             :type (:type data)}
                      (:vibe.check/origin data) (assoc :origin (:vibe.check/origin data)))))))

(def default-trials 100)

(defn requested-trials [opts] (or (:trials opts) default-trials))

(defn- preflight
  "The refusal or compile error that ends a run before any trial, or
  {:compiled bindings}. `offered` is what this entry point can run."
  [engine prop offered]
  (let [missing (remove offered (:requires prop))]
    (if (seq missing)
      {:result (unsupported-result engine prop :preflight missing)}
      (compile-bindings engine prop))))

(defn- validate-opts!
  "Throw for run options this host cannot honour."
  [opts]
  #?(:cljs
     ;; A JavaScript number is exact only to 2^53; a larger seed would be
     ;; rounded and silently draw what another seed draws on other hosts.
     (when (and (contains? opts :seed) (not (js/Number.isSafeInteger (:seed opts))))
       (throw (ex-info "a :seed on a JavaScript host must be an integer within ±(2^53-1)"
                       {:type ::invalid-seed :seed (:seed opts)})))
     :default opts))

(defn check
  "Run prop on engine. Returns a version 1 run result; never throws for a
  property verdict, an unsupported capability, or a broken generator.

  `check` never awaits, so it offers no :async-trial whatever the engine: a
  property that declares it is refused at preflight, and a body that returns a
  promise ends the run as :unsupported. Use `check-async` for those."
  ([engine prop] (check engine prop {}))
  ([engine prop opts]
   (validate-opts! opts)
   (let [{:keys [compiled result]} (preflight engine prop (disj (capabilities engine) :async-trial))
         result (or result ((:run engine) prop compiled opts))]
     (assoc-in result [:counts :requested] (requested-trials opts)))))

#?(:cljs
   (defonce ^:private async-run-active?
     ;; Without AsyncLocalStorage: whether a check-async run is in flight.
     (atom false)))

#?(:cljs
   (defn check-async
     "Run prop on engine and return a promise of its run result. On an engine
     with :async-trial (it supplies :run-async) a body may return a promise,
     and its resolved value decides the trial. On any other engine this is
     `check`, settled as a promise, so the same test code runs everywhere.
     The promise rejects only where `check` would throw.

     Where the host has AsyncLocalStorage (Node, so nbb, Bun and Deno), runs
     may overlap or nest. Elsewhere one may be in flight: starting another
     rejects at once with :vibe.check.engine/concurrent-async-run."
     ([engine prop] (check-async engine prop {}))
     ([engine prop opts]
      (let [run (fn []
                  (if-not (:run-async engine)
                    (check engine prop opts)
                    (let [{:keys [compiled result]} (preflight engine prop (capabilities engine))]
                      (if result
                        result
                        ((:run-async engine) prop compiled opts)))))
            guarded (fn []
                      (validate-opts! opts)
                      (cond
                        (property/async-trials-isolated?) (run)
                        @async-run-active?
                        (throw (ex-info "another check-async run is in flight; without AsyncLocalStorage only one may run at a time"
                                        {:type ::concurrent-async-run}))
                        :else
                        (do (reset! async-run-active? true)
                            (-> (js/Promise.resolve nil)
                                (.then (fn [_] (try (run) (catch :default e (js/Promise.reject e)))))
                                (.then (fn [r] (reset! async-run-active? false) r)
                                       (fn [e] (reset! async-run-active? false) (js/Promise.reject e)))))))]
        (let [^js started (.then (property/async-local-ready)
                                 (fn [_] (try (guarded) (catch :default e (js/Promise.reject e)))))]
          (.then started #(assoc-in % [:counts :requested] (requested-trials opts))))))))

(defn undeclared
  "Trial capabilities the body used without declaring. :assume never needs a
  declaration."
  [prop used]
  (disj (reduce disj (set used) (:requires prop)) :assume))

(defn finish
  "Attach shared bookkeeping to an engine's partial run result."
  [prop partial used]
  (let [undeclared (undeclared prop used)]
    (cond-> (assoc partial :capabilities-used (set used))
      (seq undeclared)
      (assoc :warnings [{:kind :undeclared-capabilities :capabilities undeclared}]))))

;; ---------------------------------------------------------------------------
;; Native replay

(defn replay-native
  "Ask the originating engine to reproduce its own failure. The reference must
  name this engine, its version and this property's identity."
  ([engine prop reference] (replay-native engine prop reference {}))
  ([engine prop reference opts]
   (let [version-mismatch
         (when-not (= 1 (:vibe.check/native-reference reference))
           {:path [:vibe.check/native-reference]
            :expected 1
            :actual (:vibe.check/native-reference reference)})
         mismatches (if version-mismatch
                      [version-mismatch]
                      (cond-> (identity/mismatches (:property reference) prop)
                      (not= (:id engine) (get-in reference [:engine :id]))
                      (conj {:path [:engine :id] :expected (get-in reference [:engine :id])
                             :actual (:id engine)})
                      (not= (:version engine) (get-in reference [:engine :version]))
                      (conj {:path [:engine :version] :expected (get-in reference [:engine :version])
                             :actual (:version engine)})))]
     (cond
       (seq mismatches) {:status :incompatible :mismatches mismatches}
       (not (supports? engine :native-replay))
       {:status :unsupported :capabilities #{:native-replay}}
       :else ((:replay-native engine) prop reference opts)))))
