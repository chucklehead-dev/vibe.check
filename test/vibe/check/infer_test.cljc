(ns vibe.check.infer-test
  "Requirement inference: for-all and defhelper read :vibe.check/requires from
  the vars their bodies name. Engine-independent, on a stub engine."
  (:require [clojure.test :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as p :refer [for-all defhelper draw!]]
            [vibe.check.result :as r]))

;; An engine-specific operation, defined the way an adapter module would.
(defn flip!
  "Asks the engine for a coin flip; needs the stub's own capability."
  {:vibe.check/requires #{:stub/flip}}
  []
  (p/trial-op! :stub/flip 'flip!))

(defhelper draw-pair [] [(draw! (gen/integer 0 9)) (draw! (gen/integer 0 9))])

(defhelper flip-and-draw
  "Composes helpers: inherits both requirements."
  []
  (when (flip!) (draw-pair)))

(defhelper ^{:vibe.check/requires #{:target}} declared-by-hand [] (draw-pair))

(defn plain-helper [] (draw! (gen/integer 0 9)))

#?(:cherry nil
   :default
   (deftest core-operations-declare-their-capabilities
     (is (= #{:draw-during-trial} (:vibe.check/requires (meta #'p/draw!))))
     (is (= #{:target} (:vibe.check/requires (meta #'p/target!))))
     (is (= #{:events} (:vibe.check/requires (meta #'p/event!))))
     (is (= #{:observations} (:vibe.check/requires (meta #'p/observe!))))
     (is (nil? (:vibe.check/requires (meta #'p/assume!))) "assume! never needs a declaration")))

(def ^:private resolves-at-run-time?
  "Compiled ClojureScript has no run-time resolve: infer-requires finds
  nothing there, and for-all and defhelper infer through the compiler."
  #?(:org.babashka/nbb true :cljs false :default true))

(defn- infer
  "infer-requires resolves in *ns*, which at macro time is the namespace being
  compiled; at test time bind it to this one."
  ([form] (infer #{} form))
  ([locals form]
   #?(:org.babashka/nbb (binding [*ns* (the-ns 'vibe.check.infer-test)]
                          (p/infer-requires locals form))
      :cljs (p/infer-requires locals form)
      :default (binding [*ns* (the-ns 'vibe.check.infer-test)]
                 (p/infer-requires locals form)))))

(defn- infer-requires-cases []
  (is (= #{:draw-during-trial} (infer '(draw! g))))
  (is (= #{:draw-during-trial :target}
         (infer '(do (p/target! 1) (when x (vibe.check.property/draw! g))))))
  (is (= #{:draw-during-trial} (infer '(map draw! gs)))
      "a gated function passed by name is still a named var")
  (is (= #{:stub/flip} (infer '(flip!))) "engine-specific capabilities work the same way")
  (testing "what it cannot or must not see"
    (is (= #{} (infer '(quote (draw! g)))) "quoted forms are data")
    (is (= #{} (infer '#{draw!} '(draw! g))) "locals shadow vars")
    (is (= #{} (infer '(plain-helper))) "a helper without metadata is opaque")
    (is (= #{} (infer '((:draw ops) g))) "a function reached through a value is opaque")
    (is (= #{} (infer '(no-such-ns/thing java.lang.NoSuchClass))) "unresolvable symbols are skipped")))

(deftest infer-requires-reads-var-metadata
  (if-not resolves-at-run-time?
    (is (= #{} (infer '(draw! g))))
    (infer-requires-cases)))

#?(:cherry nil
   :default
   (deftest defhelper-records-what-its-body-needs
     (is (= #{:draw-during-trial} (:vibe.check/requires (meta #'draw-pair))))
     (is (= #{:draw-during-trial :stub/flip} (:vibe.check/requires (meta #'flip-and-draw)))
         "requirements compose through helpers")
     (is (= #{:target} (:vibe.check/requires (meta #'declared-by-hand)))
         "an explicit declaration replaces inference")
     (is (= "Composes helpers: inherits both requirements." (:doc (meta #'flip-and-draw))))))

#?(:cherry nil
   :default
   (deftest for-all-infers-and-an-explicit-requires-overrides
     (is (= #{:draw-during-trial :stub/flip}
            (:requires (for-all {:id "infer/helpers"} [x (gen/integer 0 1)] (flip-and-draw)))))
     (is (= #{} (:requires (for-all {:id "infer/none"} [x (gen/integer 0 1)] (p/assume! (pos? x))))))
     (is (= #{:events} (:requires (for-all {:id "infer/override" :requires #{:events}} [x (gen/integer 0 1)]
                                    (draw-pair)))))
     (testing "binding names shadow vars"
       (is (= #{} (:requires (for-all {:id "infer/shadow"} [draw! (gen/integer 0 1)] (pos? draw!))))))
     (testing "options given as an expression"
       (let [opts {:id "infer/expr"}]
         (is (= #{:draw-during-trial} (:requires (for-all opts [x (gen/integer 0 1)] (draw-pair)))))))))

(deftest qualified-capabilities-are-valid-requirements
  (is (r/capability? :stub/flip))
  (is (r/capability? :draw-during-trial))
  (is (not (r/capability? :no-such-capability)))
  (is (thrown? #?(:cljr Exception :cljs :default :default Throwable)
               (p/property {:id "infer/bad" :bindings [] :requires #{:no-such-capability}}
                           (fn [_] true)))))

(defn- stub [capabilities]
  {:id :stub
   :version "stub/1"
   :capabilities capabilities
   :compile identity
   :run (fn [prop compiled _]
          (let [used (atom #{})
                ops {:stub/flip (constantly true)
                     :draw-during-trial (fn [g _] (second g))}
                trial (p/evaluate-trial prop (into {} (map (fn [[k g]] [k (second g)])) compiled)
                                        {:engine :stub :ops ops :used used})]
            (engine/finish prop (assoc (engine/base-result {:id :stub :version "stub/1"} prop)
                                       :status (if (= :pass (:outcome trial)) :pass :fail)
                                       :completion :search-space)
                           @used)))})

#?(:cherry nil
   :default
   (deftest an-inferred-engine-specific-requirement-is-checked-at-preflight
     (let [prop (for-all {:id "infer/flip"} [x (gen/integer 0 0)] (or (flip!) x))]
       (testing "an engine without the capability refuses before running the body"
         (let [result (check/check {:engine (stub #{:assume})} prop)]
           (is (= [] (r/explain-run result)))
           (is (= {:phase :preflight :capabilities #{:stub/flip}} (:unsupported result)))))
       (testing "an engine with it runs the operation"
         (let [result (check/check {:engine (stub #{:assume :stub/flip})} prop)]
           (is (= [] (r/explain-run result)))
           (is (= :pass (:status result)))
           (is (= #{:stub/flip} (:capabilities-used result)))
           (is (nil? (:warnings result))))))))

;; cherry has no var metadata: for-all and defhelper infer nothing there, and
;; a property declares what it needs.
#?(:cherry
   (deftest cherry-infers-nothing-and-takes-declarations
     (is (= #{} (:requires (for-all {:id "infer/cherry"} [x (gen/integer 0 1)] (draw-pair)))))
     (is (= #{:draw-during-trial}
            (:requires (for-all {:id "infer/cherry-declared" :requires #{:draw-during-trial}}
                         [x (gen/integer 0 1)]
                         (draw-pair)))))))
