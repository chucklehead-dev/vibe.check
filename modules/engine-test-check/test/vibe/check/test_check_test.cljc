(ns vibe.check.test-check-test
  "test.check adapter behaviour that the shared suite leaves engine-defined."
  (:require [clojure.test :refer [deftest is]]
            [vibe.check :as check]
            [vibe.check.conformance.corpus :as corpus]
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

(deftest test-check-capabilities
  (is (= #?(:cljs #{:assume :shrinking :portable-replay :async-trial}
            :default #{:assume :shrinking :portable-replay})
         (check/capabilities test-check/engine)))
  (is (not (check/supports? test-check/engine :draw-during-trial))))
