(ns vibe.check.event-contract-test
  "The hegel.operation-events revision \"1\" contract, ported from jolt-hegel's
  canonical event-contract tests. The identity is unchanged; error keys are
  vibe.check's own, and envelopes are checked with validate!."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check.event-contract :as contract]
            [vibe.check.host :as host]
            [vibe.check.property :as p]
            [vibe.check.trace :as trace]))

(defn- error-of [thunk] (host/try-catch-all (do (thunk) nil) e e))

(defn- error-data [thunk] (ex-data (error-of thunk)))

(def ^:private ops contract/hegel-operation-events)

(defn- check!
  ([events] (contract/check-events! ops events))
  ([events opts] (contract/check-events! ops events opts)))

(defn- rejected-as? [type thunk]
  (= type (:type (error-data thunk))))

(def ^:private one-return
  [{:seq 1 :operation-id :read :phase :invoke :operation :read
    :parent-operation-id nil :context-id :request-1 :causal-links []
    :extra {:preserved true}}
   {:seq 2 :operation-id :read :phase :return :value :ok
    :extra :terminal-metadata}])

(deftest identity-and-minimal-complete-profile-are-accepted
  (testing "the profile identity is public and versioned"
    (is (= {:contract-id "hegel.operation-events" :contract-revision "1"}
           (contract/contract-identity ops)))
    (is (= [ops] contract/contracts)))
  (testing "empty and complete histories return their identical vectors"
    (let [empty-events []]
      (is (identical? empty-events (check! empty-events))))
    (let [checked (check! one-return)]
      (is (identical? one-return checked))
      (is (= {:preserved true} (-> checked first :extra)))
      (is (= :terminal-metadata (-> checked second :extra)))))
  (testing "presence and model semantics are different obligations"
    (let [nil-operation (assoc-in one-return [0 :operation] nil)]
      (is (identical? nil-operation (check! nil-operation))))))

(deftest canonical-profile-allows-async-parentage-and-throw-terminals
  (let [async-events
        [{:seq 1 :operation-id :parent :phase :invoke :operation :start
          :parent-operation-id nil :context-id :request-2 :causal-links []}
         {:seq 2 :operation-id :parent :phase :return :value :done}
         {:seq 3 :operation-id :child :phase :invoke :operation :work
          :parent-operation-id :parent :context-id :request-2
          :causal-links [:parent]}
         {:seq 4 :operation-id :child :phase :throw :exception-class "expected"}]]
    (is (identical? async-events (check! async-events)))))

