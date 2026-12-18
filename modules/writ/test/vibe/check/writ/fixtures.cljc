(ns vibe.check.writ.fixtures
  "Writ descriptors and plans shaped like the ones Writ hands over. The tests
  need no Writ: like the adapter, they speak Writ's data contracts.")

(def history
  {:format :hegel/stateful-history
   :schema-version 1
   :stateful-step-count 50
   :rules [{:id "store/insert" :weight 1.0}
           {:id "store/revise" :weight 2.0}]
   :invariants ["receipt-consistent"]
   :max-entries 64
   :max-bytes 16384
   :events [{:rule "store/insert" :input nil :outcome :inserted :model-after {:revision 0}}
            {:rule "store/revise" :input {:expected 0} :outcome :updated
             :model-before {:revision 0} :model-after {:revision 1}}]})

(def behaviour-plan
  {:writ/behaviour-execution-plan 1
   :spec 'example.signup-spec
   :target 'example.signup
   :graph {:id 'signup :kind :behaviour}
   :input {:id 'Int :active 'Bool}
   :check! (fn [input trace]
             (if (= input (:input trace))
               {:result :pass :status :ok}
               {:result :fail :status :input-mismatch}))})

(def turnstile-descriptor
  {:writ/graph-descriptors 1
   :spec 'example.turnstile-spec
   :target 'example.turnstile
   :graphs
   [{:id 'turnstile
     :kind :value-state
     :operation {:name 'step :target 'example.turnstile}
     :states [[:Locked] [:Unlocked] [:Broken]]
     :events [[:Coin] [:Push] [:Kick] [:Repair]]
     :start [:Locked]
     :final [[:Locked]]
     :default-transition :keep
     :rules [{:id [[:Locked] [:Coin]] :from [:Locked] :event [:Coin] :to [:Unlocked]}
             {:id [[:Locked] [:Kick]] :from [:Locked] :event [:Kick] :to [:Broken]}
             {:id [[:Unlocked] [:Push]] :from [:Unlocked] :event [:Push] :to [:Locked]}
             {:id [[:Unlocked] [:Kick]] :from [:Unlocked] :event [:Kick] :to [:Broken]}]
     :path-constraints {:before [[[:Locked] [:Unlocked]]]}
     :capabilities #{:stepwise :exhaustive-domain}}]})

(defn turnstile-step [state event]
  (get {[[:Locked] [:Coin]] [:Unlocked]
        [[:Locked] [:Kick]] [:Broken]
        [[:Unlocked] [:Push]] [:Locked]
        [[:Unlocked] [:Kick]] [:Broken]}
       [state event] state))

(defn repair-unlocks [state event]
  (if (= [:Repair] event) [:Unlocked] (turnstile-step state event)))

(def type-state-descriptor
  {:writ/graph-descriptors 1
   :spec 'example.counter-spec
   :target 'example.counter
   :graphs
   [{:id 'counter
     :kind :type-state
     :states [{:id :low :type 'Low} {:id :high :type 'High}]
     :start [:low 'start-value]
     :final []
     :rules [{:id [:low 'step] :from :low
              :operation {:kind :target :name 'step :target 'example.counter
                          :arity 1 :state-position 0 :arguments []}
              :targets [:low :high]}
             {:id [:high 'step] :from :high
              :operation {:kind :target :name 'step :target 'example.counter
                          :arity 1 :state-position 0 :arguments []}
              :targets [:high]}]
     :invariants []
     :testing {:depth 3}
     :features #{}
     :execution :adapter-required
     :capabilities #{:declarative}}]})

(defn type-state-plan [apply!]
  {:writ/state-graph-explorer-plan 1
   :descriptor type-state-descriptor
   :graph 'counter
   :initial {:state :low :value [:Low 0]}
   :max-steps 3
   :states #{:low :high}
   :rules [{:id "step"
            :operation {:kind :target :name 'step :target 'example.counter
                        :arity 1 :state-position 0 :arguments []}
            :from #{:low :high}
            :apply! apply!}]})

(def generated-operation
  {:kind :target :name 'step :target 'example.counter
   :arity 2 :state-position 1 :arguments [{:kind :generated :type 'Int}]})

(defn generated-type-state-plan [apply!]
  {:writ/state-graph-explorer-plan 3
   :descriptor (-> type-state-descriptor
                   (assoc-in [:graphs 0 :features] #{:generated-arguments})
                   (update-in [:graphs 0 :rules]
                              (fn [rules] (mapv #(assoc % :operation generated-operation) rules))))
   :graph 'counter
   :initial {:state :low :value [:Low 0]}
   :max-steps 3
   :states #{:low :high}
   :selection {:scope :complete :operations ['step] :omitted []}
   :rules [{:id "step" :operation generated-operation :from #{:low :high} :apply! apply!}]})

(defn law-plan [id bindings evaluate!]
  {:writ/law-execution-plan 1 :spec 'shop.query-spec :target 'shop.query
   :laws [{:id id :bindings bindings :evaluate! evaluate!}]})

(defn law-plan-v2 [id bindings logic types evaluate!]
  {:writ/law-execution-plan 2 :spec 'shop.query-spec :target 'shop.query :types types
   :laws [{:id id :bindings bindings :logic {:kind logic} :evaluate! evaluate!}]})

(defn law-plan-v3 [id bindings logic types evaluate!]
  (assoc (law-plan-v2 id bindings logic types evaluate!) :writ/law-execution-plan 3))

(def prio-refinement
  {:kind :refinement :base 'Double :generate {:kind :range :min -1000.0 :max 1000.0}})

(def proposal-refinement
  {:kind :refinement :base {:op 'Keyword :priority 'Prio} :generate {:kind :base}})

(defn bounded-priority?
  "A finite double in Prio's range. JavaScript has one number type, so there
  a whole-valued double counts."
  [value]
  (and #?(:cljs (number? value) :default (double? value))
       (<= -1000.0 value 1000.0)))
