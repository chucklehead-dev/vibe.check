(ns vibe.check.engine.hegel-test-runner
  "Runs the Hegel engine's tests and exits non-zero on any failure."
  (:require [clojure.test :as t]
            [vibe.check.hegel-conformance-test]
            [vibe.check.hegel-engine-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'vibe.check.hegel-conformance-test
                                          'vibe.check.hegel-engine-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
