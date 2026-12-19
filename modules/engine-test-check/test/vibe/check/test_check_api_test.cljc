(ns vibe.check.test-check-api-test
  "The public vibe.check namespace on the test.check engine."
  (:require [clojure.test :refer [deftest is testing]]
            #?(:cljs [cljs.reader :refer [read-string]])
            [vibe.check :as check]
            [vibe.check.engine.test-check :as test-check]
            [vibe.check.gen :as gen]
            [vibe.check.property :as prop]))

(def roundtrip
  (prop/for-all {:id "api/roundtrip"}
    [user (gen/hash-map {:id (gen/integer 1 99)
                         :roles (gen/set (gen/elements [:reader :author :admin]))})]
    (= user (read-string (pr-str user)))))

(deftest check-runs-a-property-on-an-explicit-engine
  (let [result (check/check {:engine test-check/engine :trials 50} roundtrip)]
    (is (= [] (check/explain-run result)))
    (is (check/pass? result))
    (is (= 50 (get-in result [:counts :requested])))
    (is (= :test-check (get-in result [:engine :id])))))

(deftest the-engine-can-come-from-a-dynamic-scope
  (check/with-options {:engine test-check/engine :trials 20}
    (is (= 20 (get-in (check/check roundtrip) [:counts :requested])))
    (testing "per-call options win"
      (is (= 30 (get-in (check/check {:trials 30} roundtrip) [:counts :requested]))))))

(deftest there-is-no-default-engine
  (is (= ::check/no-engine
         (:type (ex-data (try (check/check roundtrip)
                              (catch #?(:cljr Exception :cljs :default :default Throwable) e e)))))))

(deftest a-failure-yields-a-portable-example
  (let [prop (prop/for-all {:id "api/threshold"} [x (gen/integer 0 1000)] (< x 500))
        result (check/check {:engine test-check/engine :seed 3} prop)
        example (check/portable-example result)]
    (is (check/fail? result))
    (is (= 500 (get-in example [:bindings :x])) "test.check shrinks this boundary exactly")
    (is (= :reproduced (:status (check/replay-portable prop example))))))
