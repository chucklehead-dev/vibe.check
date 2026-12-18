(ns vibe.check.conformance-test
  "The conformance suite on the engine this repository ships. Adapters in other
  repositories (jolt-hegel's Hegel engine) run the same suite on their own."
  (:require [vibe.check.conformance.suite :as suite]
            [vibe.check.engine.test-check :as test-check]))

(def config {:engines [test-check/engine]
             :run-opts {:trials 100 :seed 7}})

(suite/deftests config)