(deftest canonical-profile-uses-tagged-scalar-causal-link-order
  (let [mixed-events
        [{:seq 1 :operation-id 10 :phase :invoke :operation :first
          :parent-operation-id nil :context-id :request-3 :causal-links []}
         {:seq 2 :operation-id 10 :phase :return}
         {:seq 3 :operation-id 2 :phase :invoke :operation :second
          :parent-operation-id nil :context-id :request-3 :causal-links []}
         {:seq 4 :operation-id 2 :phase :return}
         {:seq 5 :operation-id :keyword :phase :invoke :operation :third
          :parent-operation-id nil :context-id :request-3 :causal-links []}
         {:seq 6 :operation-id :keyword :phase :return}
         {:seq 7 :operation-id "string" :phase :invoke :operation :fourth
          :parent-operation-id nil :context-id :request-3 :causal-links []}
         {:seq 8 :operation-id "string" :phase :return}
         {:seq 9 :operation-id 'symbol :phase :invoke :operation :join
          :parent-operation-id nil :context-id :request-3
          :causal-links [10 2]}
         {:seq 10 :operation-id 'symbol :phase :return}]
        noncanonical (assoc-in mixed-events [8 :causal-links] [2 10])]
    (is (identical? mixed-events (check! mixed-events)))
    (is (rejected-as? ::trace/rule-failed #(check! noncanonical)))))

(deftest canonical-profile-rejects-legacy-and-invalid-event-shapes
  (let [legacy-enter [{:seq 1 :operation-id :legacy :phase :enter :operation :read
                       :parent-operation-id nil :context-id :request :causal-links []}
                      {:seq 2 :operation-id :legacy :phase :return}]
        boolean-id (mapv #(assoc % :operation-id false) one-return)
        composite-id (mapv #(assoc % :operation-id {:not :scalar}) one-return)
        missing-operation (dissoc (first one-return) :operation)
        missing-parent (dissoc (first one-return) :parent-operation-id)
        missing-context (dissoc (first one-return) :context-id)
        missing-links (dissoc (first one-return) :causal-links)]
    (is (rejected-as? ::trace/rule-failed #(check! legacy-enter)))
    (is (rejected-as? ::trace/rule-failed #(check! boolean-id)))
    (is (rejected-as? ::trace/rule-failed #(check! composite-id)))
    (doseq [events [boolean-id composite-id [nil] [42]
                    [(dissoc (first one-return) :seq) (second one-return)]]]
      (is (= "vibe.check.trace/hegel.operation-events/shape"
             (:vibe.check/origin (error-data #(check! events))))))
    (doseq [event [missing-operation missing-parent missing-context missing-links]]
      (is (rejected-as? ::trace/rule-failed
                        #(check! [event (second one-return)]))))))

(deftest canonical-profile-rejects-sequence-lifecycle-and-metadata-violations
  (let [gapped (assoc-in one-return [1 :seq] 3)
        dangling-links (assoc-in one-return [0 :causal-links] [:absent])
        duplicate-links
        [{:seq 1 :operation-id :parent :phase :invoke :operation :start
          :parent-operation-id nil :context-id :request :causal-links []}
         {:seq 2 :operation-id :child :phase :invoke :operation :work
          :parent-operation-id :parent :context-id :request
          :causal-links [:parent :parent]}
         {:seq 3 :operation-id :parent :phase :return}
         {:seq 4 :operation-id :child :phase :return}]
        missing-parent
        [{:seq 1 :operation-id :child :phase :invoke :operation :work
          :parent-operation-id :absent :context-id :request :causal-links []}
         {:seq 2 :operation-id :child :phase :return}]
        mismatched-context
        [{:seq 1 :operation-id :parent :phase :invoke :operation :start
          :parent-operation-id nil :context-id :outer :causal-links []}
         {:seq 2 :operation-id :child :phase :invoke :operation :work
          :parent-operation-id :parent :context-id :inner :causal-links []}
         {:seq 3 :operation-id :child :phase :return}
         {:seq 4 :operation-id :parent :phase :return}]
        incomplete [(first one-return)]]
    (doseq [events [gapped dangling-links duplicate-links missing-parent
                    mismatched-context incomplete]]
      (is (rejected-as? ::trace/rule-failed #(check! events))))
    (is (rejected-as? ::trace/rule-failed
                      #(check! one-return {:sequence-start 0})))
    (is (identical? one-return
                    (check! one-return {:max-events 2
                                                  :sequence-start 1})))))

(deftest canonical-options-and-envelope-boundaries-are-fail-closed
  (testing "bad options are usage errors"
    (doseq [opts [nil [] {:max-events 0} {:max-events -1} {:max-events 1.5}
                  {:sequence-start nil} {:sequence-start false} {:unknown true}]]
      (let [data (error-data #(check! one-return opts))]
        (is (= ::contract/invalid-options (:type data)))
        (is (true? (:vibe.check/usage-error? data))))))
  (testing "oversized and non-vector inputs preserve the trace boundary taxonomy"
    (let [oversized (vec (repeat 257 {}))
          oversized-data (error-data #(check! oversized))
          nonvector-data (error-data #(check! '()))]
      (is (= ::trace/event-bound (:type oversized-data)))
      (is (not (contains? oversized-data ::trace/events)))
      (is (= ::trace/invalid-trace (:type nonvector-data)))))
  (testing "a closed, correctly identified envelope returns identically"
    (let [envelope {:contract-id "hegel.operation-events"
                    :contract-revision "1"
                    :events one-return}]
      (is (identical? envelope (contract/validate! ops envelope)))
      (is (identical? envelope
                      (contract/validate! ops envelope {:max-events 2
                                                        :sequence-start 1})))))
  (testing "bad envelopes are usage errors without event evidence"
    (doseq [envelope [nil [] {:contract-id "hegel.operation-events"
                              :contract-revision "1"}
                      {:contract-id "hegel.operation-events"
                       :contract-revision "1"
                       :events one-return :extra true}]]
      (let [data (error-data #(contract/validate! ops envelope))]
        (is (= ::contract/invalid-envelope (:type data)))
        (is (true? (:vibe.check/usage-error? data)))
        (is (not (contains? data ::trace/events))))))
  (testing "another identity is refused, never aliased, and the error says which"
    (doseq [[id revision] [["other" "1"]
                           ["hegel.operation-events" "2"]
                           ;; the wire revision is the string "1"
                           ["hegel.operation-events" 1]
                           ["vibe.check.operation-events" "1"]]]
      (let [e (error-of #(contract/validate! ops {:contract-id id :contract-revision revision
                                                  :events one-return}))
            data (ex-data e)]
        (is (= ::contract/unsupported-contract (:type data)))
        (is (p/usage-error? e))
        (is (= {:contract-id id :contract-revision revision} (:supplied data)))
        (is (= {:contract-id "hegel.operation-events" :contract-revision "1"} (:expected data)))
        (is (not (contains? data ::trace/events))))))
  (testing "something that is not a contract is a usage error"
    (doseq [c [nil {} {:contract-id "hegel.operation-events"}
               ;; rule builders that would otherwise accept every event vector
               (assoc ops :rules (fn [_] nil))
               (assoc ops :rules (fn [_] []))
               (assoc ops :rules (fn [_] [:not-a-rule]))
               (assoc ops :rules (fn [_] (trace/contiguous-sequence)))]]
      (is (= ::contract/invalid-contract (:type (error-data #(contract/check-events! c one-return)))))))
  (testing "a builder that throws is an invalid contract, a usage error that keeps the cause"
    (let [e (error-of #(contract/check-events! (assoc ops :rules (fn [_] (throw (ex-info "builder bug" {:x 1}))))
                                               one-return))]
      (is (= ::contract/invalid-contract (:type (ex-data e))))
      (is (p/usage-error? e))
      (is (= (contract/contract-identity ops) (:contract (ex-data e))))
      (is (= {:x 1} (ex-data (ex-cause e))))))
  (testing "control signals from a builder pass through"
    (let [signal (p/discard-signal)]
      (is (identical? signal (error-of #(contract/check-events! (assoc ops :rules (fn [_] (throw signal)))
                                                                one-return)))))))

(deftest semantic-failures-retain-bounded-event-evidence
  (let [events (assoc-in one-return [1 :seq] 3)
        data (error-data #(check! events))]
    (is (= ::trace/rule-failed (:type data)))
    (is (= "vibe.check.trace/hegel.operation-events/sequence"
           (:vibe.check/origin data)))
    (is (= events (::trace/events data)))
    (is (= 2 (::trace/event-count data)))
    (is (string? (:vibe.check/origin data)))))
