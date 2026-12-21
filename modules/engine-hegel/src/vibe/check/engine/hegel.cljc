(ns vibe.check.engine.hegel
  "The Hegel engine for vibe.check. It drives the public hegel.core API, so
  every Hegel feature a vibe.check property can use (mid-trial draws, target!,
  events, observations, shrinking and replay bundles) behaves as it does in
  hegel.core.

    (require '[vibe.check :as check]
             '[vibe.check.engine.hegel :as hegel])

    (check/check {:engine (hegel/engine) :trials 500} prop)

  Native replay needs the deployment identity that Hegel replay bundles carry,
  so it is offered only when `engine` is given one; see `engine`.

  This module depends on jolt-hegel; jolt-hegel does not depend on vibe.check."
  (:require [clojure.string :as str]
            [hegel.core :as h]
            [hegel.ffi :as hffi]
            [hegel.generator :as g]
            [hegel.host :as hegel-host]
            [hegel.internal.runner-signal :as runner-signal]
            [hegel.replay-bundle :as bundle]
            [hegel.stateful :as hs]
            [hegel.version :as version]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.identity :as identity]
            [vibe.check.property :as property]))

(def base-capabilities
  "On ClojureScript the engine also awaits bodies that return promises."
  (cond-> #{:draw-during-trial :target :events :observations :assume
            :state-machine :shrinking :portable-replay}
    #?(:cljs true :default false) (conj :async-trial)))

(def capabilities
  "Capabilities of an engine built with a deployment identity."
  (conj base-capabilities :native-replay))

(def qualified-hosts
  "Hosts on which this module's conformance suite runs in CI (:cljs is
  ClojureScript compiled by shadow-cljs for Node). jolt-hegel also
  runs on ClojureCLR and jank; the engine reports the same capabilities there
  until it is qualified on them."
  #{:jolt :bb :jvm :nbb :cljs})

(defn capabilities-on
  "Capabilities on `host` with `config`. This is where a capability that
  jolt-hegel cannot offer on some host (for example native replay or
  observations on an experimental host) is withdrawn, so a property that needs
  it is refused at preflight on that host only."
  [_host config]
  (if (:hegel-sha config) capabilities base-capabilities))

(def compilers
  {:integer (fn [[_ lo hi] _] (g/integer lo hi))
   :boolean (fn [_ _] (g/boolean))
   :double (fn [[_ {:keys [min max nan? infinity?]}] _]
             (g/double (cond-> {:nan? (boolean nan?) :infinity? (boolean infinity?)}
                         (some? min) (assoc :min min)
                         (some? max) (assoc :max max))))
   ;; Hegel's text never contains surrogates.
   :string (fn [[_ opts] _] (g/string opts))
   :elements (fn [[_ values] _] (g/sampled-from values))
   :just (fn [[_ value] _] (g/just value))
   :one-of (fn [[_ ds] walk] (g/one-of (mapv walk ds)))
   :map-of (fn [[_ kd vd opts] walk] (g/map opts (walk kd) (walk vd)))
   :recursive (fn [[_ leaf branch-fn opts] walk]
                (g/recursive (merge gen/default-recursion opts)
                             (walk leaf)
                             (fn [subtree] (walk (branch-fn (gen/native :hegel subtree))))))
   :tuple (fn [[_ & ds] walk] (apply g/tuple (map walk ds)))
   :vector (fn [[_ d opts] walk] (g/vector opts (walk d)))
   :set (fn [[_ d opts] walk] (g/set opts (walk d)))
   :hash-map (fn [[_ m] walk] (g/hmap (into {} (map (fn [[k d]] [k (walk d)])) m)))
   :fmap (fn [[_ f d] walk] (g/fmap f (walk d)))
   :bind (fn [[_ d f] walk] (g/bind (fn [v] (walk (f v))) (walk d)))
   :such-that (fn [[_ pred d] walk] (g/filter pred (walk d)))
   :native (gen/native-compiler :hegel)})

(defn compile-generator [d] (gen/compile-with :hegel compilers d))

(def engine-version
  (str "jolt-hegel/" version/jolt-hegel-version " libhegel/" version/libhegel-version))

(defn- assumption-signal? [e]
  (contains? #{:hegel.core/assumption-rejected :hegel.ffi/assumption-rejected}
             (:type (ex-data e))))

(defn- failure-origin
  "Hegel keeps distinct failures apart by origin. A stable :vibe.check/origin
  (trace and history checks, clojure.test assertions) names the failure
  without generated data."
  [{:keys [cause]}]
  (if (= :falsified (:kind cause))
    "vibe.check/falsified"
    (or (get-in cause [:data :vibe.check/origin])
        (get-in cause [:data :hegel/origin])
        (:type cause))))

(defn- exhausted-error? [e]
  (and (= :hegel.core/run-error (:type (ex-data e)))
       (str/includes? (or (ex-message e) "") "FilterTooMuch")))

(defn- provenance [{:keys [hegel-sha runtime]} identity]
  {:hegel-sha hegel-sha
   :libhegel-version version/libhegel-version
   :runtime (assoc runtime :host (hegel-host/runtime))
   :property-id (:origin identity)
   :generator-revision (:fingerprint identity)
   :model-revision (:revision identity)})

(defn- run-options [{:keys [trials seed observations?]}]
  (cond-> {:test-cases (or trials 100)
           :database ""
           :report-multiple-failures? false
           :verbosity :quiet}
    seed (assoc :seed seed)
    observations? (assoc :observations? true)))

(defn- fresh-counters []
  (atom {:trials 0 :passed 0 :discarded 0 :assumption-rejections 0}))

(defn- vibe-cause
  "hegel.stateful wraps an error from a rule, precondition or invariant in its
  own; vibe.check.stateful already gave it engine-neutral data, so take it
  back out. Control signals vibe.check rethrew come back out the same way."
  [e]
  (if (and (:hegel.stateful/phase (ex-data e)) (ex-cause e))
    (recur (ex-cause e))
    e))

(defn- run-state-machine
  "The :state-machine operation: Hegel's native state machine, so libhegel
  chooses the rules (swarm testing) and shrinks whole steps away."
  [{:keys [initial-state max-steps rules invariants]}]
  (host/try-catch-all
    (binding [hffi/*stateful-step-count* max-steps]
      (hs/run! {:initial-state initial-state
                :rules (mapv (fn [{:keys [id weight enabled? attempt]}]
                               (hs/rule id {:precondition enabled? :weight weight}
                                        (fn [state]
                                          (let [{:keys [applied?] :as outcome} (attempt state)]
                                            ;; Hegel's assumption rejects this rule only.
                                            (if applied? (:state outcome) (h/assume! false))))))
                             rules)
                :invariants (mapv (fn [{:keys [id check]}]
                                    (hs/invariant id (fn [state] (check state) true)))
                                  invariants)}))
    e
    (throw (vibe-cause e))))

(defn- trial-ops [counters]
  {:draw-during-trial (fn [d label]
                                  (let [gen (compile-generator d)]
                                    (if label (h/draw! gen label) (h/draw! gen))))
             :assume (fn [c]
                       (when-not c (swap! counters update :assumption-rejections inc))
                       (h/assume! c))
             :target (fn [score label] (h/target! score label))
             :events (fn [label] (h/event! label))
             :observations (fn [value label] (h/observe! value label))
             :state-machine run-state-machine})

(defn- draw-bindings [compiled]
  (reduce (fn [m [k gen]] (assoc m k (h/draw! gen (name k)))) {} compiled))

(defn- trial-result!
  "Count a trial outcome, or throw the failure for Hegel to shrink."
  [counters trial]
  (case (:outcome trial)
    :pass (swap! counters update :passed inc)
    :fail (throw (ex-info "vibe.check trial failed"
                          {::trial trial :hegel/origin (failure-origin trial)}))))

(defn- case-error
  "Turn an error from a case into the error Hegel should see, always thrown."
  [counters unsupported e]
  (cond
    (assumption-signal? e) (do (swap! counters update :discarded inc) (throw e))
    (property/stop-signal? e)
    (do (reset! unsupported e)
        ;; Inconclusive errors leave Hegel's run immediately instead of
        ;; becoming an interesting (failing) test case.
        (throw (ex-info (ex-message e) (assoc (ex-data e) :hegel/inconclusive? true))))
    :else (throw e)))

(defn- trial-opts [used counters]
  {:engine :hegel :ops (trial-ops counters) :capabilities capabilities
   :used used :propagate? runner-signal/propagate?})

(defn- case-fn [prop compiled used counters unsupported]
  (fn [_]
    (swap! counters update :trials inc)
    (host/try-catch-all
      (trial-result! counters
                     (property/evaluate-trial prop (draw-bindings compiled) (trial-opts used counters)))
      e
      (case-error counters unsupported e))))

#?(:cljs
   (defn- reject-with
     "Call f; a throw becomes a rejected promise. nbb would wrap an error
     thrown out of a promise callback."
     [f]
     (try (f) (catch :default e (js/Promise.reject e)))))

#?(:cljs
   (defn- async-case-fn [prop compiled used counters unsupported]
     (fn [_]
       (swap! counters update :trials inc)
       (-> (js/Promise.resolve nil)
           (.then (fn [_]
                    (reject-with
                     #(property/evaluate-trial-async prop (draw-bindings compiled)
                                                     (trial-opts used counters)))))
           (.then (fn [trial] (reject-with #(trial-result! counters trial)))
                  (fn [e] (reject-with #(case-error counters unsupported (host/unwrap-error e)))))))))

(defn- native-reference [config prop native]
  (let [identity (identity/of prop)]
    {:vibe.check/native-reference 1
     :engine {:id :hegel :version engine-version}
     :property identity
     :bundle (bundle/from-result (provenance config identity) native)}))

(defn- native-run-options [prop opts]
  (run-options (assoc opts :observations?
                      (boolean (some #{:events :observations} (:requires prop))))))

(defn- run-error [config prop unsupported e]
  (cond
    @unsupported (engine/stop-result (:engine config) prop @unsupported)
    (exhausted-error? e) ::exhausted
    :else (assoc (engine/error-result (:engine config) prop :run (ex-message e)
                                      (select-keys (ex-data e) [:type :seed]))
                 ::thrown true)))

(declare run-result)

(defn- run [config prop compiled opts]
  (let [used (atom #{})
        counters (fresh-counters)
        unsupported (atom nil)]
    (run-result config prop opts used counters
                (host/try-catch-all
                  (h/run-test! (native-run-options prop opts)
                               (case-fn prop compiled used counters unsupported))
                  e
                  (run-error config prop unsupported e)))))

#?(:cljs
   (defn- run-async [config prop compiled opts]
     (let [used (atom #{})
           counters (fresh-counters)
           unsupported (atom nil)]
       (-> (js/Promise.resolve nil)
           (.then (fn [_]
                    (reject-with
                     #(h/run-test-async! (native-run-options prop opts)
                                         (async-case-fn prop compiled used counters unsupported)))))
           (.then identity
                  (fn [e] (run-error config prop unsupported (host/unwrap-error e))))
           (.then (fn [native] (run-result config prop opts used counters native)))))))

(defn- run-result [config prop opts used counters native]
  (let [base (engine/base-result (:engine config) prop)
        counts #(select-keys @counters [:trials :passed :discarded])
        discard-class #(if (pos? (:assumption-rejections @counters)) :assumption :generator)
        partial
        (cond
          (= ::exhausted native)
          (assoc base :status :exhausted :discards :all
                 :exhausted {:discard (discard-class)})

          (:vibe.check/result native) (dissoc native ::thrown)

          (= :error (:status native))
          (assoc base :status :error :error {:phase :run :message (str (:error native))
                                             :data {:flaky? (:flaky? native)}})

          (= :failed (:status native))
          (let [minimal (::trial (ex-data (get-in native [:final 0 :exception])))
                original (or (get-in native [:observed-failures 0 :first :data ::trial]) minimal)]
            (cond-> (assoc base :status :fail
                           :failure {:original original :minimal minimal})
              (some? (:seed native)) (assoc :engine-data {:seed (:seed native)})
              ;; Hegel replays bundles synchronously, so an awaited
              ;; property's failure carries portable evidence only.
              (and (:hegel-sha config) (not (contains? @used :async-trial)))
              (assoc :replay (if (:flaky? native)
                               {}
                               {:native (native-reference config prop native)}))))

          :else
          ;; Hegel's :test-cases counts valid cases, so a passing run reaches
          ;; the request unless Hegel exhausted every distinct input first.
          (cond-> (assoc base :status :pass
                         :completion (if (>= (:passed @counters) (engine/requested-trials opts))
                                       :trials :search-space))
            (:observations native) (assoc :engine-data {:observations (:observations native)})))]
    (engine/finish prop
                   (cond-> (assoc partial :counts (counts))
                     (and (not= :all (:discards partial)) (pos? (:discarded @counters)))
                     (assoc :discards :some))
                   @used)))

(defn- replay-native [config prop reference _opts]
  ;; Expected provenance comes from the property offered now, never from the
  ;; reference, so Hegel's own provenance check is a second guard.
  (let [expected (provenance config (identity/of prop))
        replayed (h/replay-bundle! expected (:bundle reference)
                                   (case-fn prop
                                            (mapv (fn [[k d]] [k (compile-generator d)]) (:bindings prop))
                                            (atom #{}) (fresh-counters) (atom nil)))]
    {:status (:status replayed)
     :trial (::trial (ex-data (get-in replayed [:failures 0 :exception])))
     :mismatches (:mismatches replayed)}))

(defn engine
  "Build the Hegel engine.

  With no config, or a config without :hegel-sha, the engine runs properties
  but does not offer :native-replay: failing runs carry portable examples only.
  To record Hegel replay bundles, supply the deployment identity they carry
  (see jolt-hegel docs/REPLAY_BUNDLES.md):

    {:hegel-sha \"<40-hex source commit>\"
     :runtime {:version \"...\" :os \"...\" :arch \"...\"}}

  Run options (:trials, :seed) go to vibe.check/check."
  ([] (engine {}))
  ([config]
   (let [config (assoc config :engine {:id :hegel :version engine-version})
         replay? (some? (:hegel-sha config))]
     (cond-> {:id :hegel
              :version engine-version
              :capabilities (capabilities-on (hegel-host/runtime) config)
              :compile compile-generator
              :run (fn [prop compiled opts] (run config prop compiled opts))
              #?@(:cljs [:run-async (fn [prop compiled opts] (run-async config prop compiled opts))])}
       replay?
       (assoc :replay-native (fn [prop reference opts] (replay-native config prop reference opts)))))))
