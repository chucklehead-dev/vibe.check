(ns vibe.check.evidence
  "Portable failing examples and their replay.

  A portable example is the minimal bindings of a failing run, the cause it
  failed with, and the property identity. Any engine's example can be re-run
  against the property with no engine at all, so it can be kept as a
  regression whichever engine a suite uses. Engine-specific replay references
  live in vibe.check.engine/replay-native."
  (:require [vibe.check.identity :as identity]
            [vibe.check.property :as property]
            [vibe.check.result :as result]))

(def example-version 1)

(defn portable-example
  "The concrete example a failing run offers for portable replay, or nil when
  the run is not a :fail."
  [run]
  (when (result/fail? run)
    {:vibe.check/example example-version
     :property (:property run)
     :bindings (get-in run [:failure :minimal :bindings])
     :cause (select-keys (get-in run [:failure :minimal :cause]) [:kind :type])}))

(def ^:private ex-info-types
  "The :type of an ex-info cause on each host."
  #{"class clojure.lang.ExceptionInfo" "cljs.core/ExceptionInfo"})

(defn- same-type?
  "Whether two :thrown causes have the same exception type. ex-info is the one
  exception every host has, so its host names are the same type; any other type
  is compared by its host's name."
  [a b]
  (or (= a b) (and (contains? ex-info-types a) (contains? ex-info-types b))))

(defn replay-portable
  "Re-run a concrete example. Engine-independent by construction. A :thrown
  example reproduces when the same exception type is thrown; ex-info counts as
  the same type on every host, but another host's own exceptions do not.
  Returns {:status :reproduced|:not-reproduced|:unsupported|:incompatible ...}."
  [prop example]
  (let [version-mismatch
        (when-not (= example-version (:vibe.check/example example))
          {:path [:vibe.check/example]
           :expected example-version
           :actual (:vibe.check/example example)})
        mismatches (if version-mismatch
                     [version-mismatch]
                     (identity/mismatches (:property example) prop))]
    (if (seq mismatches)
      {:status :incompatible :mismatches mismatches}
      (let [trial (property/replay-example prop example)
            expected (:cause example)
            same-cause? (and (= :fail (:outcome trial))
                             (= (:kind expected) (get-in trial [:cause :kind]))
                             (or (not= :thrown (:kind expected))
                                 (same-type? (:type expected) (get-in trial [:cause :type]))))]
        (cond
          (= :unsupported (:outcome trial))
          {:status :unsupported :capabilities #{(:capability trial)}}
          same-cause? {:status :reproduced :trial trial}
          :else {:status :not-reproduced :trial trial})))))
