(ns vibe.check
  "The public entry point.

    (require '[vibe.check :as check]
             '[vibe.check.gen :as gen]
             '[vibe.check.property :as prop]
             '[vibe.check.engine.test-check :as test-check])

    (check/check {:engine test-check/engine :trials 200}
                 (prop/for-all {:id \"codec/roundtrip\"} [x (gen/integer 0 9)]
                   (= x (decode (encode x)))))

  `check` returns a version 1 run result (see vibe.check.result). The engine is
  chosen explicitly, per call or for a dynamic scope with `with-options`;
  loading an adapter namespace never changes a default."
  #?(:cljs (:require-macros [vibe.check]))
  (:require [vibe.check.engine :as engine]
            [vibe.check.evidence :as evidence]
            [vibe.check.result :as result]))

(def ^:dynamic *options*
  "Run options that `check` merges under its own. Bind with `with-options`."
  {})

(defmacro with-options
  "Evaluate body with `opts` merged over the current default run options, for
  example to choose an engine for a whole test namespace."
  [opts & body]
  `(binding [*options* (merge *options* ~opts)]
     ~@body))

(defn- options [opts]
  (let [opts (merge *options* opts)]
    (when-not (map? (:engine opts))
      (throw (ex-info "vibe.check/check needs an :engine, per call or through with-options"
                      {:type ::no-engine})))
    opts))

(defn check
  "Run `prop` and return its run result. opts: :engine (required, here or in
  *options*), :trials (valid trials requested, default 100), plus
  engine-specific options such as :seed. Never throws for a verdict, an
  unsupported capability or a broken generator."
  ([prop] (check {} prop))
  ([opts prop]
   (let [{:keys [engine] :as opts} (options opts)]
     (engine/check engine prop (dissoc opts :engine)))))

#?(:cljs
   (defn check-async
     "Like `check`, but returns a promise of the run result, and on an engine
     with :async-trial a body may return a promise: its resolved value decides
     the trial. Declare such a property with `:async? true` (or :requires
     #{:async-trial}). On an engine without :async-trial it runs as `check`
     would. ClojureScript hosts only."
     ([prop] (check-async {} prop))
     ([opts prop]
      (let [{:keys [engine] :as opts} (options opts)]
        (engine/check-async engine prop (dissoc opts :engine))))))

(defn capabilities [engine] (engine/capabilities engine))
(defn supports? [engine capability] (engine/supports? engine capability))

(def portable-example evidence/portable-example)
(def replay-portable evidence/replay-portable)

(defn replay-native
  "Ask the engine that found a failure to reproduce it from its native
  reference (the run's [:replay :native])."
  ([prop reference] (replay-native {} prop reference))
  ([opts prop reference]
   (let [{:keys [engine] :as opts} (options opts)]
     (engine/replay-native engine prop reference (dissoc opts :engine)))))

(def pass? result/pass?)
(def fail? result/fail?)
(def exhausted? result/exhausted?)
(def unsupported? result/unsupported?)
(def error? result/error?)
(def verdict? result/verdict?)
(def explain-run result/explain-run)
