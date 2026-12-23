(ns vibe.check.stateful-test
  "vibe.check.stateful on stub engines: the core ships no engine. Engines are
  qualified on state machines by the conformance suite."
  (:require [clojure.test :as t :refer [deftest is testing]]
            [vibe.check.engine :as engine]
            [vibe.check.property :as prop :refer [for-all]]
            [vibe.check.result :as r]
            [vibe.check.stateful :as sm]))

;; ---------------------------------------------------------------------------
;; Stub engines

(defn- scripted-draw
  "A draw function that returns the scripted integers in order, then the
  lower bound of each description."
  [script]
  (let [queue (atom (seq script))]
    (fn [[head lo hi :as d] _label]
      (assert (= :integer head) (str "the stub draws integers only: " (pr-str d)))
      (let [v (first @queue)]
        (swap! queue next)
        (if (some? v) (max lo (min hi v)) lo)))))

(defn- lcg-draw
  "A seeded draw function for integer descriptions, the same on every host."
  [seed]
  ;; MINSTD (Park-Miller): products stay below 2^53, so JavaScript agrees.
  (let [state (atom (inc (mod seed 2147483646)))]
    (fn [[_ lo hi] _label]
      (let [s (swap! state #(mod (* % 48271) 2147483647))]
        (+ lo (mod s (inc (- hi lo))))))))

(defn- trial
  "Run a property body once with `draw` as the engine's draw operation and
  the portable driver as its state machine."
  [p draw]
  (let [used (atom #{})]
    (prop/evaluate-trial p {}
                         {:engine :stub
                          :used used
                          :ops {:assume (fn [c] (when-not c (throw (prop/discard-signal))))
                                :draw-during-trial draw
                                :state-machine #(sm/run-with-draw draw %)}})))

(defn random-engine
  "Runs trials with seeded draws and the portable driver. No shrinking: the
  minimal failure is the first one."
  [capabilities]
  {:id :stub
   :version "stub/1"
   :capabilities capabilities
   :compile identity
   :run (fn [p _ opts]
          (let [used (atom #{})
                n (engine/requested-trials opts)]
            (loop [i 0 passed 0 discarded 0]
              (let [base (engine/base-result {:id :stub :version "stub/1"} p)
                    counts {:requested n :trials i :passed passed :discarded discarded}]
                (if (= passed n)
                  (engine/finish p (assoc base :status :pass :completion :trials :counts counts) @used)
                  (let [draw (lcg-draw (+ (:seed opts 0) i))
                        outcome (prop/evaluate-trial
                                 p {} {:engine :stub :used used
                                       :ops {:assume (fn [c] (when-not c (throw (prop/discard-signal))))
                                             :draw-during-trial draw
                                             :state-machine #(sm/run-with-draw draw %)}})]
                    (case (:outcome outcome)
                      :pass (recur (inc i) (inc passed) discarded)
                      :discard (recur (inc i) passed (inc discarded))
                      :fail (engine/finish p (assoc base :status :fail
                                                    :counts (update counts :trials inc)
                                                    :failure {:original outcome :minimal outcome})
                                           @used))))))))})

;; ---------------------------------------------------------------------------
;; A counter machine

(defn counter-machine
  "inc and dec on a counter; the invariant fails once the counter reaches
  `limit`."
  ([limit] (counter-machine limit {}))
  ([limit extra]
   (merge {:initial-state 0
           :rules [(sm/rule :inc (fn [n] (sm/entry! {:input n :outcome (inc n)}) (inc n)))
                   (sm/rule :dec {:precondition pos?}
                            (fn [n] (sm/entry! {:input n :outcome (dec n)}) (dec n)))]
           :invariants [(sm/invariant :below-limit #(< % limit))]}
          extra)))

;; Script: steps, then one choice per attempt (0 = first enabled rule).

(deftest run-returns-the-final-state
  (let [p (for-all {:id "sm/final"} [] (= 2 (sm/run! (counter-machine 10))))]
    (is (= #{:state-machine} (:requires p)) "for-all infers :state-machine from run!")
    (is (= :pass (:outcome (trial p (scripted-draw [2 0 0])))) "inc inc")
    (is (= :fail (:outcome (trial p (scripted-draw [3 0 0 1])))) "inc inc dec")))

(deftest preconditions-choose-among-enabled-rules
  (testing "dec is disabled at zero, so choice 1 can only mean inc"
    (let [seen (atom nil)
          p (for-all {:id "sm/precondition"} [] (reset! seen (sm/run! (counter-machine 10))) true)]
      (trial p (scripted-draw [2 1 1]))
      (is (= 0 @seen) "inc (the only enabled rule), then dec")))
  (testing "a machine stops when no rule is enabled"
    (let [m {:initial-state 0
             :rules [(sm/rule :once {:precondition zero?} inc)]}
          p (for-all {:id "sm/stops"} [] (= 1 (sm/run! (assoc m :max-steps 9))))]
      (is (= :pass (:outcome (trial p (scripted-draw [9]))))))))

(deftest invariant-failures-carry-the-trace
  (let [p (for-all {:id "sm/invariant"} [] (sm/run! (counter-machine 2)) true)
        {:keys [outcome cause]} (trial p (scripted-draw [5 0 0 0]))
        data (:data cause)]
    (is (= :fail outcome))
    (is (= :thrown (:kind cause)))
    (is (= "vibe.check.stateful/invariant:below-limit" (:vibe.check/origin data)))
    (is (= :invariant (::sm/phase data)))
    (is (= :below-limit (::sm/name data)))
    (is (= [:inc :inc] (::sm/trace data)))
    (is (nil? (::sm/journal data)) "no journal unless asked for")))

(deftest the-initial-state-is-checked
  (let [p (for-all {:id "sm/initial"} [] (sm/run! (counter-machine 0)) true)
        {:keys [cause]} (trial p (scripted-draw [5]))]
    (is (= [] (get-in cause [:data ::sm/trace])))))

(deftest rule-errors-are-wrapped-with-the-failing-rule
  (let [boom (sm/rule :boom (fn [_] (throw (ex-info "kaput" {:code 7}))))
        p (for-all {:id "sm/rule-error"} []
            (sm/run! (update (counter-machine 10) :rules conj boom))
            true)
        {:keys [cause]} (trial p (scripted-draw [5 0 2]))]
    (is (= "kaput" (:message cause)))
    (is (= {:code 7 :vibe.check/origin "vibe.check.stateful/rule:boom"
            ::sm/phase :rule ::sm/name :boom ::sm/trace [:inc :boom]}
           (:data cause))))
  (testing "an origin from inside a step is kept"
    (let [inner (sm/rule :inner (fn [_] (throw (ex-info "x" {:vibe.check/origin "my/check"}))))
          p (for-all {:id "sm/inner-origin"} []
              (sm/run! {:initial-state 0 :rules [inner]}) true)]
      (is (= "my/check" (get-in (trial p (scripted-draw [1])) [:cause :data :vibe.check/origin]))))))

(deftest assume-in-a-step-rejects-only-that-rule
  (let [picky (sm/rule :picky (fn [n] (sm/entry! {:input n}) (prop/assume! false) (* 100 n)))
        p (for-all {:id "sm/reject"} []
            (sm/run! {:journal true}
                     (-> (counter-machine 10) (update :rules conj picky)))
            true)
        seen (atom nil)
        q (for-all {:id "sm/reject-state"} []
            (reset! seen (sm/history! (update (counter-machine 10) :rules conj picky)))
            true)]
    (is (= :pass (:outcome (trial p (scripted-draw [2 0 2 0])))) "the trial is not discarded")
    (trial q (scripted-draw [2 0 2 0]))
    (is (= [{:rule "inc" :input 0 :outcome 1} {:rule "inc" :input 1 :outcome 2}]
           (:events @seen))
        "the rejected rule's entry is dropped and the state kept")
    (testing "assume! outside a step still discards the trial"
      (let [p (for-all {:id "sm/discard"} [] (sm/run! (counter-machine 10)) (prop/assume! false))]
        (is (= :discard (:outcome (trial p (scripted-draw [0])))))))
    (testing "the rejection is a control signal to code that wraps errors in a step"
      (let [wrapped (sm/rule :wrapped
                             (fn [n]
                               (try (prop/assume! false) n
                                    (catch #?(:cljs :default :default Throwable) e
                                      (if (prop/control-signal? e)
                                        (throw e)
                                        (throw (ex-info "wrapped" {} e)))))))
            p (for-all {:id "sm/reject-wrapped"} []
                (sm/run! (-> (counter-machine 10) (update :rules conj wrapped)))
                true)]
        (is (= :pass (:outcome (trial p (scripted-draw [2 0 2 0])))))))))

(deftest journals-attach-to-failures
  (let [p (for-all {:id "sm/journal"} []
            (sm/run! {:journal {:redact #(dissoc % :input)}} (counter-machine 2))
            true)
        {:keys [cause]} (trial p (scripted-draw [5 0 0]))]
    (is (= {:events [{:rule "inc" :outcome 1} {:rule "inc" :outcome 2}] :truncated? false}
           (get-in cause [:data ::sm/journal]))))
  (testing "the failing rule's own entry is kept"
    (let [boom (sm/rule :boom (fn [n] (sm/entry! {:input n}) (throw (ex-info "kaput" {}))))
          p (for-all {:id "sm/journal-failing-rule"} []
              (sm/run! {:journal true} {:initial-state 0 :rules [boom]}) true)]
      (is (= [{:rule "boom" :input 0}]
             (get-in (trial p (scripted-draw [1])) [:cause :data ::sm/journal :events])))))
  (testing "bounds truncate the journal"
    (let [p (for-all {:id "sm/journal-bounds"} []
              (sm/run! {:journal {:max-entries 1}} (counter-machine 3)) true)]
      (is (= {:events [{:rule "inc" :input 0 :outcome 1}] :truncated? true}
             (get-in (trial p (scripted-draw [5 0 0 0])) [:cause :data ::sm/journal])))))
  (testing "entry! does nothing without a journal, and a function entry is not called"
    (let [called (atom false)
          m {:initial-state 0
             :rules [(sm/rule :r (fn [n] (sm/entry! #(reset! called true)) (inc n)))]}
          p (for-all {:id "sm/no-journal"} [] (= 2 (sm/run! m)))]
      (is (= :pass (:outcome (trial p (scripted-draw [2])))))
      (is (false? @called)))))

(deftest histories-are-validated-command-records
  (let [seen (atom nil)
        p (for-all {:id "sm/history"} []
            (reset! seen (sm/history! {:max-entries 8} (counter-machine 10 {:max-steps 7})))
            true)]
    (is (= #{:state-machine} (:requires p)))
    (trial p (scripted-draw [3 0 0 1]))
    (is (= {:format :hegel/stateful-history :schema-version 1
            :stateful-step-count 7
            :rules [{:id "inc" :weight 1.0} {:id "dec" :weight 1.0}]
            :invariants ["below-limit"]
            :max-entries 8 :max-bytes 16384
            :events [{:rule "inc" :input 0 :outcome 1}
                     {:rule "inc" :input 1 :outcome 2}
                     {:rule "dec" :input 2 :outcome 1}]}
           @seen))
    (is (= @seen (sm/validate-history! @seen)))
    (is (sm/covers? @seen [{:rule :inc} {:rule :dec :outcome 1}]))
    (is (not (sm/covers? @seen [{:rule :dec} {:rule :inc}])))
    (is (= {:matched? false :indexes [2] :next-pattern {:rule :inc}}
           (sm/match-scenario @seen [{:rule :dec} {:rule :inc}])))
    (is (sm/covers-by? @seen [{:outcome 1} {:outcome 2}] :rule) "inc 1 then inc 2")
    (is (not (sm/covers-by? @seen [{:outcome 2} {:outcome 1}] :rule))
        "inc 2 and dec 1 have different keys"))
  (testing "every applied rule must make exactly one entry"
    (let [m {:initial-state 0 :rules [(sm/rule :silent inc)]}
          p (for-all {:id "sm/history-entry"} [] (sm/history! m) true)
          ;; A usage error ends the run; evaluate-trial rethrows it.
          e (try (trial p (scripted-draw [1])) nil (catch #?(:cljs :default :default Exception) e e))]
      (is (= :expected-one-command-entry (:reason (ex-data e))))
      (is (prop/usage-error? e))))
  (testing "by default a journal holds an entry for every step, up to 256"
    (doseq [[max-steps entries] [[7 64] [100 100] [1000 256]]]
      (let [seen (atom nil)
            p (for-all {:id "sm/history-default-entries"} []
                (reset! seen (sm/history! (counter-machine 1000 {:max-steps max-steps})))
                true)]
        (trial p (scripted-draw (into [(min max-steps 100)] (repeat 100 0))))
        (is (= entries (:max-entries @seen)))
        (is (= (min max-steps 100) (count (:events @seen)))))))
  (testing "a truncated history is a usage error"
    (let [p (for-all {:id "sm/history-truncated"} []
              (sm/history! {:max-entries 1} (counter-machine 10)) true)
          e (try (trial p (scripted-draw [3 0 0 0])) nil
                 (catch #?(:cljs :default :default Exception) e e))]
      (is (= :incomplete-journal (:reason (ex-data e)))))))

(defn- history-error [h]
  (try (sm/validate-history! h) nil
       (catch #?(:cljs :default :default Exception) e (:reason (ex-data e)))))

(deftest history-validation
  (let [h {:format :hegel/stateful-history :schema-version 1 :stateful-step-count 5
           :rules [{:id "a" :weight 1.0}] :invariants [] :max-entries 4 :max-bytes 100
           :events [{:rule "a" :input 1}]}]
    (is (nil? (history-error h)))
    (is (= :unsupported-format (history-error (assoc h :schema-version 2))))
    (is (= :invalid-fields (history-error (assoc h :extra 1))))
    (is (= :invalid-declarations (history-error (assoc h :rules [{:id "a" :weight 0}]))))
    (is (= :invalid-events (history-error (assoc h :events [{:rule "b"}]))))
    (is (= :invalid-events (history-error (assoc h :events [{:rule "a" :other 1}]))))
    (is (= :max-bytes (history-error (assoc h :max-bytes 10))))
    (is (= :opaque-value (history-error (assoc h :events [{:rule "a" :input #{1}}]))))
    (is (= h (sm/upgrade-v0-history (dissoc h :format :schema-version))))))

(deftest declarations-are-validated
  (doseq [[label f] {"rule options" #(sm/rule :a {:bogus 1} inc)
                     "weight" #(sm/rule :a {:weight 0} inc)
                     ;; Exact numbers that round to 0.0 or infinity as doubles.
                     #?@(:cljs []
                         :default ["weight rounding to zero"
                                   #(sm/rule :a {:weight (/ 1 (apply * (repeat 400 10N)))} inc)
                                   "weight rounding to infinity" #(sm/rule :a {:weight 1e400M} inc)])
                     "precondition" #(sm/rule :a {:precondition 1} inc)
                     "step" #(sm/rule :a 1)
                     "blank name" #(sm/rule "" inc)
                     "invariant" #(sm/invariant :a 1)
                     "machine map" #(sm/validate-machine! [])
                     "initial state" #(sm/validate-machine! {:rules [(sm/rule :a inc)]})
                     "no rules" #(sm/validate-machine! {:initial-state 0 :rules []})
                     "duplicate rules" #(sm/validate-machine! {:initial-state 0
                                                               :rules [(sm/rule :a inc) (sm/rule "a" inc)]})
                     "foreign rule" #(sm/validate-machine! {:initial-state 0 :rules [{:name :a}]})
                     "max-steps" #(sm/validate-machine! {:initial-state 0 :rules [(sm/rule :a inc)]
                                                         :max-steps 0})
                     "unknown key" #(sm/validate-machine! {:initial-state 0 :rules [(sm/rule :a inc)]
                                                           :bogus 1})}]
    (testing label
      (let [e (try (f) nil (catch #?(:cljs :default :default Exception) e e))]
        (is (some? e))
        (is (prop/usage-error? e)))))
  (is (= "ns/a" (sm/rule-id :ns/a)))
  (is (= "a.b" (sm/rule-id 'a.b))))

(deftest final-checks-run-after-the-machine
  (let [p (for-all {:id "sm/final-check"} []
            (sm/run! {:final-check #(when (odd? %) (throw (ex-info "odd" {})))
                      :final-check-id :even}
                     (counter-machine 10))
            true)]
    (is (= :pass (:outcome (trial p (scripted-draw [2 0 0])))))
    (is (= {:vibe.check/origin "vibe.check.stateful/final-check/even"
            ::sm/phase :final-check ::sm/trace [:inc]}
           (get-in (trial p (scripted-draw [1 0])) [:cause :data])))))

(deftest weights-bias-the-choice
  (let [m {:initial-state []
           :max-steps 200
           :rules [(sm/rule :rare {:weight 1} #(conj % :rare))
                   (sm/rule :common {:weight 9} #(conj % :common))]}
        seen (atom nil)
        p (for-all {:id "sm/weights"} [] (reset! seen (sm/run! m)) true)]
    (trial p (let [d (lcg-draw 3)] (fn [desc label] (if (= "vibe.check.stateful/steps" label) 200 (d desc label)))))
    (let [{:keys [rare common]} (frequencies @seen)]
      (is (= 200 (+ rare common)))
      (is (< rare 60) (str "rare " rare " of 200")))))

(deftest journals-keep-no-metadata
  (let [secret (atom :secret)
        seen (atom nil)
        m {:initial-state 0
           :rules [(sm/rule :r (fn [n]
                                 (sm/entry! (with-meta {:input (with-meta [n] {:secret secret})}
                                              {:secret secret}))
                                 (inc n)))]}
        p (for-all {:id "sm/metadata"} [] (reset! seen (sm/history! {:redact identity} m)) true)]
    (trial p (scripted-draw [2]))
    (is (= [{:rule "r" :input [0]} {:rule "r" :input [1]}] (:events @seen)))
    (is (every? #(and (nil? (meta %)) (nil? (meta (:input %)))) (:events @seen))
        "an opaque object in metadata does not survive into the history")
    (is (nil? (meta (sm/validate-history! @seen))))))

(defrecord Entry [input])

(deftest record-entries-are-refused
  (doseq [[label entry] {"a record entry" (->Entry 1)
                         "a nested record" {:input (->Entry 1)}}]
    (testing label
      (let [m {:initial-state 0 :rules [(sm/rule :r (fn [n] (sm/entry! entry) (inc n)))]}
            p (for-all {:id "sm/record"} [] (sm/run! {:journal true} m) true)
            e (try (trial p (scripted-draw [1])) nil
                   (catch #?(:cljs :default :default Exception) e e))]
        (is (prop/usage-error? e))
        (is (= :opaque-value (:reason (ex-data e))))))))

(deftest nested-machines-do-not-share-journals
  (let [inner {:initial-state 0
               :rules [(sm/rule :inner (fn [n] (sm/entry! {:input :inner}) (inc n)))]}
        outer {:initial-state 0
               :rules [(sm/rule :outer (fn [n]
                                         (sm/entry! {:input :outer})
                                         (sm/run! inner)
                                         (inc n)))]}
        seen (atom nil)
        p (for-all {:id "sm/nested"} [] (reset! seen (sm/history! outer)) true)]
    ;; Outer: 1 step, choice 0. Inner: 2 steps, choices 0 0.
    (is (= :pass (:outcome (trial p (scripted-draw [1 0 2 0 0])))))
    (is (= [{:rule "outer" :input :outer}] (:events @seen)))))

(deftest extreme-weights-still-choose-by-weight
  (let [big #?(:cljs js/Number.MAX_VALUE :default Double/MAX_VALUE)
        m {:initial-state []
           :max-steps 1
           :rules [(sm/rule :half {:weight (/ big 2)} #(conj % :half))
                   (sm/rule :full {:weight big} #(conj % :full))]}
        seen (atom nil)
        p (for-all {:id "sm/extreme-weights"} [] (reset! seen (sm/run! m)) true)]
    (testing "the sum of the weights would overflow; a zero draw picks the first rule"
      (trial p (scripted-draw [1 0]))
      (is (= [:half] @seen)))
    (testing "the top of the range picks the last rule"
      (trial p (scripted-draw [1 999999]))
      (is (= [:full] @seen)))
    (testing "a point just past a third picks the heavier rule"
      (trial p (scripted-draw [1 340000]))
      (is (= [:full] @seen)))))

(deftest engines-without-state-machines-refuse-at-preflight
  (let [p (for-all {:id "sm/preflight"} [] (sm/run! (counter-machine 3)) true)
        result (engine/check (random-engine #{:assume}) p {:trials 5})]
    (is (= [] (r/explain-run result)))
    (is (= {:phase :preflight :capabilities #{:state-machine}} (:unsupported result)))))

(deftest a-run-finds-and-reports-a-failing-sequence
  (let [p (for-all {:id "sm/run"} [] (sm/run! {:journal true} (counter-machine 3)) true)
        eng (random-engine #{:assume :draw-during-trial :state-machine})
        result (engine/check eng p {:trials 50 :seed 1})
        trace (sm/failure-trace result)]
    (is (= [] (r/explain-run result)))
    (is (= :fail (:status result)))
    (is (= #{:state-machine} (:capabilities-used result))
        "the driver's own draws are not the body's")
    (is (nil? (:warnings result)))
    (is (= 3 (- (count (filter #{:inc} trace)) (count (filter #{:dec} trace))))
        "the trace really reaches the limit")
    (is (= (count trace) (count (:events (sm/failure-journal result)))))))

(deftest run-outside-a-trial-or-without-the-operation
  (is (= ::prop/no-trial
         (:type (ex-data (try (sm/run! (counter-machine 3)) nil
                              (catch #?(:cljs :default :default Exception) e e)))))))
