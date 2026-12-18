(ns test-check-runner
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
(defonce ^:private run-finished? (atom false))

(defmethod t/report [::t/default :end-run-tests] [{:keys [fail error]}]
  (reset! run-finished? true)
  (when (pos? (+ fail error))
    (set! (.-exitCode js/process) 1)))

;; A test whose promise never settles leaves nothing for Node to wait on, so
;; the process would exit quietly with status 0.
(.on js/process "exit"
     (fn [_]
       (when-not @run-finished?
         (println "FAIL: the test run never finished; an async test did not settle")
         (set! (.-exitCode js/process) 1))))

(t/run-tests 'vibe.check.test-check-api-test
             'vibe.check.test-check-test
             'vibe.check.conformance-test)
