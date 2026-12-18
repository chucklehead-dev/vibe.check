(ns vibe.check.test-runner
  "Runs the core's tests and exits non-zero on any failure. Engines are
  qualified in their own modules under modules/."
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

(def namespaces
  '[vibe.check.digest-test
    vibe.check.result-test
    vibe.check.replay-test
    vibe.check.infer-test
    vibe.check.api-test
    vibe.check.trace-test
    vibe.check.history-test
    vibe.check.stateful-test
    vibe.check.event-domains-test
    vibe.check.event-contract-test
    vibe.check.report-test
    vibe.check.clojure-test-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
