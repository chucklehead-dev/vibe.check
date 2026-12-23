(ns vibe.check.replay-test
  "Replay identity and envelopes, without any particular engine: a portable
  example names its property, and native replay refuses another property,
  engine or version before the property runs."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check.engine :as engine]
            [vibe.check.evidence :as evidence]
            [vibe.check.gen :as gen]
            [vibe.check.identity :as identity]
            [vibe.check.internal.portable-data :as data]
            [vibe.check.property :as p :refer [for-all]]))

(def calls (atom 0))

(defn- threshold [opts]
  (for-all (merge {:id "replay/threshold"} opts)
    [x (gen/integer 0 1000)]
    (swap! calls inc)
    (< x 500)))

(def replays (atom []))

(def stub
  "An engine with native replay whose reference is opaque. Its :run is never
  called here."
  {:id :stub
   :version "stub/1"
   :capabilities #{:native-replay :portable-replay}
   :compile identity
   :run (fn [& _] (throw (ex-info "not used" {})))
   :replay-native (fn [prop reference _]
                    (swap! replays conj reference)
                    {:status :reproduced :trial (p/evaluate-trial prop {:x 500} {:used (atom #{})})})})

(defn- reference [prop]
  {:vibe.check/native-reference 1
   :engine {:id :stub :version "stub/1"}
   :property (identity/of prop)
   :token :opaque})

(def failing-run
  {:vibe.check/result 1
   :status :fail
   :property (identity/of (threshold {}))
   :failure {:original {:outcome :fail :bindings {:x 700} :cause {:kind :falsified}}
             :minimal {:outcome :fail :bindings {:x 500} :cause {:kind :falsified}}}})

(deftest native-replay-passes-matching-references-to-the-engine
  (reset! replays [])
  (reset! calls 0)
  (is (= :reproduced (:status (engine/replay-native stub (threshold {}) (reference (threshold {}))))))
  (is (= 1 (count @replays)))
  (is (= 1 @calls)))

(deftest native-replay-rejects-the-wrong-property-before-running-it
  (let [ref (reference (threshold {}))]
    (doseq [[label prop path]
            [["different origin" (threshold {:id "replay/other"}) [:property :origin]]
             ["different inputs, same origin"
              (for-all {:id "replay/threshold"} [x (gen/integer 0 999)] (swap! calls inc) (< x 500))
              [:property :fingerprint]]
             ["new requirement, same origin" (threshold {:requires #{:target}}) [:property :fingerprint]]
             ["bumped revision" (threshold {:revision "2"}) [:property :revision]]]]
      (testing label
        (reset! replays [])
        (let [replayed (engine/replay-native stub prop ref)]
          (is (= :incompatible (:status replayed)))
          (is (some #(= path (:path %)) (:mismatches replayed)))
          (is (empty? @replays)))))))

(deftest native-replay-rejects-another-engine-version-or-engine
  (reset! replays [])
  (let [ref (reference (threshold {}))]
    (is (= [{:path [:engine :version] :expected "stub/0" :actual "stub/1"}]
           (:mismatches (engine/replay-native stub (threshold {}) (assoc-in ref [:engine :version] "stub/0")))))
    (is (= :incompatible (:status (engine/replay-native stub (threshold {})
                                                        (assoc-in ref [:engine :id] :other)))))
    (is (empty? @replays))))

(deftest engines-without-native-replay-say-so
  (let [eng (assoc stub :capabilities #{:portable-replay})]
    (is (= {:status :unsupported :capabilities #{:native-replay}}
           (engine/replay-native eng (threshold {}) (reference (threshold {})))))))

(deftest replay-rejects-missing-or-unknown-envelope-versions-before-running
  (let [example (evidence/portable-example failing-run)]
    (doseq [[replay version-key envelope]
            [[#(engine/replay-native stub (threshold {}) %)
              :vibe.check/native-reference (reference (threshold {}))]
             [#(evidence/replay-portable (threshold {}) %)
              :vibe.check/example example]]
            candidate [(dissoc envelope version-key)
                       (assoc envelope version-key 2)]]
      (reset! calls 0)
      (reset! replays [])
      (let [result (replay candidate)]
        (is (= :incompatible (:status result)))
        (is (= [version-key] (get-in result [:mismatches 0 :path])))
        (is (= 1 (get-in result [:mismatches 0 :expected])))
        (is (zero? @calls))
        (is (empty? @replays))))))

(deftest portable-examples-carry-and-check-identity
  (let [example (evidence/portable-example failing-run)]
    (is (= {:vibe.check/example 1
            :property (identity/of (threshold {}))
            :bindings {:x 500}
            :cause {:kind :falsified}}
           example))
    (is (= :reproduced (:status (evidence/replay-portable (threshold {}) example))))
    (is (= :not-reproduced (:status (evidence/replay-portable (threshold {})
                                                              (assoc example :bindings {:x 1}))))
        "an example that no longer fails is reported, not silently passed")
    (is (= :incompatible (:status (evidence/replay-portable (threshold {:id "replay/other"}) example))))
    (is (nil? (evidence/portable-example (assoc failing-run :status :pass))))))

(deftest a-thrown-ex-info-replays-across-hosts
  (let [prop (for-all {:id "replay/thrown"} [x (gen/integer 0 9)]
               (throw (ex-info "always" {:x x})))
        replay (fn [type]
                 (:status (evidence/replay-portable
                           prop {:vibe.check/example 1 :property (identity/of prop)
                                 :bindings {:x 1} :cause {:kind :thrown :type type}})))]
    (is (= :reproduced (replay "class clojure.lang.ExceptionInfo")))
    (is (= :reproduced (replay "cljs.core/ExceptionInfo")))
    (is (= :not-reproduced (replay "class java.lang.IllegalArgumentException")))
    (is (= :not-reproduced (replay "TypeError")))))

(deftest portable-replay-honours-assume-and-ignores-reporting
  (let [prop (for-all {:id "replay/ops" :requires #{:target :events :observations}} [x (gen/integer 0 9)]
               (p/assume! (pos? x))
               (p/target! x "x")
               (p/event! "e")
               (p/observe! x "x")
               (< x 5))
        example {:vibe.check/example 1 :property (identity/of prop)
                 :bindings {:x 7} :cause {:kind :falsified}}]
    (is (= :reproduced (:status (evidence/replay-portable prop example))))
    (is (= {:outcome :discard :bindings {:x 0} :discard :assumption}
           (:trial (evidence/replay-portable prop (assoc example :bindings {:x 0})))))))

(deftest portable-replay-of-a-draw-is-unsupported-not-a-failure
  (let [prop (for-all {:id "replay/draws" :requires #{:draw-during-trial}} [x (gen/integer 0 3)]
               (< (+ x (p/draw! (gen/integer 0 3))) 0))
        example {:vibe.check/example 1 :property (identity/of prop)
                 :bindings {:x 0} :cause {:kind :falsified}}]
    (is (= {:status :unsupported :capabilities #{:draw-during-trial}}
           (evidence/replay-portable prop example)))))

(deftest fingerprints-are-canonical-and-host-independent
  (let [a (for-all {:id "fp"} [m (gen/hash-map {:a (gen/integer 0 1) :b gen/boolean})] true)
        b (for-all {:id "fp"} [m (gen/hash-map {:b gen/boolean :a (gen/integer 0 1)})] true)
        f1 (for-all {:id "fp2"} [x (gen/fmap inc (gen/integer 0 1))] true)
        f2 (for-all {:id "fp2"} [x (gen/fmap dec (gen/integer 0 1))] true)
        n1 (for-all {:id "fp3"} [x (gen/native :some-engine [:opaque 1])] true)
        n2 (for-all {:id "fp3"} [x (gen/native :some-engine [:opaque 2])] true)]
    (testing "map order does not matter"
      (is (= (identity/fingerprint a) (identity/fingerprint b))))
    (testing "functions and native generators are opaque: bump :revision instead"
      (is (= (identity/fingerprint f1) (identity/fingerprint f2)))
      (is (= (identity/fingerprint n1) (identity/fingerprint n2))))
    (testing "the canonical text and digest are pinned, so every host computes the same identity"
      (is (= "{:bindings [[:m [:hash-map {:a [:integer 0 1] :b [:boolean]}]]] :identity 1 :requires #{}}"
             (identity/canonical-text (identity/fingerprint-input a))))
      ;; The same digest jolt-hegel's conformance contract pinned before the
      ;; extraction, so references recorded then still match.
      (is (= "bff014bf98f9cb469340888a2d3bbd9e5835fa65baf00b7a4b9794bd19ba289e"
             (identity/fingerprint a))))
    (testing "any value has a canonical text, the same on every host"
      (is (= "[\"a\" #uuid \"00000000-0000-0000-0000-000000000001\" #inst 1577836800000 :vibe.check/opaque #{:vibe.check/fn}]"
             (identity/canonical-text
              ;; Built, not #uuid and #inst literals, which cherry cannot compile.
              [\a (parse-uuid "00000000-0000-0000-0000-000000000001")
               #?(:cljs (js/Date. 1577836800000) :default (java.util.Date. 1577836800000))
               #"re" #{inc}])))
      (is (not= (identity/fingerprint (for-all {:id "fp4"} [x (gen/just \a)] true))
                (identity/fingerprint (for-all {:id "fp4"} [x (gen/just \b)] true)))))))

(deftest encoding-many-small-collections-uses-a-flat-stack
  (let [n (dec (:max-nodes data/limits))
        invalid! (fn [path reason] (throw (ex-info (str reason) {:path path})))]
    (is (= (+ 2 (* 3 n)) (count (data/encode (vec (repeat n [])) data/limits invalid!))))
    (is (= "[{:a [1 \"b\" ] } nil ]" (data/encode [{:a [1 "b"]} nil] data/limits invalid!)))))
