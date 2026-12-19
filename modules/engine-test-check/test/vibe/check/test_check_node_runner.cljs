(ns vibe.check.test-check-node-runner
  "The test.check engine's tests on Node. `main` runs them and sets the
  process exit code; nbb calls it from test/nbb and shadow-cljs builds from
  the repository's test/shadow.

  nbb bundles no test.check, so its classpath carries test.check's source
  and, ahead of it, this module's nbb/ directory, which replaces the one
  test.check namespace that nbb cannot load. Compiled builds use test.check
  itself."
  (:require [clojure.test :as t]
            [vibe.check.conformance-test]
            [vibe.check.test-check-api-test]
            [vibe.check.test-check-test]))

;; Async tests finish after run-tests returns, so take the verdict from the
;; summary cljs.test reports at the end of the whole run.
(defonce ^:private run-finished? (atom false))

(defmethod t/report [::t/default :end-run-tests] [{:keys [test fail error]}]
  (reset! run-finished? true)
  (when (zero? test)
    ;; A build that dropped its tests must not pass.
    (println "FAIL: no tests ran"))
  (when (or (zero? test) (pos? (+ fail error)))
    (set! (.-exitCode js/process) 1)))

;; A test whose promise never settles leaves nothing for Node to wait on, so
;; the process would exit quietly with status 0.
(defn- fail-unfinished-runs! []
  (.on js/process "exit"
       (fn [_]
         (when-not @run-finished?
           (println "FAIL: the test run never finished; an async test did not settle")
           (set! (.-exitCode js/process) 1)))))

(defn main [& _]
  (fail-unfinished-runs!)
  (t/run-tests 'vibe.check.test-check-api-test
               'vibe.check.test-check-test
               'vibe.check.conformance-test))
