(ns vibe.check.hegel-clj-conformance-test
  "vibe.check's conformance suite on the hegel-clj engine, alongside test.check
  so the checks that compare engines see both."
  (:require [hegel-clj.generator :as g]
            [vibe.check.conformance.suite :as suite]
            [vibe.check.engine.hegel-clj :as hegel-clj]
            [vibe.check.engine.test-check :as test-check]))

(def config
  {:engines [hegel-clj/engine test-check/engine]
   :run-opts {:trials 100 :seed 7}
   :native {:hegel-clj {:generator (g/long 0 3) :valid? #(and (integer? %) (<= 0 % 3))}}})

(suite/deftests config)
