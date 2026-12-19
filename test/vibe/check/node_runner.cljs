(ns vibe.check.node-runner
  "vibe.check's core tests on Node: the same namespaces as
  vibe.check.test-runner. `main` runs them and sets the process exit code;
  nbb calls it from test/nbb (`npm ci && npm test` there) and shadow-cljs
  builds from test/shadow."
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

;; Async tests finish after run-tests returns, so take the verdict from the
;; summary cljs.test reports at the end of the whole run.
(defonce ^:private finished? (atom false))

(defmethod t/report [::t/default :end-run-tests] [{:keys [test fail error]}]
  (reset! finished? true)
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
         (when-not @finished?
           (println "FAIL: the test run never finished; an async test did not settle")
           (set! (.-exitCode js/process) 1)))))

(defn main [& _]
  (fail-unfinished-runs!)
  (t/run-tests 'vibe.check.digest-test
               'vibe.check.result-test
               'vibe.check.replay-test
               'vibe.check.infer-test
               'vibe.check.api-test
               'vibe.check.trace-test
               'vibe.check.history-test
               'vibe.check.stateful-test
               'vibe.check.event-domains-test
               'vibe.check.event-contract-test
               'vibe.check.report-test
               'vibe.check.clojure-test-test))
