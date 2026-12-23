(ns vibe.check.clojure-test-test
  "check!, defspec and clojure.test reporting on a stub engine that evaluates
  a fixed list of inputs. Real engines run the same integration in the
  conformance suite."
  (:require [clojure.string :as str]
            [clojure.test :as ct :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.clojure-test :as vct :refer [check! defspec]]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as p]))

(def inputs [{:x 0} {:x 3} {:x 7}])

(defn- stub-run [prop _ opts]
  (let [eng {:id :stub :version "stub/1"}
        used (atom #{})
        trials (map #(p/evaluate-trial prop % {:engine :stub :ops {} :used used}) inputs)
        failure (first (filter #(= :fail (:outcome %)) trials))
        n (if failure (inc (count (take-while #(not= :fail (:outcome %)) trials))) (count inputs))]
    (engine/finish prop
                   (cond-> (assoc (engine/base-result eng prop)
                                  :counts {:requested (engine/requested-trials opts) :trials n
                                           :passed (if failure (dec n) n) :discarded 0})
                     failure (assoc :status :fail :failure {:original failure :minimal failure})
                     (not failure) (assoc :status :pass :completion :search-space))
                   @used)))

(def stub {:id :stub :version "stub/1" :capabilities #{:assume} :compile identity :run stub-run})

(defn- published [f]
  (let [events (atom [])]
    (binding [ct/report #(swap! events conj %)] (f))
    @events))

(deftest assertions-are-captured-and-decide-the-trial
  (let [prop (p/for-all {:id "ct/is"} [x (gen/integer 0 9)] (is (< x 5) "small"))
        result (atom nil)
        during (published #(reset! result (vct/run {:engine stub} prop)))
        minimal (get-in @result [:failure :minimal])]
    (is (= [] during))
    (is (= {:x 7} (:bindings minimal)))
    (is (= :thrown (get-in minimal [:cause :kind])))
    (is (= ::vct/assertion-failed (get-in minimal [:cause :data :type])))
    (is (str/ends-with? (get-in minimal [:cause :data :vibe.check/origin]) ":(< x 5)"))
    (let [[event :as events] (published #(vct/report! @result))]
      (is (= 1 (count events)))
      (is (= :fail (:type event)))
      (is (str/starts-with? (:message event) "small\nFAIL ct/is")))))

(deftest the-origin-ignores-generated-values
  (is (= (vct/assertion-origin [{:type :pass} {:type :fail :file "f" :line 3 :expected '(< x 5) :actual 7}])
         (vct/assertion-origin [{:type :fail :file "f" :line 3 :expected '(< x 5) :actual 9 :message "x=9"}]))))

(deftest return-values-decide-only-without-assertions
  (let [assertions (p/for-all {:id "ct/assert-nil"} [x (gen/integer 0 9)] (is (integer? x)) nil)
        plain (p/for-all {:id "ct/plain"} [x (gen/integer 0 9)] (< x 5))]
    (is (= :pass (:status (vct/run {:engine stub} assertions))))
    (is (= :falsified (get-in (vct/run {:engine stub} plain) [:failure :minimal :cause :kind])))))

(deftest check!-reports-with-its-location
  (let [result (atom nil)
        events (published #(reset! result (check! {:engine stub}
                                                  (p/for-all {:id "ct/check!"} [x (gen/integer 0 9)] (< x 5)))))]
    (is (= :fail (:status @result)))
    (is (= [:fail] (mapv :type events)))
    (is (pos? (:line (first events))))
    (is (str/includes? (str (:file (first events))) "clojure_test_test"))))

(deftest check!-takes-the-engine-from-with-options
  (check/with-options {:engine stub}
    (is (= [:pass] (mapv :type (published #(check! (p/for-all {:id "ct/opts"} [x (gen/integer 0 9)]
                                                     (<= 0 x 9)))))))))

(defspec stub-spec {:engine stub :trials 3}
  ;; clojure.test also runs this as a test, so it passes.
  (p/for-all {:id "ct/spec"} [x (gen/integer 0 9)] (<= 0 x 9)))

(deftest defspec-defines-a-callable-test
  (is (:test (meta #'stub-spec)))
  (is (::vct/defspec (meta #'stub-spec)))
  (is (= 3 (get-in (stub-spec) [:counts :requested])))
  (is (= 11 (get-in (stub-spec 11) [:counts :requested])))
  (is (= 12 (get-in (stub-spec {:trials 12}) [:counts :requested])))
  (testing "running it as a test reports the run once"
    (let [events (published #((:test (meta #'stub-spec))))]
      (is (= [:pass] (mapv :type events)))
      (is (pos? (:line (first events)))))))

(def evaluations (atom 0))

(defspec counted-options {:engine stub :trials (swap! evaluations inc)}
  (p/for-all {:id "ct/counted-options"} [x (gen/integer 0 9)] (<= 0 x 9)))

(deftest running-a-defspec-evaluates-its-options-once
  (doseq [[label go] [["called" counted-options]
                      ["run as a test" #(published (:test (meta #'counted-options)))]]]
    (testing label
      (reset! evaluations 0)
      (go)
      (is (= 1 @evaluations)))))

(deftest options-fixture-binds-default-options
  (let [seen (atom nil)]
    ((vct/options-fixture {:engine stub :trials 4})
     #(reset! seen (get-in (vct/run {} (p/for-all {:id "ct/fixture"} [x (gen/integer 0 9)] true))
                           [:counts :requested])))
    (is (= 4 @seen))))

(deftest invalid-defspec-options-are-usage-errors
  (is (p/usage-error? (try (vct/spec-options :many)
                           (catch #?(:cljr Exception :cljs :default :default Throwable) e e)))))
