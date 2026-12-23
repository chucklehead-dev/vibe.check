(ns vibe.check.writ
  "Writ integration: Writ specs explored and checked by any vibe.check engine,
  and vibe.check stateful evidence projected as Writ traces.

  Ported from jolt-hegel's hegel.writ. Like it, this namespace does not
  require Writ: Writ hands over data descriptors and ephemeral plans whose
  callbacks keep Writ's own semantics, and this namespace turns them into
  ordinary vibe.check values:

  - `history->trace`, `failure->trace`: stateful histories and confirmed
    failure journals as Writ v1 paths.
  - `value-state-machine`, `type-state-machine`: Writ state graphs as
    vibe.check.stateful machines (engines with :state-machine).
  - `law-properties`: Writ laws as properties, with generators derived from
    Writ types (every engine; nothing is drawn mid-trial).
  - `law-coverage`: run-level non-vacuity evidence for a law, from a
    generation-only run on any engine.
  - `behavior-property`: one property running a real executor against
    Writ's trace checker.

  Generated evidence is never proof: every result names what it does not
  check, and Writ's own checks stay authoritative."
  (:require #?(:cljs [cljs.reader :as edn] :default [clojure.edn :as edn])
            [clojure.set :as set]
            [clojure.string :as str]
            [vibe.check :as check]
            [vibe.check.gen :as gen]
            [vibe.check.host :as host]
            [vibe.check.internal.validation :as validation]
            [vibe.check.property :as p]
            [vibe.check.stateful :as sm]))

;; ---------------------------------------------------------------------------
;; Shared helpers

(defn- usage! [type message reason data]
  (validation/usage-error! type message (assoc data :reason reason)))

(defn- edn-roundtrip? [value]
  (host/try-catch-all (= value (edn/read-string (pr-str value))) _ false))

(defn- readable-symbol? [value]
  (and (symbol? value) (edn-roundtrip? value)))

(defn- writ-simple-symbol? [value]
  (and (symbol? value) (nil? (namespace value))))

(defn- finite-number? [value]
  (and (number? value) (<= -1.7976931348623157E308 value 1.7976931348623157E308)))

(defn- operation-callable? [value]
  (and (ifn? value)
       (not (or (symbol? value) (keyword? value) (map? value) (set? value) (vector? value)))))

(defn- error-chain [e] (take-while some? (iterate ex-cause e)))

