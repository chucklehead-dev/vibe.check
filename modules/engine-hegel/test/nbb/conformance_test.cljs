(ns conformance-test
  "vibe.check's conformance suite on the Hegel engine on nbb, where jolt-hegel
  reaches libhegel through koffi. test.check is not run here, so the checks
  that compare engines see Hegel alone.

  Run from this directory with JOLT_HEGEL set to a jolt-hegel checkout at the
  commit deps.edn pins: `npm ci && npm test`. npm's pretest step refuses a
  checkout at another commit unless JOLT_HEGEL_ANY_COMMIT=1."
  (:require [clojure.test :as t]
            [vibe.check :as check]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as prop]
            [hegel.generator :as g]
            [vibe.check.conformance.suite :as suite]
            [vibe.check.engine.hegel :as hegel]))

;; The same fixed deployment identity as the JVM-family conformance test.
(def engine
  (hegel/engine {:hegel-sha "0123456789abcdef0123456789abcdef01234567"
                 :runtime {:version "conformance" :os "conformance" :arch "conformance"}}))

(def config
  {:engines [engine]
   :run-opts {:trials 100 :seed 7}
   :native {:hegel {:generator (g/integer 0 3)
                    :valid? #(and (integer? %) (<= 0 % 3))}}})

(suite/deftests config)

(t/deftest runs-on-nbb
  (t/is (= :nbb (get-in (engine/check engine
                                      (prop/for-all {:id "nbb/host"} [n (gen/integer 0 3)]
                                        (<= 0 n 3)))
                        [:engine :host]))))

;; Awaited properties: Hegel shrinks across an await, and a failure carries
;; portable evidence only, since Hegel replays bundles synchronously.
(t/deftest hegel-awaits-and-shrinks-async-properties
  (t/async done
    (let [p (prop/for-all {:id "nbb/async-shrink" :async? true
                           :requires #{:draw-during-trial}}
                          [x (gen/integer 0 1000)]
              (-> (js/Promise.resolve x)
                  (.then (fn [x]
                           (let [y (prop/draw! (gen/integer 0 10) "y")]
                             (< (+ x y) 500))))))]
      (-> (check/check-async {:engine engine :trials 200 :seed 7} p)
          (.then (fn [result]
                   (t/is (= :fail (:status result)))
                   ;; The smallest failing x draws the largest y: 490 + 10.
                   (t/is (= {:x 490} (get-in result [:failure :minimal :bindings])))
                   (t/is (nil? (get-in result [:replay :native])))))
          (.catch (fn [e] (t/is (nil? e))))
          (.then done)))))

;; Async tests finish after run-tests returns, so take the verdict from the
;; summary cljs.test reports at the end of the whole run.
(defonce ^:private finished? (atom false))

(defmethod t/report [::t/default :end-run-tests] [{:keys [fail error]}]
  (reset! finished? true)
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))

;; A test whose promise never settles leaves nothing for Node to wait on, so
;; the process would exit quietly with status 0.
(.on js/process "exit"
     (fn [_]
       (when-not @finished?
         (println "FAIL: the test run never finished; an async test did not settle")
         (set! (.-exitCode js/process) 1))))

(t/run-tests 'conformance-test)
