(ns vibe.check.stateful
  "Portable state machines: rules, invariants and command journals.

    (require '[vibe.check.stateful :as sm])

    (def machine
      {:initial-state {:model [] :sut (new-stack)}
       :rules [(sm/rule :push
                        (fn [{:keys [model sut] :as s}]
                          (let [x (prop/draw! (gen/integer 0 9))]
                            (push! sut x)
                            (assoc s :model (conj model x)))))
               (sm/rule :pop {:precondition #(seq (:model %))}
                        (fn [{:keys [model sut] :as s}]
                          (assert (= (peek model) (pop! sut)))
                          (assoc s :model (pop model))))]
       :invariants [(sm/invariant :size #(= (count (:model %)) (size (:sut %))))]})

    (prop/for-all {:id \"stack/model\"} []
      (sm/run! machine)
      true)

  `run!` runs inside a property body. The engine chooses which rule runs next
  and how many steps a trial takes, and shrinks failures toward fewer and
  simpler steps. It needs the :state-machine capability, which for-all infers,
  so an engine without it refuses the property at preflight. This namespace
  owns everything else, identically on every engine: validation, invariant
  checks, rule rejection, failure data, journals and command histories.

  Ported from jolt-hegel's hegel.stateful, hegel.stateful.journal and
  hegel.stateful.history, which stay as they are there. The semantics are the
  same; error keys are vibe.check's own (:vibe.check/origin and
  :vibe.check.stateful/*). Concurrent state machines and Hegel's value pools are
  not part of this namespace.

  Rules:
  - A rule's step receives the current state and returns the next one. It may
    call any trial operation the engine offers, such as prop/draw! for its
    arguments.
  - :precondition is called with the current state, possibly for rules that
    are not then chosen, so it must not have effects.
  - prop/assume! inside a step rejects that rule only: the state is kept, any
    journal entries it made are dropped, and the machine goes on. Outside a
    step (an invariant, the body around run!) it discards the trial as usual.
    The rejection is a control signal (prop/control-signal?), so code in a
    step that wraps errors can let it through.
  - Invariants run before the first rule and after every applied rule.
  - A step, precondition or invariant that throws, or an invariant that returns
    false, fails the trial with a thrown cause whose data carries ::phase,
    ::name, ::trace (the applied rule names, ending with the failing rule) and,
    when journaling, ::journal. Control signals (stop signals, discards and
    the engine's own control flow) pass through unchanged."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [vibe.check.host :as host]
            [vibe.check.internal.portable-data :as data]
            [vibe.check.internal.validation :as validation]
            [vibe.check.property :as property]))

(def default-max-steps
  "Applied rules per trial when a machine gives no :max-steps; Hegel's default."
  50)

(defn- invalid-argument [message data]
  (validation/usage-error! ::invalid-argument message data))

(defn- canonical [kind value]
  (let [value (cond
                (string? value) value
                (keyword? value) (subs (str value) 1)
                (symbol? value) (str value)
                :else nil)]
    (when (or (nil? value) (str/blank? value) (str/includes? value "\u0000"))
      (invalid-argument (str (name kind) " name must be a nonblank string, keyword, or symbol")
                        {:kind kind :name value}))
    value))

(defn rule-id
  "The canonical string used in journals, histories and engine rule
  identities. Accepts a rule name (keyword, symbol or string), qualified too."
  [rule-name]
  (canonical :rule rule-name))

;; ---------------------------------------------------------------------------
;; Declarations

(defn rule?
  "True when value was created by `rule`."
  [value]
  (= ::rule (::kind value)))

(defn invariant?
  "True when value was created by `invariant`."
  [value]
  (= ::invariant (::kind value)))

(def ^:private max-double 1.7976931348623157E308)

(defn rule
  "Declare a named rule. `step` receives the current state and returns the
  next state. opts:
    :precondition  (fn [state] boolean); a false result means the rule cannot
                   run now. Default: always.
    :weight        finite positive relative selection weight, default 1.0"
  ([name step] (rule name {} step))
  ([name opts step]
   (when-not (map? opts)
     (invalid-argument "rule options must be a map" {:name name :options opts}))
   (when-let [unknown (seq (remove #{:precondition :weight} (keys opts)))]
     (invalid-argument "unknown rule options" {:name name :options (vec unknown)}))
   (let [weight (get opts :weight 1.0)
         ;; Checked as the double the engines receive: a tiny ratio or a huge
         ;; decimal can round to 0.0 or infinity.
         native-weight (when (number? weight) (double weight))
         precondition (get opts :precondition (constantly true))]
     (when-not (and (some? native-weight) (pos? native-weight) (<= native-weight max-double))
       (invalid-argument "rule weight must be finite and positive" {:name name :weight weight}))
     (when-not (fn? precondition)
       (invalid-argument "rule precondition must be a function" {:name name :precondition precondition}))
     (when-not (fn? step)
       (invalid-argument "rule step must be a function" {:name name :step step}))
     {::kind ::rule
      :name name
      ::id (rule-id name)
      ::weight native-weight
      ::precondition precondition
      ::step step})))

(defn invariant
  "Declare a named invariant: a predicate on the state, checked before the
  first rule and after every applied rule."
  ([name pred] (invariant name {} pred))
  ([name opts pred]
   (validation/reject-unknown-keys! ::invalid-argument "invariant options" #{} opts {:name name})
   (when-not (fn? pred)
     (invalid-argument "invariant predicate must be a function" {:name name :predicate pred}))
   {::kind ::invariant :name name ::id (canonical :invariant name) ::predicate pred}))

(defn- validate-items! [kind pred items]
  (doseq [item items]
    (when-not (pred item)
      (invalid-argument (str "state machine contains a value not created by " (name kind))
                        {:kind kind :value item})))
  (let [ids (mapv ::id items)]
    (when-not (= (count ids) (count (distinct ids)))
      (invalid-argument (str "state machine has duplicate " (name kind) " names")
                        {:kind kind :names ids})))
  items)

(defn validate-machine!
  "Validate a machine map and return it with defaults filled in.

    {:initial-state  any value (required)
     :rules          non-empty collection of `rule` values
     :invariants     collection of `invariant` values (optional)
     :max-steps      most applied rules in one trial, default 50}"
  [machine]
  (when-not (map? machine)
    (invalid-argument "state machine must be a map" {:machine machine}))
  (when-let [unknown (seq (remove #{:initial-state :rules :invariants :max-steps} (keys machine)))]
    (invalid-argument "unknown state machine options" {:options (vec unknown)}))
  (when-not (contains? machine :initial-state)
    (invalid-argument "state machine requires :initial-state" {}))
  (let [rules (vec (or (:rules machine) []))
        invariants (vec (or (:invariants machine) []))
        max-steps (get machine :max-steps default-max-steps)]
    (validate-items! :rule rule? rules)
    (validate-items! :invariant invariant? invariants)
    (when (empty? rules)
      (invalid-argument "cannot run a state machine with no rules" {}))
    (validation/require-integer-range! ::invalid-argument :max-steps max-steps 1 1000000)
    (assoc machine :rules rules :invariants invariants :max-steps max-steps)))

;; ---------------------------------------------------------------------------
;; Journals

(def ^:private ^:dynamic *entry!* nil)

(defn capturing?
  "True inside a rule step whose journal entries are being collected."
  []
  (some? *entry!*))

(defn entry!
  "While journaling, record one projected command event for the running rule.
  Accepts a map with any of :input :outcome :model-before :model-after, or a
  zero-argument function returning one; the function runs only while
  journaling. The running rule supplies :rule. Elsewhere it does nothing."
  [entry]
  (when-let [append! *entry!*]
    (append! (if (fn? entry) (entry) entry)))
  nil)

(defn- invalid-journal! [reason]
  (validation/usage-error! ::invalid-journal "invalid stateful execution journal" {:reason reason}))

(def ^:private entry-keys #{:input :outcome :model-before :model-after})

(defn- append! [journal opts rule-id entry]
  (let [{:keys [events bytes truncated?]} @journal]
    (when-not truncated?
      (if (>= (count events) (:max-entries opts))
        (swap! journal assoc :truncated? true)
        (let [safe (host/try-catch-all ((:redact opts) entry) _ (invalid-journal! :redaction-failed))]
          (when-not (and (map? safe) (every? entry-keys (keys safe)))
            (invalid-journal! :invalid-entry))
          (let [raw (assoc safe :rule rule-id)
                ;; Validates the raw entry first (records, depth, size).
                text (data/encode raw data/limits (fn [_ reason] (invalid-journal! reason)))
                ;; Then keep a metadata-free copy: metadata is never
                ;; validated and could carry anything past redaction.
                event (data/canonical raw)
                size (+ bytes 1 (data/utf-8-size text))]
            (if (> size (:max-bytes opts))
              (swap! journal assoc :truncated? true)
              (reset! journal {:events (conj events event) :bytes size :truncated? false}))))))))

(def ^:private journal-option-keys #{:max-entries :max-bytes :redact})

(def ^:private default-max-entries 64)
(def ^:private most-entries 256)

(defn- journal-options
  "Validated journal options. A machine that may apply more rules than the
  default :max-entries gets one entry for each, up to the limit."
  [machine opts]
  (let [opts (merge {:max-entries (max default-max-entries
                                       (min most-entries (:max-steps machine)))
                     :max-bytes 16384 :redact identity}
                    (if (map? opts) opts {}))]
    (validation/reject-unknown-keys! ::invalid-journal "journal options" journal-option-keys opts)
    (validation/require-integer-range! ::invalid-journal :max-entries (:max-entries opts) 1 most-entries)
    (validation/require-integer-range! ::invalid-journal :max-bytes (:max-bytes opts) 2 262144)
    (when-not (fn? (:redact opts)) (invalid-journal! :invalid-redactor))
    opts))

(defn- final-check-options [opts]
  (when (and (contains? opts :final-check) (not (fn? (:final-check opts))))
    (invalid-journal! :invalid-final-check))
  (when (and (contains? opts :final-check-id) (nil? (:final-check opts)))
    (invalid-journal! :final-check-required))
  (cond-> opts
    (contains? opts :final-check-id) (update :final-check-id #(canonical :final-check %))))

(defn- run-options [machine opts]
  (validation/reject-unknown-keys! ::invalid-argument "run! options"
                                   #{:journal :final-check :final-check-id} opts)
  (let [journal (:journal opts)]
    (when-not (or (nil? journal) (boolean? journal) (map? journal))
      (invalid-journal! :invalid-journal-option))
    (cond-> (final-check-options opts)
      (or (true? journal) (map? journal)) (assoc :journal (journal-options machine journal))
      (not (or (true? journal) (map? journal))) (dissoc :journal))))

(defn- history-options [machine opts]
  (validation/reject-unknown-keys! ::invalid-journal "history! options"
                                   (into journal-option-keys #{:final-check :final-check-id}) opts)
  (assoc (final-check-options (apply dissoc opts journal-option-keys))
         :journal (journal-options machine (select-keys opts journal-option-keys))))

;; ---------------------------------------------------------------------------
;; Command histories

(defn- invalid-history! [reason]
  (validation/usage-error! ::invalid-history "invalid stateful history" {:reason reason}))

(defn- id? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))

(defn- unique-vector? [xs]
  (and (vector? xs) (= (count xs) (count (set xs)))))

(def history-format
  "The wire format of a command history: jolt-hegel's, unchanged. As with
  operation events, the format id names a wire contract, not a library."
  {:format :hegel/stateful-history :schema-version 1})

(defn validate-history!
  "Validate a version 1 command history: declarations, event membership and
  journal bounds. Returns the input; a usage error otherwise."
  [{:keys [format schema-version rules invariants events stateful-step-count max-bytes max-entries]
    :as history}]
  (when-not (map? history) (invalid-history! :map-required))
  (data/validate! history data/limits (fn [_ reason] (invalid-history! reason)))
  (when-not (and (= format :hegel/stateful-history) (= schema-version 1))
    (invalid-history! :unsupported-format))
  (when-not (= (set (keys history)) #{:format :schema-version :rules :invariants :stateful-step-count
                                      :max-entries :max-bytes :events})
    (invalid-history! :invalid-fields))
  (doseq [[k v lo hi] [[:stateful-step-count stateful-step-count 1 9223372036854775807]
                       [:max-entries max-entries 1 256] [:max-bytes max-bytes 2 262144]]]
    (validation/require-integer-range! ::invalid-history k v lo hi))
  (when-not (and (vector? rules) (seq rules)
                 (every? (fn [{:keys [id weight] :as rule}]
                           (and (map? rule) (= #{:id :weight} (set (keys rule))) (id? id)
                                (number? weight) (< 0 weight) (<= weight max-double)))
                         rules)
                 (unique-vector? (mapv :id rules)) (unique-vector? invariants) (every? id? invariants))
    (invalid-history! :invalid-declarations))
  (let [ids (set (map :id rules))]
    (when-not (and (vector? events) (<= (count events) max-entries)
                   (every? #(and (map? %) (contains? ids (:rule %))
                                 (every? (conj entry-keys :rule) (keys %)))
                           events))
      (invalid-history! :invalid-events)))
  (let [size (reduce + 2 (map #(inc (data/utf-8-size
                                     (data/encode % data/limits (fn [_ r] (invalid-history! r)))))
                              events))]
    (when (> size max-bytes) (invalid-history! :max-bytes)))
  history)

(defn upgrade-v0-history
  "Validate and return the version 1 form of an unversioned (jolt-hegel
  v0.7.0) history."
  [history]
  (when-not (and (map? history) (not (contains? history :format))
                 (not (contains? history :schema-version)))
    (invalid-history! :expected-unversioned-history))
  (validate-history! (merge history history-format)))

(defn match-scenario
  "Match an ordered scenario of {:rule ... :outcome ...} patterns against a
  history's events, allowing events in between. Returns {:matched? true
  :indexes [...]} or, on a miss, the longest matched prefix and the
  :next-pattern. With key-fn, all matched events must share one non-nil key."
  ([history scenario] (match-scenario history scenario (constantly true)))
  ([history scenario key-fn]
   (when-not (and (vector? scenario) (seq scenario)
                  (every? #(and (map? %) (seq %) (every? #{:rule :outcome} (keys %))) scenario))
     (invalid-history! :invalid-scenario))
   (let [patterns (mapv #(cond-> % (contains? % :rule) (update :rule rule-id)) scenario)]
     (loop [i 0 groups {} best []]
       (if (= (count best) (count patterns))
         {:matched? true :indexes best}
         (if (= i (count (:events history)))
           {:matched? false :indexes best :next-pattern (nth scenario (count best))}
           (let [event (nth (:events history) i)
                 k (key-fn event)
                 indexes (get groups k [])
                 pattern (nth patterns (count indexes))]
             (if (and (some? k) (not (and (sequential? k) (some nil? k)))
                      (= pattern (select-keys event (keys pattern))))
               (let [indexes (conj indexes i)]
                 (recur (inc i) (assoc groups k indexes)
                        (if (> (count indexes) (count best)) indexes best)))
               (recur (inc i) groups best)))))))))

(defn covers?
  "Does this history contain the ordered rule/outcome patterns in scenario?
  Intervening events are allowed. Each pattern names :rule, :outcome or both."
  [history scenario]
  (:matched? (match-scenario history scenario)))

(defn covers-by?
  "Match the ordered scenario within one correlation key."
  [history scenario key-fn]
  (:matched? (match-scenario history scenario key-fn)))

;; ---------------------------------------------------------------------------
;; Running

(defn- rejection [] (ex-info "rule rejected by assume!" {:type ::rule-rejected}))
(defn- rejection? [e] (= ::rule-rejected (:type (ex-data e))))

(defn- origin [phase id]
  (str "vibe.check.stateful/" (name phase) ":" id))

(defn- failure-data [ctx data]
  (cond-> (assoc data ::trace @(:trace ctx))
    (:journal ctx) (assoc ::journal (select-keys @(:journal ctx) [:events :truncated?]))))

(defn- stateful-error
  "Wrap an error from a step, precondition or invariant. An inner
  :vibe.check/origin (a trace or history check in a step) is kept."
  [ctx phase item trace e]
  (let [data (or (ex-data e) {})]
    (ex-info (or (ex-message e) (str (name phase) " " (::id item) " failed"))
             (assoc (failure-data ctx data)
                    :vibe.check/origin (or (:vibe.check/origin data) (origin phase (::id item)))
                    ::phase phase
                    ::name (:name item)
                    ::trace trace)
             e)))

(defn- guarded
  "Call (f) and wrap anything but control flow as a stateful error."
  [ctx phase item trace f]
  (host/try-catch-all
    (f)
    e
    (if (or (property/control-signal? e) (rejection? e))
      (throw e)
      (throw (stateful-error ctx phase item trace e)))))

(defn- rule-entry [ctx history? rule]
  (let [{:keys [journal trace]} ctx
        id (::id rule)
        assume-op {:assume (fn [c] (when-not c (throw (rejection))))}]
    {:name (:name rule)
     :id id
     :weight (::weight rule)
     :enabled? (fn [state]
                 (boolean (guarded ctx :rule rule (conj @trace (:name rule))
                                   #((::precondition rule) state))))
     :attempt
     (fn [state]
       (let [before (some-> journal deref)
             failing-trace (conj @trace (:name rule))
             step #(property/with-trial-ops assume-op rejection? (fn [] ((::step rule) state)))
             outcome (host/try-catch-all
                       {:applied? true
                        ;; Always rebound, so a machine nested in a step never
                        ;; records into an outer machine's journal.
                        :state (binding [*entry!* (when journal
                                                    #(append! journal (:journal-opts ctx) id %))]
                                 (guarded ctx :rule rule failing-trace step))}
                       e
                       (cond
                         (rejection? e) (do (when journal (reset! journal before))
                                            {:applied? false :state state})
                         ;; A failure keeps the failing rule's entries, as
                         ;; jolt-hegel's journal does.
                         (= :rule (::phase (ex-data e))) (throw e)
                         :else (do (when journal (reset! journal before)) (throw e))))]
         (when (:applied? outcome)
           (when (and history? (not (:truncated? @journal))
                      (not= (inc (count (:events before))) (count (:events @journal))))
             (invalid-journal! :expected-one-command-entry))
           (swap! trace conj (:name rule)))
         outcome))}))

(defn- invariant-entry [ctx inv]
  {:name (:name inv)
   :id (::id inv)
   :check (fn [state]
            (let [trace @(:trace ctx)]
              (when-not (guarded ctx :invariant inv trace #((::predicate inv) state))
                (throw (ex-info (str "stateful invariant " (::id inv) " failed")
                                (failure-data ctx
                                              {:type ::invariant-failed
                                               :vibe.check/origin (origin :invariant (::id inv))
                                               ::phase :invariant
                                               ::name (:name inv)
                                               ::trace trace}))))
              nil))})

(defn- check-final! [ctx state {:keys [final-check final-check-id]}]
  (when final-check
    (host/try-catch-all
      (final-check state)
      e
      (let [data (or (ex-data e) {})]
        (when (property/control-signal? e) (throw e))
        (throw (ex-info (or (ex-message e) "stateful final check failed")
                        (assoc (failure-data ctx data)
                               ::phase :final-check
                               :vibe.check/origin
                               (or (:vibe.check/origin data)
                                   (str "vibe.check.stateful/final-check"
                                        (when final-check-id (str "/" final-check-id)))))
                        e)))))
  state)

(defn driver-machine
  "The machine an engine's :state-machine operation receives:

    {:initial-state  the machine's initial state
     :max-steps      most applied rules in one trial
     :rules          [{:name :id :weight :enabled? :attempt}]
     :invariants     [{:name :id :check}]}

  (:enabled? rule state) is the precondition. (:attempt rule state) runs the
  rule and returns {:applied? true :state next} or, when the rule rejected
  itself, {:applied? false :state state}; the engine must then try another
  choice. (:check invariant state) throws when the invariant fails. The engine
  checks every invariant on the initial state and after every applied rule,
  and returns the final state. Failure data, journals and rejections are
  handled inside these functions, the same on every engine."
  ([machine] (driver-machine {:trace (atom [])} false machine))
  ([ctx history? machine]
   (let [{:keys [initial-state rules invariants max-steps]} (validate-machine! machine)]
     {:initial-state initial-state
      :max-steps max-steps
      :rules (mapv #(rule-entry ctx history? %) rules)
      :invariants (mapv #(invariant-entry ctx %) invariants)})))

(defn- run-machine [normalize-opts opts machine history?]
  (let [machine (validate-machine! machine)
        opts (normalize-opts machine opts)
        ctx {:trace (atom [])
             :journal (when (:journal opts) (atom {:events [] :bytes 2 :truncated? false}))
             :journal-opts (:journal opts)}
        state (property/trial-op! :state-machine 'run! (driver-machine ctx history? machine))]
    (check-final! ctx state opts)
    (if history?
      (let [{:keys [events truncated?]} @(:journal ctx)]
        (when truncated? (invalid-journal! :incomplete-journal))
        (validate-history!
         (merge history-format
                {:stateful-step-count (:max-steps machine)
                 :rules (mapv (fn [r] {:id (::id r) :weight (::weight r)}) (:rules machine))
                 :invariants (mapv ::id (:invariants machine))
                 :max-entries (get-in opts [:journal :max-entries])
                 :max-bytes (get-in opts [:journal :max-bytes])
                 :events events})))
      state)))

(defn run!
  "Run a state machine inside a property body and return its final state.
  See the namespace doc. opts:
    :journal         true, or journal options {:max-entries (default the
                     machine's :max-steps, at least 64 and at most 256)
                     :max-bytes (default 16384) :redact (fn [entry] entry)}: collect the entries rules make with
                     `entry!`, and attach them to a failure under ::journal
    :final-check     (fn [final-state]) run after the machine stops; a throw
                     fails the trial with ::phase :final-check
    :final-check-id  a name for the final check's origin"
  {:vibe.check/requires #{:state-machine}}
  ([machine] (run! {} machine))
  ([opts machine]
   (run-machine run-options opts machine false)))

(defn history!
  "Run a state machine and return its bounded, redacted command history, in
  jolt-hegel's :hegel/stateful-history format (schema version 1). Every
  applied rule must call `entry!` exactly once; a rejected rule's entries are
  dropped. A history that would exceed its bounds is a usage error, so a
  machine with :max-steps past 256, the most entries a history holds, can end
  the run as an :error. opts: the
  journal options of `run!` and :final-check, :final-check-id."
  {:vibe.check/requires #{:state-machine}}
  ([machine] (history! {} machine))
  ([opts machine]
   (run-machine history-options opts machine true)))

(defn failure-journal
  "The journal {:events [...] :truncated? bool} of a failed run's minimal
  failure, or nil when it carries none."
  [run-result]
  (get-in run-result [:failure :minimal :cause :data ::journal]))

(defn failure-trace
  "The applied rule names of a failed run's minimal failure, or nil."
  [run-result]
  (get-in run-result [:failure :minimal :cause :data ::trace]))

;; ---------------------------------------------------------------------------
;; A driver for engines that draw during trials

(def ^:private weight-resolution 1000000)

(defn- choose [draw enabled]
  (let [weights (map :weight enabled)]
    (if (apply = weights)
      (nth enabled (draw [:integer 0 (dec (count enabled))] "vibe.check.stateful/rule"))
      ;; Scale by the largest weight first: finite weights can sum past the
      ;; largest double, and the scaled ones sum to at most the rule count.
      (let [heaviest (apply max weights)
            scaled (mapv #(/ % heaviest) weights)
            total (reduce + scaled)
            point (* total (/ (draw [:integer 0 (dec weight-resolution)] "vibe.check.stateful/rule")
                              weight-resolution))]
        (loop [i 0 acc 0.0]
          (let [acc (+ acc (nth scaled i))]
            (if (or (= i (dec (count enabled))) (< point acc))
              (nth enabled i)
              (recur (inc i) acc))))))))

(defn run-with-draw
  "Run a driver machine (see `driver-machine`) by drawing the choices: first
  the number of steps, then each rule among those enabled. `draw` is the
  engine's own :draw-during-trial operation, (fn [description label] value).
  An engine that draws during trials but has no native state machine offers
  :state-machine through this. Shrinking then shortens the step count and
  moves each choice toward the first enabled rule; it cannot delete a step in
  the middle as a native state machine can. A trial stops early when no rule
  is enabled, or after four rejected attempts per step."
  [draw {:keys [initial-state max-steps rules invariants]}]
  (doseq [inv invariants] ((:check inv) initial-state))
  (let [steps (draw [:integer 0 max-steps] "vibe.check.stateful/steps")]
    (loop [state initial-state applied 0 rejected 0]
      (if (or (>= applied steps) (>= rejected (* 4 (max 1 steps))))
        state
        (let [enabled (filterv #((:enabled? %) state) rules)]
          (if (empty? enabled)
            state
            (let [{:keys [applied?] next-state :state} ((:attempt (choose draw enabled)) state)]
              (if applied?
                (do (doseq [inv invariants] ((:check inv) next-state))
                    (recur next-state (inc applied) rejected))
                (recur state applied (inc rejected))))))))))
