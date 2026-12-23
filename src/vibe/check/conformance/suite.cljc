(ns vibe.check.conformance.suite
  "The conformance suite every engine adapter runs. Each check takes a config
  and makes clojure.test assertions, so an adapter's test namespace states which
  engines it qualifies:

    (def config {:engines [my-engine test-check/engine]
                 :run-opts {:trials 100 :seed 7}
                 :native {:my-engine {:generator (my/int 0 3) :valid? #(<= 0 % 3)}}})
    (suite/deftests config)

  config:
    :engines   engines to qualify; checks that compare engines use all of them
    :run-opts  options for every run (default {:trials 100 :seed 7})
    :native    optional, per engine id: a native generator the engine must
               compile and a predicate for its values

  Only semantic outcomes are compared: status, failure kind, discard behaviour
  and class, and capability refusals. Seeds, counts, budgets and exact minima
  are engine-specific."
  #?(:cljs (:require-macros [vibe.check.conformance.suite]))
  (:require [clojure.string :as str]
            [clojure.test :as ct :refer [deftest is testing]]
            [vibe.check.clojure-test :as vct]
            [vibe.check.conformance.corpus :as corpus]
            [vibe.check.engine :as engine]
            [vibe.check.evidence :as evidence]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.property :as p :refer [for-all]]
            [vibe.check.report :as report]
            [vibe.check.result :as r]
            [vibe.check.stateful :as sm]))

(def default-run-opts {:trials 100 :seed 7})

(defn- run-opts [config] (merge default-run-opts (:run-opts config)))

(defn- run [config eng prop] (engine/check eng prop (run-opts config)))

(defn- entries
  "The corpus plus each engine's own native-generator entry."
  [config eng]
  (cond-> corpus/entries
    (get-in config [:native (:id eng)])
    (conj (corpus/native-entry (:id eng) (get-in config [:native (:id eng)])))))

(defn- entry [id] (some #(when (= id (:id %)) %) corpus/entries))

(defn corpus-runs-conform-and-match-semantic-expectations [config]
  (doseq [eng (:engines config)
          entry (entries config eng)]
    (testing (str (:id entry) " on " (:id eng))
      (reset! corpus/invocations {})
      (let [result (run config eng (:property entry))]
        (is (= [] (r/explain-run result)))
        (is (= (corpus/expectation entry eng) (r/semantic-outcome result)))
        (is (= (:id eng) (get-in result [:engine :id])))
        (is (= (:trials (run-opts config)) (get-in result [:counts :requested])))
        (when-let [phase (:error-phase entry)]
          (is (= phase (get-in result [:error :phase]))))
        (when-let [reason (:error-reason entry)]
          (is (= reason (get-in result [:error :data :reason]))))
        (when (corpus/never-invoked? entry eng)
          (is (nil? (get @corpus/invocations (:id entry)))
              "a preflight refusal never runs the property body"))))))

(defn failing-evidence-is-valid [config]
  (doseq [entry corpus/entries
          :when (:counterexample? entry)
          eng (:engines config)]
    (testing (str (:id entry) " on " (:id eng))
      (let [result (run config eng (:property entry))
            {:keys [original minimal]} (:failure result)]
        (is (r/fail? result))
        (is ((:counterexample? entry) (:bindings original)) "original example is a real counterexample")
        (is ((:counterexample? entry) (:bindings minimal)) "minimal example is a real counterexample")
        (is (= (set (map first (get-in entry [:property :bindings])))
               (set (keys (:bindings minimal)))))
        (when-let [cause? (:cause entry)]
          (is (cause? (:cause minimal))))))))

(defn portable-examples-replay-without-an-engine [config]
  (doseq [entry corpus/entries
          :when (:counterexample? entry)
          eng (:engines config)]
    (testing (str (:id entry) " from " (:id eng))
      (let [result (run config eng (:property entry))
            example (evidence/portable-example result)
            replayed (evidence/replay-portable (:property entry) example)]
        (is (= :reproduced (:status replayed)))
        (is (= (get-in result [:failure :minimal :bindings])
               (get-in replayed [:trial :bindings])))))))

(defn unsupported-and-error-runs-are-never-verdicts [config]
  (doseq [eng (:engines config)
          entry (entries config eng)
          :let [result (run config eng (:property entry))]
          :when (#{:unsupported :error} (:status result))]
    (testing (str (:id entry) " on " (:id eng))
      (is (not (r/verdict? result)))
      (is (not (contains? result :failure)))
      (is (nil? (evidence/portable-example result))))))

(defn undeclared-capabilities-are-reported-even-where-they-work [config]
  (doseq [eng (:engines config)]
    (is (= [{:kind :undeclared-capabilities :capabilities #{:draw-during-trial}}]
           (:warnings (run config eng (:property (entry :undeclared-draw)))))
        (str (:id eng)))))

(defn requires-are-inferred-from-the-body [config]
  (testing "for-all fills :requires from what the vars in its body declare"
    (doseq [[entry-id expected] {:inferred-draw #{:draw-during-trial}
                                 :inferred-trial-ops #{:target :events :observations}
                                 :helper-draw #{:draw-during-trial}
                                 :metadata-helper-target #{:target}
                                 ;; higher-order use is invisible; an explicit
                                 ;; :requires replaces inference
                                 :undeclared-draw #{}
                                 :overridden-draw #{}}]
      (is (= expected (:requires (:property (entry entry-id)))) (str entry-id))))
  (doseq [eng (:engines config)]
    (testing (str "runs report the inferred requirement on " (:id eng))
      (is (= #{:draw-during-trial}
             (:requires (run config eng (:property (entry :inferred-draw)))))))
    (when (engine/supports? eng :draw-during-trial)
      (testing (str "an overridden requirement is still reported as undeclared on " (:id eng))
        (is (= [{:kind :undeclared-capabilities :capabilities #{:draw-during-trial}}]
               (:warnings (run config eng (:property (entry :overridden-draw))))))))))

(defn a-pass-means-the-requested-valid-trials-passed [config]
  (doseq [eng (:engines config)
          entry (entries config eng)
          :let [result (run config eng (:property entry))]
          :when (r/pass? result)]
    (testing (str (:id entry) " on " (:id eng))
      (is (= :trials (:completion result)))
      (is (>= (get-in result [:counts :passed]) (get-in result [:counts :requested])))))
  (testing "discarded trials never count toward the request"
    (doseq [eng (:engines config)]
      (let [{:keys [counts]} (run config eng (:property (entry :partial-discard)))]
        (is (= (:trials (run-opts config)) (:requested counts)))
        (is (>= (:passed counts) (:requested counts)))
        (is (pos? (:discarded counts)))))))

(defn an-early-finish-means-the-search-space-was-exhausted [config]
  (let [prop (p/property {:id "corpus/no-inputs" :bindings []} (fn [_] true))]
    (doseq [eng (:engines config)]
      (let [result (run config eng prop)]
        (testing (str (:id eng))
          (is (= [] (r/explain-run result)))
          (is (r/pass? result))
          (when (< (get-in result [:counts :passed]) (get-in result [:counts :requested]))
            (is (= :search-space (:completion result)))))))))

(def malformed
  "Descriptions that pass the head check in for-all but are malformed below it."
  {"bad nested bounds" [:tuple [:integer 1 0]]
   "unknown nested head" [:vector [:bogus]]
   "negative size" [:vector [:integer 0 1] {:min-size -1}]
   "unknown size option" [:vector [:integer 0 1] {:size 3}]
   "inverted set size" [:set gen/boolean {:min-size 3 :max-size 1}]
   "missing integer bound" [:tuple [:integer 0]]
   "empty elements" [:hash-map {:a [:elements []]}]
   "fmap without a function" [:fmap :inc gen/boolean]
   "size options not a map" [:vector gen/boolean [1 2]]
   "malformed inside bind" [:bind (gen/vector gen/boolean {:max-size -2}) (fn [_] gen/boolean)]
   "inverted double bounds" [:double {:min 1 :max 0}]
   "NaN with a double bound" [:double {:min 0 :nan? true}]
   "infinite double bound" [:double {:max ##Inf}]
   "unknown string option" [:string {:alphabet "abc"}]
   "code point past Unicode" [:string {:max-codepoint 0x110000}]
   "only surrogate code points" [:string {:min-size 1 :min-codepoint 0xD800 :max-codepoint 0xDFFF}]
   "no characters, even for empty strings" [:string {:min-codepoint 0xD800 :max-codepoint 0xD8FF}]
   "empty one-of" [:one-of []]
   "malformed inside one-of" [:one-of [gen/boolean [:integer 2 1]]]
   "map-of size options" [:map-of gen/boolean gen/boolean {:min-size -1}]
   "recursive without a function" [:recursive gen/boolean :vector {}]
   "negative recursive depth" [:recursive gen/boolean (fn [s] (gen/vector s)) {:max-depth -1}]
   "no room for a leaf" [:recursive gen/boolean (fn [s] (gen/vector s)) {:max-leaves 0}]
   "malformed recursive branch" [:recursive gen/boolean (fn [_] [:integer 1 0]) {}]
   ;; The constructors keep the options they are given.
   "gen/vector with an unknown option" (gen/vector gen/boolean {:size 3})
   "gen/vector with options not a map" (gen/vector gen/boolean [1 2])
   "gen/set with an unknown option" (gen/set gen/boolean {:size 3})})

(defn malformed-descriptions-are-compile-errors [config]
  (doseq [[label d] malformed
          eng (:engines config)]
    (testing (str label " on " (:id eng))
      (let [result (run config eng (p/property {:id "corpus/malformed" :bindings [[:x d]]}
                                               (fn [_] true)))]
        (is (= [] (r/explain-run result)))
        (is (= :error (:status result)))
        (is (= :compile (get-in result [:error :phase])))
        (is (some? (get-in result [:error :data :reason])))
        (is (nil? (get-in result [:error :data :during])) "found before the run")
        (is (zero? (get-in result [:counts :trials])))))))

(defn recursive-branches-are-compiled-before-the-run [config]
  (doseq [eng (:engines config)
          [label branch expected]
          [["a foreign generator"
            (fn [_] (gen/native :vibe.check.conformance/no-such-engine :anything))
            :unsupported]
           ["a branch function that throws" (fn [_] (throw (ex-info "bad branch" {}))) :error]]]
    (testing (str label " on " (:id eng))
      (let [result (run config eng (p/property {:id "corpus/recursive-branch"
                                                :bindings [[:x (gen/recursive gen/boolean branch)]]}
                                               (fn [_] true)))]
        (is (= [] (r/explain-run result)))
        (is (= expected (:status result)))
        (is (= :compile (get-in result [expected :phase])))
        (is (zero? (get-in result [:counts :trials])))))))

(def opaque-values
  "Values `just` and `elements` accept that are not plain EDN collections."
  [\a #uuid "00000000-0000-0000-0000-000000000001" #inst "2020-01-01" #"re" #{inc}])

(defn any-value-can-be-generated-and-replayed [config]
  (doseq [eng (:engines config)]
    (testing (str (:id eng))
      (let [prop (for-all {:id "corpus/any-value"}
                   [x (gen/elements opaque-values) y (gen/just (first opaque-values))]
                   (= [x y] :neither))
            result (run config eng prop)]
        (is (= [] (r/explain-run result)))
        (is (= :fail (:status result)))
        (is (= :reproduced
               (:status (evidence/replay-portable prop (evidence/portable-example result)))))))))

(defn bind-results-are-validated-during-generation [config]
  (doseq [eng (:engines config)]
    (let [result (run config eng (for-all {:id "corpus/bind-result"}
                                   [x (gen/bind (gen/integer 0 3) (fn [n] [:integer n 0]))]
                                   (integer? x)))]
      (testing (str (:id eng))
        (is (= [] (r/explain-run result)))
        (is (= :error (:status result)))
        (is (= :compile (get-in result [:error :phase])))
        (is (= :generation (get-in result [:error :data :during])))))))

(defn draw-arguments-are-validated-during-generation [config]
  (doseq [eng (:engines config)
          :when (engine/supports? eng :draw-during-trial)]
    (let [bad (run config eng (for-all {:id "corpus/bad-draw" :requires #{:draw-during-trial}}
                                [x (gen/integer 0 3)]
                                (< x (p/draw! [:integer 5 1]))))
          foreign (run config eng (for-all {:id "corpus/foreign-draw" :requires #{:draw-during-trial}}
                                    [x (gen/integer 0 3)]
                                    (< x (p/draw! (gen/native :vibe.check.conformance/no-such-engine
                                                              :anything)))))]
      (testing (str (:id eng))
        (is (= [] (r/explain-run bad) (r/explain-run foreign)))
        (is (= [:error :compile] [(:status bad) (get-in bad [:error :phase])]))
        (is (= [:unsupported :compile] [(:status foreign) (get-in foreign [:unsupported :phase])]))))))

(defn examples-found-by-any-engine-falsify-the-property [config]
  ;; Evaluates every engine's example with the engine-independent evaluator.
  ;; This shows the evidence is portable data; it does not run the example
  ;; through another engine's runner (no engine has that entry point yet).
  (doseq [entry corpus/entries
          :when (:counterexample? entry)
          eng (:engines config)]
    (let [example (evidence/portable-example (run config eng (:property entry)))]
      (is (= :reproduced (:status (evidence/replay-portable (:property entry) example)))
          (str (:id entry) " from " (:id eng))))))

;; ---------------------------------------------------------------------------
;; Native replay, for engines that offer it

(def replay-calls (atom 0))

(defn- threshold [opts]
  (for-all (merge {:id "replay/threshold"} opts)
    [x (gen/integer 0 1000)]
    (swap! replay-calls inc)
    (< x 500)))

(defn native-replay-reproduces-and-checks-identity [config]
  (doseq [eng (:engines config)
          :when (engine/supports? eng :native-replay)]
    (testing (str (:id eng))
      (let [recorded (run config eng (threshold {}))
            reference (get-in recorded [:replay :native])]
        (is (= {:id (:id eng) :version (:version eng)} (:engine reference)))
        (testing "reproduces the minimal trial"
          (reset! replay-calls 0)
          (let [replayed (engine/replay-native eng (threshold {}) reference)]
            (is (= :reproduced (:status replayed)))
            (is (= (get-in recorded [:failure :minimal :bindings])
                   (get-in replayed [:trial :bindings])))
            (is (pos? @replay-calls))))
        (doseq [[label prop path]
                [["different origin" (threshold {:id "replay/other"}) [:property :origin]]
                 ["different inputs, same origin"
                  (for-all {:id "replay/threshold"} [x (gen/integer 0 999)]
                    (swap! replay-calls inc) (< x 500))
                  [:property :fingerprint]]
                 ["new requirement, same origin" (threshold {:requires #{:target}})
                  [:property :fingerprint]]
                 ["bumped revision" (threshold {:revision "2"}) [:property :revision]]]]
          (testing label
            (reset! replay-calls 0)
            (let [replayed (engine/replay-native eng prop reference)]
              (is (= :incompatible (:status replayed)))
              (is (some #(= path (:path %)) (:mismatches replayed)))
              (is (zero? @replay-calls)))))
        (testing "another engine version or engine"
          (reset! replay-calls 0)
          (let [stale (assoc-in reference [:engine :version] "stale/0.0.0")
                foreign (assoc-in reference [:engine :id] :vibe.check.conformance/other)]
            (is (= [{:path [:engine :version] :expected "stale/0.0.0" :actual (:version eng)}]
                   (:mismatches (engine/replay-native eng (threshold {}) stale))))
            (is (= :incompatible (:status (engine/replay-native eng (threshold {}) foreign))))
            (is (zero? @replay-calls))))))))

(defn engines-without-native-replay-say-so [config]
  (doseq [eng (:engines config)
          :when (not (engine/supports? eng :native-replay))]
    (let [reference {:vibe.check/native-reference 1
                     :engine {:id (:id eng) :version (:version eng)}
                     :property (:property (engine/base-result eng (threshold {})))}]
      (is (= {:status :unsupported :capabilities #{:native-replay}}
             (engine/replay-native eng (threshold {}) reference))
          (str (:id eng))))))

(defn portable-replay-of-a-draw-is-unsupported [config]
  (doseq [eng (:engines config)
          :when (engine/supports? eng :draw-during-trial)]
    (let [prop (for-all {:id "replay/draws" :requires #{:draw-during-trial}} [x (gen/integer 0 3)]
                 (< (+ x (p/draw! (gen/integer 0 3))) 0))
          result (run config eng prop)]
      (is (= :fail (:status result)))
      (is (= {:status :unsupported :capabilities #{:draw-during-trial}}
             (evidence/replay-portable prop (evidence/portable-example result)))))))

;; ---------------------------------------------------------------------------
;; Asynchronous trials

#?(:cljs
   (def ^:private unawaited
     "The semantic outcome of a body whose promise nobody awaits."
     {:status :unsupported :discards :none
      :unsupported {:phase :trial :capabilities #{:async-trial} :operation 'promise}}))

(defn check-never-awaits [config]
  (testing "check refuses a property declared :async? on every engine, before any trial"
    (doseq [eng (:engines config)]
      (let [calls (atom 0)
            prop (for-all {:id "async/declared" :async? true} [x (gen/integer 0 3)]
                   (swap! calls inc)
                   (<= 0 x 3))
            result (run config eng prop)]
        (is (= [] (r/explain-run result)) (str (:id eng)))
        (is (= {:status :unsupported :discards :none
                :unsupported {:phase :preflight :capabilities #{:async-trial}}}
               (r/semantic-outcome result))
            (str (:id eng)))
        (is (zero? @calls) (str (:id eng))))))
  #?(:cljs
     (testing "a body that returns a promise to check is :unsupported, never a verdict"
       (doseq [eng (:engines config)]
         (let [prop (for-all {:id "async/undeclared"} [x (gen/integer 0 3)]
                      (js/Promise.resolve false))
               result (run config eng prop)]
           (is (= [] (r/explain-run result)) (str (:id eng)))
           (is (= unawaited (r/semantic-outcome result)) (str (:id eng))))))))

#?(:cljs
   (defn- later
     "A promise of `value` that settles on a later turn of the event loop."
     [value]
     (js/Promise. (fn [resolve] (js/setTimeout #(resolve value) 0)))))

#?(:cljs
   (def ^:private async-entries
     "Asynchronous counterparts of corpus entries: id, property, expected
     semantic outcome on an engine with :async-trial, and a counterexample
     predicate for failing ones."
     [{:id :async-pass
       :property (for-all {:id "async/pass" :async? true} [x (gen/integer 0 1000)]
                   (.then (later x) #(<= 0 % 1000)))
       :expect {:status :pass :discards :none}}
      {:id :async-falsified
       :property (for-all {:id "async/falsified" :async? true} [x (gen/integer 0 1000)]
                   (.then (later x) #(< % 500)))
       :expect {:status :fail :discards :none :failure-kind :falsified}
       :counterexample? (fn [{:keys [x]}] (<= 500 x 1000))}
      {:id :async-rejected
       :property (for-all {:id "async/rejected" :async? true} [x (gen/integer 0 100)]
                   (.then (later x)
                          (fn [x] (when (> x 10) (throw (ex-info "too big" {:x x}))) true)))
       :expect {:status :fail :discards :none :failure-kind :thrown}
       :counterexample? (fn [{:keys [x]}] (<= 11 x 100))}
      {:id :async-assume-after-await
       :property (for-all {:id "async/assume" :async? true} [x (gen/integer 0 9)]
                   (.then (later x) (fn [x] (p/assume! (even? x)) (even? x))))
       :expect {:status :pass :discards :some}}]))

#?(:cljs
   (defn- each-in-turn
     "Call (f item) for each item, each after the promise of the one before has
     settled. Returns a promise."
     [f items]
     (reduce (fn [^js prior item] (.then prior #(f item))) (js/Promise.resolve nil) items)))

#?(:cljs
   (defn async-trials
     "The checks for :async-trial, run through check-async. Returns a promise;
     deftests runs it as an asynchronous clojure.test test on ClojureScript."
     [config]
     (each-in-turn
      (fn [[eng entry]]
        (let [label (str (:id entry) " on " (:id eng))]
          (.then (engine/check-async eng (:property entry) (run-opts config))
                 (fn [result]
                   (testing label
                     (is (= [] (r/explain-run result)))
                     (is (= (:trials (run-opts config)) (get-in result [:counts :requested])))
                     (if (engine/supports? eng :async-trial)
                       (do
                         (is (= (:expect entry) (r/semantic-outcome result)))
                         (when (r/pass? result) (is (= :trials (:completion result))))
                         (when-let [ok? (:counterexample? entry)]
                           (is (ok? (get-in result [:failure :original :bindings])))
                           (is (ok? (get-in result [:failure :minimal :bindings])))))
                       (is (= {:status :unsupported :discards :none
                               :unsupported {:phase :preflight :capabilities #{:async-trial}}}
                              (r/semantic-outcome result)))))))))
      (for [eng (:engines config) entry async-entries] [eng entry]))))

#?(:cljs
   (defn async-undeclared-promises-are-reported
     "Undeclared, a body's promise is awaited where the engine can, with a
     warning; elsewhere the run is :unsupported, as under check."
     [config]
     (each-in-turn
      (fn [eng]
        (let [prop (for-all {:id "async/undeclared"} [x (gen/integer 0 9)] (later true))]
          (.then (engine/check-async eng prop (run-opts config))
                 (fn [result]
                   (testing (str (:id eng))
                     (if (engine/supports? eng :async-trial)
                       (is (= [{:kind :undeclared-capabilities :capabilities #{:async-trial}}]
                              (:warnings result)))
                       (is (= unawaited (r/semantic-outcome result)))))))))
      (:engines config))))

;; ---------------------------------------------------------------------------
;; clojure.test integration and reporting

(defn- published
  "The clojure.test events `f` reports, captured instead of counted."
  [f]
  (let [events (atom [])]
    (binding [ct/report #(swap! events conj %)]
      (f))
    @events))

(defn- with-engine [config eng] (assoc (run-opts config) :engine eng))

(defn clojure-test-assertions-decide-trials [config]
  (doseq [eng (:engines config)]
    (testing (str (:id eng))
      (testing "a failing assertion fails the trial and shrinks; only the minimal trial is reported"
        (let [prop (for-all {:id "clojure-test/assertion"} [x (gen/integer 0 100)]
                     (is (< x 50)))
              result (atom nil)
              during (published #(reset! result (vct/run (with-engine config eng) prop)))
              {:keys [minimal]} (:failure @result)
              events (published #(vct/report! @result))]
          (is (= [] during) "no trial reports to clojure.test while the engine runs")
          (is (= [] (r/explain-run @result)))
          (is (= :fail (:status @result)))
          (is (= :thrown (get-in minimal [:cause :kind])))
          (is (<= 50 (get-in minimal [:bindings :x]) 100))
          (is (str/starts-with? (get-in minimal [:cause :data :vibe.check/origin])
                                "vibe.check.clojure-test/"))
          (is (= [:fail] (mapv :type events)))
          (is (= '(< x 50) (:expected (first events))))
          (is (str/includes? (:message (first events)) "clojure-test/assertion"))))
      (testing "passing assertions report one pass"
        (let [prop (for-all {:id "clojure-test/assertion-passes"} [x (gen/integer 0 100)]
                     (is (<= 0 x 100))
                     nil)
              result (atom nil)
              during (published #(reset! result (vct/run (with-engine config eng) prop)))]
          (is (= [] during))
          (is (= :pass (:status @result)) "assertions decide; the nil return is ignored")
          (is (= [:pass] (mapv :type (published #(vct/report! @result)))))))
      (testing "without assertions the return value decides"
        (let [result (vct/run (with-engine config eng)
                              (for-all {:id "clojure-test/falsy"} [x (gen/integer 0 100)] (< x 50)))]
          (is (= :falsified (get-in result [:failure :minimal :cause :kind])))
          (is (= [:fail] (mapv :type (published #(vct/report! result))))))))))

(defn- never-supported []
  (p/property {:id "clojure-test/never-supported" :bindings []
               :requires #{:vibe.check.conformance/never}}
              (fn [_] true)))

(defn each-status-reports-to-clojure-test [config]
  (doseq [eng (:engines config)
          [label prop expected] [["pass" (:property (entry :scalar-domain)) [:pass]]
                                 ["fail" (:property (entry :falsified-threshold)) [:fail]]
                                 ["exhausted" (:property (entry :total-discard)) [:fail]]
                                 ["error" (:property (entry :trace-usage-error)) [:error]]
                                 ["unsupported" (never-supported) [:fail]]]]
    (testing (str label " on " (:id eng))
      (let [result (vct/run (with-engine config eng) prop)]
        (is (= (keyword label) (:status result)))
        (is (= expected (mapv :type (published #(vct/report! result)))))
        (is (= (first expected) (report/outcome result)))
        (is (str/starts-with? (report/explain result) (str/upper-case label))))))
  (testing "an unsupported run can be skipped instead"
    (doseq [eng (:engines config)]
      (let [result (vct/run (with-engine config eng) (never-supported))]
        (is (= :skip (report/outcome result {:on-unsupported :skip})))
        (let [out (atom nil)
              events (published
                      #(reset! out (with-out-str
                                     #?(:cljs (vct/report! {:on-unsupported :skip} result)
                                        :default (binding [ct/*test-out* *out*]
                                                   (vct/report! {:on-unsupported :skip} result))))))]
          (is (= [] events) "a skipped run makes no assertion")
          (is (str/starts-with? @out "SKIP UNSUPPORTED")))))))

(defn defspec-options-reach-the-engine [config]
  (doseq [eng (:engines config)]
    (testing (str (:id eng))
      (let [prop (:property (entry :scalar-domain))
            defaults (assoc (run-opts config) :engine eng)]
        (is (= 25 (get-in (vct/run-spec (assoc defaults :trials 25) prop nil)
                          [:counts :requested])))
        (is (= 7 (get-in (vct/run-spec (assoc defaults :trials 25) prop 7)
                         [:counts :requested]))
            "a number given when calling the spec overrides the trials")
        (is (= :pass (:status (vct/run-spec defaults prop {:trials 10}))))))))

(defn counting-runner-counts-outcomes [config]
  (doseq [eng (:engines config)]
    (testing (str (:id eng))
      (let [events (atom [])
            runner (report/counting-runner {:reporter #(swap! events conj %)})
            go (fn [prop] #(engine/check eng prop (run-opts config)))]
        (report/run! runner "pass" (go (:property (entry :scalar-domain))))
        (report/run! runner "fail" (go (:property (entry :falsified-threshold))))
        (report/run! runner "error" (go (:property (entry :history-inconclusive))))
        (report/run! runner "unsupported" (go (never-supported)))
        (report/run! runner "threw" #(throw (ex-info "setup failed" {})))
        (is (= {:runs 5 :pass 1 :fail 2 :error 2 :skip 0} (report/counts runner)))
        (is (= 4 (report/failure-count runner)))
        (is (not (report/passed? runner)))
        (is (= [:pass :fail :error :fail :error] (mapv :outcome @events)))
        (is (some? (:exception (last @events))))))))

;; ---------------------------------------------------------------------------
;; State machines

(defn state-machine-failures-carry-their-commands [config]
  (doseq [eng (:engines config)
          :when (engine/supports? eng :state-machine)]
    (testing (str "invariant failure on " (:id eng))
      (let [result (run config eng (:property (entry :state-machine-invariant)))
            start (get-in result [:failure :minimal :bindings :start])
            data (get-in result [:failure :minimal :cause :data])
            trace (sm/failure-trace result)
            journal (sm/failure-journal result)]
        (is (= :fail (:status result)))
        (is (= "vibe.check.stateful/invariant:in-range" (:vibe.check/origin data)))
        (is (= :invariant (::sm/phase data)))
        (is (corpus/reaches-limit? start 4 trace) "the minimal trace really breaks the invariant")
        (is (= (mapv sm/rule-id trace) (mapv :rule (:events journal)))
            "the journal records the applied rules")
        (is (corpus/consistent-history? start journal))
        (is (= #{:state-machine} (:capabilities-used result)))
        (is (nil? (:warnings result)) "the engine's own choices are not undeclared draws")))
    (testing (str "rule error on " (:id eng))
      (let [result (run config eng (:property (entry :state-machine-rule-error)))
            data (get-in result [:failure :minimal :cause :data])]
        (is (= :fail (:status result)))
        (is (= "seven" (get-in result [:failure :minimal :cause :message])))
        (is (= {:x 7 :vibe.check/origin "vibe.check.stateful/rule:push"
                ::sm/phase :rule ::sm/name :push}
               (dissoc data ::sm/trace)))
        (is (= :push (peek (::sm/trace data))))))
    (testing (str "usage error on " (:id eng))
      (let [result (run config eng (:property (entry :state-machine-usage-error)))]
        (is (= :run (get-in result [:error :phase])))
        (is (= :usage (get-in result [:error :data :reason])))))))

(def checks
  "Every check in the suite, in order."
  [#'corpus-runs-conform-and-match-semantic-expectations
   #'failing-evidence-is-valid
   #'portable-examples-replay-without-an-engine
   #'unsupported-and-error-runs-are-never-verdicts
   #'undeclared-capabilities-are-reported-even-where-they-work
   #'requires-are-inferred-from-the-body
   #'a-pass-means-the-requested-valid-trials-passed
   #'an-early-finish-means-the-search-space-was-exhausted
   #'malformed-descriptions-are-compile-errors
   #'recursive-branches-are-compiled-before-the-run
   #'any-value-can-be-generated-and-replayed
   #'bind-results-are-validated-during-generation
   #'draw-arguments-are-validated-during-generation
   #'examples-found-by-any-engine-falsify-the-property
   #'native-replay-reproduces-and-checks-identity
   #'engines-without-native-replay-say-so
   #'portable-replay-of-a-draw-is-unsupported
   #'check-never-awaits
   #'clojure-test-assertions-decide-trials
   #'each-status-reports-to-clojure-test
   #'defspec-options-reach-the-engine
   #'counting-runner-counts-outcomes
   #'state-machine-failures-carry-their-commands])

(defn run-checks
  "Run every check against `config` inside the caller's deftest."
  [config]
  (doseq [check checks]
    (testing (str (:name (meta check)))
      (host/try-catch-all
        (check config)
        e
        (is (nil? e) (str (:name (meta check)) " threw"))))))

(def async-checks
  "Checks that return a promise; ClojureScript only."
  #?(:cljs [#'async-trials #'async-undeclared-promises-are-reported] :default []))

(def async-check-names
  "The names of async-checks, for `deftests`: compiled ClojureScript expands
  it on the JVM, where async-checks is empty."
  '[async-trials async-undeclared-promises-are-reported])

#?(:cljs
   (defn run-async-check
     "Run an asynchronous check inside the caller's async deftest, then `done`."
     [check config done]
     (-> (js/Promise.resolve nil)
         (.then #(check config))
         (.catch (fn [e] (is (nil? e) (str (:name (meta check)) " threw"))))
         (.then (fn [_] (done))))))

(defmacro deftests
  "Define one deftest per suite check, each running it against `config`. On
  ClojureScript the asynchronous checks become async tests."
  [config]
  ;; Compiled ClojureScript expands this on the JVM (&env has :ns there),
  ;; where syntax quote would name clojure.test, so it names cljs.test itself.
  (let [compiled-cljs? (contains? &env :ns)
        js? (or compiled-cljs? #?(:cljs true :default false))
        deftest-sym (if compiled-cljs? 'cljs.test/deftest `deftest)
        async-sym (if compiled-cljs? 'cljs.test/async `ct/async)
        is-sym (if compiled-cljs? 'cljs.test/is `is)]
    `(do
       ~@(for [check checks
               :let [n (:name (meta check))]]
           `(~deftest-sym ~(symbol (str "conformance-" n))
              (~(symbol "vibe.check.conformance.suite" (str n)) ~config)))
       ~@(for [n (when js? async-check-names)]
           `(~deftest-sym ~(symbol (str "conformance-" n))
              (~async-sym done#
                (run-async-check ~(symbol "vibe.check.conformance.suite" (str n)) ~config done#))))
       ;; async-check-names is kept by hand; fail when it drifts from
       ;; async-checks, which would leave an async check without a test.
       ~@(when js?
           [`(~deftest-sym ~'conformance-async-check-names-match
               (~is-sym (= (set async-check-names)
                           (set (map (comp :name meta) async-checks)))))]))))
