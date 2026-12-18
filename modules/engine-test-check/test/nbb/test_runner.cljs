(ns test-runner
  "The test.check engine's tests on nbb. nbb bundles no test.check, so the
  classpath carries test.check's source and, ahead of it, this module's nbb/
  directory, which replaces the one test.check namespace that nbb cannot load.

  Run from this directory: `npm ci && npm test`."
  (:require [clojure.test :as t]
            [vibe.check.conformance-test]
            [vibe.check.test-check-api-test]
            [vibe.check.test-check-test]))

;; Async tests finish after run-tests returns, so take the verdict from the
;; summary cljs.test reports at the end of the whole run.
(defmethod t/report [::t/default :end-run-tests] [{:keys [fail error]}]
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))

(t/run-tests 'vibe.check.test-check-api-test
             'vibe.check.test-check-test
             'vibe.check.conformance-test)
