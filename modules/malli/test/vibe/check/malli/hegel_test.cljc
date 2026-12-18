(ns vibe.check.malli.hegel-test
  "The Malli module's suite on the Hegel engine (jolt-hegel)."
  (:require [vibe.check.engine.hegel :as hegel]
            [vibe.check.malli.suite :as suite]))

(suite/deftests {:engines [(hegel/engine)]})
