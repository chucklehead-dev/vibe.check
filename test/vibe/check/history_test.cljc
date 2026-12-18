(ns vibe.check.history-test
  "Bounded linearizability, engine-free. Ported from jolt-hegel's history
  scenarios and budget tests with vibe.check's error keys."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check.history :as history]
            [vibe.check.host :as host]
            [vibe.check.property :as p]
            [vibe.check.trace :as trace]))

(defn- error-of [thunk] (host/try-catch-all (do (thunk) nil) e e))

(defn- register-step [state operation]
  (case (:operation operation)
    :write (when (and (= :return (:outcome operation)) (= :ok (:value operation)))
             {:state (:input operation)})
    :read (when (= state (:value operation)) {:state state})
    :fail {:state state}
    nil))

(defn- one-write [id partition start]
  [{:seq start :operation-id id :phase :invoke :operation :write :input 1 :partition partition}
   {:seq (inc start) :operation-id id :phase :return :value :ok :partition partition}])

(def overlap
  [{:seq 0 :operation-id :write :phase :invoke :operation :write :input 1}
   {:seq 1 :operation-id :read :phase :invoke :operation :read}
   {:seq 2 :operation-id :write :phase :return :value :ok}
   {:seq 3 :operation-id :read :phase :return :value 0}])

(deftest overlapping-operations-may-linearize-outside-invocation-order
  (let [witness (history/linearization 0 register-step overlap)]
    (is (= [:read :write] (:order witness)))
    (is (= 1 (:final-state witness)))
    (is (= 2 (:operation-count witness)))))

