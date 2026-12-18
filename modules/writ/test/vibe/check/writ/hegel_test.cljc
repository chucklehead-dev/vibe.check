(ns vibe.check.writ.hegel-test
  "The Writ module's suite on the Hegel engine (jolt-hegel)."
  (:require [vibe.check.engine.hegel :as hegel]
            [vibe.check.writ.suite :as suite]))

(suite/deftests {:engines [(hegel/engine)]})
