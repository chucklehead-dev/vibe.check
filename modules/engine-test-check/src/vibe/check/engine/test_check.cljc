(ns vibe.check.engine.test-check
  "The test.check engine. Needs org.clojure/test.check on the classpath
  (Babashka bundles it).

  test.check generates all inputs before the property body runs and has no
  per-trial operations, so the adapter offers bindings, assume!, shrinking and
  portable replay. draw!, target!, event! and observe! are unsupported: a
  property that declares them is refused at preflight, and an undeclared call
  ends the run as :unsupported instead of a failure."
  (:require [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as tg]
            [clojure.test.check.properties :as tp]
            #?@(:cljs [[clojure.test.check.random :as random]
                       [clojure.test.check.rose-tree :as rose]])
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.property :as property]))

(def capabilities
  "On ClojureScript the engine also awaits bodies that return promises."
  #?(:cljs #{:assume :shrinking :portable-replay :async-trial}
     :default #{:assume :shrinking :portable-replay}))

(defn- sized-vector [g {:keys [min-size max-size]}]
  (cond
    (and min-size max-size) (tg/vector g min-size max-size)
    min-size (tg/fmap (fn [[a b]] (into a b))
                      (tg/tuple (tg/vector g min-size) (tg/vector g)))
    max-size (tg/vector g 0 max-size)
    :else (tg/vector g)))

(defn- string-gen [opts]
  (let [[n nth-codepoint] (gen/codepoint-range opts)]
    (tg/fmap gen/codepoints->string
             (sized-vector (tg/fmap nth-codepoint (tg/choose 0 (dec n)))
                           (select-keys opts [:min-size :max-size])))))

(defn- recursive-gen
  "Like test.check's recursive-gen, but every value nests at most `max-depth`
  branches: a height up to max-depth (and up to log2 of the size) is chosen,
  and each level gets size^(1/height), so a tree has about `size` leaves."
  [leaf branch {:keys [max-depth]}]
  (tg/sized
   (fn [size]
     (let [cap (min max-depth (inc (long (/ (Math/log (max size 1)) (Math/log 2)))))]
       (tg/bind (tg/choose 0 cap)
                (fn [height]
                  (let [child-size (if (pos? height)
                                     (max 1 (long (Math/pow size (/ 1.0 height))))
                                     size)]
                    (loop [g (tg/resize size leaf) level 0]
                      (if (= level height)
                        g
                        (recur (tg/resize child-size
                                          (tg/frequency [[1 (tg/resize size leaf)] [3 (branch g)]]))
                               (inc level)))))))))))

(def compilers
  {:integer (fn [[_ lo hi] _] (tg/large-integer* {:min lo :max hi}))
   :boolean (fn [_ _] tg/boolean)
   :double (fn [[_ {:keys [min max nan? infinity?]}] _]
             (tg/double* (cond-> {:NaN? (boolean nan?) :infinite? (boolean infinity?)}
                           (some? min) (assoc :min min)
                           (some? max) (assoc :max max))))
   :string (fn [[_ opts] _] (string-gen opts))
   :elements (fn [[_ values] _] (tg/elements values))
   :just (fn [[_ value] _] (tg/return value))
   :one-of (fn [[_ ds] walk] (tg/one-of (mapv walk ds)))
   :tuple (fn [[_ & ds] walk] (apply tg/tuple (map walk ds)))
   :vector (fn [[_ d opts] walk] (sized-vector (walk d) opts))
   :map-of (fn [[_ kd vd {:keys [min-size max-size]}] walk]
             (tg/map (walk kd) (walk vd)
                     (cond-> {}
                       min-size (assoc :min-elements min-size)
                       max-size (assoc :max-elements max-size))))
   :recursive (fn [[_ leaf branch-fn opts] walk]
                (recursive-gen (walk leaf)
                               (fn [subtree] (walk (branch-fn (gen/native :test-check subtree))))
                               (merge gen/default-recursion opts)))
   :set (fn [[_ d {:keys [min-size max-size]}] walk]
          (tg/set (walk d) (cond-> {}
                             min-size (assoc :min-elements min-size)
                             max-size (assoc :max-elements max-size))))
   :hash-map (fn [[_ m] walk] (apply tg/hash-map (mapcat (fn [[k d]] [k (walk d)]) m)))
   :fmap (fn [[_ f d] walk] (tg/fmap f (walk d)))
   :bind (fn [[_ d f] walk] (tg/bind (walk d) (fn [v] (walk (f v)))))
   :such-that (fn [[_ pred d] walk] (tg/such-that pred (walk d)))
   :native (gen/native-compiler :test-check)})

(defn compile-generator [d] (gen/compile-with :test-check compilers d))

(defn- such-that-exhausted? [e]
  (str/starts-with? (or (ex-message e) "") "Couldn't satisfy such-that predicate"))

(defn- trial-ops [counters]
  {:assume (fn [c]
             (when-not c
               (swap! counters update :assumption-rejections inc)
               (throw (property/discard-signal))))})

(defn- evaluator [prop used counters]
  (let [ops (trial-ops counters)]
    (fn [bindings]
      (property/evaluate-trial prop bindings
                               {:engine :test-check :ops ops :capabilities capabilities :used used}))))

(defn- fresh-counters []
  (atom {:trials 0 :passed 0 :discarded 0 :assumption-rejections 0}))

(def default-max-discard-ratio
  "test.check has no discard budget of its own. The adapter allows this many
  discarded attempts per requested valid trial before it reports :exhausted."
  10)

(defn- run [eng prop compiled {:keys [seed max-discard-ratio] :as opts}]
  (let [requested (engine/requested-trials opts)
        max-attempts (* requested (inc (or max-discard-ratio default-max-discard-ratio)))
        used (atom #{})
        counters (fresh-counters)
        unsupported (atom nil)
        failed? (atom false)
        done? #(and (not @failed?) (>= (:passed @counters) requested))
        evaluate (evaluator prop used counters)
        names (mapv first compiled)
        bindings-gen (tg/fmap #(zipmap names %) (apply tg/tuple (map second compiled)))
        body (fn [bindings]
               ;; Stop doing work while test.check unwinds its shrink.
               (if @unsupported
                 true
                 (let [trial (host/try-catch-all
                               (evaluate bindings)
                               e
                               (if (property/stop-signal? e)
                                 (do (reset! unsupported e) nil)
                                 (throw e)))]
                   (when (and trial (not @failed?))
                     (swap! counters update :trials inc)
                     (case (:outcome trial)
                       :pass (swap! counters update :passed inc)
                       :discard (swap! counters update :discarded inc)
                       nil))
                   (cond
                     (nil? trial) (throw (ex-info "vibe.check run stopped" {}))
                     (= :fail (:outcome trial)) (do (reset! failed? true) false)
                     :else true))))
        base (engine/base-result eng prop)
        ;; test.check counts a discarded trial as a test, so the adapter asks
        ;; for the whole attempt budget. Once enough valid trials have passed,
        ;; throwing from the reporter, which quick-check calls after each trial
        ;; and does not guard, ends the run before another input is generated.
        native (host/try-catch-all
                 (if (done?)
                   ::done
                   (tc/quick-check max-attempts (tp/for-all* [bindings-gen] body)
                                   :seed (or seed 0)
                                   :reporter-fn (fn [_]
                                                  (when (done?)
                                                    (throw (ex-info "enough trials passed" {}))))))
                 e
                 (cond
                   (done?) ::done
                   (such-that-exhausted? e) ::such-that
                   ;; A bind result is validated while test.check generates.
                   (property/stop-signal? e)
                   (do (reset! unsupported e) ::stopped)
                   :else e))
        counts (select-keys @counters [:trials :passed :discarded])
        stopped @unsupported
        partial
        (cond
          stopped
          (engine/stop-result eng prop stopped)

          (= ::such-that native)
          (assoc base :status :exhausted :discards :all :exhausted {:discard :generator})

          (host/throwable? native)
          (engine/error-result eng prop :run (ex-message native) {})

          (false? (:pass? native))
          ;; Re-evaluate the reported inputs so the evidence carries the same
          ;; trial shape as every other engine, and so a flaky property is an
          ;; :error rather than misleading evidence.
          (let [again (evaluator prop (atom #{}) (fresh-counters))
                original (again (first (:fail native)))
                minimal (again (first (get-in native [:shrunk :smallest])))]
            (if (and (= :fail (:outcome original)) (= :fail (:outcome minimal)))
              (assoc base :status :fail :failure {:original original :minimal minimal}
                     :engine-data {:seed (:seed native)})
              (engine/error-result eng prop :run "failure did not reproduce on re-evaluation"
                                   {:original (:outcome original) :minimal (:outcome minimal)})))

          (< (:passed counts) requested)
          ;; The attempt budget ran out before enough valid trials passed.
          (assoc base :status :exhausted :discards :all :exhausted {:discard :assumption})

          :else (assoc base :status :pass :completion :trials))]
    (engine/finish prop
                   (cond-> (assoc partial :counts counts)
                     (and (not= :all (:discards partial)) (pos? (:discarded counts)))
                     (assoc :discards :some))
                   @used)))

#?(:cljs
   (defn- run-async
     "The run, awaiting each trial. test.check's quick-check calls the body
     synchronously, so this drives test.check's generators the way quick-check
     does: the same seed, random-state splits, sizes and depth-first shrink
     search. A seed therefore draws the same inputs as the synchronous run, and
     the same failure shrinks to the same example."
     [eng prop compiled {:keys [seed max-discard-ratio] :as opts}]
     (let [requested (engine/requested-trials opts)
           max-attempts (* requested (inc (or max-discard-ratio default-max-discard-ratio)))
           used (atom #{})
           counters (fresh-counters)
           ops (trial-ops counters)
           evaluate (fn [bindings]
                      (property/evaluate-trial-async
                       prop bindings
                       {:engine :test-check :ops ops :capabilities capabilities :used used}))
           names (mapv first compiled)
           ;; quick-check calls the property's generator, (tuple bindings-gen)
           ;; under fmap; fmap draws nothing, so this rose has the same values.
           args-gen (tg/tuple (tg/fmap #(zipmap names %) (apply tg/tuple (map second compiled))))
           base (engine/base-result eng prop)
           counts #(select-keys @counters [:trials :passed :discarded])
           failing? #(= :fail (:outcome %))
           shrink
           ;; quick-check's shrink-loop: descend into the children of each
           ;; failing node, otherwise move on to its right sibling.
           (fn shrink [nodes smallest]
             (if (empty? nodes)
               (js/Promise.resolve smallest)
               (let [node (first nodes)]
                 (.then (evaluate (first (rose/root node)))
                        (fn [trial]
                          (if (failing? trial)
                            (if-let [children (seq (rose/children node))]
                              (shrink children trial)
                              (shrink (rest nodes) trial))
                            (shrink (rest nodes) smallest)))))))
           search
           (fn search [attempt sizes rstate]
             (if (or (>= (:passed @counters) requested) (>= attempt max-attempts))
               (js/Promise.resolve nil)
               (let [[r1 r2] (random/split rstate)
                     tree (tg/call-gen args-gen r1 (first sizes))]
                 (.then (evaluate (first (rose/root tree)))
                        (fn [trial]
                          (swap! counters update :trials inc)
                          (case (:outcome trial)
                            :pass (swap! counters update :passed inc)
                            :discard (swap! counters update :discarded inc)
                            nil)
                          (if (failing? trial)
                            (.then (shrink (rose/children tree) trial)
                                   (fn [minimal] {:original trial :minimal minimal}))
                            (search (inc attempt) (rest sizes) r2)))))))
           finish (fn [partial]
                    (engine/finish prop
                                   (cond-> (assoc partial :counts (counts))
                                     (and (not= :all (:discards partial)) (pos? (:discarded @counters)))
                                     (assoc :discards :some))
                                   @used))]
       (-> (js/Promise.resolve nil)
           (.then #(search 0 (tg/make-size-range-seq 200) (random/make-random (or seed 0))))
           (.then (fn [failure]
                    ;; As in the synchronous run, re-evaluate the reported
                    ;; inputs so that a flaky property is an :error rather
                    ;; than misleading evidence.
                    (if-not failure
                      nil
                      (let [again (fn [{:keys [bindings]}]
                                    (property/evaluate-trial-async
                                     prop bindings
                                     {:engine :test-check :ops (trial-ops (fresh-counters))
                                      :capabilities capabilities :used (atom #{})}))]
                        ;; One after the other: without AsyncLocalStorage only
                        ;; one asynchronous trial may be in flight.
                        (-> (again (:original failure))
                            (.then (fn [original]
                                     (.then (again (:minimal failure))
                                            (fn [minimal]
                                              (assoc failure :reproduced
                                                     {:original original :minimal minimal}))))))))))
           (.then (fn [failure]
                    (finish
                     (cond
                       (and failure
                            (not (and (failing? (get-in failure [:reproduced :original]))
                                      (failing? (get-in failure [:reproduced :minimal])))))
                       (engine/error-result eng prop :run "failure did not reproduce on re-evaluation"
                                            {:original (get-in failure [:reproduced :original :outcome])
                                             :minimal (get-in failure [:reproduced :minimal :outcome])})

                       failure
                       (assoc base :status :fail
                              :failure (select-keys (:reproduced failure) [:original :minimal])
                              :engine-data {:seed (or seed 0)})

                       (< (:passed @counters) requested)
                       (assoc base :status :exhausted :discards :all :exhausted {:discard :assumption})

                       :else (assoc base :status :pass :completion :trials))))
                  (fn [e]
                    (finish
                     (let [e (host/unwrap-error e)]
                      (cond
                       (property/stop-signal? e) (engine/stop-result eng prop e)
                       (such-that-exhausted? e)
                       (assoc base :status :exhausted :discards :all :exhausted {:discard :generator})
                       :else (engine/error-result eng prop :run (ex-message e) {}))))))))))

(def engine
  {:id :test-check
   :version nil
   :capabilities capabilities
   :compile compile-generator
   :run (fn [prop compiled opts] (run {:id :test-check :version nil} prop compiled opts))
   #?@(:cljs [:run-async (fn [prop compiled opts]
                           (run-async {:id :test-check :version nil} prop compiled opts))])})
