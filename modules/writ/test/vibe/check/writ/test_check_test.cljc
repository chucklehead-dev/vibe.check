(ns vibe.check.writ.test-check-test
  "The Writ module's suite on the test.check engine."
  (:require [vibe.check.engine.test-check :as test-check]
            [vibe.check.writ.suite :as suite]))

(suite/deftests {:engines [test-check/engine]})
