(ns test-runner
  "vibe.check's core tests on nbb. Run from this directory with
  `npm ci && npm test`."
  (:require [clojure.test :as t]
            [vibe.check.api-test]
            [vibe.check.digest-test]
            [vibe.check.infer-test]
            [vibe.check.replay-test]
            [vibe.check.result-test]))

(let [{:keys [fail error]} (t/run-tests 'vibe.check.api-test
                                        'vibe.check.digest-test
                                        'vibe.check.infer-test
                                        'vibe.check.replay-test
                                        'vibe.check.result-test)]
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))
