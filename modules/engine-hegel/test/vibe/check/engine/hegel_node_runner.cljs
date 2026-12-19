(ns vibe.check.engine.hegel-node-runner
  "The Hegel engine's tests on Node. `main` runs them and sets the process
  exit code; nbb calls it from test/nbb and shadow-cljs builds from
  test/shadow. Both load jolt-hegel from a checkout at the commit deps.edn
  pins (JOLT_HEGEL, or one beside this repository)."
  (:require [clojure.test :as t]
            [vibe.check.engine.hegel-node-test]))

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
  (t/run-tests 'vibe.check.engine.hegel-node-test))
