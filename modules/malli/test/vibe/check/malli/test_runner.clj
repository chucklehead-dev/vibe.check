(ns vibe.check.malli.test-runner
  "Runs the Malli module's suite on one engine and exits non-zero on any
  failure: `test-check` (the default), `hegel` or `hegel-clj`. Each engine's
  test namespace is loaded only when chosen, so a run needs only that
  engine's module."
  (:require [clojure.test :as t]))

(def engine-namespaces
  {"test-check" 'vibe.check.malli.test-check-test
   "hegel" 'vibe.check.malli.hegel-test
   "hegel-clj" 'vibe.check.malli.hegel-clj-test})

(defn -main [& [engine]]
  (let [n (or (get engine-namespaces (or engine "test-check"))
              (throw (ex-info (str "unknown engine " engine) {:engine engine})))]
    (require n)
    (let [{:keys [fail error]} (t/run-tests n)]
      (System/exit (if (zero? (+ fail error)) 0 1)))))
