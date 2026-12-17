(ns vibe.check.test-runner
  "Runs every vibe.check test namespace and exits non-zero on any failure."
  (:require [clojure.test :as t]
            [vibe.check.api-test]
            [vibe.check.conformance-test]
            [vibe.check.digest-test]
            [vibe.check.replay-test]
            [vibe.check.result-test]
            [vibe.check.test-check-test]))

(def namespaces
  '[vibe.check.digest-test
    vibe.check.result-test
    vibe.check.replay-test
    vibe.check.api-test
    vibe.check.test-check-test
    vibe.check.conformance-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
