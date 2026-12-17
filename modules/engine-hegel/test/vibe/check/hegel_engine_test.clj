(ns vibe.check.hegel-engine-test
  "Hegel engine behaviour that vibe.check leaves engine-defined."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.engine.hegel :as hegel]
            [vibe.check.gen :as gen]
            [vibe.check.hegel-conformance-test :as conformance]
            [vibe.check.identity :as identity]
            [vibe.check.property :as prop]))

(def threshold
  (prop/for-all {:id "hegel-engine/threshold" :revision "1"} [x (gen/integer 0 1000)]
    (< x 500)))

(deftest a-property-with-no-inputs-exhausts-the-search-space
  (let [result (check/check {:engine conformance/engine :trials 100}
                            (prop/property {:id "hegel-engine/no-inputs" :bindings []}
                                           (fn [_] true)))]
    (is (= [] (check/explain-run result)))
    (is (= :search-space (:completion result)))
    (is (< (get-in result [:counts :passed]) 100))))

(deftest native-references-wrap-replay-bundles-with-matching-provenance
  (let [result (check/check {:engine conformance/engine :seed 7} threshold)
        reference (get-in result [:replay :native])
        provenance (get-in reference [:bundle :provenance])
        id (identity/of threshold)]
    (is (= 500 (get-in result [:failure :minimal :bindings :x])))
    (is (= :hegel/replay-bundle (get-in reference [:bundle :format])))
    (is (= {:property-id (:origin id)
            :generator-revision (:fingerprint id)
            :model-revision (:revision id)
            :hegel-sha (:hegel-sha conformance/hegel-config)}
           (select-keys provenance [:property-id :generator-revision :model-revision :hegel-sha])))
    (is (= :reproduced (:status (check/replay-native {:engine conformance/engine}
                                                     threshold reference))))))

(deftest without-a-deployment-identity-there-is-no-native-replay
  (let [eng (hegel/engine)
        result (check/check {:engine eng :seed 7} threshold)]
    (is (not (check/supports? eng :native-replay)))
    (is (check/fail? result))
    (is (not (contains? result :replay)))
    (testing "portable replay still works"
      (is (= :reproduced (:status (check/replay-portable threshold (check/portable-example result))))))))

(deftest mid-trial-draws-run-on-hegel-and-are-refused-elsewhere
  (let [p (prop/for-all {:id "hegel-engine/draws" :requires #{:draw-during-trial}} [n (gen/integer 0 5)]
            (let [ks (vec (repeatedly n #(prop/draw! (gen/integer 0 9) "key")))]
              (= n (count ks))))]
    (is (check/pass? (check/check {:engine (hegel/engine) :trials 50} p)))))
