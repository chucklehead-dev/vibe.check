(ns vibe.check.api-test
  "The public vibe.check namespace, on a stub engine: the core ships no engine."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as prop]))

(def runs (atom []))

(def stub
  {:id :stub
   :version "stub/1"
   :capabilities #{:assume}
   :compile identity
   :run (fn [p _ opts]
          (swap! runs conj opts)
          (engine/finish p (assoc (engine/base-result {:id :stub :version "stub/1"} p)
                                  :status :pass :completion :search-space)
                         #{}))})

(def p (prop/for-all {:id "api/p"} [x (gen/integer 0 1)] (<= 0 x 1)))

(deftest check-runs-on-the-engine-it-is-given
  (reset! runs [])
  (let [result (check/check {:engine stub :trials 50 :seed 9} p)]
    (is (= [] (check/explain-run result)))
    (is (= 50 (get-in result [:counts :requested])))
    (is (keyword? (get-in result [:engine :host])) "results record the host the engine ran on")
    (is (= {:trials 50 :seed 9} (first @runs)) "engine options pass through without :engine")))

(deftest the-engine-can-come-from-a-dynamic-scope
  (check/with-options {:engine stub :trials 20}
    (is (= 20 (get-in (check/check p) [:counts :requested])))
    (testing "per-call options win"
      (is (= 30 (get-in (check/check {:trials 30} p) [:counts :requested]))))))

(deftest there-is-no-default-engine
  (is (= ::check/no-engine
         (:type (ex-data (try (check/check p)
                              (catch #?(:cljr Exception :cljs :default :default Throwable) e e)))))))

(deftest missing-capabilities-are-refused-before-the-engine-runs
  (reset! runs [])
  (let [result (check/check {:engine stub}
                            (prop/for-all {:id "api/draws" :requires #{:draw-during-trial}} [x (gen/integer 0 1)]
                              (prop/draw! (gen/integer 0 1))))]
    (is (= :unsupported (:status result)))
    (is (= {:phase :preflight :capabilities #{:draw-during-trial}} (:unsupported result)))
    (is (empty? @runs))))