(deftest real-time-precedence-cannot-be-reordered
  (let [events [{:seq 0 :operation-id :write :phase :invoke :operation :write :input 1}
                {:seq 1 :operation-id :write :phase :return :value :ok}
                {:seq 2 :operation-id :read :phase :invoke :operation :read}
                {:seq 3 :operation-id :read :phase :return :value 0}]
        data (ex-data (error-of #(history/check! 0 register-step events {:name :register-agrees})))]
    (is (not (history/linearizable? 0 register-step events)))
    (is (= ::history/not-linearizable (:type data)))
    (is (= "vibe.check.history/register-agrees" (:vibe.check/origin data)))
    (is (= events (::history/events data)))
    (is (false? (::history/evidence-truncated? data)))
    (is (not (p/stop-signal? (error-of #(history/check! 0 register-step events))))
        "a non-linearizable history is a verdict, not a stop")))

(deftest throw-terminals-take-part-in-the-model
  (let [witness (history/check! :open register-step
                                [{:seq 9 :operation-id :f :phase :invoke :operation :fail}
                                 {:seq 10 :operation-id :f :phase :throw :exception-class "expected"}])]
    (is (= [:f] (:order witness)))
    (is (= :throw (-> witness :operations first :outcome)))))

(deftest partitions-use-one-model-state-each
  (let [events [{:seq 0 :operation-id :a-write :phase :invoke :operation :write :input 1 :account :a}
                {:seq 1 :operation-id :b-read :phase :invoke :operation :read :account :b}
                {:seq 2 :operation-id :a-write :phase :return :value :ok :account :a}
                {:seq 3 :operation-id :b-read :phase :return :value 0 :account :b}]
        witness (history/check! 0 register-step events {:partition-by #(-> % :invoke :account)})]
    (is (= [:a :b] (mapv :partition (:partitions witness))))
    (is (= [1 0] (mapv :final-state (:partitions witness))))))

(deftest malformed-histories-are-rejected
  (doseq [events [[{:seq 0 :operation-id :x :phase :invoke :operation :read}]
                  [{:seq 0 :operation-id :x :phase :invoke :operation :read}
                   {:seq 1 :operation-id :x :phase :invoke :operation :read}]
                  [{:seq 0 :operation-id :x :phase :invoke :operation :read}
                   {:seq 2 :operation-id :x :phase :return :value 0}]
                  [{:seq 0 :operation-id nil :phase :invoke :operation :read}
                   {:seq 1 :operation-id nil :phase :return :value 0}]]]
    (is (= ::history/malformed-history (:type (ex-data (error-of #(history/operations events))))))))

(deftest the-operation-bound-fails-before-search
  (let [events (vec (concat (one-write :a nil 0) (one-write :b nil 2)))
        data (ex-data (error-of #(history/check! 0 register-step events {:max-operations 1})))]
    (is (= ::history/operation-bound (:type data)))
    (is (= 2 (count (::history/events data))))
    (is (true? (::history/evidence-truncated? data)))))

(deftest search-budget
  (testing "an empty history is decided with no budget"
    (is (= :linearizable (:status (history/analyze 0 register-step [] {:max-search-steps 0})))))
  (testing "exact budget boundaries"
    (is (= :inconclusive (:status (history/analyze 0 register-step overlap {:max-search-steps 3}))))
    (let [enough (history/analyze 0 register-step overlap {:max-search-steps 4})]
      (is (= :linearizable (:status enough)))
      (is (= 4 (get-in enough [:search :search-steps])))))
  (testing "partitions share one global budget and keep witness order"
    (let [events (vec (concat (one-write :first :b 0) (one-write :second :a 2)
                              (one-write :third :b 4) (one-write :fourth :a 6)))
          run (fn [budget] (history/analyze 0 register-step events
                                            {:partition-by #(-> % :invoke :partition)
                                             :max-search-steps budget}))]
      (is (= :inconclusive (:status (run 3))))
      (is (= [[:b [:first :third]] [:a [:second :fourth]]]
             (mapv (juxt :partition :order) (get-in (run 4) [:witness :partitions])))))))

(deftest exhaustion-is-inconclusive-never-a-negative-verdict
  (let [events (one-write :w nil 0)]
    (doseq [thunk [#(history/linearization 0 register-step events {:max-search-steps 0})
                   #(history/linearizable? 0 register-step events {:max-search-steps 0})
                   #(history/check! 0 register-step events {:max-search-steps 0})]]
      (let [e (error-of thunk)]
        (is (= ::history/search-exhausted (:type (ex-data e))))
        (is (p/inconclusive? e))
        (is (p/stop-signal? e))))
    (testing "and passes through trace rules unchanged"
      (let [inner (error-of #(trace/check! events [(history/rule :budgeted {:initial 0 :step register-step
                                                                            :max-search-steps 0})]))]
        (is (p/inconclusive? inner))))))

(deftest model-callbacks
  (testing "a throwing model is reported with the operation"
    (let [data (ex-data (error-of #(history/check! 0 (fn [_ _] (throw (ex-info "model bug" {})))
                                                   (one-write :w nil 0))))]
      (is (= ::history/model-error (:type data)))))
  (testing "a transition must be nil or a map with :state"
    (is (= ::history/invalid-transition
           (:type (ex-data (error-of #(history/check! 0 (fn [_ _] :oops) (one-write :w nil 0))))))))
  (testing "control signals from the model pass through"
    (let [signal (p/discard-signal)]
      (is (identical? signal (error-of #(history/check! 0 (fn [_ _] (throw signal))
                                                        (one-write :w nil 0))))))))

(deftest history-rules-compose-with-trace-evidence
  (let [events [{:seq 1 :operation-id :read :phase :invoke :operation :read}
                {:seq 2 :operation-id :read :phase :return :value 1}]
        data (ex-data (error-of #(trace/check! events [(history/rule :register {:initial 0 :step register-step
                                                                                :sequence-start 1})])))]
    (is (= "vibe.check.trace/register" (:vibe.check/origin data)))
    (is (= events (::trace/events data)))))

(deftest invalid-options-are-usage-errors
  (doseq [thunk [#(history/check! 0 register-step [] {:max-operations -1})
                 #(history/check! 0 register-step [] {:bogus true})
                 #(history/check! 0 register-step [] {:partition-by 7})
                 #(history/analyze 0 :not-callable-at-all? [] {:max-search-steps -1})
                 #(history/rule :r {:initial 0})]]
    (is (p/usage-error? (error-of thunk)))))
