(ns vibe.check.malli.hegel-clj-test
  "The Malli module's suite on the hegel-clj engine (JVM, Java 22+)."
  (:require [vibe.check.engine.hegel-clj :as hegel-clj]
            [vibe.check.malli.suite :as suite]))

(suite/deftests {:engines [hegel-clj/engine]})
