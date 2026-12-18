(ns vibe.check.engine.hegel-clj-test-runner
  "Runs the hegel-clj engine's tests and exits non-zero on any failure."
  (:require [clojure.test :as t]
            [vibe.check.hegel-clj-conformance-test]
            [vibe.check.hegel-clj-engine-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'vibe.check.hegel-clj-conformance-test
                                          'vibe.check.hegel-clj-engine-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
