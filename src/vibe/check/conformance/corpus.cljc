(ns vibe.check.conformance.corpus
  "The shared conformance corpus. Every entry is one property, written once,
  plus the engine-independent outcome each engine must produce.

  Expectations compare semantic outcomes only (vibe.check.result/
  semantic-outcome): status, failure kind, discard behaviour and class, and the
  capability refusal. Seeds, trial counts, retry budgets and exact minima are
  never compared. A failing entry instead supplies :counterexample?, which every
  reported example (original and minimal) must satisfy: it is in the generator
  domain and it is a genuine counterexample.

  Expectations that depend on a capability are written once for an engine that
  has it (:with) and once for one that lacks it (:without), so the corpus runs
  unchanged on any adapter."
  (:require [vibe.check.gen :as gen]
            [vibe.check.history :as history]
            [vibe.check.property :as p :refer [for-all]]
            [vibe.check.stateful :as sm]
            [vibe.check.trace :as trace]))

(def invocations
  "Counts property-body calls for entries that must never be invoked."
  (atom {}))

(defn- invoked! [id] (swap! invocations update id (fnil inc 0)))

(def domain-id "corpus/")

(defn- id [suffix] (str domain-id suffix))

;; Helpers for the inference entries.

(p/defhelper draw-elements
  "Draws n elements mid-trial; defhelper records :draw-during-trial."
  [n]
  (vec (repeatedly n #(p/draw! (gen/integer 0 9) "element"))))

(defn score!
  "Declares its requirement by hand, as any helper or adapter operation can."
  {:vibe.check/requires #{:target}}
  [x]
  (p/target! x "score"))

(def opaque-ops
  "Operations held as values. for-all sees only this var, which declares
  nothing, so a property that draws through it is undetectable statically."
  {:draw p/draw!})

;; Helpers for the trace and history entries.

(defn journal
  "A trace of n events whose :seq skips a number after the fifth event, as a
  ring journal that dropped one event would."
  [n]
  (vec (for [i (range n)] {:seq (if (> i 4) (+ i 2) (inc i))})))

(defn register-history
  "A write of 1 that completes before a read that returns `read`."
  [read]
  [{:seq 1 :operation-id :w :phase :invoke :operation :write :input 1}
   {:seq 2 :operation-id :w :phase :return}
   {:seq 3 :operation-id :r :phase :invoke :operation :read}
   {:seq 4 :operation-id :r :phase :return :value read}])

(defn concurrent-increments
  "Two increments that overlap in time, observed in either completion order."
  [first-done]
  (let [other (if (= :a first-done) :b :a)]
    [{:seq 1 :operation-id :a :phase :invoke :operation :inc}
     {:seq 2 :operation-id :b :phase :invoke :operation :inc}
     {:seq 3 :operation-id first-done :phase :return}
     {:seq 4 :operation-id other :phase :return}]))

(defn register-step
  "Sequential model of a register: a read must return the current value."
  [state {:keys [operation input value]}]
  (case operation
    :write {:state input}
    :read (when (= state value) {:state state})
    :inc {:state (inc state)}))

;; Helpers for the state machine entries.

(defn counter-machine
  "A counter from `start` with inc and a guarded dec, which journal each step.
  With a `limit`, the invariant fails once the counter reaches it."
  [start limit]
  {:initial-state start
   :max-steps 20
   :rules [(sm/rule :inc (fn [n] (sm/entry! {:model-before n :model-after (inc n)}) (inc n)))
           (sm/rule :dec {:precondition pos?}
                    (fn [n] (sm/entry! {:model-before n :model-after (dec n)}) (dec n)))]
   :invariants [(sm/invariant :in-range #(and (<= 0 %) (or (nil? limit) (< % limit))))]})

(defn consistent-history?
  "Each event moves the counter by one in its rule's direction, from where the
  previous event left it."
  [start {:keys [events]}]
  (loop [n start [{:keys [rule model-before model-after]} & more :as events] events]
    (or (empty? events)
        (and (= n model-before)
             (= model-after (if (= "inc" rule) (inc n) (dec n)))
             (recur model-after more)))))

(defn reaches-limit?
  "True when the applied rules in `trace` take the counter from start to limit."
  [start limit trace]
  (= limit (+ start (count (filter #{:inc} trace)) (- (count (filter #{:dec} trace))))))

;; Helpers for the extended generator entries.

(defn finite-double?
  "True for a number that is neither infinite nor NaN."
  [x]
  (<= -1.7976931348623157E308 x 1.7976931348623157E308))

(defn leaves [t] (if (vector? t) (mapcat leaves t) [t]))

(defn tree?
  "True when `t` nests vectors of at most three elements at most `depth`
  deep, with integers from 0 to 9 at the bottom."
  [t depth]
  (if (vector? t)
    (and (pos? depth) (<= (count t) 3) (every? #(tree? % (dec depth)) t))
    (and (integer? t) (<= 0 t 9))))

(def entries
  [;; -- Domain validity and correlated inputs ---------------------------------
   {:id :scalar-domain
    :property (for-all {:id (id "scalar-domain")}
                [n (gen/integer -5 5)
                 b gen/boolean
                 k (gen/elements [:reader :author :admin])
                 c (gen/just :constant)]
                (and (<= -5 n 5) (boolean? b) (contains? #{:reader :author :admin} k)
                     (= :constant c)))
    :expect {:status :pass :discards :none}}

   {:id :collection-domain
    :property (for-all {:id (id "collection-domain")}
                [v (gen/vector (gen/integer 0 9) {:min-size 1 :max-size 5})
                 s (gen/set (gen/elements [:a :b :c]) {:max-size 3})
                 t (gen/tuple (gen/integer 0 1) gen/boolean)
                 m (gen/hash-map {:id (gen/integer 1 99)
                                  :roles (gen/set (gen/elements [:reader :admin]))})]
                (and (vector? v) (<= 1 (count v) 5) (every? #(<= 0 % 9) v)
                     (set? s) (every? #{:a :b :c} s)
                     (vector? t) (= 2 (count t)) (<= 0 (first t) 1) (boolean? (second t))
                     (= #{:id :roles} (set (keys m))) (<= 1 (:id m) 99)
                     (every? #{:reader :admin} (:roles m))))
    :expect {:status :pass :discards :none}}

   {:id :dependent-bindings
    :property (for-all {:id (id "dependent-bindings")}
                [sized (gen/bind (gen/integer 0 6)
                                 (fn [n] (gen/tuple (gen/just n)
                                                    (gen/vector (gen/integer 0 9)
                                                                {:min-size n :max-size n}))))
                 bounds (gen/bind (gen/integer 0 50)
                                 (fn [lo] (gen/tuple (gen/just lo) (gen/integer lo 100))))]
                (let [[n v] sized [lo hi] bounds]
                  (and (= n (count v)) (<= 0 lo hi 100))))
    :expect {:status :pass :discards :none}}

   {:id :mapped-values
    :property (for-all {:id (id "mapped-values")}
                [even (gen/fmap #(* 2 %) (gen/integer 0 50))]
                (and (even? even) (<= 0 even 100)))
    :expect {:status :pass :discards :none}}

   ;; -- Failures -------------------------------------------------------------------
   {:id :extended-domain
    :property (for-all {:id (id "extended-domain")}
                [d (gen/double {:min -1.5 :max 2.5})
                 u (gen/double)
                 s (gen/string {:max-size 5 :max-codepoint 0xFFFF})
                 a (gen/string {:min-size 1 :max-size 3 :min-codepoint 97 :max-codepoint 99})
                 o (gen/one-of [(gen/integer 0 3) (gen/elements [:x :y])])
                 n (gen/optional (gen/integer 5 6))
                 m (gen/map-of (gen/integer 0 1000) gen/boolean {:min-size 1 :max-size 4})
                 t (gen/recursive (gen/integer 0 9) (fn [sub] (gen/vector sub {:max-size 3}))
                                  {:max-depth 3})]
                (let [s-cps (gen/string->codepoints s) a-cps (gen/string->codepoints a)]
                  (and (number? d) (<= -1.5 d 2.5)
                       (number? u) (finite-double? u)
                       (string? s) (<= (count s-cps) 5) (every? #(and (<= 0 % 0xFFFF) (not (gen/surrogate? %))) s-cps)
                       (<= 1 (count a-cps) 3) (every? #(<= 97 % 99) a-cps)
                       (or (contains? #{0 1 2 3} o) (contains? #{:x :y} o))
                       (contains? #{nil 5 6} n)
                       (map? m) (<= 1 (count m) 4) (every? #(<= 0 % 1000) (keys m)) (every? boolean? (vals m))
                       (tree? t 3))))
    :expect {:status :pass :discards :none}}

   {:id :recursive-failure
    :property (for-all {:id (id "recursive-failure")}
                [t (gen/recursive (gen/integer 0 9) (fn [sub] (gen/vector sub {:max-size 3}))
                                  {:max-depth 3})]
                (not (some #{9} (leaves t))))
    :expect {:status :fail :discards :none :failure-kind :falsified}
    :counterexample? (fn [{:keys [t]}] (and (tree? t 3) (some #{9} (leaves t))))}

   {:id :falsified-threshold
    :property (for-all {:id (id "falsified-threshold")} [x (gen/integer 0 1000)] (< x 500))
    :expect {:status :fail :discards :none :failure-kind :falsified}
    :counterexample? (fn [{:keys [x]}] (<= 500 x 1000))}

   {:id :thrown-failure
    :property (for-all {:id (id "thrown-failure")} [x (gen/integer 0 100)]
                (when (> x 10) (throw (ex-info "x too large" {:x x})))
                true)
    :expect {:status :fail :discards :none :failure-kind :thrown}
    :counterexample? (fn [{:keys [x]}] (<= 11 x 100))
    :cause (fn [cause] (and (= "x too large" (:message cause))
                            (<= 11 (get-in cause [:data :x]) 100)))}

   {:id :correlated-failure
    :property (for-all {:id (id "correlated-failure")}
                [a (gen/integer 0 10) b (gen/integer 0 10)]
                (not (and (>= a 3) (>= b a))))
    :expect {:status :fail :discards :none :failure-kind :falsified}
    :counterexample? (fn [{:keys [a b]}] (and (<= 3 a 10) (<= a b 10)))}

   {:id :collection-failure
    :property (for-all {:id (id "collection-failure")}
                [v (gen/vector (gen/integer 0 100) {:max-size 20})]
                (<= (reduce + 0 v) 100))
    :expect {:status :fail :discards :none :failure-kind :falsified}
    :counterexample? (fn [{:keys [v]}] (and (<= (count v) 20) (every? #(<= 0 % 100) v)
                                            (> (reduce + 0 v) 100)))}

   ;; -- Discards: compare classes, never counts or budgets ---------------------------
   {:id :partial-discard
    :property (for-all {:id (id "partial-discard")} [x (gen/integer 0 10)]
                (p/assume! (even? x))
                (even? x))
    :expect {:status :pass :discards :some}}

   {:id :total-discard
    :property (for-all {:id (id "total-discard")} [x (gen/integer 0 10)]
                (p/assume! (> x 10))
                true)
    :expect {:status :exhausted :discards :all :discard-class :assumption}}

   {:id :sparse-discard
    ;; About one input in a hundred is valid: too few for the requested 100
    ;; valid trials within either engine's attempt budget.
    :property (for-all {:id (id "sparse-discard")} [x (gen/integer 0 100)]
                (p/assume! (zero? x))
                true)
    :expect {:status :exhausted :discards :all :discard-class :assumption}}

   {:id :generator-discard
    :property (for-all {:id (id "generator-discard")}
                [x (gen/such-that #(> % 10) (gen/integer 0 10))]
                true)
    :expect {:status :exhausted :discards :all :discard-class :generator}}

   ;; -- Capabilities ---------------------------------------------------------------
   {:id :undeclared-draw
    ;; The draw is reached through a value, so for-all cannot infer it and the
    ;; runtime backstop must catch it. Fails on every trial that reaches the
    ;; draw, so an engine that turned the refusal into a verdict would report
    ;; :fail.
    :property (for-all {:id (id "undeclared-draw")} [x (gen/integer 0 10)]
                (let [y ((:draw opaque-ops) (gen/integer 0 10) "y")]
                  (< (+ x y) 0)))
    :expect {:capabilities #{:draw-during-trial}
             :with {:status :fail :discards :none :failure-kind :falsified}
             :without {:status :unsupported :discards :none
                       :unsupported {:phase :trial :capabilities #{:draw-during-trial}
                                     :operation 'draw!}}}}

   {:id :overridden-draw
    ;; An explicit :requires replaces inference, even when it leaves out a
    ;; capability the body visibly uses; the backstop then applies.
    :property (for-all {:id (id "overridden-draw") :requires #{}} [x (gen/integer 0 10)]
                (< (+ x (p/draw! (gen/integer 0 10) "y")) 0))
    :expect {:capabilities #{:draw-during-trial}
             :with {:status :fail :discards :none :failure-kind :falsified}
             :without {:status :unsupported :discards :none
                       :unsupported {:phase :trial :capabilities #{:draw-during-trial}
                                     :operation 'draw!}}}}

   {:id :inferred-draw
    ;; No :requires: for-all infers :draw-during-trial from the body, so an
    ;; incapable engine refuses at preflight without running it.
    :property (for-all {:id (id "inferred-draw")} [n (gen/integer 0 5)]
                (invoked! :inferred-draw)
                (let [v (vec (repeatedly n #(p/draw! (gen/integer 0 9) "element")))]
                  (and (= n (count v)) (every? #(<= 0 % 9) v))))
    :expect {:capabilities #{:draw-during-trial}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :inferred-trial-ops
    :property (for-all {:id (id "inferred-trial-ops")} [x (gen/integer 0 100)]
                (invoked! :inferred-trial-ops)
                (p/target! x "x")
                (p/event! (if (even? x) "even" "odd"))
                (p/observe! x "x")
                true)
    :expect {:capabilities #{:target :events :observations}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :helper-draw
    ;; The draw happens in a defhelper, which records the requirement on its
    ;; var; the property inherits it from there.
    :property (for-all {:id (id "helper-draw")} [n (gen/integer 0 5)]
                (invoked! :helper-draw)
                (let [v (draw-elements n)]
                  (and (= n (count v)) (every? #(<= 0 % 9) v))))
    :expect {:capabilities #{:draw-during-trial}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :metadata-helper-target
    ;; A plain defn that declares its requirement in var metadata by hand.
    :property (for-all {:id (id "metadata-helper-target")} [x (gen/integer 0 100)]
                (invoked! :metadata-helper-target)
                (score! x)
                true)
    :expect {:capabilities #{:target}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :declared-draw
    :property (for-all {:id (id "declared-draw") :requires #{:draw-during-trial}}
                [n (gen/integer 0 5)]
                (invoked! :declared-draw)
                (let [v (vec (repeatedly n #(p/draw! (gen/integer 0 9) "element")))]
                  (and (= n (count v)) (every? #(<= 0 % 9) v))))
    :expect {:capabilities #{:draw-during-trial}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :declared-target
    :property (for-all {:id (id "declared-target") :requires #{:target}} [x (gen/integer 0 100)]
                (invoked! :declared-target)
                (p/target! x "x")
                true)
    :expect {:capabilities #{:target}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :declared-events-and-observations
    :property (for-all {:id (id "declared-events-and-observations")
                        :requires #{:events :observations}}
                [x (gen/integer 0 100)]
                (invoked! :declared-events-and-observations)
                (p/event! (if (even? x) "even" "odd"))
                (p/observe! x "x")
                true)
    :expect {:capabilities #{:events :observations}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}
    :never-invoked-without-capabilities true}

   {:id :foreign-native-generator
    :property (for-all {:id (id "foreign-native-generator")}
                [x (gen/native :vibe.check.conformance/no-such-engine :opaque)]
                (some? x))
    :expect {:status :unsupported :discards :none
             :unsupported {:phase :compile :capabilities #{}
                           :generator [:native :vibe.check.conformance/no-such-engine
                                       :vibe.check/native]
                           :reason :foreign-native-generator}}}

   {:id :invalid-description
    :property (for-all {:id (id "invalid-description")} [x [:integer 5 1]] true)
    :expect {:status :error :discards :none}
    :error-phase :compile}

   ;; -- Trace and history checks ---------------------------------------------------
   ;; Every engine must turn a failing check into a shrinkable :thrown failure
   ;; with a stable origin, and a usage error or inconclusive check into :error.
   {:id :trace-rule-failure
    :property (for-all {:id (id "trace-rule-failure")} [n (gen/integer 0 20)]
                (trace/check! (journal n) [(trace/contiguous-sequence)])
                true)
    :expect {:status :fail :discards :none :failure-kind :thrown}
    :counterexample? (fn [{:keys [n]}] (<= 6 n 20))
    :cause (fn [cause] (= "vibe.check.trace/contiguous-sequence"
                          (get-in cause [:data :vibe.check/origin])))}

   {:id :trace-rule-assumes
    ;; assume! inside a rule is control flow, not a rule error.
    :property (for-all {:id (id "trace-rule-assumes")} [n (gen/integer 0 20)]
                (trace/check! (journal (min n 5))
                              [(trace/rule :even-only (fn [_] (p/assume! (even? n)) true))])
                true)
    :expect {:status :pass :discards :some}}

   {:id :history-not-linearizable
    :property (for-all {:id (id "history-not-linearizable")} [read (gen/integer 0 3)]
                (history/check! 0 register-step (register-history read))
                true)
    :expect {:status :fail :discards :none :failure-kind :thrown}
    :counterexample? (fn [{:keys [read]}] (and (<= 0 read 3) (not= 1 read)))
    :cause (fn [cause] (= "vibe.check.history/linearizable"
                          (get-in cause [:data :vibe.check/origin])))}

   {:id :history-linearizable
    :property (for-all {:id (id "history-linearizable")} [first-done (gen/elements [:a :b])]
                (= 2 (:final-state (history/check! 0 register-step
                                                   (concurrent-increments first-done)))))
    :expect {:status :pass :discards :none}}

   {:id :trace-usage-error
    :property (for-all {:id (id "trace-usage-error")} [n (gen/integer 0 3)]
                (trace/check! (journal n) [(trace/contiguous-sequence)] {:max-events 0}))
    :expect {:status :error :discards :none}
    :error-phase :run
    :error-reason :usage}

   {:id :history-inconclusive
    :property (for-all {:id (id "history-inconclusive")} [first-done (gen/elements [:a :b])]
                (history/check! 0 register-step (concurrent-increments first-done)
                                {:max-search-steps 0}))
    :expect {:status :error :discards :none}
    :error-phase :run
    :error-reason :inconclusive}

   ;; -- State machines -----------------------------------------------------------
   ;; vibe.check.stateful/run! needs :state-machine; the engine chooses rules
   ;; and shrinks, the core owns invariants, rejections and journals.
   {:id :state-machine-history
    :property (for-all {:id (id "state-machine-history")} [start (gen/integer 0 3)]
                (consistent-history? start (sm/history! (counter-machine start nil))))
    :expect {:capabilities #{:state-machine}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}}

   {:id :state-machine-invariant
    :property (for-all {:id (id "state-machine-invariant")} [start (gen/integer 0 1)]
                (sm/run! {:journal true} (counter-machine start 4))
                true)
    :expect {:capabilities #{:state-machine}
             :with {:status :fail :discards :none :failure-kind :thrown}
             :without :preflight-refusal}}

   {:id :state-machine-rule-error
    ;; A step that draws its argument; pushing a 7 breaks the system.
    :property (for-all {:id (id "state-machine-rule-error")} [cap (gen/integer 5 10)]
                (sm/run! {:initial-state []
                          :rules [(sm/rule :push (fn [xs]
                                                   (let [x (p/draw! (gen/integer 0 9) "x")]
                                                     (when (= 7 x) (throw (ex-info "seven" {:x x})))
                                                     (conj xs x))))
                                  (sm/rule :clear {:precondition #(>= (count %) cap)} (constantly []))]})
                true)
    :expect {:capabilities #{:state-machine :draw-during-trial}
             :with {:status :fail :discards :none :failure-kind :thrown}
             :without :preflight-refusal}}

   {:id :state-machine-rejection
    ;; assume! inside a step rejects that rule only, never the trial.
    :property (for-all {:id (id "state-machine-rejection")} [start (gen/integer 0 3)]
                (let [final (sm/run! {:initial-state start
                                      :rules [(sm/rule :inc inc)
                                              (sm/rule :odd-only (fn [n] (p/assume! (odd? n)) (dec n)))]})]
                  (<= 0 final)))
    :expect {:capabilities #{:state-machine}
             :with {:status :pass :discards :none}
             :without :preflight-refusal}}

   {:id :state-machine-usage-error
    :property (for-all {:id (id "state-machine-usage-error")} [n (gen/integer 0 3)]
                (sm/run! {:initial-state n :rules []}))
    :expect {:capabilities #{:state-machine}
             :with {:status :error :discards :none}
             :without :preflight-refusal}}])

(defn missing-capabilities
  "Capabilities the entry depends on that the engine lacks."
  [entry engine]
  (set (remove (:capabilities engine) (get-in entry [:expect :capabilities]))))

(defn expectation
  "The semantic outcome `engine` must produce for `entry`."
  [entry engine]
  (let [e (:expect entry)
        missing (missing-capabilities entry engine)]
    (cond
      (contains? e :status) e
      (empty? missing) (:with e)
      (= :preflight-refusal (:without e))
      {:status :unsupported :discards :none
       :unsupported {:phase :preflight :capabilities missing}}
      :else (:without e))))

(defn never-invoked?
  "True when the entry's body must never run on `engine`: a preflight refusal."
  [entry engine]
  (boolean (and (:never-invoked-without-capabilities entry)
                (seq (missing-capabilities entry engine)))))

(defn native-entry
  "An entry that checks an engine compiles its own native generator.
  `native` is {:generator engine-generator :valid? (fn [value] ...)}."
  [engine-id {:keys [generator valid?]}]
  {:id :own-native-generator
   :property (for-all {:id (id "own-native-generator")}
               [x (gen/native engine-id generator)]
               (valid? x))
   :expect {:status :pass :discards :none}})
