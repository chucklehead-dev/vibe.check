(ns vibe.check.writ.suite
  "The Writ module's tests, written once and run against every engine a
  runner passes in `:engines`. Ported from jolt-hegel's hegel.writ tests.

  Expectations depend only on what an engine reports: state machines run on
  engines with :state-machine (the rest must refuse them as :unsupported),
  generated type-state arguments also need :draw-during-trial, and minimal
  counterexamples are checked only on engines with :shrinking. Laws and
  behaviour plans run everywhere."
  (:require #?(:cljs [cljs.reader :as edn] :default [clojure.edn :as edn])
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [vibe.check :as check]
            [vibe.check.gen :as gen]
            [vibe.check.property :as p]
            [vibe.check.stateful :as sm]
            [vibe.check.writ :as writ]
            [vibe.check.writ.fixtures :as f]))

(defn- caught [thunk]
  (try (thunk) nil (catch #?(:cljs :default :default Throwable) e e)))

(defn- reason-of [thunk] (:reason (ex-data (caught thunk))))

(defn- no-fns? [x] (not-any? fn? (tree-seq coll? seq x)))

;; -- Engine-free checks --------------------------------------------------------

;; Behaviour plans

(defn behaviour-plans-derive-inputs-and-bracket-every-execution []
  (let [events (atom [])
        compiled (writ/behavior-property
                  f/behaviour-plan
                  {:setup #(do (swap! events conj :setup) :fixture)
                   :execute (fn [fixture input] (swap! events conj [fixture input]) {:input input})
                   :teardown #(swap! events conj [:teardown %])})
        input {:id 7 :active true}]
    (is (= :derived (get-in compiled [:provenance :input-generator :source])))
    (is (= :fixed-map (get-in compiled [:provenance :input-generator :domain :kind])))
    (is (= "writ/behaviour/example.signup-spec/signup" (get-in compiled [:property :id])))
    (is (true? ((get-in compiled [:property :fn]) {:input input})))
    (is (= [:setup [:fixture input] [:teardown :fixture]] @events))))

(defn behaviour-failures-still-teardown-and-have-a-stable-origin []
  (let [torn-down (atom [])
        compiled (writ/behavior-property
                  f/behaviour-plan
                  {:input-generator (gen/just {:id 1 :active false})
                   :setup (constantly :fixture)
                   :execute (fn [_ _] {:input :wrong})
                   :teardown #(swap! torn-down conj %)})
        error (caught #((get-in compiled [:property :fn]) {:input {:id 1 :active false}}))]
    (is (= :caller (get-in compiled [:provenance :input-generator :source])))
    (is (= "vibe.check.writ/behaviour-mismatch" (:vibe.check/origin (ex-data error))))
    (is (= {:result :fail :status :input-mismatch} (:writ/verdict (ex-data error))))
    (is (= [:fixture] @torn-down))))

(defn behaviour-teardown-does-not-hide-the-primary-counterexample []
  (let [cleanup (ex-info "cleanup failed" {:phase :teardown})
        compiled (writ/behavior-property
                  f/behaviour-plan
                  {:input-generator (gen/just {:id 1 :active false})
                   :execute (fn [_ _] {:input :wrong})
                   :teardown (fn [_] (throw cleanup))})
        error (caught #((get-in compiled [:property :fn]) {:input {:id 1 :active false}}))]
    (is (= "vibe.check.writ/behaviour-mismatch" (:vibe.check/origin (ex-data error))))
    #?(:cljs nil
       :default (is (= [cleanup] (vec (.getSuppressed ^Throwable error)))))))

(defn behaviour-teardown-failure-propagates-after-successful-execution []
  (let [cleanup (ex-info "cleanup failed" {:phase :teardown})
        compiled (writ/behavior-property
                  f/behaviour-plan
                  {:execute (fn [_ input] {:input input})
                   :teardown (fn [_] (throw cleanup))})]
    (is (identical? cleanup (caught #((get-in compiled [:property :fn]) {:input {:id 1 :active false}}))))))

(defn behaviour-plans-are-validated []
  (is (= :missing-execute (reason-of #(writ/behavior-property f/behaviour-plan {}))))
  (is (= :unsupported-plan
         (reason-of #(writ/behavior-property (assoc f/behaviour-plan :writ/behaviour-execution-plan 2)
                                             {:execute (fn [_ i] {:input i})}))))
  (is (= :missing-input-generator
         (reason-of #(writ/behavior-property (assoc f/behaviour-plan :input 'Order)
                                             {:execute (fn [_ i] {:input i})}))))
  (is (= :invalid-input-generator
         (reason-of #(writ/behavior-property f/behaviour-plan
                                             {:execute (fn [_ i] {:input i}) :input-generator identity}))))
  (is (true? (:vibe.check/usage-error? (ex-data (caught #(writ/behavior-property f/behaviour-plan {})))))))

;; Traces

(defn successful-history-is-a-lossless-writ-path-projection []
  (let [trace (writ/history->trace f/history {:meta {:target 'store}})]
    (is (= 1 (:writ/trace trace)))
    (is (= {:source :vibe.check.stateful :kind :path :target 'store
            :vibe.check/history (dissoc f/history :events)}
           (:meta trace)))
    (is (= [] (:vars trace)))
    (is (nil? (:loop trace)))
    (is (= [{:kind :step :step 'store/insert :value (first (:events f/history))}
            {:kind :step :step 'store/revise :value (second (:events f/history))}]
           (:states trace)))
    (is (= trace (edn/read-string (pr-str trace))))))

(defn invalid-histories-fail-before-projection []
  (let [data (ex-data (caught #(writ/history->trace (assoc f/history :schema-version 2))))]
    (is (true? (:vibe.check/usage-error? data)))
    (is (= ::sm/invalid-history (:type data)))))

(defn rule-step-mapping-must-be-readable-symbols-and-one-to-one []
  (let [odd (-> f/history
                (assoc :rules [{:id "rule with spaces" :weight 1.0}])
                (assoc :events [{:rule "rule with spaces"}]))]
    (testing "the default refuses a rule id that is not readable EDN"
      (is (= :invalid-step (reason-of #(writ/history->trace odd)))))
    (testing "a caller can provide a stable safe mapping"
      (is (= 'counter/step
             (get-in (writ/history->trace odd {:rule->step (constantly 'counter/step)}) [:states 0 :step])))))
  (testing "two rules cannot collapse to one Writ step"
    (is (= :duplicate-steps (reason-of #(writ/history->trace f/history {:rule->step (constantly 'same)})))))
  (testing "a custom step must also round-trip through EDN"
    (is (= :invalid-step
           (reason-of #(writ/history->trace f/history {:rule->step (constantly (symbol "bad step"))}))))))

(defn trace-metadata-is-portable-and-cannot-change-the-contract []
  (doseq [k [:source :kind :vibe.check/history :vibe.check/origin]]
    (is (= :reserved-meta-keys (reason-of #(writ/history->trace f/history {:meta {k :override}})))))
  (is (= :invalid-meta (reason-of #(writ/history->trace f/history {:meta {:secret identity}}))))
  (is (= ::writ/invalid-trace-projection
         (:type (ex-data (caught #(writ/history->trace f/history {:unknown true})))))))

(defn- failed-run [journal]
  {:status :fail
   :failure {:minimal {:cause {:kind :thrown :type "clojure.lang.ExceptionInfo"
                               :message "secret exception text"
                               :data {:vibe.check/origin "store/durable" ::sm/journal journal}}}}})

(defn failure-projection-uses-only-the-confirmed-journal []
  (let [events [{:rule "store/insert" :input {:id 1} :outcome :inserted}]
        trace (writ/failure->trace (failed-run {:events events :truncated? false}))]
    (is (= :counterexample (get-in trace [:meta :kind])))
    (is (= "store/durable" (get-in trace [:meta :vibe.check/origin])))
    (is (= events (mapv :value (:states trace))))
    (is (not (str/includes? (pr-str trace) "secret exception text"))))
  (is (= :not-a-failure (reason-of #(writ/failure->trace {:status :pass}))))
  (is (= :no-journal (reason-of #(writ/failure->trace (failed-run nil)))))
  (is (= :truncated-journal (reason-of #(writ/failure->trace (failed-run {:events [] :truncated? true}))))))

;; Value-state graphs

(defn value-state-descriptors-compile-to-ordinary-state-machines []
  (let [resolved (atom [])
        compiled (writ/value-state-machine
                  f/turnstile-descriptor
                  {:resolve-operation (fn [operation] (swap! resolved conj operation) f/turnstile-step)})
        rules (mapv #(str "writ/example.turnstile-spec/turnstile/event-" %) (range 4))]
    (is (= [{:name 'step :target 'example.turnstile}] @resolved))
    (is (= [:Locked] (get-in compiled [:machine :initial-state])))
    (is (= rules (mapv :name (get-in compiled [:machine :rules]))))
    (is (= (mapv (fn [r e] {:rule r :event e}) rules [[:Coin] [:Push] [:Kick] [:Repair]])
           (get-in compiled [:provenance :rule-events])))
    (is (= #{:state-machine} (:requires compiled)))
    (is (= #{:all-state-event-pairs :final-reachability :path-constraints}
           (get-in compiled [:provenance :not-checked])))
    (is (no-fns? (:provenance compiled)))))

(defn invalid-value-state-descriptors-fail-before-resolution []
  (doseq [[reason descriptor]
          [[:unsupported-version (assoc f/turnstile-descriptor :writ/graph-descriptors 2)]
           [:duplicate-domain-value (assoc-in f/turnstile-descriptor [:graphs 0 :events] [[:Coin] [:Coin]])]
           [:duplicate-transition (update-in f/turnstile-descriptor [:graphs 0 :rules]
                                             conj (get-in f/turnstile-descriptor [:graphs 0 :rules 0]))]
           [:invalid-operation (assoc-in f/turnstile-descriptor [:graphs 0 :operation :target] 'other.target)]
           [:invalid-graph-id (assoc-in f/turnstile-descriptor [:graphs 0 :id] nil)]
           [:unsupported-default-transition (assoc-in f/turnstile-descriptor [:graphs 0 :default-transition] :error)]
           [:missing-capabilities (assoc-in f/turnstile-descriptor [:graphs 0 :capabilities] #{:stepwise})]
           [:value-graph-not-found (assoc f/turnstile-descriptor :graphs [])]]]
    (testing (str reason)
      (let [calls (atom 0)
            data (ex-data (caught #(writ/value-state-machine
                                    descriptor
                                    {:resolve-operation (fn [_] (swap! calls inc) f/turnstile-step)})))]
        (is (= reason (:reason data)))
        (is (= ::writ/invalid-value-state (:type data)))
        (is (true? (:vibe.check/usage-error? data)))
        (is (zero? @calls))))))

(defn resolvers-are-checked []
  (let [cause (ex-info "missing target" {:private :detail})
        error (caught #(writ/value-state-machine f/turnstile-descriptor {:resolve-operation (fn [_] (throw cause))}))]
    (is (= :operation-resolution-failed (:reason (ex-data error))))
    (is (identical? cause (ex-cause error))))
  (is (= :invalid-resolved-operation
         (reason-of #(writ/value-state-machine f/turnstile-descriptor
                                               {:resolve-operation (constantly 'turnstile-step)}))))
  (is (= :invalid-resolver (reason-of #(writ/value-state-machine f/turnstile-descriptor {})))))

(defn value-state-graph-selection-is-explicit-when-ambiguous []
  (let [descriptor (update f/turnstile-descriptor :graphs conj
                           (assoc (first (:graphs f/turnstile-descriptor)) :id 'other))]
    (is (= :ambiguous-value-graph
           (reason-of #(writ/value-state-machine descriptor {:resolve-operation (constantly f/turnstile-step)}))))
    (is (= 'other (get-in (writ/value-state-machine descriptor {:graph 'other
                                                                :resolve-operation (constantly f/turnstile-step)})
                          [:provenance :graph])))))

;; Type-state explorer plans

(defn type-state-plans-compile-to-machines []
  (let [compiled (writ/type-state-machine
                  (f/type-state-plan (fn [{:keys [state value]}] {:state state :value (update value 1 inc)})))]
    (is (= ["step"] (mapv :name (get-in compiled [:machine :rules]))))
    (is (= 3 (get-in compiled [:machine :max-steps])))
    (is (= #{:state-machine} (:requires compiled)))
    (is (= :writ/type-state (get-in compiled [:provenance :source])))
    (is (= #{:all-paths :final-reachability :writ-proof-obligations}
           (get-in compiled [:provenance :not-checked])))
    (is (no-fns? (:provenance compiled)))))

(defn selected-type-state-plans-retain-selection-provenance []
  (let [plan (assoc (f/type-state-plan identity)
                    :writ/state-graph-explorer-plan 2
                    :selection {:scope :complete :operations ['step] :omitted []})
        compiled (writ/type-state-machine plan)]
    (is (= {:scope :complete :operations ['step] :omitted []} (get-in compiled [:provenance :selection])))
    (is (not (contains? (get-in compiled [:provenance :not-checked]) :omitted-operations)))
    (is (= :invalid-selection (reason-of #(writ/type-state-machine (assoc-in plan [:selection :omitted] ['step])))))))

(defn generated-type-state-provenance-names-no-generators []
  (let [compiled (writ/type-state-machine (f/generated-type-state-plan (fn [s _] s))
                                          {:argument-generators {'step [(gen/just 7)]}})
        provenance (:provenance compiled)]
    (is (= #{:state-machine :draw-during-trial} (:requires compiled)))
    (is (= 3 (:plan-version provenance)))
    (is (= {:source :caller :operations {'step 1}} (:argument-generators provenance)))
    (is (= provenance (edn/read-string (pr-str provenance))))))

(defn generated-type-state-argument-options-fail-before-callbacks []
  (let [calls (atom 0)
        plan (f/generated-type-state-plan (fn [state _] (swap! calls inc) state))]
    (doseq [[reason opts]
            [[:missing-argument-generators {}]
             [:unknown-argument-generators {:argument-generators {'step [(gen/just 1)] 'other [(gen/just 2)]}}]
             [:argument-generator-count {:argument-generators {'step []}}]
             [:invalid-argument-generator {:argument-generators {'step [identity]}}]]]
      (is (= reason (reason-of #(writ/type-state-machine plan opts))) (str reason)))
    (is (= :unsupported-argument-generators
           (reason-of #(writ/type-state-machine (f/type-state-plan identity)
                                                {:argument-generators {'step [(gen/just 1)]}}))))
    (is (zero? @calls))))

(defn malformed-type-state-plans-fail-before-callbacks-run []
  (let [calls (atom 0)
        plan (f/type-state-plan (fn [state] (swap! calls inc) state))]
    (is (= :descriptor-states-mismatch (reason-of #(writ/type-state-machine (assoc plan :states #{:low})))))
    (is (= :max-steps-mismatch (reason-of #(writ/type-state-machine (assoc plan :max-steps 4)))))
    (testing "a depth beyond what a state machine runs is refused when compiling"
      (is (= :invalid-max-steps
             (reason-of #(writ/type-state-machine
                          (-> plan (assoc :max-steps 1000001)
                              (assoc-in [:descriptor :graphs 0 :testing :depth] 1000001)))))))
    (is (= :unsupported-version (reason-of #(writ/type-state-machine (assoc plan :writ/state-graph-explorer-plan 4)))))
    (is (= :duplicate-rule-operations
           (reason-of #(writ/type-state-machine
                        (update plan :rules conj (assoc (first (:rules plan)) :id "step-again"))))))
    (is (zero? @calls))))

;; Law plans

(defn writ-scalar-types-describe-their-domains []
  (let [compiled (writ/law-properties
                  (f/law-plan 'commutes [{:name 'a :type 'Int} {:name 'b :type 'Int}] (constantly {:result :pass}))
                  {})
        law (get-in compiled [:provenance :input-generators :laws 'commutes])]
    (is (= :derived (:source law)))
    (is (= [:signed-integer :signed-integer] (mapv :kind (:domains law))))
    (is (every? #(< (:min %) 0 (:max %)) (:domains law)))
    (is (= "writ/law/shop.query-spec/commutes" (get-in compiled [:properties 0 :property :id])))
    (is (gen/generator? (get-in compiled [:properties 0 :property :bindings 0 1])))
    (is (no-fns? (:provenance compiled)))))

(defn binding-overrides-are-validated []
  (let [plan (f/law-plan 'mixed-input [{:name 'n :type 'Int} {:name 'order :type 'Order}]
                         (constantly {:result :pass}))]
    (doseq [[opts reason]
            [[{:binding-generators {'unknown {'n (gen/just 1)}}} :unknown-binding-generator-laws]
             [{:binding-generators {'mixed-input {'unknown (gen/just 1)}}} :unknown-binding-generators]
             [{:binding-generators {'mixed-input {'n :not-a-generator}}} :invalid-binding-generator]
             [{:binding-generators {'mixed-input {}}} :empty-law-binding-generators]
             [{:input-generators {'mixed-input (gen/tuple (gen/just 1) (gen/just :safe))}
               :binding-generators {'mixed-input {'order (gen/just :safe)}}}
              :conflicting-input-generators]
             [{:input-generators {'mixed-input identity}} :invalid-input-generator]
             [{:input-generators {'other (gen/just [1])}} :unknown-input-generators]
             [{} :missing-input-generator]]]
      (is (= reason (reason-of #(writ/law-properties plan opts))) (str reason))))
  (let [plan (f/law-plan 'partly-supplied [{:name 'supplied :type 'Opaque} {:name 'missing :type 'Refined}]
                         (constantly {:result :pass}))
        data (ex-data (caught #(writ/law-properties plan {:binding-generators
                                                            {'partly-supplied {'supplied (gen/just :value)}}})))]
    (is (= {:reason :missing-binding-generator :law 'partly-supplied :binding 'missing
            :declared-type 'Refined :remedy :supply-binding-generator}
           (select-keys data [:reason :law :binding :declared-type :remedy])))))

(defn unsupported-binder-types-ask-for-an-explicit-input-generator []
  (let [data (ex-data (caught #(writ/law-properties
                                (f/law-plan 'custom [{:name 'x :type 'Order}] (constantly {:result :pass})) {})))]
    (is (= :missing-input-generator (:reason data)))
    (is (= ['Order] (:types data))))
  (doseq [[type types limitation]
          [['(Grow Int)
            '{Grow {:kind :data :parameters [a]
                    :constructors [{:tag :Stop :fields []} {:tag :More :fields [(Grow (List a))]}]}}
            :recursive-record-or-unsupported-type-form]
           ['Left
            '{Left {:kind :data :parameters [] :constructors [{:tag :ToRight :fields [Right]}]}
              Right {:kind :data :parameters [] :constructors [{:tag :ToLeft :fields [Left]}]}}
            :recursive-record-or-unsupported-type-form]
           ['Never '{Never {:kind :data :parameters [] :constructors []}} :uninhabited-data]
           ['(Vec) {} nil]
           ['(List Int String) {} nil]
           ['(Opt Int Int) {} nil]
           ['(Set) {} nil]
           ['(Map Keyword) {} nil]
           ['First '{First {:kind :refinement :base Second :generate {:kind :base}}
                     Second {:kind :refinement :base First :generate {:kind :base}}}
            :recursive-record-or-unsupported-type-form]]]
    (testing (str type)
      (let [plan ((if (some #(= :refinement (:kind %)) (vals types)) f/law-plan-v3 f/law-plan-v2)
                  'law [{:name 'value :type type}] :unconditional types
                  (constantly {:result :pass :path :unconditional}))
            data (ex-data (caught #(writ/law-properties plan {})))]
        (if limitation
          (do (is (= :unsupported-automatic-generator (:reason data)))
              (is (= limitation (:limitation data)))
              (is (= :supply-input-generator (:remedy data))))
          (is (= :missing-input-generator (:reason data)) "a malformed form derives nothing"))))))

(defn writ-v3-validates-refinement-descriptors-before-execution []
  (let [valid (:generate f/prio-refinement)]
    (doseq [descriptor [{:kind :refinement :base 'Double :generate (dissoc valid :max)}
                        {:kind :refinement :base 'Double :generate (assoc valid :extra true)}
                        {:kind :refinement :base 'Double :generate (assoc valid :kind :elements)}
                        {:kind :refinement :base 'Int :generate valid}
                        {:kind :refinement :base 'Double :generate (assoc valid :min ##NaN)}
                        {:kind :refinement :base 'Double :generate (assoc valid :max ##Inf)}
                        {:kind :refinement :base 'Double :generate {:kind :range :min 2.0 :max 1.0}}
                        {:kind :refinement :base {:priority 'Prio} :generate {:kind :base :extra true}}
                        (assoc f/prio-refinement :extra true)]]
      (let [data (ex-data (caught #(writ/law-properties
                                    (f/law-plan-v3 'invalid-priority [{:name 'p :type 'Prio}] :unconditional
                                                   {'Prio descriptor}
                                                   (constantly {:result :pass :path :unconditional}))
                                    {})))]
        (is (= :invalid-refinement-descriptor (:reason data)) (pr-str descriptor))
        (is (= 'Prio (:declared-type data))))))
  (is (= :invalid-type-descriptor
         (reason-of #(writ/law-properties
                      (f/law-plan-v2 'old-plan [{:name 'p :type 'Prio}] :unconditional {'Prio f/prio-refinement}
                                     (constantly {:result :pass :path :unconditional}))
                      {})))))

(defn law-plans-are-validated []
  (let [plan (f/law-plan 'l [{:name 'n :type 'Int}] (constantly {:result :pass}))]
    (is (= :unsupported-version (reason-of #(writ/law-properties (assoc plan :writ/law-execution-plan 9) {}))))
    (is (= :invalid-plan-fields (reason-of #(writ/law-properties (assoc plan :extra 1) {}))))
    (is (= :duplicate-law-ids (reason-of #(writ/law-properties (update plan :laws conj (first (:laws plan))) {}))))
    (is (= :invalid-evaluator (reason-of #(writ/law-properties (assoc-in plan [:laws 0 :evaluate!] :x) {}))))
    (is (= :invalid-law-logic
           (reason-of #(writ/law-properties
                        (f/law-plan-v2 'l [{:name 'n :type 'Int}] :sometimes {} (constantly {:result :pass}))
                        {}))))))

(defn evaluator-verdicts-are-checked-inside-the-property []
  (let [run-body (fn [logic verdict]
                   (let [compiled (writ/law-properties
                                   (f/law-plan-v2 'v [{:name 'n :type 'Int}] logic {} (constantly verdict)) {})]
                     ((get-in compiled [:properties 0 :property :fn]) {:input [1]})))]
    (is (true? (run-body :unconditional {:result :pass :path :unconditional})))
    (is (= :invalid-evaluator-path (reason-of #(run-body :implication {:result :pass :path :hypothesis-false}))))
    (is (= :invalid-evaluator-result (reason-of #(run-body :unconditional {:result :maybe}))))
    (is (true? (:vibe.check/usage-error? (ex-data (caught #(run-body :unconditional {:result :maybe}))))))))

(defn law-coverage-requirements-are-validated []
  (let [total (get-in (writ/law-properties
                       (f/law-plan-v2 'total [{:name 'n :type 'Int}] :unconditional {}
                                      (constantly {:result :pass :path :unconditional}))
                       {})
                      [:properties 0])
        v1 (get-in (writ/law-properties
                    (f/law-plan 'v1 [{:name 'n :type 'Int}] (constantly {:result :pass}))
                    {})
                   [:properties 0])]
    (is (= :invalid-law-coverage (reason-of #(writ/law-coverage total {} {}))))
    (is (= :unknown-law-coverage (reason-of #(writ/law-coverage total {} {:min-trials 1}))))
    (is (= :invalid-discard-ratio (reason-of #(writ/law-coverage total {} {:max-discard-ratio 2}))))
    (is (= ::writ/invalid-law-plan (:type (ex-data (caught #(writ/law-coverage total {} {:min-conclusion-checks 0}))))))
    (doseq [requirements [{:min-hypothesis-true 1} {:min-hypothesis-false 1} {:max-discard-ratio 0.5}]]
      (is (= :inapplicable-law-coverage (reason-of #(writ/law-coverage total {} requirements)))))
    (is (= :law-coverage-requires-v2 (reason-of #(writ/law-coverage v1 {} {:min-conclusion-checks 1}))))))

;; -- Runs on each engine ------------------------------------------------------

(defn- run [config engine prop]
  (check/check (merge {:trials 50 :seed 424242} (:run-opts config) {:engine engine}) prop))

(defn- trials [config n] (assoc-in config [:run-opts :trials] n))

(defn- passes? [result] (= :pass (:status result)))

(defn- cause-data [result] (get-in result [:failure :minimal :cause :data]))

(defn- machine-property
  ([id compiled] (machine-property id compiled {:journal true}))
  ([id compiled opts]
   (p/property {:id id :bindings [] :requires (:requires compiled)}
               (fn [_] (sm/run! opts (:machine compiled)) true))))

(defn- state-machines? [engine] (check/supports? engine :state-machine))

(defn- each-engine [config pred f]
  (doseq [engine (:engines config) :when (pred engine)]
    (testing (str "on " (:id engine)) (f engine))))

(defn engines-without-state-machines-refuse-writ-machines [config]
  (each-engine config (complement state-machines?)
               (fn [engine]
                 (let [compiled (writ/value-state-machine f/turnstile-descriptor
                                                          {:resolve-operation (constantly f/turnstile-step)})]
                   (is (= :unsupported (:status (run config engine (machine-property "writ/refused" compiled)))))))))

(defn value-state-machines-run [config]
  (each-engine config state-machines?
               (fn [engine]
                 (let [compiled (writ/value-state-machine f/turnstile-descriptor
                                                          {:resolve-operation (constantly f/turnstile-step)})]
                   (is (passes? (run config engine (machine-property "writ/turnstile" compiled)))))
                 (let [descriptor {:writ/graph-descriptors 1 :spec 'example.boolean-spec :target 'example.boolean
                                   :graphs [{:id 'boolean :kind :value-state
                                             :operation {:name 'step :target 'example.boolean}
                                             :states [true false] :events [:toggle] :start false :final [false]
                                             :default-transition :keep :rules []
                                             :capabilities #{:stepwise :exhaustive-domain}}]}
                       compiled (writ/value-state-machine descriptor {:resolve-operation (constantly (fn [s _] s))})]
                   (testing "false is a valid state"
                     (is (false? (get-in compiled [:machine :initial-state])))
                     (is (passes? (run (trials config 5) engine (machine-property "writ/boolean" compiled)))))))))

(defn value-state-default-keeps-fail-with-structured-evidence-and-safe-journal [config]
  (each-engine config state-machines?
               (fn [engine]
                 (let [compiled (writ/value-state-machine f/turnstile-descriptor
                                                          {:resolve-operation (constantly f/repair-unlocks)})
                       result (run config engine (machine-property "writ/repair" compiled))
                       data (cause-data result)
                       events (:events (sm/failure-journal result))]
                   (is (= :fail (:status result)))
                   (is (= "vibe.check.writ/value-state-mismatch" (:vibe.check/origin data)))
                   (is (= [:Repair] (:event data)))
                   (is (= [:Locked] (:expected data)))
                   (is (= [:Unlocked] (:actual data)))
                   (is (false? (:listed? data)))
                   (is (= :mismatch (:outcome (last events))))
                   (is (every? #(every? #{:rule :outcome} (keys %)) events))
                   (testing "the journal projects as a Writ counterexample"
                     (let [trace (writ/failure->trace result {:rule->step (fn [rule] (symbol (last (str/split rule #"/"))))})]
                       (is (= "vibe.check.writ/value-state-mismatch" (get-in trace [:meta :vibe.check/origin])))
                       (is (= events (mapv :value (:states trace))))
                       (is (= trace (edn/read-string (pr-str trace))))))
                   (when (check/supports? engine :shrinking)
                     (testing "shrinks to the one offending event"
                       (is (= ["writ/example.turnstile-spec/turnstile/event-3"]
                              (sm/failure-trace result)))))))))

(defn value-state-operation-errors-remain-distinct [config]
  (each-engine config state-machines?
               (fn [engine]
                 (let [compiled (writ/value-state-machine
                                 f/turnstile-descriptor
                                 {:resolve-operation (constantly (fn [_ _] (throw (ex-info "target boom" {}))))})
                       result (run (trials config 5) engine (machine-property "writ/boom" compiled))]
                   (is (= :fail (:status result)))
                   (is (= "vibe.check.writ/value-state-operation" (:vibe.check/origin (cause-data result))))
                   (is (= :threw (:outcome (last (:events (sm/failure-journal result))))))))))

(defn resolved-operations-propagate-control-signals [config]
  (each-engine config state-machines?
               (fn [engine]
                 (testing "assume! rejects the rule, not the run"
                   (let [compiled (writ/value-state-machine
                                   f/turnstile-descriptor
                                   {:resolve-operation (constantly (fn [s e] (p/assume! (not= [:Kick] e))
                                                                     (f/turnstile-step s e)))})]
                     (is (passes? (run config engine (machine-property "writ/assume" compiled))))))
                 (testing "usage errors end the run as :error, not as operation defects"
                   (let [compiled (writ/value-state-machine
                                   f/turnstile-descriptor
                                   {:resolve-operation (constantly (fn [_ _] (throw (ex-info "bad setup" {:vibe.check/usage-error? true}))))})
                         result (run (trials config 1) engine (machine-property "writ/usage" compiled))]
                     (is (= :error (:status result)))
                     (is (= :usage (get-in result [:error :data :reason]))))))))

(defn type-state-machines-run [config]
  (each-engine config state-machines?
               (fn [engine]
                 (let [steps (atom 0)
                       compiled (writ/type-state-machine
                                 (f/type-state-plan (fn [{:keys [state value]}]
                                                      (swap! steps inc)
                                                      {:state state :value (update value 1 inc)})))]
                   (is (passes? (run (trials config 10) engine (machine-property "writ/counter" compiled))))
                   (is (pos? @steps))))))

(defn- landing-error [data] (ex-info "Writ landing" (merge {:writ/error :invalid-landing :reason :disallowed-state
                                                            :rule "step" :from :low :allowed [:high]
                                                            :matching-states [:low]}
                                                           data)))

(defn type-state-failures-have-stable-origins-and-safe-journals [config]
  (each-engine config state-machines?
               (fn [engine]
                 (testing "invalid landings are property failures"
                   (let [compiled (writ/type-state-machine
                                   (f/type-state-plan (fn [_] (throw (landing-error {:actual [:Low 0]})))))
                         result (run (trials config 1) engine (machine-property "writ/landing" compiled))]
                     (is (= :fail (:status result)))
                     (is (= "vibe.check.writ/type-state-mismatch" (:vibe.check/origin (cause-data result))))
                     (is (= :disallowed-state (:reason (cause-data result))))
                     (is (= [{:rule "step" :outcome :mismatch}] (:events (sm/failure-journal result))))))
                 (testing "target exceptions are distinct"
                   (let [compiled (writ/type-state-machine
                                   (f/type-state-plan (fn [_] (throw (ex-info "Writ target"
                                                                              {:writ/error :target-threw :rule "step" :from :low}
                                                                              (ex-info "target secret" {:secret true}))))))
                         result (run (trials config 1) engine (machine-property "writ/target" compiled))]
                     (is (= "vibe.check.writ/type-state-operation" (:vibe.check/origin (cause-data result))))
                     (is (= :threw (:outcome (last (:events (sm/failure-journal result)))))))))))

(defn type-state-control-signals-propagate [config]
  (each-engine config state-machines?
               (fn [engine]
                 (testing "Writ usage errors end the run"
                   (let [compiled (writ/type-state-machine
                                   (f/type-state-plan (fn [_] (throw (ex-info "bad Writ callback input"
                                                                              {:writ/usage-error? true :reason :invalid-current})))))
                         result (run (trials config 1) engine (machine-property "writ/writ-usage" compiled))]
                     (is (= :error (:status result)))
                     (is (= {:reason :usage :type ::writ/explorer-callback-usage}
                            (select-keys (get-in result [:error :data]) [:reason :type])))))
                 (doseq [[label control] [[:assumption #(p/assume! false)]
                                          [:usage #(throw (ex-info "setup" {:vibe.check/usage-error? true}))]]]
                   (testing (str "a " (name label) " wrapped by Writ")
                     (let [compiled (writ/type-state-machine
                                     (f/type-state-plan
                                      (fn [_]
                                        (try (control)
                                             (catch #?(:cljs :default :default Throwable) signal
                                               (throw (ex-info "Writ target wrapper"
                                                               {:writ/error :target-threw :rule "step" :from :low}
                                                               signal)))))))
                           result (run (trials config 1) engine (machine-property "writ/wrapped" compiled))]
                       (is (= (if (= :assumption label) :pass :error) (:status result)))))))))

(defn- generated-args? [engine]
  (and (state-machines? engine) (check/supports? engine :draw-during-trial)))

(defn generated-type-state-arguments-are-drawn-without-entering-evidence [config]
  (each-engine config generated-args?
               (fn [engine]
                 (let [seen (atom [])
                       compiled (writ/type-state-machine
                                 (f/generated-type-state-plan
                                  (fn [{:keys [state value]} arguments]
                                    (swap! seen conj arguments)
                                    {:state state :value (update value 1 + (first arguments))}))
                                 {:argument-generators {'step [(gen/just 7)]}})]
                   (is (passes? (run (trials config 3) engine (machine-property "writ/args" compiled))))
                   (is (seq @seen))
                   (is (every? #(= [7] %) @seen)))
                 (let [compiled (writ/type-state-machine
                                 (f/generated-type-state-plan (fn [_ [argument]] (throw (landing-error {:actual argument}))))
                                 {:argument-generators {'step [(gen/just 37)]}})
                       result (run (trials config 1) engine (machine-property "writ/args-journal" compiled))]
                   (is (= "vibe.check.writ/type-state-mismatch" (:vibe.check/origin (cause-data result))))
                   (is (= [{:rule "step" :outcome :mismatch}] (:events (sm/failure-journal result))))
                   (is (not (str/includes? (pr-str (sm/failure-journal result)) "37")))))))

(defn generated-type-state-arguments-shrink [config]
  (each-engine config #(and (generated-args? %) (check/supports? % :shrinking))
               (fn [engine]
                 (let [compiled (writ/type-state-machine
                                 (f/generated-type-state-plan
                                  (fn [{:keys [state] :as current} [argument]]
                                    (if (zero? argument)
                                      current
                                      (throw (landing-error {:from state :actual argument})))))
                                 {:argument-generators {'step [(gen/integer -100 100)]}})
                       result (run (merge-with merge config {:run-opts {:seed 20261217 :trials 50}}) engine
                                   (machine-property "writ/args-shrink" compiled))]
                   (is (= :fail (:status result)))
                   (is (= 1 (let [a (:actual (cause-data result))] (max a (- a)))))))))

(defn writ-scalar-laws-run [config]
  (each-engine config any?
               (fn [engine]
                 (let [compiled (writ/law-properties
                                 (f/law-plan 'commutes [{:name 'a :type 'Int} {:name 'b :type 'Int}]
                                             (fn [[a b]] {:result (if (= #?(:cljs (+ a b) :default (+' a b)) #?(:cljs (+ b a) :default (+' b a))) :pass :fail)}))
                                 {})]
                   (is (passes? (run config engine (get-in compiled [:properties 0 :property])))))
                 (let [seen (atom [])
                       compiled (writ/law-properties
                                 (f/law-plan 'scalars (mapv (fn [n t] {:name n :type t})
                                                            '[n b s c k u] '[Nat Bool String Char Keyword Unit])
                                             (fn [values] (swap! seen conj values) {:result :pass}))
                                 {})]
                   (is (passes? (run config engine (get-in compiled [:properties 0 :property]))))
                   (is (seq @seen))
                   (is (every? (fn [[n b s c k u]]
                                 (and (integer? n) (not (neg? n)) (boolean? b) (string? s)
                                      #?(:cljs (and (string? c) (= 1 (count c))) :default (char? c))
                                      (keyword? k) (nil? u)))
                               @seen))))))

(defn input-overrides-shape-law-inputs [config]
  (each-engine config any?
               (fn [engine]
                 (testing "a whole-input override correlates bindings"
                   (let [equal (atom 0)
                         compiled (writ/law-properties
                                   (f/law-plan 'same-pair [{:name 'a :type 'Int} {:name 'b :type 'Int}]
                                               (fn [[a b]] (when (= a b) (swap! equal inc)) {:result :pass}))
                                   {:input-generators {'same-pair (gen/fmap (fn [x] [x x]) (gen/integer -100 100))}})]
                     (is (passes? (run config engine (get-in compiled [:properties 0 :property]))))
                     (is (pos? @equal))
                     (is (= {:source :caller} (get-in compiled [:provenance :input-generators :laws 'same-pair])))))
                 (testing "sparse overrides compose with derived bindings in law order"
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan 'mixed-input [{:name 'n :type 'Int} {:name 'order :type 'Order}]
                                               (fn [values] (swap! seen conj values) {:result :pass}))
                                   {:binding-generators {'mixed-input {'order (gen/just :safe)}}})
                         provenance (get-in compiled [:provenance :input-generators :laws 'mixed-input])]
                     (is (passes? (run (trials config 20) engine (get-in compiled [:properties 0 :property]))))
                     (is (every? (fn [[n order]] (and (integer? n) (= :safe order))) @seen))
                     (is (= :mixed (:source provenance)))
                     (is (= [:derived :caller] (mapv :source (:domains provenance))))
                     (is (= :signed-integer (get-in provenance [:domains 0 :kind])))))
                 (testing "all-binding overrides keep the declared order"
                   (let [seen (atom nil)
                         compiled (writ/law-properties
                                   (f/law-plan 'caller-bindings [{:name 'first :type 'First} {:name 'second :type 'Second}]
                                               (fn [values] (reset! seen values) {:result :pass}))
                                   {:binding-generators {'caller-bindings {'second (gen/just :b) 'first (gen/just :a)}}})
                         provenance (get-in compiled [:provenance :input-generators :laws 'caller-bindings])]
                     (is (passes? (run (trials config 1) engine (get-in compiled [:properties 0 :property]))))
                     (is (= [:a :b] @seen))
                     (is (= :caller-bindings (:source provenance)))
                     (is (= [{:source :caller} {:source :caller}] (:domains provenance))))))))

(defn writ-law-failures-carry-the-binding-environment [config]
  (each-engine config any?
               (fn [engine]
                 (let [prop (get-in (writ/law-properties
                                     (f/law-plan 'not-seven [{:name 'n :type 'Int}]
                                                 (fn [[n]] (if (= 7 n) {:result :fail :detail [['n "was seven"]]} {:result :pass})))
                                     {:input-generators {'not-seven (gen/tuple (gen/just 7))}})
                                    [:properties 0 :property])
                       result (run (trials config 1) engine prop)
                       data (cause-data result)]
                   (is (= :fail (:status result)))
                   (is (= 'not-seven (:writ/law data)))
                   (is (= {'n 7} (:input data)))
                   (is (= [['n "was seven"]] (:detail data)))
                   (is (= "vibe.check.writ/law-failed/shop.query-spec/not-seven" (:vibe.check/origin data)))
                   (is (= :reproduced (:status (check/replay-portable prop (check/portable-example result)))))))))

(defn writ-v2-data-descriptors-derive-application-values [config]
  (each-engine config any?
               (fn [engine]
                 (let [seen (atom #{})
                       types {'Life {:kind :data :parameters [] :constructors [{:tag :Running :fields []} {:tag :Dead :fields []}]}
                              'Event {:kind :data :parameters [] :constructors [{:tag :Mail :fields []} {:tag :Exit :fields []}]}}
                       compiled (writ/law-properties
                                 (f/law-plan-v2 'life-law [{:name 'life :type 'Life} {:name 'event :type 'Event}]
                                                :unconditional types
                                                (fn [values] (swap! seen conj values) {:result :pass :path :unconditional}))
                                 {})]
                   (is (passes? (run (trials config 80) engine (get-in compiled [:properties 0 :property]))))
                   (is (= #{[[:Running] [:Mail]] [[:Running] [:Exit]] [[:Dead] [:Mail]] [[:Dead] [:Exit]]} @seen))
                   (is (= :writ-data (get-in compiled [:provenance :input-generators :laws 'life-law :domains 0 :kind])))
                   (is (= 2 (get-in compiled [:provenance :plan-version]))))
                 (let [values (atom [])
                       compiled (writ/law-properties
                                 (f/law-plan-v2 'boxed-int [{:name 'box :type '(Box Int)}] :unconditional
                                                {'Box {:kind :data :parameters ['a] :constructors [{:tag :Box :fields ['a]}]}}
                                                (fn [[box]] (swap! values conj box) {:result :pass :path :unconditional}))
                                 {})]
                   (is (passes? (run (trials config 10) engine (get-in compiled [:properties 0 :property]))))
                   (is (every? #(and (= :Box (first %)) (integer? (second %))) @values))
                   (is (= '(Box Int) (get-in compiled [:provenance :input-generators :laws 'boxed-int :domains 0 :type])))))))

(defn structural-types-derive-portable-generators [config]
  (each-engine config any?
               (fn [engine]
                 (let [seen (atom [])
                       compiled (writ/law-properties
                                 (f/law-plan-v2 'structural-inputs
                                                [{:name 'numbers :type '(List Nat)}
                                                 {:name 'request :type {:day 'String :ids '(Vec Nat)}}
                                                 {:name 'note :type '(Opt String)}
                                                 {:name 'tags :type '(Set Keyword)}
                                                 {:name 'scores :type '(Map Keyword Bool)}
                                                 {:name 'pair :type '(Tuple Int (Or Bool Unit))}]
                                                :unconditional {}
                                                (fn [values] (swap! seen conj values) {:result :pass :path :unconditional}))
                                 {})
                       domains (get-in compiled [:provenance :input-generators :laws 'structural-inputs :domains])
                       nat? #(and (integer? %) (not (neg? %)))]
                   (is (passes? (run (trials config 30) engine (get-in compiled [:properties 0 :property]))))
                   (is (seq @seen))
                   (is (every? (fn [[numbers request note tags scores [i b]]]
                                 (and (seq? numbers) (every? nat? numbers) (<= (count numbers) 20)
                                      (= #{:day :ids} (set (keys request)))
                                      (string? (:day request)) (vector? (:ids request)) (every? nat? (:ids request))
                                      (or (nil? note) (string? note))
                                      (set? tags) (every? keyword? tags)
                                      (map? scores) (every? keyword? (keys scores)) (every? boolean? (vals scores))
                                      (integer? i) (or (boolean? b) (nil? b))))
                               @seen))
                   (is (= [:list :fixed-map :string :set :map :tuple] (mapv :kind domains)))
                   (is (true? (get-in domains [2 :optional?])))))))

(defn direct-recursive-writ-data-derives-bounded-trees [config]
  (letfn [(tree? [value]
            (case (first value)
              :Leaf (and (= 2 (count value)) (integer? (second value)))
              :Node (and (= 3 (count value)) (tree? (second value)) (tree? (nth value 2)))
              false))]
    (each-engine config any?
                 (fn [engine]
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan-v2 'tree-law [{:name 'tree :type '(Tree Int)}] :unconditional
                                                  {'Tree {:kind :data :parameters ['a]
                                                          :constructors [{:tag :Leaf :fields ['a]}
                                                                         {:tag :Node :fields ['(Tree a) '(Tree a)]}]}}
                                                  (fn [[tree]] (swap! seen conj tree) {:result :pass :path :unconditional}))
                                   {})
                         domain (get-in compiled [:provenance :input-generators :laws 'tree-law :domains 0])]
                     (is (passes? (run (trials config 100) engine (get-in compiled [:properties 0 :property]))))
                     (is (every? tree? @seen))
                     (is (some #(= :Node (first %)) @seen))
                     (is (true? (:recursive? domain)))
                     (is (= {:kind :recursive-reference :type '(Tree Int)} (get-in domain [:constructors 1 :fields 0]))))))))

(defn derived-data-fields-shrink-inside-a-valid-constructor [config]
  (each-engine config #(check/supports? % :shrinking)
               (fn [engine]
                 (let [result (run (trials config 20) engine
                                   (get-in (writ/law-properties
                                            (f/law-plan-v2 'counterexample [{:name 'counter :type 'Counter}] :unconditional
                                                           {'Counter {:kind :data :parameters [] :constructors [{:tag :Count :fields ['Int]}]}}
                                                           (fn [[counter]]
                                                             (when-not (and (= :Count (first counter)) (= 2 (count counter))
                                                                            (integer? (second counter)))
                                                               (throw (ex-info "invalid derived Writ value" {})))
                                                             {:result :fail :path :unconditional}))
                                            {})
                                           [:properties 0 :property]))]
                   (is (= :fail (:status result)))
                   (is (= {'counter [:Count 0]} (:input (cause-data result))))))))

(defn writ-v3-refinements-derive-bounded-doubles [config]
  (each-engine config any?
               (fn [engine]
                 (testing "range refinements"
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan-v3 'priority-law [{:name 'pa :type 'Prio} {:name 'pb :type 'Prio}]
                                                  :unconditional {'Prio f/prio-refinement}
                                                  (fn [values] (swap! seen conj values) {:result :pass :path :unconditional}))
                                   {})
                         domain {:kind :writ-refinement :type 'Prio :base 'Double
                                 :generate {:kind :range :min -1000.0 :max 1000.0}}]
                     (is (passes? (run (trials config 80) engine (get-in compiled [:properties 0 :property]))))
                     (is (seq @seen))
                     (is (every? #(every? f/bounded-priority? %) @seen))
                     (is (= [domain domain] (get-in compiled [:provenance :input-generators :laws 'priority-law :domains])))
                     (is (= 3 (get-in compiled [:provenance :plan-version])))))
                 (testing "refinements compose through data and collections"
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan-v3 'offers-law [{:name 'offers :type '(List Offer)}] :unconditional
                                                  {'Prio f/prio-refinement
                                                   'Offer {:kind :data :parameters [] :constructors [{:tag :Offer :fields ['Prio]}]}}
                                                  (fn [[offers]] (swap! seen conj offers) {:result :pass :path :unconditional}))
                                   {})]
                     (is (passes? (run (trials config 100) engine (get-in compiled [:properties 0 :property]))))
                     (is (some seq @seen))
                     (is (every? (fn [offers] (every? #(and (= :Offer (first %)) (f/bounded-priority? (second %))) offers))
                                 @seen))))
                 (testing "transparent refinements reuse their base"
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan-v3 'proposal-law [{:name 'proposal :type 'Proposal}
                                                                 {:name 'proposals :type '(List Proposal)}]
                                                  :unconditional {'Prio f/prio-refinement 'Proposal f/proposal-refinement}
                                                  (fn [values] (swap! seen conj values) {:result :pass :path :unconditional}))
                                   {})
                         domains (get-in compiled [:provenance :input-generators :laws 'proposal-law :domains])
                         valid? (fn [proposal] (and (= #{:op :priority} (set (keys proposal)))
                                                    (keyword? (:op proposal))
                                                    (f/bounded-priority? (:priority proposal))))]
                     (is (passes? (run (trials config 100) engine (get-in compiled [:properties 0 :property]))))
                     (is (every? (fn [[proposal proposals]] (and (valid? proposal) (every? valid? proposals))) @seen))
                     (is (= :fixed-map (get-in domains [0 :base-domain :kind])))
                     (is (= (first domains) (get-in domains [1 :item])))))
                 (testing "overrides take precedence over refinements"
                   (let [seen (atom [])
                         compiled (writ/law-properties
                                   (f/law-plan-v3 'sparse-priority [{:name 'n :type 'Int} {:name 'p :type 'Prio}]
                                                  :unconditional {'Prio f/prio-refinement}
                                                  (fn [values] (swap! seen conj values) {:result :pass :path :unconditional}))
                                   {:binding-generators {'sparse-priority {'p (gen/just 7.25)}}})]
                     (is (passes? (run (trials config 10) engine (get-in compiled [:properties 0 :property]))))
                     (is (every? (fn [[n p]] (and (integer? n) (= 7.25 p))) @seen)))))))

(defn writ-v3-refinement-failures-shrink-inside-the-declared-range [config]
  (each-engine config #(check/supports? % :shrinking)
               (fn [engine]
                 (let [result (run (trials config 10) engine
                                   (get-in (writ/law-properties
                                            (f/law-plan-v3 'planted-priority [{:name 'p :type 'Prio}] :unconditional
                                                           {'Prio f/prio-refinement}
                                                           (fn [[p]]
                                                             (when-not (f/bounded-priority? p)
                                                               (throw (ex-info "invalid refined priority" {})))
                                                             {:result :fail :path :unconditional}))
                                            {})
                                           [:properties 0 :property]))]
                   (is (= :fail (:status result)))
                   (is (f/bounded-priority? (get-in (cause-data result) [:input 'p]))))
                 (let [result (run (trials config 100) engine
                                   (get-in (writ/law-properties
                                            (f/law-plan-v3 'planted-proposals [{:name 'proposals :type '(List Proposal)}]
                                                           :unconditional {'Prio f/prio-refinement 'Proposal f/proposal-refinement}
                                                           (fn [[proposals]]
                                                             {:result (if (seq proposals) :fail :pass) :path :unconditional}))
                                            {})
                                           [:properties 0 :property]))
                       minimized (get-in (cause-data result) [:input 'proposals])]
                   (is (= :fail (:status result)))
                   (is (= 1 (count minimized)))
                   (is (every? #(and (keyword? (:op %)) (f/bounded-priority? (:priority %))) minimized))))))

(defn implication-coverage-counts-semantic-paths [config]
  (each-engine config any?
               (fn [engine]
                 (let [property (get-in (writ/law-properties
                                         (f/law-plan-v2 'positive-is-nonzero [{:name 'n :type 'Int}] :implication {}
                                                        (fn [[n]] (if (pos? n)
                                                                    {:result :pass :path :hypothesis-true}
                                                                    {:result :discard :path :hypothesis-false})))
                                         {:input-generators {'positive-is-nonzero (gen/tuple (gen/integer -1000 1000))}})
                                        [:properties 0])
                       evidence (writ/law-coverage property (merge {:seed 424242 :trials 60} (:run-opts config) {:engine engine})
                                                   {:min-hypothesis-true 1 :min-hypothesis-false 1
                                                    :min-conclusion-checks 1 :max-discard-ratio 0.95})
                       {:keys [hypothesis-true hypothesis-false conclusion-checks conclusion-passed conclusion-failed]}
                       (:counts evidence)]
                   (is (:passed? evidence))
                   (is (= :generation-only (:scope evidence)))
                   (is (= :pass (get-in evidence [:run :status])))
                   (is (= (get-in evidence [:run :counts :passed]) (+ hypothesis-true hypothesis-false)))
                   (is (pos? hypothesis-true))
                   (is (pos? hypothesis-false))
                   (is (= hypothesis-true conclusion-checks conclusion-passed))
                   (is (zero? conclusion-failed))
                   (is (= 4 (count (:checks evidence)))))
                 (testing "an unmet requirement is a verdict on the evidence"
                   (let [property (get-in (writ/law-properties
                                           (f/law-plan-v2 'never [{:name 'n :type 'Int}] :implication {}
                                                          (constantly {:result :discard :path :hypothesis-false}))
                                           {})
                                          [:properties 0])
                         evidence (writ/law-coverage property (merge {:seed 1 :trials 10} (:run-opts config) {:engine engine})
                                                     {:min-conclusion-checks 1})]
                     (is (false? (:passed? evidence)))
                     (is (= [{:requirement :min-conclusion-checks :expected 1 :actual 0 :passed? false}]
                            (:checks evidence)))))
                 (testing "a conclusion failure is counted, not shrunk"
                   (let [property (get-in (writ/law-properties
                                           (f/law-plan-v2 'total [{:name 'n :type 'Int}] :unconditional {}
                                                          (constantly {:result :fail :path :unconditional}))
                                           {})
                                          [:properties 0])
                         evidence (writ/law-coverage property (merge {:seed 1 :trials 10} (:run-opts config) {:engine engine})
                                                     {:min-conclusion-checks 1})]
                     (is (:passed? evidence))
                     (is (pos? (get-in evidence [:counts :conclusion-failed])))))
                 (testing "an invalid evaluator path ends the coverage run"
                   (let [property (get-in (writ/law-properties
                                           (f/law-plan-v2 'bad [{:name 'n :type 'Int}] :implication {}
                                                          (constantly {:result :pass :path :hypothesis-false}))
                                           {})
                                          [:properties 0])]
                     (is (= :law-coverage-run-failed
                            (reason-of #(writ/law-coverage property (merge {:trials 1} (:run-opts config) {:engine engine})
                                                           {:min-conclusion-checks 1})))))))))

(defn behaviour-plans-run [config]
  (each-engine config any?
               (fn [engine]
                 (let [setups (atom 0)
                       teardowns (atom 0)
                       ok (writ/behavior-property f/behaviour-plan
                                                  {:setup #(swap! setups inc)
                                                   :execute (fn [_ input] {:input input})
                                                   :teardown (fn [_] (swap! teardowns inc))})]
                   (is (passes? (run (trials config 20) engine (:property ok))))
                   (is (pos? @setups))
                   (is (= @setups @teardowns)))
                 (let [bad (writ/behavior-property f/behaviour-plan
                                                   {:execute (fn [_ input] {:input (if (:active input) :wrong input)})})
                       result (run config engine (:property bad))]
                   (is (= :fail (:status result)))
                   (is (= "vibe.check.writ/behaviour-mismatch" (:vibe.check/origin (cause-data result))))
                   (is (true? (get-in result [:failure :minimal :bindings :input :active])))
                   (when (check/supports? engine :shrinking)
                     (is (= {:id 0 :active true} (get-in result [:failure :minimal :bindings :input]))))))))

(defn stateful-histories-project-as-writ-paths [config]
  (each-engine config state-machines?
               (fn [engine]
                 (let [traces (atom [])
                       machine {:initial-state 0
                                :max-steps 5
                                :rules [(sm/rule "counter/inc" (fn [n] (sm/entry! {:outcome :incremented :model-after (inc n)}) (inc n)))]}
                       prop (p/property {:id "writ/history" :bindings [] :requires #{:state-machine}}
                                        (fn [_] (swap! traces conj (writ/history->trace (sm/history! machine))) true))]
                   (is (passes? (run (trials config 5) engine prop)))
                   (is (seq @traces))
                   (is (every? #(and (= 1 (:writ/trace %)) (= :path (get-in % [:meta :kind]))
                                     (every? (fn [s] (= 'counter/inc (:step s))) (:states %)))
                               @traces))))))

;; -----------------------------------------------------------------------------

(def checks
  [#'behaviour-plans-derive-inputs-and-bracket-every-execution
   #'behaviour-failures-still-teardown-and-have-a-stable-origin
   #'behaviour-teardown-does-not-hide-the-primary-counterexample
   #'behaviour-teardown-failure-propagates-after-successful-execution
   #'behaviour-plans-are-validated
   #'successful-history-is-a-lossless-writ-path-projection
   #'invalid-histories-fail-before-projection
   #'rule-step-mapping-must-be-readable-symbols-and-one-to-one
   #'trace-metadata-is-portable-and-cannot-change-the-contract
   #'failure-projection-uses-only-the-confirmed-journal
   #'value-state-descriptors-compile-to-ordinary-state-machines
   #'invalid-value-state-descriptors-fail-before-resolution
   #'resolvers-are-checked
   #'value-state-graph-selection-is-explicit-when-ambiguous
   #'type-state-plans-compile-to-machines
   #'selected-type-state-plans-retain-selection-provenance
   #'generated-type-state-provenance-names-no-generators
   #'generated-type-state-argument-options-fail-before-callbacks
   #'malformed-type-state-plans-fail-before-callbacks-run
   #'writ-scalar-types-describe-their-domains
   #'binding-overrides-are-validated
   #'unsupported-binder-types-ask-for-an-explicit-input-generator
   #'writ-v3-validates-refinement-descriptors-before-execution
   #'law-plans-are-validated
   #'evaluator-verdicts-are-checked-inside-the-property
   #'law-coverage-requirements-are-validated])

(def engine-checks
  [#'engines-without-state-machines-refuse-writ-machines
   #'value-state-machines-run
   #'value-state-default-keeps-fail-with-structured-evidence-and-safe-journal
   #'value-state-operation-errors-remain-distinct
   #'resolved-operations-propagate-control-signals
   #'type-state-machines-run
   #'type-state-failures-have-stable-origins-and-safe-journals
   #'type-state-control-signals-propagate
   #'generated-type-state-arguments-are-drawn-without-entering-evidence
   #'generated-type-state-arguments-shrink
   #'writ-scalar-laws-run
   #'input-overrides-shape-law-inputs
   #'writ-law-failures-carry-the-binding-environment
   #'writ-v2-data-descriptors-derive-application-values
   #'structural-types-derive-portable-generators
   #'direct-recursive-writ-data-derives-bounded-trees
   #'derived-data-fields-shrink-inside-a-valid-constructor
   #'writ-v3-refinements-derive-bounded-doubles
   #'writ-v3-refinement-failures-shrink-inside-the-declared-range
   #'implication-coverage-counts-semantic-paths
   #'behaviour-plans-run
   #'stateful-histories-project-as-writ-paths])

(defmacro deftests
  "One deftest per check, the engine checks run against `config`."
  [config]
  `(do
     ~@(for [v checks :let [n (:name (meta v))]]
         `(deftest ~(symbol (str "writ-" n))
            (~(symbol "vibe.check.writ.suite" (str n)))))
     ~@(for [v engine-checks :let [n (:name (meta v))]]
         `(deftest ~(symbol (str "writ-" n))
            (~(symbol "vibe.check.writ.suite" (str n)) ~config)))))
