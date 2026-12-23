(ns vibe.check.test-check-test
  "test.check adapter behaviour that the shared suite leaves engine-defined."
  (:require [clojure.test :as t :refer [deftest is]]
            [vibe.check :as check]
            [vibe.check.conformance.corpus :as corpus]
            [vibe.check.gen :as gen]
            [vibe.check.engine.test-check :as test-check]
            [vibe.check.property :as p]
            [vibe.check.result :as r]))

(defn- entry [id] (:property (some #(when (= id (:id %)) %) corpus/entries)))

(deftest the-attempt-budget-is-separate-from-the-valid-trial-request
  ;; The adapter allows :max-discard-ratio discards per requested trial. With
  ;; no allowance, a half-discarding property cannot reach 100 valid trials and
  ;; is :exhausted rather than a thin :pass.
  (let [result (check/check {:engine test-check/engine :trials 100 :seed 7 :max-discard-ratio 0}
                            (entry :partial-discard))]
    (is (= [] (r/explain-run result)))
    (is (= {:status :exhausted :discards :all :discard-class :assumption}
           (r/semantic-outcome result)))
    (is (< 0 (get-in result [:counts :passed]) 100))))

(deftest test-check-never-claims-an-exhausted-search-space
  (let [result (check/check {:engine test-check/engine :trials 100 :seed 7}
                            (p/property {:id "tc/no-inputs" :bindings []} (fn [_] true)))]
    (is (= :trials (:completion result)))))

(deftest a-run-stops-generating-once-enough-trials-passed
  (let [draws (atom 0)
        counted (gen/fmap (fn [v]
                            ;; A draw past the request must never happen, so a
                            ;; generator that breaks there cannot matter.
                            (when (> (swap! draws inc) 20) (throw (ex-info "unused input" {})))
                            v)
                          (gen/integer 0 9))
        result (check/check {:engine test-check/engine :trials 20 :seed 7}
                            (p/for-all {:id "tc/stops"} [x counted] (<= 0 x 9)))]
    (is (= :pass (:status result)))
    (is (= {:requested 20 :trials 20 :passed 20 :discarded 0} (:counts result)))
    (is (= 20 @draws))))

(deftest test-check-capabilities
  (is (= #?(:cljs #{:assume :shrinking :portable-replay :async-trial}
            :default #{:assume :shrinking :portable-replay})
         (check/capabilities test-check/engine)))
  (is (not (check/supports? test-check/engine :draw-during-trial))))

#?(:cljs
   (deftest an-async-failure-that-does-not-reproduce-is-an-error
     ;; As in the synchronous run, the reported inputs are re-evaluated.
     (t/async done
       (let [calls (atom 0)
             flaky (p/for-all {:id "tc/flaky-async" :async? true} [x (gen/integer 0 10)]
                     (js/Promise.resolve (not= 1 (swap! calls inc))))]
         (-> (check/check-async {:engine test-check/engine :trials 20 :seed 7} flaky)
             (.then (fn [result]
                      (is (= [] (r/explain-run result)))
                      (is (= :error (:status result)))
                      (is (= "failure did not reproduce on re-evaluation"
                             (get-in result [:error :message])))))
             (.catch (fn [e] (is (nil? e))))
             (.then done))))))
