(ns vibe.check.engine.test-check-test-runner
  "Runs the test.check engine's tests and exits non-zero on any failure."
  (:require [clojure.test :as t]
            [vibe.check.conformance-test]
            [vibe.check.test-check-api-test]
            [vibe.check.test-check-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'vibe.check.test-check-api-test
                                          'vibe.check.test-check-test
                                          'vibe.check.conformance-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
