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
            [vibe.check.trace-test]))

(let [{:keys [fail error]} (t/run-tests 'vibe.check.digest-test
                                        'vibe.check.result-test
                                        'vibe.check.replay-test
                                        'vibe.check.infer-test
                                        'vibe.check.api-test
                                        'vibe.check.trace-test
                                        'vibe.check.history-test
                                        'vibe.check.event-domains-test
                                        'vibe.check.event-contract-test
                                        'vibe.check.report-test
                                        'vibe.check.clojure-test-test)]
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))
