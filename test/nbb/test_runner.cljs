(ns test-runner
  "vibe.check's core tests on nbb: the same namespaces as
  vibe.check.test-runner. Run from this directory with `npm ci && npm test`."
  (:require [clojure.test :as t]
            [vibe.check.api-test]
            [vibe.check.clojure-test-test]
            [vibe.check.digest-test]
            [vibe.check.event-contract-test]
            [vibe.check.event-domains-test]
            [vibe.check.history-test]
            [vibe.check.infer-test]
            [vibe.check.replay-test]
            [vibe.check.report-test]
            [vibe.check.result-test]
            [vibe.check.stateful-test]
            [vibe.check.trace-test]))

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

(t/run-tests 'vibe.check.digest-test
             'vibe.check.result-test
             'vibe.check.replay-test
             'vibe.check.infer-test
             'vibe.check.api-test
             'vibe.check.trace-test
             'vibe.check.history-test
             'vibe.check.stateful-test
             'vibe.check.event-domains-test
             'vibe.check.event-contract-test
             'vibe.check.report-test
             'vibe.check.clojure-test-test)
