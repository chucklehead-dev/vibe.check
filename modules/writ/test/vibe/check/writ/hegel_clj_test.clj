(ns vibe.check.writ.hegel-clj-test
  "The Writ module's suite on the hegel-clj engine (JVM, Java 22+)."
  (:require [vibe.check.engine.hegel-clj :as hegel-clj]
            [vibe.check.writ.suite :as suite]))

(suite/deftests {:engines [hegel-clj/engine]})
