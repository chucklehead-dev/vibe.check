(ns malli-runner
  "The Malli module's suite on nbb, on the test.check engine and on the Hegel
  engine (jolt-hegel through koffi). The classpath carries Malli's and
  test.check's source, fetched by npm's pretest step, and the jolt-hegel
  checkout named by JOLT_HEGEL at the commit modules/engine-hegel pins.

  Run from this directory: `npm ci && npm test`."
  (:require [clojure.test :as t]
            [vibe.check.malli.hegel-test]
            [vibe.check.malli.test-check-test]))

(defmethod t/report [::t/default :end-run-tests] [{:keys [fail error]}]
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))

(t/run-tests 'vibe.check.malli.test-check-test
             'vibe.check.malli.hegel-test)
