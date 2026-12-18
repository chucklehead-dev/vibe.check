(ns vibe.check.trace-test
  "Trace rules, engine-free. Ported from jolt-hegel's trace scenarios with
  vibe.check's error keys."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check.host :as host]
            [vibe.check.property :as p]
            [vibe.check.trace :as trace]))

(defn- error-of [thunk] (host/try-catch-all (do (thunk) nil) e e))

(def nested
  [{:seq 1 :operation-id 1 :parent-operation-id nil :phase :enter :role :agent/run}
   {:seq 2 :operation-id 2 :parent-operation-id 1 :phase :enter :role :agent/model}
   {:seq 3 :operation-id 2 :parent-operation-id 1 :phase :return :role :agent/model}
   {:seq 4 :operation-id 1 :parent-operation-id nil :phase :return :role :agent/run}])

(deftest semantic-rules-accept-a-complete-nested-trace
  (is (= nested
         (trace/check! nested
                       [(trace/contiguous-sequence)
                        (trace/closed-lifecycles)
                        (trace/synchronous-parentage)
                        (trace/every-eventually
                         :model-terminates
                         #(and (= :agent/model (:role %)) (= :enter (:phase %)))
                         #(contains? #{:return :throw} (:phase %)))]))))

(deftest async-histories-allow-a-parent-to-return-before-its-child
  (let [events [{:seq 1 :operation-id :parent :parent-operation-id nil
                 :context-id :request-9 :phase :invoke :operation :agent/run}
                {:seq 2 :operation-id :parent :phase :return}
                {:seq 3 :operation-id :child :parent-operation-id :parent
                 :context-id :request-9 :phase :invoke :operation :agent/model}
                {:seq 4 :operation-id :child :phase :return}]]
    (is (= events (trace/check! events [(trace/contiguous-sequence)
                                        (trace/closed-lifecycles)
                                        (trace/causal-parentage)
                                        (trace/context-coherence)])))
    (is (= "vibe.check.trace/synchronous-parentage"
           (:vibe.check/origin (ex-data (error-of #(trace/check! events [(trace/synchronous-parentage)]))))))))

(deftest causal-and-context-failures-keep-their-rule-origins
  (let [child-first [{:seq 1 :operation-id :child :parent-operation-id :parent
                      :context-id :r :phase :invoke}
                     {:seq 2 :operation-id :parent :parent-operation-id nil
                      :context-id :r :phase :invoke}]
        split-context [{:seq 1 :operation-id :parent :parent-operation-id nil
                        :context-id :r1 :phase :invoke}
                       {:seq 2 :operation-id :child :parent-operation-id :parent
                        :context-id :r2 :phase :invoke}]]
    (is (= "vibe.check.trace/parent-first"
           (:vibe.check/origin (ex-data (error-of #(trace/check! child-first [(trace/causal-parentage :parent-first)]))))))
    (is (= "vibe.check.trace/same-context"
           (:vibe.check/origin (ex-data (error-of #(trace/check! split-context [(trace/context-coherence :same-context)]))))))))

(deftest causal-links-need-canonical-earlier-fan-in
  (let [base [{:seq 1 :operation-id 1 :phase :invoke :causal-links []}
              {:seq 2 :operation-id "b" :phase :invoke :causal-links []}]
        with-links (fn [links] (conj base {:seq 3 :operation-id :c :phase :invoke :causal-links links}))
        ok? (fn [links] (nil? (error-of #(trace/check! (with-links links) [(trace/causal-links)]))))]
    (is (ok? [1 "b"]) "integers sort before strings")
    (is (not (ok? ["b" 1])) "links must be in canonical order")
    (is (not (ok? [1 1])) "links must be unique")
    (is (not (ok? [:missing])) "links must name an earlier invocation")
    (is (not (ok? [{:id 1}])) "links must be portable scalars")))

(deftest failures-carry-a-stable-origin-and-the-bounded-trace
  (let [events [{:seq 1} {:seq 3}]
        data (ex-data (error-of #(trace/check! events [(trace/contiguous-sequence :journal)])))]
    (is (= {:vibe.check/origin "vibe.check.trace/journal"
            :type ::trace/rule-failed
            ::trace/rule :journal
            ::trace/event-count 2
            ::trace/events events}
           data))))

(deftest sequence-rules
  (testing "scoped strict increase is not continuity"
    (let [events [{:seq 1 :scope :a :n 1} {:seq 2 :scope :b :n 1} {:seq 3 :scope :a :n 4}]]
      (is (nil? (error-of #(trace/check! events [(trace/ordered-sequence :inc {:value :n :scope :scope})]))))
      (is (some? (error-of #(trace/check! events [(trace/ordered-sequence :contig {:value :n :scope :scope
                                                                                    :order :contiguous})]))))))
  (testing "nondecreasing permits duplicates and gaps"
    (is (nil? (error-of #(trace/check! [{:seq 1} {:seq 1} {:seq 5}]
                                       [(trace/ordered-sequence :nd {:order :nondecreasing})]))))))

(deftest event-models-fold-each-scope
  (let [rule (trace/event-model :resource
                                {:initial :closed
                                 :scope :id
                                 :step (fn [state {:keys [op]}]
                                         (case [state op]
                                           [:closed :open] :open
                                           [:open :close] :closed
                                           :invalid))
                                 :invariant (fn [state _] (not= :invalid state))
                                 :final #(= :closed %)})]
    (is (nil? (error-of #(trace/check! [{:id 1 :op :open} {:id 2 :op :open}
                                        {:id 1 :op :close} {:id 2 :op :close}] [rule]))))
    (is (some? (error-of #(trace/check! [{:id 1 :op :open}] [rule]))) "final state must be closed")
    (is (some? (error-of #(trace/check! [{:id 1 :op :close}] [rule]))) "invariant")
    (is (some? (error-of #(trace/check! [:not-a-map] [rule]))))))

(deftest bounds-and-shapes
  (is (= ::trace/event-bound
         (:type (ex-data (error-of #(trace/check! [{:seq 1} {:seq 2}] [] {:max-events 1}))))))
  (is (= ::trace/invalid-trace (:type (ex-data (error-of #(trace/check! '({:seq 1}) [])))))))

(deftest invalid-definitions-are-usage-errors
  (doseq [[label thunk] {"max-events" #(trace/check! [] [] {:max-events 0})
                         "unknown option" #(trace/check! [] [] {:bogus 1})
                         "not a rule" #(trace/check! [] [(fn [_] true)])
                         "rule name" #(trace/rule 42 identity)
                         "sequence order" #(trace/ordered-sequence :x {:order :sideways})
                         "event model step" #(trace/event-model :x {})}]
    (let [e (error-of thunk)]
      (is (p/usage-error? e) label)
      (is (p/stop-signal? e) label))))

(deftest a-throwing-rule-keeps-its-origin-and-cause
  (let [e (error-of #(trace/check! [] [(trace/rule :boom (fn [_] (throw (ex-info "inner" {:x 1}))))]))]
    (is (= ::trace/rule-error (:type (ex-data e))))
    (is (= "vibe.check.trace/boom" (:vibe.check/origin (ex-data e))))
    (is (= {:x 1} (ex-data (ex-cause e))))))

(deftest control-signals-pass-through-rules-unchanged
  (doseq [signal [(p/discard-signal)
                  (p/unsupported-signal :draw-during-trial 'draw!)
                  (ex-info "inconclusive" {:vibe.check/inconclusive? true})]]
    (is (identical? signal (error-of #(trace/check! [] [(trace/rule :r (fn [_] (throw signal)))]))))))

(deftest engine-signals-pass-through-while-a-trial-runs
  (let [native (ex-info "engine assumption" {:type :some-engine/assumption})
        prop (p/property {:id "trace/engine-signal" :bindings []}
                         (fn [_] (trace/check! [] [(trace/rule :r (fn [_] (throw native)))])))]
    (is (identical? native
                    (error-of #(p/evaluate-trial prop {} {:engine :stub :ops {} :used (atom #{})
                                                          :propagate? (fn [e] (identical? e native))}))))))
