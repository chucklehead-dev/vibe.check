(ns vibe.check.hegel-clj-engine-test
  "hegel-clj engine behaviour that vibe.check leaves engine-defined."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.engine.hegel-clj :as hegel-clj]
            [vibe.check.gen :as gen]
            [vibe.check.property :as prop]))

(def threshold
  (prop/for-all {:id "hegel-clj-engine/threshold" :revision "1"} [x (gen/integer 0 1000)]
    (< x 500)))

(deftest reports-its-libraries-and-capabilities
  (is (re-matches #"hegel-clj/\S+ hegel-java/\S+" (:version hegel-clj/engine)))
  (testing "hegel-java 0.11 has no events or observations"
    (is (not (check/supports? hegel-clj/engine :events)))
    (is (not (check/supports? hegel-clj/engine :observations)))))

(deftest native-replay-needs-known-library-versions
  (let [capabilities-for @#'hegel-clj/capabilities-for]
    (is (contains? (capabilities-for {:hegel-clj "0.1.1" :hegel-java "0.11.1"}) :native-replay))
    (is (not (contains? (capabilities-for {:hegel-clj nil :hegel-java "0.11.1"}) :native-replay)))
    (is (not (contains? (capabilities-for {:hegel-clj "0.1.1" :hegel-java nil}) :native-replay)))
    (is (check/supports? hegel-clj/engine :native-replay))))

(deftest shrinks-to-the-threshold
  (let [result (check/check {:engine hegel-clj/engine :seed 7} threshold)]
    (is (= [] (check/explain-run result)))
    (is (= 500 (get-in result [:failure :minimal :bindings :x])))
    (is (<= 500 (get-in result [:failure :original :bindings :x])))))

(deftest a-property-with-no-inputs-exhausts-the-search-space
  (let [result (check/check {:engine hegel-clj/engine :trials 100}
                            (prop/property {:id "hegel-clj-engine/no-inputs" :bindings []}
                                           (fn [_] true)))]
    (is (= [] (check/explain-run result)))
    (is (= :search-space (:completion result)))
    (is (< (get-in result [:counts :passed]) 100))))

(deftest native-references-carry-a-reproduce-blob
  (let [result (check/check {:engine hegel-clj/engine :seed 7} threshold)
        reference (get-in result [:replay :native])]
    (is (string? (:reproduce-blob reference)))
    (is (= {:id :hegel-clj :version (:version hegel-clj/engine)} (:engine reference)))
    (let [replayed (check/replay-native {:engine hegel-clj/engine} threshold reference)]
      (is (= :reproduced (:status replayed)))
      (is (= 500 (get-in replayed [:trial :bindings :x]))))))

(deftest mid-trial-draws-and-targets-run
  (let [p (prop/for-all {:id "hegel-clj-engine/draws"} [n (gen/integer 0 5)]
            (prop/target! (double n) "n")
            (let [ks (vec (repeatedly n #(prop/draw! (gen/integer 0 9) "key")))]
              (= n (count ks))))
        result (check/check {:engine hegel-clj/engine :trials 50} p)]
    (is (= #{:draw-during-trial :target} (:requires p)))
    (is (check/pass? result))
    (is (= #{:draw-during-trial :target} (:capabilities-used result)))))

(deftest events-are-refused-at-preflight
  (let [p (prop/for-all {:id "hegel-clj-engine/events"} [n (gen/integer 0 5)]
            (prop/event! "seen")
            (<= 0 n))
        result (check/check {:engine hegel-clj/engine} p)]
    (is (= :unsupported (:status result)))
    (is (= {:phase :preflight :capabilities #{:events}} (:unsupported result)))))
