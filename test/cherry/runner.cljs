(ns cherry.runner
  "vibe.check's core tests on cherry, except the clojure.test integration,
  which cherry cannot compile yet (see compile.mjs). Run from this directory:
  `npm ci && npm test`."
  (:require [clojure.test :as t]
            [vibe.check.api-test]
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

;; cherry's run-tests awaits tests that return promises, and returns a
;; promise of the counters when any did.
(-> (js/Promise.resolve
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
                  'vibe.check.report-test))
    (.then (fn [{:keys [test fail error]}]
             (when (zero? test) (println "FAIL: no tests ran"))
             (when (or (zero? test) (pos? (+ fail error)))
               (set! (.-exitCode js/process) 1))))
    (.catch (fn [e]
              (println "FAIL:" e)
              (set! (.-exitCode js/process) 1))))
