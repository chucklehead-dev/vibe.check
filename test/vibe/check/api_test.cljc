(ns vibe.check.api-test
  "The public vibe.check namespace, on a stub engine: the core ships no engine."
  (:require [clojure.test :as t :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as prop]
            #?(:cljs [vibe.check.test-async :as ta])))

(def runs (atom []))

(def stub
  {:id :stub
   :version "stub/1"
   :capabilities #{:assume}
   :compile identity
   :run (fn [p _ opts]
          (swap! runs conj opts)
          (engine/finish p (assoc (engine/base-result {:id :stub :version "stub/1"} p)
                                  :status :pass :completion :search-space)
                         #{}))})

(def p (prop/for-all {:id "api/p"} [x (gen/integer 0 1)] (<= 0 x 1)))

(deftest check-runs-on-the-engine-it-is-given
  (reset! runs [])
  (let [result (check/check {:engine stub :trials 50 :seed 9} p)]
    (is (= [] (check/explain-run result)))
    (is (= 50 (get-in result [:counts :requested])))
    (is (keyword? (get-in result [:engine :host])) "results record the host the engine ran on")
    (is (= {:trials 50 :seed 9} (first @runs)) "engine options pass through without :engine")))

(deftest the-engine-can-come-from-a-dynamic-scope
  (check/with-options {:engine stub :trials 20}
    (is (= 20 (get-in (check/check p) [:counts :requested])))
    (testing "per-call options win"
      (is (= 30 (get-in (check/check {:trials 30} p) [:counts :requested]))))))

(deftest there-is-no-default-engine
  (is (= ::check/no-engine
         (:type (ex-data (try (check/check p)
                              (catch #?(:cljr Exception :cljs :default :default Throwable) e e)))))))

(deftest missing-capabilities-are-refused-before-the-engine-runs
  (reset! runs [])
  (let [result (check/check {:engine stub}
                            (prop/for-all {:id "api/draws" :requires #{:draw-during-trial}} [x (gen/integer 0 1)]
                              (prop/draw! (gen/integer 0 1))))]
    (is (= :unsupported (:status result)))
    (is (= {:phase :preflight :capabilities #{:draw-during-trial}} (:unsupported result)))
    (is (empty? @runs))))

;; ---------------------------------------------------------------------------
;; Asynchronous trials

(def async-stub
  "A stub that claims :async-trial and supplies :run-async on ClojureScript."
  (cond-> (assoc stub :capabilities #{:assume :async-trial})
    #?(:cljs true :default false)
    (assoc :run-async
           #?(:cljs (fn [p _ opts]
                      (swap! runs conj (assoc opts ::async true))
                      (.then (prop/evaluate-trial-async p {:x 1} {:engine :stub :used (atom #{})
                                                                  :ops {:assume (fn [_] nil)}})
                             (fn [trial]
                               (engine/finish p (assoc (engine/base-result {:id :stub :version "stub/1"} p)
                                                       :status (if (= :pass (:outcome trial)) :pass :error)
                                                       :completion :search-space)
                                              #{}))))
              :default nil))))

(deftest async-adds-the-async-trial-requirement
  (is (= #{:async-trial} (:requires (prop/for-all {:id "api/async" :async? true} [x (gen/integer 0 1)] true))))
  (is (= #{:async-trial :target}
         (:requires (prop/property {:id "api/async" :async? true :requires #{:target} :bindings []} (fn [_] true)))))
  (is (= ::prop/invalid-property
         (:type (ex-data (try (prop/property {:id "api/async" :async? :yes :bindings []} (fn [_] true))
                              (catch #?(:cljr Exception :cljs :default :default Throwable) e e)))))))

(deftest check-refuses-async-properties-even-on-a-capable-engine
  (reset! runs [])
  (let [result (check/check {:engine async-stub}
                            (prop/for-all {:id "api/async" :async? true} [x (gen/integer 0 1)] true))]
    (is (= [] (check/explain-run result)))
    (is (= {:phase :preflight :capabilities #{:async-trial}} (:unsupported result)))
    (is (empty? @runs))))

#?(:cljs
   (deftest a-promise-the-runner-does-not-await-is-unsupported
     (let [p (prop/for-all {:id "api/promise"} [x (gen/integer 0 1)] (js/Promise.resolve false))]
       (is (thrown-with-msg? js/Error #"needs capability :async-trial"
                             (prop/evaluate-trial p {:x 0} {:engine :stub :used (atom #{})})))
       (is (= {:outcome :unsupported :capability :async-trial}
              (prop/replay-example p {:bindings {:x 0}})))
       (testing "a thenable without .catch is still unsupported, not a failure"
         (let [bare (prop/for-all {:id "api/thenable"} [x (gen/integer 0 1)]
                      #js {:then (fn [_ on-reject] (on-reject (js/Error. "no")))})]
           (is (thrown-with-msg? js/Error #"needs capability :async-trial"
                                 (prop/evaluate-trial bare {:x 0} {:engine :stub :used (atom #{})}))))))))

#?(:cljs
   (deftest check-async-awaits-on-a-capable-engine
     (ta/async done
       (reset! runs [])
       (let [later (fn [v] (js/Promise. (fn [resolve] (js/setTimeout #(resolve v) 0))))
             async-p (prop/for-all {:id "api/async" :async? true} [x (gen/integer 0 1)]
                       (.then (later x) (fn [x] (prop/assume! true) (= 1 x))))]
         (-> (check/check-async {:engine async-stub :trials 5} async-p)
             (.then (fn [result]
                      (is (= :pass (:status result)))
                      (is (= 5 (get-in result [:counts :requested])))
                      (is (::async (first @runs)))
                      (testing "an engine without :run-async runs check and refuses async properties"
                        (check/check-async {:engine stub} async-p))))
             (.then (fn [result]
                      (is (= {:phase :preflight :capabilities #{:async-trial}} (:unsupported result)))
                      (testing "and runs synchronous properties as check does"
                        (check/check-async {:engine stub :trials 7} p))))
             (.then (fn [result]
                      (is (= :pass (:status result)))
                      (is (= 7 (get-in result [:counts :requested])))))
             (.catch (fn [e] (is (nil? e))))
             (.then done))))))

#?(:cljs
   (deftest javascript-hosts-refuse-seeds-they-cannot-represent
     (is (= ::engine/invalid-seed
            (:type (ex-data (try (check/check {:engine stub :seed 9007199254740993} p)
                                 (catch :default e e))))))
     (is (= :pass (:status (check/check {:engine stub :seed 9007199254740991} p))))
     (ta/async done
       (-> (check/check-async {:engine async-stub :seed 1.5} p)
           (.then (fn [_] (is false "an unsafe seed was accepted"))
                  (fn [e] (is (= ::engine/invalid-seed (:type (ex-data e))))))
           (.then done)))))

#?(:cljs
   (deftest async-trials-nest-and-keep-their-context-to-themselves
     (ta/async done
       (let [later (fn [v] (js/Promise. (fn [resolve] (js/setTimeout #(resolve v) 0))))
             pause (fn [ms] (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))
             ambient (atom [])
             inner (prop/for-all {:id "api/inner" :async? true} [x (gen/integer 0 1)] (later true))
             outer (prop/for-all {:id "api/outer" :async? true} [x (gen/integer 0 1)]
                     (-> (pause 20)
                         (.then (fn [_] (check/check-async {:engine async-stub} inner)))
                         (.then (fn [r]
                                  ;; The outer trial's context survives the nested run.
                                  (prop/assume! true)
                                  (= :pass (:status r))))))]
         ;; A timer no trial started fires while the outer trial awaits.
         (js/setTimeout #(swap! ambient conj
                                (try (prop/assume! true) :reached
                                     (catch :default e (:type (ex-data e)))))
                        5)
         (-> (check/check-async {:engine async-stub} outer)
             (.then (fn [result]
                      (is (prop/async-trials-isolated?))
                      (is (= :pass (:status result)) "a nested check-async completes")
                      (is (= [::prop/no-trial] @ambient))))
             (.catch (fn [e] (is (nil? e))))
             (.then done))))))

#?(:cljs
   (deftest work-a-trial-leaves-behind-gets-no-trial-context
     (ta/async done
       (let [late (atom nil)
             pause (fn [ms] (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))
             prop* (prop/for-all {:id "api/leaves-work" :async? true} [x (gen/integer 0 1)]
                     ;; Started by the body, but fires after the trial settles.
                     (js/setTimeout #(reset! late (try (prop/assume! true) :reached
                                                       (catch :default e (:type (ex-data e)))))
                                    10)
                     (js/Promise.resolve true))]
         (-> (check/check-async {:engine async-stub} prop*)
             (.then (fn [result]
                      (is (= :pass (:status result)))
                      (pause 30)))
             (.then (fn [_] (is (= ::prop/no-trial @late))))
             (.catch (fn [e] (is (nil? e))))
             (.then done))))))

#?(:cljs
   (deftest a-microtask-queued-by-a-synchronous-trial-gets-no-trial-context
     ;; A body that returns a plain value has ended when it returns, even
     ;; though check-async only learns that through a promise.
     (ta/async done
       (let [late (atom [])
             prop* (prop/for-all {:id "api/sync-return-microtask" :async? true} [x (gen/integer 0 1)]
                     (js/queueMicrotask
                      #(swap! late conj (try (prop/assume! true) :reached
                                             (catch :default e (:type (ex-data e))))))
                     true)]
         (-> (check/check-async {:engine async-stub} prop*)
             (.then (fn [result]
                      (is (= :pass (:status result)))
                      (is (seq @late))
                      (is (every? #{::prop/no-trial} @late))))
             (.catch (fn [e] (is (nil? e))))
             (.then done))))))

;; Reaches a private var, which cherry cannot.
#?(:cherry nil
   :cljs
   (deftest without-async-local-storage-one-async-run-may-be-in-flight
     ;; Browsers lack AsyncLocalStorage; simulate that host by hiding it.
     (ta/async done
       (let [slot @#'prop/async-local
             als @slot
             set-als! (fn [v] (reset! slot v))
             later (fn [v] (js/Promise. (fn [resolve] (js/setTimeout #(resolve v) 0))))
             slow (prop/for-all {:id "api/slow" :async? true} [x (gen/integer 0 1)] (later true))]
         (set-als! nil)
         (-> (js/Promise.all
              #js [(check/check-async {:engine async-stub} slow)
                   (.catch (check/check-async {:engine async-stub} slow)
                           (fn [e] (:type (ex-data e))))])
             (.then (fn [results]
                      (is (not (prop/async-trials-isolated?)))
                      (is (= :pass (:status (aget results 0))))
                      (is (= ::engine/concurrent-async-run (aget results 1)))
                      (check/check-async {:engine async-stub} slow)))
             (.then (fn [result] (is (= :pass (:status result)) "a later run proceeds")))
             (.catch (fn [e] (is (nil? e))))
             (.then (fn [_] (set-als! als) (done))))))))
