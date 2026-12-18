(ns vibe.check.event-contract
  "Versioned operation-event contracts: named, revisioned profiles of the
  events a producer emits, checked explicitly.

  vibe.check is the steward of the existing `hegel.operation-events` revision
  \"1\" contract, which it took over from jolt-hegel's hegel.event-contract. A
  format id names a wire contract, not the library that implements its rules,
  so the id and revision are unchanged and existing journals, fixtures and
  replay artifacts stay valid. A genuinely different schema would get a new id
  with its own revisions and an explicit converter; ids are never silent
  aliases of each other.

    (require '[vibe.check.event-contract :as events])

    (events/validate! events/hegel-operation-events
                      {:contract-id \"hegel.operation-events\"
                       :contract-revision \"1\"
                       :events [...]})

  Trace rules (vibe.check.trace) know nothing about contracts. A contract is a
  plain map that names an identity and builds the trace rules for it, and
  validating against one is always a separate, explicit step:

    {:contract-id       \"hegel.operation-events\"
     :contract-revision \"1\"
     :defaults          {:max-events 256 :sequence-start 1}
     :rules             (fn [opts] [trace-rule ...])}

  Invalid options, an envelope with another identity and a malformed envelope
  are usage errors: inside a property the run ends as :error, never :fail.
  Event failures keep vibe.check.trace's taxonomy and bounded evidence."
  (:require [vibe.check.host :as host]
            [vibe.check.internal.event-id :as event-id]
            [vibe.check.internal.validation :as validation]
            [vibe.check.property :as property]
            [vibe.check.trace :as trace]))

(def option-keys #{:max-events :sequence-start})

(defn- shape-rule []
  (trace/rule
   :hegel.operation-events/shape
   (fn [events]
     (every?
      (fn [event]
        (and (map? event)
             (integer? (:seq event))
             (some? (event-id/key (:operation-id event)))
             (contains? #{:invoke :return :throw} (:phase event))
             (or (not= :invoke (:phase event))
                 (and (contains? event :operation)
                      (contains? event :parent-operation-id)
                      (or (nil? (:parent-operation-id event))
                          (some? (event-id/key (:parent-operation-id event))))
                      (contains? event :context-id)))))
      events))))

(def hegel-operation-events
  "The `hegel.operation-events` revision \"1\" contract: contiguous :seq from
  :sequence-start, scalar operation ids, one invocation and one terminal per
  id, causal (not synchronous) parentage, canonical causal links and coherent
  contexts. See docs/EVENT_CONTRACT.md."
  {:contract-id "hegel.operation-events"
   :contract-revision "1"
   :defaults {:max-events trace/default-max-events :sequence-start 1}
   :rules (fn [{:keys [sequence-start]}]
            [(shape-rule)
             (trace/contiguous-sequence :hegel.operation-events/sequence sequence-start)
             (trace/closed-lifecycles :hegel.operation-events/lifecycles)
             (trace/causal-parentage :hegel.operation-events/parentage)
             (trace/causal-links :hegel.operation-events/causal-links)
             (trace/context-coherence :hegel.operation-events/context)])})

(def contracts
  "The contracts vibe.check maintains."
  [hegel-operation-events])

(defn contract-identity
  "{:contract-id :contract-revision} of a contract or an envelope."
  [x]
  (select-keys x [:contract-id :contract-revision]))

(defn- contract! [contract]
  (when-not (and (map? contract)
                 (string? (:contract-id contract))
                 (string? (:contract-revision contract))
                 (map? (:defaults contract))
                 (fn? (:rules contract)))
    (validation/usage-error! ::invalid-contract
                             "expected an event contract such as vibe.check.event-contract/hegel-operation-events"
                             {}))
  contract)

(defn- options! [contract opts]
  (validation/reject-unknown-keys! ::invalid-options "event contract options" option-keys opts)
  (let [opts (merge (:defaults contract) opts)]
    (when-not (and (integer? (:max-events opts)) (pos? (:max-events opts)))
      (validation/usage-error! ::invalid-options
                               "event contract :max-events must be a positive integer" {}))
    (when-not (integer? (:sequence-start opts))
      (validation/usage-error! ::invalid-options
                               "event contract :sequence-start must be an integer" {}))
    opts))

(defn- contract-rules
  "The contract's trace rules for `opts`. A contract that builds no rules
  would accept every event vector, so anything but a non-empty sequence of
  trace rules is an invalid contract."
  [contract opts]
  (let [rules (host/try-catch-all
                ((:rules contract) opts)
                e
                (if (property/control-signal? e)
                  (throw e)
                  (throw (ex-info "an event contract's :rules builder threw"
                                  {:type ::invalid-contract
                                   validation/usage-key true
                                   :contract (contract-identity contract)}
                                  e))))]
    (when-not (and (sequential? rules) (seq rules) (every? trace/rule? rules))
      (validation/usage-error! ::invalid-contract
                               "an event contract's :rules must build a non-empty sequence of trace rules"
                               {:contract (contract-identity contract)}))
    (vec rules)))

(defn check-events!
  "Check a complete event vector against `contract` and return it unchanged.

  opts: :max-events (positive, default 256) and :sequence-start (integer,
  default 1: the start the producer promises, not the first event of a
  possibly truncated journal). Use this when the identity is known out of
  band; use `validate!` for an envelope that names its contract."
  ([contract events] (check-events! contract events {}))
  ([contract events opts]
   (let [contract (contract! contract)
         opts (options! contract opts)]
     (trace/check! events (contract-rules contract opts) {:max-events (:max-events opts)}))))

(defn- scalar-or-type
  "An identity field to report without echoing an arbitrary payload."
  [x]
  (if (or (string? x) (keyword? x) (integer? x) (nil? x)) x (str (type x))))

(defn validate!
  "Check an envelope against `contract` and return the same envelope.

  The envelope has exactly :contract-id, :contract-revision and :events, and
  its identity must equal the contract's. Another identity is refused, never
  inferred from the event shape or treated as an alias: the error names the
  identity supplied and the one expected, and does not echo the events. Then
  the events are checked as by `check-events!` with the same opts."
  ([contract envelope] (validate! contract envelope {}))
  ([contract envelope opts]
   (let [contract (contract! contract)
         expected (contract-identity contract)]
     (when-not (and (map? envelope)
                    (= #{:contract-id :contract-revision :events} (set (keys envelope))))
       (validation/usage-error! ::invalid-envelope
                                "an event envelope has exactly :contract-id, :contract-revision and :events"
                                {:expected expected
                                 :keys (when (map? envelope) (vec (sort-by str (keys envelope))))}))
     (when-not (= expected (contract-identity envelope))
       (validation/usage-error! ::unsupported-contract
                                (str "envelope names contract " (pr-str (scalar-or-type (:contract-id envelope)))
                                     " revision " (pr-str (scalar-or-type (:contract-revision envelope)))
                                     ", not " (:contract-id expected) " revision "
                                     (:contract-revision expected))
                                {:expected expected
                                 :supplied {:contract-id (scalar-or-type (:contract-id envelope))
                                            :contract-revision (scalar-or-type (:contract-revision envelope))}}))
     (check-events! contract (:events envelope) opts)
     envelope)))
