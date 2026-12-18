(ns vibe.check.malli.test-check-test
  "The Malli module's suite on the test.check engine."
  (:require [vibe.check.engine.test-check :as test-check]
            [vibe.check.malli.suite :as suite]))

(suite/deftests {:engines [test-check/engine]})
