(ns vibe.check.report-test
  "Run reporting and the counting runner, on hand-built run results."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.property :as p]
            [vibe.check.report :as report]
            [vibe.check.result :as r]))

(def prop (p/for-all {:id "report/p"} [x (gen/integer 0 9)] (< x 5)))

(def eng {:id :stub :version "stub/1"})

(defn- base [] (assoc (engine/base-result eng prop) :counts {:requested 100 :trials 7 :passed 6 :discarded 0}))

(def runs
  {:pass (assoc (base) :status :pass :completion :trials
                :counts {:requested 100 :trials 100 :passed 100 :discarded 0})
   :fail (assoc (base) :status :fail
                :failure {:original {:outcome :fail :bindings {:x 8} :cause {:kind :falsified}}
                          :minimal {:outcome :fail :bindings {:x 5} :cause {:kind :falsified}}}
                :engine-data {:seed 42})
   :exhausted (assoc (base) :status :exhausted :discards :all :exhausted {:discard :assumption})
   :unsupported (engine/unsupported-result eng prop :preflight #{:draw-during-trial})
   :error (engine/error-result eng prop :run "boom" {:reason :usage})})

(deftest fixtures-conform
  (doseq [[status run] runs]
    (is (= [] (r/explain-run run)) (str status))))

(deftest outcomes
  (is (= {:pass :pass :fail :fail :exhausted :fail :unsupported :fail :error :error}
         (into {} (map (fn [[k v]] [k (report/outcome v)])) runs)))
  (is (= :skip (report/outcome (:unsupported runs) {:on-unsupported :skip})))
  (is (= :error (report/outcome {:status :pass})) "a non-conforming value is an error")
  (is (p/usage-error? (host/try-catch-all (report/outcome (:pass runs) {:on-unsupported :maybe}) e e))))

(deftest explanations
  (let [text (into {} (map (fn [[k v]] [k (report/explain v)])) runs)]
    (is (str/starts-with? (:pass text) "PASS report/p (stub on "))
    (is (str/includes? (:fail text) "minimal: {:x 5}"))
    (is (str/includes? (:fail text) "original: {:x 8}"))
    (is (str/includes? (:fail text) "seed: 42"))
    (is (str/includes? (:exhausted text) "discards: assumption"))
    (is (str/includes? (:unsupported text) "#{:draw-during-trial} (preflight)"))
    (is (str/includes? (:error text) "error (run): boom")))
  (testing "a thrown cause shows its origin when it has one"
    (let [run (assoc-in (:fail runs) [:failure :minimal :cause]
                        {:kind :thrown :type "T" :message "trace rule failed"
                         :data {:vibe.check/origin "vibe.check.trace/r"}})]
      (is (str/includes? (report/explain run) "cause: trace rule failed [vibe.check.trace/r]")))))

(deftest counting-runner
  (let [events (atom [])
        runner (report/counting-runner {:reporter #(swap! events conj %) :on-unsupported :skip})]
    (doseq [[status run] runs] (report/run! runner (name status) (constantly run)))
    (is (nil? (report/run! runner "threw" #(throw (ex-info "setup" {})))))
    (is (= {:runs 6 :pass 1 :fail 2 :error 2 :skip 1} (report/counts runner)))
    (is (= 6 (report/run-count runner)))
    (is (= 4 (report/failure-count runner)))
    (is (not (report/passed? runner)))
    (is (= "setup" (ex-message (:exception (last @events))))))
  (testing "the default reporter prints the explanation"
    (let [runner (report/counting-runner)
          out (with-out-str (report/run! runner "codec" (constantly (:fail runs))))]
      (is (str/starts-with? out "codec: FAIL report/p"))
      (is (report/passed? (doto (report/counting-runner {:reporter (fn [_])})
                            (report/run! "ok" (constantly (:pass runs))))))))
  (testing "invalid use is a usage error"
    (doseq [thunk [#(report/counting-runner {:bogus 1})
                   #(report/counting-runner {:reporter 7})
                   #(report/run! (report/counting-runner) "x" :not-a-thunk)]]
      (is (p/usage-error? (host/try-catch-all (thunk) e e))))))

(def invalid-values
  "Values a thunk could return that are not run results."
  [{:status 1 :engine {:id 1}}
   {:status :pass}
   {:status :fail :engine 5 :warnings 3}
   (assoc (:pass runs) :engine {:id "stub"})
   nil
   42
   "pass"
   [:pass]])

(deftest explanations-are-total
  (doseq [value invalid-values]
    (testing (pr-str value)
      (let [text (report/explain value)]
        (is (string? text))
        (is (str/starts-with? text "INVALID run result"))
        (is (str/includes? text "problem:") "explain-run's diagnostics are included")))))

(deftest the-runner-keeps-going-after-an-invalid-result
  (let [runner (report/counting-runner)
        out (with-out-str
              (doseq [value invalid-values]
                (report/run! runner "invalid" (constantly value)))
              (report/run! runner "ok" (constantly (:pass runs))))]
    (is (= {:runs 9 :pass 1 :fail 0 :error 8 :skip 0} (report/counts runner)))
    (is (str/includes? out "invalid: INVALID run result"))
    (is (str/includes? out "problem: [:status] unknown run status"))
    (is (str/includes? out "ok: PASS report/p"))))
