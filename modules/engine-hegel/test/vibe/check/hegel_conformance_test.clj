(ns vibe.check.hegel-conformance-test
  "vibe.check's conformance suite on the Hegel engine, alongside test.check so
  the checks that compare engines see both."
  (:require [hegel.generator :as g]
            [vibe.check.conformance.suite :as suite]
            [vibe.check.engine.hegel :as hegel]
            [vibe.check.engine.test-check :as test-check]))

;; Hegel replay bundles carry a caller-supplied deployment identity. Tests use a
;; fixed one, as hegel.replay-bundle-native-test does.
(def hegel-config
  {:hegel-sha "0123456789abcdef0123456789abcdef01234567"
   :runtime {:version "conformance" :os "conformance" :arch "conformance"}})

(def engine (hegel/engine hegel-config))

(def config
  {:engines [engine test-check/engine]
   :run-opts {:trials 100 :seed 7}
   :native {:hegel {:generator (g/integer 0 3) :valid? #(and (integer? %) (<= 0 % 3))}}})

(suite/deftests config)