(defn- rethrow-control! [e]
  (when-let [signal (some #(when (p/control-signal? %) %) (error-chain e))]
    (throw signal)))

;; ---------------------------------------------------------------------------
;; Traces

(def ^:private reserved-meta-keys
  #{:source :kind :vibe.check/history :vibe.check/origin})

(defn- invalid-trace! [reason data]
  (usage! ::invalid-trace-projection "cannot project stateful evidence as a Writ trace" reason data))

(defn- default-step [rule]
  (let [candidate (symbol rule)]
    (when (readable-symbol? candidate) candidate)))

(defn- trace-options [opts]
  (validation/reject-unknown-keys! ::invalid-trace-projection "Writ trace projection"
                                   #{:meta :rule->step} opts)
  (let [opts (merge {:meta {} :rule->step default-step} opts)
        meta (:meta opts)]
    (validation/require-map! ::invalid-trace-projection "Writ trace metadata" meta)
    (when-not (fn? (:rule->step opts))
      (invalid-trace! :invalid-rule->step {}))
    (when-not (edn-roundtrip? meta) (invalid-trace! :invalid-meta {}))
    (when-let [reserved (seq (filter reserved-meta-keys (keys meta)))]
      (invalid-trace! :reserved-meta-keys {:keys (vec reserved)}))
    opts))

(defn- step-map [events rule->step]
  (let [rules (vec (distinct (map :rule events)))
        pairs (mapv (fn [rule]
                      (let [step (rule->step rule)]
                        (when-not (readable-symbol? step)
                          (invalid-trace! :invalid-step {:rule rule :step step}))
                        [rule step]))
                    rules)
        steps (mapv second pairs)]
    (when-not (= (count steps) (count (distinct steps)))
      (invalid-trace! :duplicate-steps {:rules rules :steps steps}))
    (into {} pairs)))

(defn- trace [events kind metadata opts]
  (let [opts (trace-options opts)
        steps (step-map events (:rule->step opts))
        result {:writ/trace 1
                :meta (merge (:meta opts) {:source :vibe.check.stateful :kind kind} metadata)
                :vars []
                ;; The whole bounded, redacted journal event is the step value:
                ;; treating :outcome or :model-after as Writ's passed value would
                ;; claim graph semantics a generic journal does not have.
                :states (mapv (fn [event] {:kind :step :step (get steps (:rule event)) :value event})
                              events)
                :loop nil}]
    (when-not (edn-roundtrip? result) (invalid-trace! :nonportable-trace {}))
    result))

(defn history->trace
  "Project a successful command history (vibe.check.stateful/history!) as a
  Writ v1 path. opts: `:meta`, more portable Writ metadata, and
  `:rule->step`, a function from rule id strings to readable, distinct
  symbols (default: the id as a symbol, when it reads back as EDN)."
  ([history] (history->trace history {}))
  ([history opts]
   (sm/validate-history! history)
   (trace (:events history) :path {:vibe.check/history (dissoc history :events)} opts)))

(defn failure->trace
  "Project the journal of a failed run's minimal failure (a run of a property
  that called vibe.check.stateful/run! with :journal) as a Writ v1
  counterexample path. A run that is not a failure, carries no journal, or
  whose journal was truncated is refused. Exception text is left out."
  ([run-result] (failure->trace run-result {}))
  ([run-result opts]
   (when-not (check/fail? run-result) (invalid-trace! :not-a-failure {:status (:status run-result)}))
   (let [journal (sm/failure-journal run-result)]
     (when-not journal (invalid-trace! :no-journal {}))
     (when (:truncated? journal) (invalid-trace! :truncated-journal {}))
     (trace (:events journal) :counterexample
            {:vibe.check/origin (get-in run-result [:failure :minimal :cause :data :vibe.check/origin])}
            opts))))

;; ---------------------------------------------------------------------------
;; Value-state graphs

(defn- invalid-value-state!
  ([reason data]
   (usage! ::invalid-value-state "cannot compile Writ value-state descriptor" reason data))
  ([reason data cause]
   (throw (ex-info "cannot compile Writ value-state descriptor"
                   (assoc data :reason reason :type ::invalid-value-state validation/usage-key true)
                   cause))))

(defn- distinct-vector! [label values]
  (when-not (and (vector? values) (seq values))
    (invalid-value-state! :invalid-domain {:domain label :value values}))
  (when-not (= (count values) (count (distinct values)))
    (invalid-value-state! :duplicate-domain-value {:domain label}))
  values)

(defn- select-value-graph [descriptor graph-id]
  (when-not (map? descriptor) (invalid-value-state! :invalid-descriptor {}))
  (when-not (= 1 (:writ/graph-descriptors descriptor))
    (invalid-value-state! :unsupported-version {:version (:writ/graph-descriptors descriptor)}))
  (when-not (symbol? (:spec descriptor)) (invalid-value-state! :invalid-spec {:spec (:spec descriptor)}))
  (when-not (symbol? (:target descriptor)) (invalid-value-state! :invalid-target {:target (:target descriptor)}))
  (when-not (vector? (:graphs descriptor)) (invalid-value-state! :invalid-graphs {}))
  (let [value-graphs (filterv #(= :value-state (:kind %)) (:graphs descriptor))
        matches (if (some? graph-id) (filterv #(= graph-id (:id %)) value-graphs) value-graphs)]
    (when-not (= 1 (count matches))
      (invalid-value-state! (if (empty? matches) :value-graph-not-found :ambiguous-value-graph)
                            {:graph graph-id :matches (mapv :id matches)}))
    (first matches)))

(defn- transition-table! [graph states events]
  (when-not (vector? (:rules graph)) (invalid-value-state! :invalid-rules {:graph (:id graph)}))
  (reduce
   (fn [table {:keys [from event to] :as rule}]
     (when-not (map? rule) (invalid-value-state! :invalid-rule {:graph (:id graph)}))
     (when-not (contains? states from) (invalid-value-state! :unknown-rule-state {:graph (:id graph) :state from}))
     (when-not (contains? events event) (invalid-value-state! :unknown-rule-event {:graph (:id graph) :event event}))
     (when-not (contains? states to) (invalid-value-state! :unknown-rule-target {:graph (:id graph) :target to}))
     (when (contains? table [from event])
       (invalid-value-state! :duplicate-transition {:graph (:id graph) :state from :event event}))
     (assoc table [from event] to))
   {} (:rules graph)))

(defn- event-rule-id [spec graph-id index]
  (str "writ/" spec "/" graph-id "/event-" index))

(defn- value-state-context [descriptor opts]
  (validation/reject-unknown-keys! ::invalid-value-state "Writ value-state adapter"
                                   #{:graph :resolve-operation} opts)
  (when-not (fn? (:resolve-operation opts)) (invalid-value-state! :invalid-resolver {}))
  (let [graph (select-value-graph descriptor (:graph opts))
        states-vector (distinct-vector! :states (:states graph))
        events-vector (distinct-vector! :events (:events graph))
        states (set states-vector)
        events (set events-vector)
        operation (:operation graph)]
    (when-not (and (symbol? (:id graph)) (not (str/blank? (str (:id graph))))
                   (not (str/includes? (str (:id graph)) "\u0000")))
      (invalid-value-state! :invalid-graph-id {:graph (:id graph)}))
    (when-not (= :keep (:default-transition graph))
      (invalid-value-state! :unsupported-default-transition
                            {:graph (:id graph) :default (:default-transition graph)}))
    (when-not (and (set? (:capabilities graph))
                   (every? (:capabilities graph) [:stepwise :exhaustive-domain]))
      (invalid-value-state! :missing-capabilities {:graph (:id graph) :capabilities (:capabilities graph)}))
    (when-not (contains? states (:start graph))
      (invalid-value-state! :invalid-start {:graph (:id graph) :start (:start graph)}))
    (when-not (and (vector? (:final graph)) (every? #(contains? states %) (:final graph)))
      (invalid-value-state! :invalid-final {:graph (:id graph)}))
    (when-not (and (map? operation) (symbol? (:name operation)) (symbol? (:target operation))
                   (= (:target descriptor) (:target operation)))
      (invalid-value-state! :invalid-operation {:graph (:id graph) :operation operation}))
    (let [transitions (transition-table! graph states events)
          mappings (mapv (fn [index event]
                           {:rule (event-rule-id (:spec descriptor) (:id graph) index) :event event})
                         (range) events-vector)
          _ (doseq [{:keys [rule]} mappings] (sm/rule-id rule))
          operation-fn (host/try-catch-all
                        ((:resolve-operation opts) operation)
                        e (invalid-value-state! :operation-resolution-failed {:graph (:id graph)} e))]
      (when-not (operation-callable? operation-fn)
        (invalid-value-state! :invalid-resolved-operation {:graph (:id graph)}))
      {:descriptor descriptor :graph graph :rule-events mappings :transitions transitions
       :operation operation :operation-fn operation-fn})))

(defn- apply-value-event [{:keys [graph transitions operation operation-fn]} rule-id event state]
  (let [listed? (contains? transitions [state event])
        expected (get transitions [state event] state)
        actual (host/try-catch-all
                (operation-fn state event)
                e (do (rethrow-control! e)
                      (sm/entry! (fn [] {:outcome :threw}))
                      (throw (ex-info "Writ value-state operation threw"
                                      {:type ::value-state-operation
                                       :vibe.check/origin "vibe.check.writ/value-state-operation"
                                       :graph (:id graph) :rule rule-id :operation (:name operation)
                                       :state state :event event}
                                      e))))]
    (if (= expected actual)
      (do (sm/entry! (fn [] {:outcome :matched})) actual)
      (do (sm/entry! (fn [] {:outcome :mismatch}))
          (throw (ex-info "Writ value-state transition mismatch"
                          {:type ::value-state-mismatch
                           :vibe.check/origin "vibe.check.writ/value-state-mismatch"
                           :graph (:id graph) :rule rule-id :operation (:name operation)
                           :state state :event event :listed? listed?
                           :expected expected :actual actual}))))))

(defn value-state-machine
  "Compile one Writ v1 value-state graph into a vibe.check.stateful machine.

  `descriptor` is the complete `writ.spec/graph-descriptors` envelope. opts:
  `:resolve-operation` (required), called once with the graph's operation map
  and returning the function to check; `:graph` selects a graph id when the
  envelope has several value-state graphs.

  Returns {:machine ... :requires #{:state-machine} :provenance ...}; pass
  :requires to the property that runs the machine. The machine has one rule
  per event and checks each listed transition and Writ's default :keep for
  the rest. It is generated-history evidence; :provenance names the claims
  it does not make. Unknown descriptor keys are ignored."
  [descriptor opts]
  (let [{:keys [graph rule-events operation] :as context} (value-state-context descriptor opts)]
    {:machine {:initial-state (:start graph)
               :rules (mapv (fn [{:keys [rule event]}]
                              (sm/rule rule #(apply-value-event context rule event %)))
                            rule-events)}
     :requires #{:state-machine}
     :provenance {:source :writ/value-state
                  :descriptor-version 1
                  :spec (:spec descriptor)
                  :target (:target descriptor)
                  :graph (:id graph)
                  :operation operation
                  :rule-events rule-events
                  :not-checked #{:all-state-event-pairs :final-reachability :path-constraints}}}))

;; ---------------------------------------------------------------------------
;; Type-state explorer plans

(defn- invalid-explorer-plan! [reason data]
  (usage! ::invalid-explorer-plan "cannot compile Writ state-graph explorer plan" reason data))

(defn- type-state-descriptor! [descriptor graph-id]
  (when-not (and (map? descriptor) (= 1 (:writ/graph-descriptors descriptor))
                 (symbol? (:spec descriptor)) (symbol? (:target descriptor))
                 (vector? (:graphs descriptor)))
    (invalid-explorer-plan! :invalid-descriptor {}))
  (let [matches (filterv #(and (= :type-state (:kind %)) (= graph-id (:id %))) (:graphs descriptor))]
    (when-not (= 1 (count matches))
      (invalid-explorer-plan! :descriptor-graph-mismatch {:graph graph-id :matches (mapv :id matches)}))
    (first matches)))

(defn- explorer-rule-contexts! [rules graph states selected-operations]
  (when-not (and (vector? rules) (seq rules)) (invalid-explorer-plan! :invalid-rules {}))
  (let [declared (select-keys (group-by #(get-in % [:operation :name]) (:rules graph)) selected-operations)
        contexts (mapv
                  (fn [{:keys [id operation from apply!] :as rule}]
                    (when-not (= #{:id :operation :from :apply!} (set (keys rule)))
                      (invalid-explorer-plan! :invalid-rule-fields {:rule id}))
                    (let [rule-id (sm/rule-id id)
                          declarations (get declared (:name operation))]
                      (when-not (and (map? operation) (seq declarations)
                                     (every? #(= operation (:operation %)) declarations))
                        (invalid-explorer-plan! :rule-operation-mismatch {:rule rule-id}))
                      (when-not (and (set? from) (seq from) (= (set (map :from declarations)) from)
                                     (every? states from))
                        (invalid-explorer-plan! :rule-state-mismatch {:rule rule-id}))
                      (when-not (fn? apply!) (invalid-explorer-plan! :invalid-rule-callback {:rule rule-id}))
                      {:rule rule-id :operation operation :from from :apply! apply!}))
                  rules)
        ids (mapv :rule contexts)
        operations (mapv (comp :name :operation) contexts)]
    (when-not (= (count ids) (count (distinct ids))) (invalid-explorer-plan! :duplicate-rule-ids {:rules ids}))
    (when-not (= (set operations) (set (keys declared)))
      (invalid-explorer-plan! :missing-rule-operations {:operations operations}))
    (when-not (= (count operations) (count (distinct operations)))
      (invalid-explorer-plan! :duplicate-rule-operations {:operations operations}))
    contexts))

(defn- checked-selection! [selection declared]
  (let [{:keys [scope operations omitted]} selection]
    (when-not (and (map? selection) (= #{:scope :operations :omitted} (set (keys selection)))
                   (contains? #{:partial :complete} scope)
                   (vector? operations) (seq operations) (every? symbol? operations)
                   (apply distinct? operations)
                   (vector? omitted) (every? symbol? omitted)
                   (or (empty? omitted) (apply distinct? omitted))
                   (empty? (set/intersection (set operations) (set omitted)))
                   (= (set declared) (set (concat operations omitted)))
                   (= scope (if (seq omitted) :partial :complete)))
      (invalid-explorer-plan! :invalid-selection {:selection selection}))
    selection))

(defn- selection-context! [plan graph]
  (let [declared (vec (distinct (map #(get-in % [:operation :name]) (:rules graph))))]
    (case (:writ/state-graph-explorer-plan plan)
      1 {:operations declared :omitted [] :scope :complete}
      (2 3) (checked-selection! (:selection plan) declared))))

;; The most steps a vibe.check.stateful machine accepts: a deeper Writ plan
;; is refused here rather than when its machine first runs.
(def ^:private max-steps-limit 1000000)

(defn- explorer-context! [plan]
  (when-not (map? plan) (invalid-explorer-plan! :invalid-plan {}))
  (let [version (:writ/state-graph-explorer-plan plan)]
    (when-not (contains? #{1 2 3} version) (invalid-explorer-plan! :unsupported-version {:version version}))
    (when-not (= (cond-> #{:writ/state-graph-explorer-plan :descriptor :graph :initial :max-steps :states :rules}
                   (contains? #{2 3} version) (conj :selection))
                 (set (keys plan)))
      (invalid-explorer-plan! :invalid-plan-fields {})))
  (when-not (symbol? (:graph plan)) (invalid-explorer-plan! :invalid-graph {:graph (:graph plan)}))
  (when-not (and (set? (:states plan)) (seq (:states plan))) (invalid-explorer-plan! :invalid-states {}))
  (when-not (and (integer? (:max-steps plan)) (<= 1 (:max-steps plan) max-steps-limit))
    (invalid-explorer-plan! :invalid-max-steps {:max-steps (:max-steps plan)}))
  (let [graph (type-state-descriptor! (:descriptor plan) (:graph plan))
        states (:states plan)
        initial (:initial plan)
        selection (selection-context! plan graph)]
    (when-not (= states (set (map :id (:states graph))))
      (invalid-explorer-plan! :descriptor-states-mismatch {}))
    (when-not (and (map? initial) (= #{:state :value} (set (keys initial)))
                   (contains? states (:state initial)) (= (:state initial) (first (:start graph))))
      (invalid-explorer-plan! :invalid-initial {:initial initial}))
    (when-not (= (:max-steps plan) (get-in graph [:testing :depth]))
      (invalid-explorer-plan! :max-steps-mismatch {:max-steps (:max-steps plan)}))
    {:graph graph
     :selection selection
     :rules (explorer-rule-contexts! (:rules plan) graph states (:operations selection))}))

(defn- type-state-callback-error [e]
  (rethrow-control! e)
  (let [data (ex-data e)]
    (cond
      (:writ/usage-error? data)
      (throw (ex-info "Writ explorer callback rejected its invocation"
                      (assoc (select-keys data [:reason :rule :state])
                             :type ::explorer-callback-usage validation/usage-key true)
                      e))
      (= :invalid-landing (:writ/error data))
      (do (sm/entry! (fn [] {:outcome :mismatch}))
          (throw (ex-info "Writ type-state transition mismatch"
                          (merge {:type ::type-state-mismatch
                                  :vibe.check/origin "vibe.check.writ/type-state-mismatch"}
                                 (select-keys data [:reason :rule :from :allowed :matching-states :actual]))
                          e)))
      (= :target-threw (:writ/error data))
      (do (sm/entry! (fn [] {:outcome :threw}))
          (throw (ex-info "Writ type-state operation threw"
                          (merge {:type ::type-state-operation
                                  :vibe.check/origin "vibe.check.writ/type-state-operation"}
                                 (select-keys data [:rule :from]))
                          e)))
      :else
      (throw (ex-info "Writ explorer callback failed"
                      {:type ::explorer-callback-failed validation/usage-key true}
                      e)))))

(defn- argument-generators! [version rules opts]
  (when-not (map? opts) (invalid-explorer-plan! :invalid-options {:options opts}))
  (validation/reject-unknown-keys! ::invalid-explorer-plan "Writ type-state adapter" #{:argument-generators} opts)
  (let [supplied (get opts :argument-generators {})]
    (when-not (map? supplied)
      (invalid-explorer-plan! :invalid-argument-generators {:argument-generators supplied}))
    (if (not= 3 version)
      (do (when (seq supplied)
            (invalid-explorer-plan! :unsupported-argument-generators
                                    {:plan-version version :operations (vec (sort-by str (keys supplied)))}))
          {})
      (let [required (into {}
                           (keep (fn [{:keys [operation]}]
                                   (let [arguments (:arguments operation)]
                                     (when-not (and (vector? arguments)
                                                    (every? #(and (map? %) (= :generated (:kind %))) arguments))
                                       (invalid-explorer-plan! :invalid-generated-arguments
                                                               {:operation (:name operation) :arguments arguments}))
                                     (when (seq arguments) [(:name operation) (count arguments)]))))
                           rules)
            missing (vec (sort-by str (set/difference (set (keys required)) (set (keys supplied)))))
            unknown (vec (sort-by str (set/difference (set (keys supplied)) (set (keys required)))))]
        (when (seq missing) (invalid-explorer-plan! :missing-argument-generators {:operations missing}))
        (when (seq unknown) (invalid-explorer-plan! :unknown-argument-generators {:operations unknown}))
        (doseq [[operation expected] required
                :let [gens (get supplied operation)]]
          (when-not (and (vector? gens) (= expected (count gens)))
            (invalid-explorer-plan! :argument-generator-count
                                    {:operation operation :expected expected
                                     :actual (when (vector? gens) (count gens))}))
          (when-not (every? gen/generator? gens)
            (invalid-explorer-plan! :invalid-argument-generator {:operation operation})))
        supplied))))

(defn- apply-type-state-rule [states version gens {:keys [apply! operation]} current]
  (let [generated? (and (= 3 version) (seq (:arguments operation)))
        arguments (when generated? (mapv #(p/draw! % "argument") gens))
        next-state (host/try-catch-all
                    (if generated? (apply! current arguments) (apply! current))
                    e (type-state-callback-error e))]
    (when-not (and (map? next-state) (= #{:state :value} (set (keys next-state)))
                   (contains? states (:state next-state)))
      (invalid-explorer-plan! :invalid-callback-result {}))
    (sm/entry! (fn [] {:outcome :applied}))
    next-state))

(defn type-state-machine
  "Compile a Writ state-graph explorer plan (versions 1 to 3, from Writ's
  `state-graph-explorer-plan`) into a vibe.check.stateful machine whose
  :max-steps is Writ's depth. Writ's callbacks keep its refinement and edge
  semantics. Version 3 plans draw `:argument-generators`, vibe.check
  generator descriptions keyed by operation symbol, for operations with
  generated arguments; such a machine also needs :draw-during-trial.
  Journals record outcomes only, never arguments or state values.

  Returns {:machine ... :requires ... :provenance ...}. :requires names the
  capabilities running the machine needs (:state-machine, and
  :draw-during-trial when arguments are drawn); the draws happen inside
  Writ's callbacks, where for-all cannot see them, so pass it to the
  property."
  ([plan] (type-state-machine plan {}))
  ([plan opts]
   (let [{:keys [graph rules selection]} (explorer-context! plan)
         version (:writ/state-graph-explorer-plan plan)
         argument-generators (argument-generators! version rules opts)
         states (:states plan)]
     {:machine {:initial-state (:initial plan)
                :max-steps (:max-steps plan)
                :rules (mapv (fn [{:keys [rule from operation] :as context}]
                               (let [gens (get argument-generators (:name operation) [])]
                                 (sm/rule rule {:precondition #(contains? from (:state %))}
                                          #(apply-type-state-rule states version gens context %))))
                             rules)}
      :requires (if (seq argument-generators) #{:state-machine :draw-during-trial} #{:state-machine})
      :provenance (cond-> {:source :writ/type-state
                           :plan-version version
                           :descriptor-version 1
                           :spec (get-in plan [:descriptor :spec])
                           :target (get-in plan [:descriptor :target])
                           :graph (:id graph)
                           :selection selection
                           :rules (mapv #(select-keys % [:rule :operation :from]) rules)
                           :not-checked (cond-> #{:all-paths :final-reachability :writ-proof-obligations}
                                          (= :partial (:scope selection)) (conj :omitted-operations))}
                    (= 3 version)
                    (assoc :argument-generators
                           {:source :caller
                            :operations (into (sorted-map)
                                              (map (fn [[op gens]] [op (count gens)]))
                                              argument-generators)}))})))

;; ---------------------------------------------------------------------------
;; Writ types as generator descriptions

(defn- invalid-law-plan! [reason data]
  (usage! ::invalid-law-plan "cannot compile Writ law execution plan" reason data))

(def ^:private int-min #?(:cljs (- (dec (Math/pow 2 53))) :default -9223372036854775808))
(def ^:private int-max #?(:cljs (dec (Math/pow 2 53)) :default 9223372036854775807))

(def ^:private identifier-characters
  "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_")

(defn- builtin-type [type]
  (case type
    Int {:generator (gen/integer int-min int-max)
         :domain {:kind :signed-integer :min int-min :max int-max}}
    Nat {:generator (gen/integer 0 int-max)
         :domain {:kind :natural-integer :min 0 :max int-max}}
    Bool {:generator gen/boolean :domain {:kind :boolean}}
    String {:generator (gen/string {:max-size 100}) :domain {:kind :string :max-size 100}}
    ;; One UTF-16 unit on every host: a Character on the JVM, a one-character
    ;; string on JavaScript.
    Char {:generator (gen/fmap first (gen/string {:min-size 1 :max-size 1 :max-codepoint 0xFFFF}))
          :domain {:kind :utf16-character}}
    Keyword {:generator (gen/fmap #(keyword (apply str %))
                                  (gen/vector (gen/elements (mapv str identifier-characters))
                                              {:min-size 1 :max-size 20}))
             :domain {:kind :keyword :min-size 1 :max-size 20 :alphabet :portable-identifier}}
    Unit {:generator (gen/just nil) :domain {:kind :unit}}
    nil))

(declare shape-generator)

(defn- applied-type [type]
  (if (and (seq? type) (seq type)) [(first type) (vec (rest type))] [type []]))

(defn- substitute-type [type substitution]
  (cond
    (symbol? type) (get substitution type type)
    (seq? type) (apply list (map #(substitute-type % substitution) type))
    :else type))

(defn- instantiated-type [type arguments]
  (if (seq arguments) (apply list type arguments) type))

(defn- constructor-part [types declared-type arguments stack substitution self {:keys [tag fields]}]
  (let [self-type (instantiated-type declared-type arguments)
        parts (mapv (fn [field]
                      (let [field (substitute-type field substitution)]
                        (if (= self-type field)
                          (when self {:generator self :domain {:kind :recursive-reference :type self-type}})
                          (shape-generator types field (conj stack declared-type)))))
                    fields)]
    (when (every? some? parts)
      {:generator (if (seq parts)
                    (gen/fmap (fn [values] (into [tag] values)) (apply gen/tuple (mapv :generator parts)))
                    (gen/just [tag]))
       :domain {:tag tag :fields (mapv :domain parts)}})))

(defn- choice [parts]
  (if (= 1 (count parts)) (:generator (first parts)) (gen/one-of (mapv :generator parts))))

(defn- data-type-generator [types type arguments stack]
  (when-let [{:keys [kind parameters constructors]} (get types type)]
    (when (and (= :data kind) (= (count parameters) (count arguments))
               ;; Guard by declaration name, not instantiation, so a
               ;; parameter-changing recursion cannot evade the cycle check.
               ;; Direct same-instantiation self references are compiled here.
               (not (contains? stack type)))
      (let [substitution (zipmap parameters arguments)
            self-type (instantiated-type type arguments)
            recursive? (fn [{:keys [fields]}]
                         (some #(= self-type (substitute-type % substitution)) fields))
            leaves (filterv (complement recursive?) constructors)
            branches (filterv recursive? constructors)
            part (fn [self c] (constructor-part types type arguments stack substitution self c))
            leaf-parts (mapv #(part nil %) leaves)
            branch-parts (mapv #(part (gen/just ::recursive-reference) %) branches)]
        (when (and (seq leaf-parts) (every? some? leaf-parts) (every? some? branch-parts))
          {:generator (if (seq branches)
                        (gen/recursive (choice leaf-parts)
                                       (fn [child] (choice (mapv #(part child %) branches))))
                        (choice leaf-parts))
           :domain {:kind :writ-data :type self-type :recursive? (boolean (seq branches))
                    :constructors (mapv :domain (concat leaf-parts branch-parts))}})))))

(defn- refinement-type-generator [types type arguments stack]
  (when (and (empty? arguments) (not (contains? stack type)))
    (let [{:keys [kind base generate]} (get types type)]
      (when (= :refinement kind)
        (case (:kind generate)
          :range {:generator (gen/double {:min (:min generate) :max (:max generate)})
                  :domain {:kind :writ-refinement :type type :base base :generate generate}}
          :base (when-let [part (shape-generator types base (conj stack type))]
                  {:generator (:generator part)
                   :domain {:kind :writ-refinement :type type :base base :generate generate
                            :base-domain (:domain part)}})
          nil)))))

(def ^:private collection-max-size 20)

(defn- collection-form [kind arguments part sized]
  (case kind
    Opt (some-> (part (first arguments))
                (update :generator gen/optional)
                (assoc-in [:domain :optional?] true))
    Tuple (let [parts (mapv part arguments)]
            (when (every? some? parts)
              {:generator (apply gen/tuple (mapv :generator parts))
               :domain {:kind :tuple :items (mapv :domain parts)}}))
    Or (let [parts (mapv part arguments)]
         (when (and (seq parts) (every? some? parts))
           {:generator (gen/one-of (mapv :generator parts))
            :domain {:kind :union :alternatives (mapv :domain parts)}}))
    Vec (when-let [item (part (first arguments))]
          {:generator (gen/vector (:generator item) sized)
           :domain {:kind :vector :max-size collection-max-size :item (:domain item)}})
    List (when-let [item (part (first arguments))]
           {:generator (gen/fmap #(apply list %) (gen/vector (:generator item) sized))
            :domain {:kind :list :max-size collection-max-size :item (:domain item)}})
    Set (when-let [item (part (first arguments))]
          {:generator (gen/set (:generator item) sized)
           :domain {:kind :set :max-size collection-max-size :item (:domain item)}})
    Map (let [[k v] (map part arguments)]
          (when (and k v)
            {:generator (gen/map-of (:generator k) (:generator v) sized)
             :domain {:kind :map :max-size collection-max-size :key (:domain k) :value (:domain v)}}))
    nil))

(def ^:private collection-arity
  "Argument counts of the fixed-arity forms; Tuple and Or take any number."
  {'Opt 1 'Vec 1 'List 1 'Set 1 'Map 2})

(defn- collection-generator
  "A malformed form (a fixed-arity form with the wrong number of arguments)
  derives nothing, like any other unsupported shape."
  [types [kind & arguments] stack]
  (let [arity (get collection-arity kind)]
    (when-not (and arity (not= arity (count arguments)))
      (collection-form kind arguments #(shape-generator types % stack)
                       {:max-size collection-max-size}))))

(defn- fixed-map-generator [types shape stack]
  (let [parts (into {} (map (fn [[k s]] [k (shape-generator types s stack)])) shape)]
    (when (every? some? (vals parts))
      {:generator (gen/hash-map (update-vals parts :generator))
       :domain {:kind :fixed-map :fields (update-vals parts :domain)}})))

(defn- shape-generator
  "{:generator description :domain callback-free description}, or nil when
  the shape is outside what can be derived."
  [types shape stack]
  (or (builtin-type shape)
      (when (or (keyword? shape) (number? shape) (string? shape) (boolean? shape) (char? shape) (nil? shape))
        {:generator (gen/just shape) :domain {:kind :literal :value shape}})
      (when (map? shape) (fixed-map-generator types shape stack))
      (when (seq? shape) (collection-generator types shape stack))
      (let [[name arguments] (applied-type shape)]
        (when (writ-simple-symbol? name)
          (or (refinement-type-generator types name arguments stack)
              (data-type-generator types name arguments stack))))))

;; ---------------------------------------------------------------------------
;; Law execution plans

(defn- validate-data-type! [type {:keys [kind parameters constructors] :as descriptor}]
  (when-not (and (= #{:kind :parameters :constructors} (set (keys descriptor)))
                 (= :data kind) (vector? parameters) (every? writ-simple-symbol? parameters)
                 (= (count parameters) (count (distinct parameters))) (vector? constructors))
    (invalid-law-plan! :invalid-type-descriptor {:declared-type type}))
  (doseq [{:keys [tag fields] :as constructor} constructors]
    (when-not (and (map? constructor) (= #{:tag :fields} (set (keys constructor)))
                   (keyword? tag) (nil? (namespace tag)) (vector? fields))
      (invalid-law-plan! :invalid-constructor-descriptor {:declared-type type})))
  (when-not (= (count constructors) (count (distinct (map :tag constructors))))
    (invalid-law-plan! :duplicate-constructor-tags {:declared-type type})))

(defn- validate-refinement-type! [type {:keys [kind base generate] :as descriptor}]
  (when-not (and (= #{:kind :base :generate} (set (keys descriptor)))
                 (= :refinement kind)
                 (map? generate)
                 (case (:kind generate)
                   :range (and (= 'Double base) (= #{:kind :min :max} (set (keys generate)))
                               (finite-number? (:min generate)) (finite-number? (:max generate))
                               (<= (:min generate) (:max generate)))
                   :base (= #{:kind} (set (keys generate)))
                   false))
    (invalid-law-plan! :invalid-refinement-descriptor {:declared-type type})))

(defn- validate-law-types! [version types]
  (when-not (map? types) (invalid-law-plan! :invalid-types {}))
  (doseq [[type descriptor] types]
    (when-not (and (writ-simple-symbol? type) (map? descriptor))
      (invalid-law-plan! :invalid-type-descriptor {:declared-type type}))
    (case (:kind descriptor)
      :data (validate-data-type! type descriptor)
      :refinement (if (= 3 version)
                    (validate-refinement-type! type descriptor)
                    (invalid-law-plan! :invalid-type-descriptor {:declared-type type}))
      (invalid-law-plan! :invalid-type-descriptor {:declared-type type})))
  types)

(defn- law-plan-context! [plan]
  (when-not (map? plan) (invalid-law-plan! :invalid-plan {}))
  (let [version (:writ/law-execution-plan plan)
        fields (case version
                 1 #{:writ/law-execution-plan :spec :target :laws}
                 (2 3) #{:writ/law-execution-plan :spec :target :types :laws}
                 (invalid-law-plan! :unsupported-version {:version version}))]
    (when-not (= fields (set (keys plan))) (invalid-law-plan! :invalid-plan-fields {:version version}))
    (when-not (symbol? (:spec plan)) (invalid-law-plan! :invalid-spec {:spec (:spec plan)}))
    (when-not (symbol? (:target plan)) (invalid-law-plan! :invalid-target {:target (:target plan)}))
    (when-not (and (vector? (:laws plan)) (seq (:laws plan))) (invalid-law-plan! :invalid-laws {}))
    (let [laws (mapv
                (fn [{:keys [id bindings logic evaluate!] :as law}]
                  (when-not (= (cond-> #{:id :bindings :evaluate!} (not= 1 version) (conj :logic))
                               (set (keys law)))
                    (invalid-law-plan! :invalid-law-fields {:law id}))
                  (when-not (symbol? id) (invalid-law-plan! :invalid-law-id {:law id}))
                  (when-not (and (vector? bindings) (seq bindings)
                                 (every? #(and (map? %) (= #{:name :type} (set (keys %))) (symbol? (:name %)))
                                         bindings))
                    (invalid-law-plan! :invalid-bindings {:law id}))
                  (when-not (= (count bindings) (count (distinct (map :name bindings))))
                    (invalid-law-plan! :duplicate-bindings {:law id}))
                  (when-not (fn? evaluate!) (invalid-law-plan! :invalid-evaluator {:law id}))
                  (when (and (not= 1 version)
                             (not (and (map? logic) (= #{:kind} (set (keys logic)))
                                       (contains? #{:implication :unconditional} (:kind logic)))))
                    (invalid-law-plan! :invalid-law-logic {:law id}))
                  law)
                (:laws plan))
          ids (mapv :id laws)]
      (when-not (= (count ids) (count (distinct ids))) (invalid-law-plan! :duplicate-law-ids {:laws ids}))
      (when (not= 1 version) (validate-law-types! version (:types plan)))
      {:version version :laws laws :types (:types plan)})))

(defn- declared-writ-type? [types type]
  (contains? types (first (applied-type type))))

(defn- unsupported-data-limitation [types binding-types]
  (if (some (fn [type]
              (let [[n _] (applied-type type)]
                (and (= :data (get-in types [n :kind])) (empty? (get-in types [n :constructors])))))
            binding-types)
    :uninhabited-data
    :recursive-record-or-unsupported-type-form))

(defn- derived-law-input [types law binding-generators]
  (let [mixed? (seq binding-generators)
        parts (mapv (fn [{:keys [name type]}]
                      (if-let [g (get binding-generators name)]
                        {:generator g :overridden? true}
                        (or (shape-generator types type #{})
                            (when mixed?
                              (invalid-law-plan! :missing-binding-generator
                                                 {:law (:id law) :binding name :declared-type type
                                                  :limitation (when (declared-writ-type? types type)
                                                                (unsupported-data-limitation types [type]))
                                                  :remedy :supply-binding-generator})))))
                    (:bindings law))]
    (when (every? some? parts)
      {:generator (apply gen/tuple (mapv :generator parts))
       :domains (mapv (fn [{:keys [domain overridden?]}]
                        (cond (not mixed?) domain
                              overridden? {:source :caller}
                              :else (assoc domain :source :derived)))
                      parts)
       :source (cond (empty? binding-generators) :derived
                     (= (count binding-generators) (count (:bindings law))) :caller-bindings
                     :else :mixed)})))

(defn- checked-law-map! [laws supplied reason unknown-reason]
  (when-not (map? supplied) (invalid-law-plan! reason {}))
  (let [unknown (vec (sort-by str (set/difference (set (keys supplied)) (set (map :id laws)))))]
    (when (seq unknown) (invalid-law-plan! unknown-reason {:laws unknown})))
  supplied)

(defn- checked-binding-generators! [laws supplied]
  (checked-law-map! laws supplied :invalid-binding-generators :unknown-binding-generator-laws)
  (let [by-id (into {} (map (juxt :id identity)) laws)]
    (doseq [[law gens] supplied]
      (when-not (map? gens) (invalid-law-plan! :invalid-law-binding-generators {:law law}))
      (when (empty? gens) (invalid-law-plan! :empty-law-binding-generators {:law law}))
      (let [unknown (vec (sort-by str (set/difference (set (keys gens))
                                                      (set (map :name (:bindings (get by-id law)))))))]
        (when (seq unknown) (invalid-law-plan! :unknown-binding-generators {:law law :bindings unknown})))
      (doseq [[binding g] gens]
        (when-not (gen/generator? g) (invalid-law-plan! :invalid-binding-generator {:law law :binding binding})))))
  supplied)

(defn- compiled-law-input [types law whole binding-generators]
  (or (when whole {:generator whole :source :caller})
      (derived-law-input types law binding-generators)
      (let [binding-types (mapv :type (:bindings law))]
        (if (some #(declared-writ-type? types %) binding-types)
          (invalid-law-plan! :unsupported-automatic-generator
                             {:law (:id law) :types binding-types
                              :limitation (unsupported-data-limitation types binding-types)
                              :remedy :supply-input-generator})
          (invalid-law-plan! :missing-input-generator {:law (:id law) :types binding-types})))))

(defn- law-inputs! [types laws opts]
  (when-not (map? opts) (invalid-law-plan! :invalid-options {:options opts}))
  (validation/reject-unknown-keys! ::invalid-law-plan "Writ law adapter"
                                   #{:input-generators :binding-generators} opts)
  (let [whole (checked-law-map! laws (get opts :input-generators {})
                                :invalid-input-generators :unknown-input-generators)
        bindings (checked-binding-generators! laws (get opts :binding-generators {}))
        conflicts (vec (sort-by str (set/intersection (set (keys whole)) (set (keys bindings)))))]
    (when (seq conflicts) (invalid-law-plan! :conflicting-input-generators {:laws conflicts}))
    (doseq [[law g] whole]
      (when-not (gen/generator? g) (invalid-law-plan! :invalid-input-generator {:law law})))
    (into {} (map (fn [law] [(:id law) (compiled-law-input types law (get whole (:id law))
                                                           (get bindings (:id law) {}))]))
          laws)))

(defn- checked-verdict! [id logic verdict]
  (let [{:keys [result path]} verdict]
    (when-not (contains? #{:pass :discard :fail} result)
      (invalid-law-plan! :invalid-evaluator-result {:law id}))
    (when logic
      (let [expected (case [(:kind logic) result]
                       [:implication :discard] :hypothesis-false
                       ([:implication :pass] [:implication :fail]) :hypothesis-true
                       ([:unconditional :pass] [:unconditional :fail]) :unconditional
                       nil)]
        (when-not (= expected path)
          (invalid-law-plan! :invalid-evaluator-path
                             {:law id :logic (:kind logic) :result result :path path}))))
    verdict))

(defn- evaluate-law [{:keys [id bindings logic evaluate!]} values]
  (when-not (and (vector? values) (= (count bindings) (count values)))
    (invalid-law-plan! :invalid-generated-bindings {:law id :expected (count bindings)}))
  (checked-verdict! id logic (evaluate! values)))

(defn- law-origin [spec id] (str "vibe.check.writ/law-failed/" spec "/" id))

(defn- law-property [spec {:keys [id bindings] :as law} generator]
  (p/property
   {:id (str "writ/law/" spec "/" id) :bindings [[:input generator]]}
   (fn [{:keys [input]}]
     (let [verdict (evaluate-law law input)]
       (case (:result verdict)
         :pass true
         :discard (p/assume! false)
         :fail (throw (ex-info "Writ law failed"
                               {:type ::law-failed
                                :vibe.check/origin (law-origin spec id)
                                :writ/law id
                                :input (zipmap (map :name bindings) input)
                                :detail (:detail verdict)})))))))

(defn law-properties
  "Compile a Writ law execution plan (versions 1 to 3) into one property per
  law, for any engine: each law's bindings are one generated vector, so
  nothing is drawn mid-trial.

  Binding generators are derived from Writ types: Int, Nat, Bool, String,
  Char, Keyword and Unit, literals, Opt, Tuple, Or, Vec, List, Set, Map,
  fixed maps, v2 data descriptors (constructor fields, instantiated
  parameters, direct same-instantiation recursion) and v3 refinements (finite
  Double ranges, and :base for a literal-true predicate). opts:
  `:input-generators` {law description} replaces a law's whole binding
  vector, for correlated values; `:binding-generators` {law {binding
  description}} replaces some bindings while the rest are derived. The two
  cannot name the same law. Writ's evaluator stays authoritative for type
  conformance, implication and the verdict: :discard discards the trial and
  :fail fails it with `:vibe.check/origin \"vibe.check.writ/law-failed/<spec>/<law>\"`.

  Returns {:properties [{:law :logic :property} ...] :provenance ...}; pass
  a `:properties` entry to `law-coverage` for non-vacuity evidence. A
  generated pass is evidence, never a Writ proof."
  [plan opts]
  (let [{:keys [version laws types]} (law-plan-context! plan)
        inputs (law-inputs! types laws opts)]
    {:properties (mapv (fn [law]
                         {:law (:id law)
                          :logic (:logic law)
                          :property (law-property (:spec plan) law (get-in inputs [(:id law) :generator]))
                          ::law law
                          ::generator (get-in inputs [(:id law) :generator])})
                       laws)
     :provenance {:source :writ/law
                  :plan-version version
                  :spec (:spec plan)
                  :target (:target plan)
                  :laws (mapv (fn [{:keys [id bindings]}]
                                {:id id :bindings (mapv #(select-keys % [:name :type]) bindings)})
                              laws)
                  :input-generators {:shape :binding-vector
                                     :laws (into (sorted-map)
                                                 (map (fn [[law {:keys [source domains]}]]
                                                        [law (cond-> {:source source} domains (assoc :domains domains))]))
                                                 inputs)}
                  :not-checked #{:proof :writ-generator-equivalence :adequacy :termination-obligations}}}))

;; ---------------------------------------------------------------------------
;; Law coverage

(def ^:private law-coverage-keys
  #{:min-hypothesis-true :min-hypothesis-false :min-conclusion-checks :max-discard-ratio})

(defn- checked-law-coverage! [requirements]
  (when-not (and (map? requirements) (seq requirements)) (invalid-law-plan! :invalid-law-coverage {}))
  (when-let [unknown (seq (remove law-coverage-keys (keys requirements)))]
    (invalid-law-plan! :unknown-law-coverage {:options (vec (sort-by str unknown))}))
  (doseq [k [:min-hypothesis-true :min-hypothesis-false :min-conclusion-checks]
          :when (contains? requirements k)]
    (validation/require-integer-range! ::invalid-law-plan k (get requirements k) 1 int-max))
  (when (contains? requirements :max-discard-ratio)
    (let [ratio (:max-discard-ratio requirements)]
      (when-not (and (number? ratio) (<= 0 ratio 1))
        (invalid-law-plan! :invalid-discard-ratio {}))))
  requirements)

(defn law-coverage
  "Run-level non-vacuity evidence for one compiled law (an entry of
  `law-properties`' :properties), from a generation-only run on any engine.

  `run-opts` are vibe.check/check options (:engine, :trials, :seed, ...).
  The run uses a coverage property that never fails or discards: it records
  Writ's semantic path for every generated input, so neither shrinking nor
  replay can inflate the counts, and a conclusion failure is counted, not
  shrunk. Every recorded evaluation must be one of the run's passed trials.
  `requirements` may set positive :min-hypothesis-true,
  :min-hypothesis-false or :min-conclusion-checks counts and a
  :max-discard-ratio from 0 to 1; an unconditional law accepts only
  :min-conclusion-checks. Needs a law from a version 2 or 3 plan.

  Returns {:law :logic :scope :generation-only :counts :requirements :checks
  :passed? :run}. A coverage failure is a verdict on the evidence, never a
  counterexample."
  [{law-id :law logic :logic law ::law generator ::generator} run-opts requirements]
  (checked-law-coverage! requirements)
  (when-not (and (map? law) (map? logic) (contains? #{:implication :unconditional} (:kind logic)))
    (invalid-law-plan! :law-coverage-requires-v2 {:law law-id}))
  (let [inapplicable (when (= :unconditional (:kind logic))
                       (filterv #(contains? requirements %)
                                [:max-discard-ratio :min-hypothesis-false :min-hypothesis-true]))]
    (when (seq inapplicable)
      (invalid-law-plan! :inapplicable-law-coverage {:law law-id :logic :unconditional :options inapplicable})))
  (let [paths (atom [])
        prop (p/property {:id (str "writ/law-coverage/" law-id) :bindings [[:input generator]]}
                         (fn [{:keys [input]}]
                           (let [{:keys [result path]} (evaluate-law law input)]
                             (swap! paths conj [path result])
                             true)))
        run (check/check run-opts prop)]
    (when-not (check/pass? run)
      (invalid-law-plan! :law-coverage-run-failed {:law law-id :status (:status run)
                                                   :error (:error run)}))
    (when-not (= (count @paths) (get-in run [:counts :passed]))
      (invalid-law-plan! :invalid-law-coverage-evidence
                         {:law law-id :evaluations (count @paths) :passed (get-in run [:counts :passed])}))
    (let [freq (frequencies @paths)
          n (fn [path & results] (reduce + 0 (map #(get freq [path %] 0) results)))
          implication? (= :implication (:kind logic))
          hypothesis-true (n :hypothesis-true :pass :fail)
          hypothesis-false (n :hypothesis-false :discard)
          conclusion-checks (if implication? hypothesis-true (n :unconditional :pass :fail))
          total (+ hypothesis-true hypothesis-false)
          counts {:hypothesis-true hypothesis-true
                  :hypothesis-false hypothesis-false
                  :conclusion-checks conclusion-checks
                  :conclusion-passed (if implication? (n :hypothesis-true :pass) (n :unconditional :pass))
                  :conclusion-failed (if implication? (n :hypothesis-true :fail) (n :unconditional :fail))
                  :discard-ratio (when (and implication? (pos? total)) (/ (double hypothesis-false) total))}
          checks (mapv (fn [[k expected]]
                         (let [[actual-key ok?] (case k
                                                  :min-hypothesis-true [:hypothesis-true >=]
                                                  :min-hypothesis-false [:hypothesis-false >=]
                                                  :min-conclusion-checks [:conclusion-checks >=]
                                                  :max-discard-ratio [:discard-ratio <=])
                               observed (get counts actual-key)]
                           {:requirement k :expected expected :actual observed
                            :passed? (boolean (and (some? observed) (ok? observed expected)))}))
                       (sort-by key requirements))]
      {:law law-id
       :logic (:kind logic)
       :scope :generation-only
       :counts counts
       :requirements requirements
       :checks checks
       :passed? (every? :passed? checks)
       :run (select-keys run [:status :counts :engine])})))

;; ---------------------------------------------------------------------------
;; Behaviour execution plans

(defn- invalid-behaviour-plan! [reason data]
  (usage! ::invalid-behaviour-plan "cannot compile Writ behaviour execution plan" reason data))

(defn- behaviour-plan! [plan]
  (when-not (and (map? plan) (= 1 (:writ/behaviour-execution-plan plan)))
    (invalid-behaviour-plan! :unsupported-plan {:version (when (map? plan) (:writ/behaviour-execution-plan plan))}))
  (when-not (= #{:writ/behaviour-execution-plan :spec :target :graph :input :check!} (set (keys plan)))
    (invalid-behaviour-plan! :invalid-plan-fields {}))
  (when-not (and (symbol? (:spec plan)) (symbol? (:target plan)))
    (invalid-behaviour-plan! :invalid-identity {:spec (:spec plan) :target (:target plan)}))
  (when-not (and (map? (:graph plan)) (= :behaviour (get-in plan [:graph :kind]))
                 (symbol? (get-in plan [:graph :id])))
    (invalid-behaviour-plan! :invalid-graph {}))
  (when-not (fn? (:check! plan)) (invalid-behaviour-plan! :invalid-checker {}))
  plan)

(defn- behaviour-options! [plan opts]
  (when-not (map? opts) (invalid-behaviour-plan! :invalid-options {:options opts}))
  (validation/reject-unknown-keys! ::invalid-behaviour-plan "Writ behaviour adapter"
                                   #{:input-generator :setup :execute :teardown} opts)
  (doseq [k [:setup :execute :teardown] :when (contains? opts k)]
    (when-not (fn? (get opts k)) (invalid-behaviour-plan! :invalid-callback {:callback k})))
  (when-not (fn? (:execute opts)) (invalid-behaviour-plan! :missing-execute {}))
  (let [supplied (:input-generator opts)
        derived (when-not supplied (shape-generator {} (:input plan) #{}))]
    (when (and supplied (not (gen/generator? supplied))) (invalid-behaviour-plan! :invalid-input-generator {}))
    (when-not (or supplied derived)
      (invalid-behaviour-plan! :missing-input-generator {:input (:input plan) :remedy :supply-input-generator}))
    {:generator (or supplied (:generator derived))
     :source (if supplied :caller :derived)
     :domain (:domain derived)
     :setup (get opts :setup (constantly nil))
     :execute (:execute opts)
     :teardown (get opts :teardown (fn [_] nil))}))

;; Diagnostic only: never let a host without addSuppressed hide the semantic
;; failure.
#?(:cljs (defn- add-suppressed! [_primary _cleanup] nil)
   :default (defn- add-suppressed! [primary cleanup]
              (host/try-catch-all (.addSuppressed ^Throwable primary ^Throwable cleanup) _ nil)))

(defn- behaviour-body [plan {:keys [setup execute teardown]}]
  (fn [{:keys [input]}]
    (let [fixture (setup)
          outcome (host/try-catch-all
                   (let [candidate (execute fixture input)
                         verdict ((:check! plan) input candidate)]
                     (when-not (= :pass (:result verdict))
                       (throw (ex-info "Writ behaviour run did not conform"
                                       {:type ::behaviour-mismatch
                                        :vibe.check/origin "vibe.check.writ/behaviour-mismatch"
                                        :writ/spec (:spec plan)
                                        :writ/graph (get-in plan [:graph :id])
                                        :writ/verdict verdict})))
                     {:ok true})
                   e {:error e})]
      (host/try-catch-all
       (teardown fixture)
       cleanup (if-let [primary (:error outcome)]
                 (add-suppressed! primary cleanup)
                 (throw cleanup)))
      (if-let [e (:error outcome)] (throw e) true))))

(defn behavior-property
  "Compile a Writ behaviour execution plan (version 1) into one property.

  opts: `:execute` (required) receives [fixture input] and returns a complete
  Writ trace for Writ's checker; zero-argument `:setup` and one-argument
  `:teardown` run around every candidate, generated or replayed. The input
  generator is derived from the plan's input shape, or given as
  `:input-generator`. When execution and cleanup both fail, the execution
  failure is the cause and, on the JVM family, the cleanup error is attached
  as suppressed. A non-conforming run fails with
  `:vibe.check/origin \"vibe.check.writ/behaviour-mismatch\"`.

  Returns {:property ... :provenance ...}."
  [plan opts]
  (let [plan (behaviour-plan! plan)
        compiled (behaviour-options! plan opts)]
    {:property (p/property {:id (str "writ/behaviour/" (:spec plan) "/" (get-in plan [:graph :id]))
                            :bindings [[:input (:generator compiled)]]}
                           (behaviour-body plan compiled))
     :provenance {:source :writ/behaviour
                  :plan-version 1
                  :spec (:spec plan)
                  :target (:target plan)
                  :graph (get-in plan [:graph :id])
                  :input-generator (cond-> {:source (:source compiled)}
                                     (:domain compiled) (assoc :domain (:domain compiled)))
                  :lifecycle {:setup? (contains? opts :setup) :teardown? (contains? opts :teardown)}
                  :not-checked #{:proof :generator-equivalence :implementation-purity}}}))
