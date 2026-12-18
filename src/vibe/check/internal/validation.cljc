(ns vibe.check.internal.validation
  "Small portable mechanics for public usage validation.

  A usage error is a broken test definition, never a property verdict: its
  ex-data carries :vibe.check/usage-error? true, the property context rethrows
  it, and engines end the run as :error (see vibe.check.property/stop-signal?).
  Callers keep their own namespace-specific error types and messages.")

(def usage-key :vibe.check/usage-error?)

(defn usage-error!
  [type message data]
  (throw (ex-info message (assoc data :type type usage-key true))))

(defn require-map!
  ([type label value] (require-map! type label value {}))
  ([type label value data]
   (when-not (map? value)
     (usage-error! type (str label " must be a map") (assoc data :value value)))
   value))

(defn reject-unknown-keys!
  ([type label allowed opts] (reject-unknown-keys! type label allowed opts {}))
  ([type label allowed opts data]
   (require-map! type label opts data)
   (when-let [unknown (seq (remove allowed (keys opts)))]
     (usage-error! type (str label " received unknown options")
                   (assoc data :unknown-keys (vec unknown))))
   opts))

(defn require-integer-range!
  [type option value minimum maximum]
  (when-not (and (integer? value) (<= minimum value maximum))
    (usage-error! type
                  (str (name option) " must be an integer from " minimum
                       " through " maximum)
                  {option value :minimum minimum :maximum maximum}))
  value)
