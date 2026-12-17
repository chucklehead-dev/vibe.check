(ns vibe.check.report
  "Reading run results as a test suite: how each status counts, a readable
  explanation, and a counting runner for suites without a test framework.

  How a run counts (`outcome`):

    :pass         -> :pass
    :fail         -> :fail
    :exhausted    -> :fail   too few valid trials is not a pass
    :error        -> :error  a broken definition or engine, never a verdict
    :unsupported  -> :fail by default, or :skip with {:on-unsupported :skip}

  An unsupported run fails by default so that a suite never goes green
  because its engine silently could not run a property. Choose :skip when one
  suite runs on several engines and some of them lack a capability on purpose.

  Ported in spirit from jolt-hegel's counting runner, which stays as it is
  there; this one reads vibe.check run results from any engine."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [vibe.check.evidence :as evidence]
            [vibe.check.host :as host]
            [vibe.check.internal.validation :as validation]
            [vibe.check.result :as result]))

(def unsupported-policies #{:fail :skip})

(defn- on-unsupported [opts]
  (let [policy (get opts :on-unsupported :fail)]
    (when-not (contains? unsupported-policies policy)
      (validation/usage-error! ::invalid-option ":on-unsupported must be :fail or :skip"
                               {:on-unsupported policy}))
    policy))

(defn outcome
  "How a suite should count `run`: :pass, :fail, :error or :skip. A value that
  is not a conforming run result counts as :error."
  ([run] (outcome run {}))
  ([run opts]
   (let [policy (on-unsupported opts)]
     (if-not (result/run? run)
       :error
       (case (:status run)
         :pass :pass
         :fail :fail
         :exhausted :fail
         :error :error
         :unsupported (if (= :skip policy) :skip :fail))))))

;; ---------------------------------------------------------------------------
;; Text

(defn- show [value]
  #?(:jank (pr-str value)
     :default (binding [*print-length* 32 *print-level* 8] (pr-str value))))

(defn- engine-name [run]
  (let [{:keys [id host]} (:engine run)]
    (str (when id (name id)) (when host (str " on " (name host))))))

(defn headline
  "One line: status, property origin, engine and counts."
  [run]
  (if-not (map? run)
    (str "ERROR not a run result: " (show run))
    (let [{:keys [requested trials passed discarded]} (:counts run)]
      (str (str/upper-case (name (or (:status run) :unknown)))
           " " (get-in run [:property :origin])
           " (" (engine-name run) ")"
           (case (:status run)
             :pass (str ", " passed " passing trials"
                        (when (= :search-space (:completion run)) ", every input tried")
                        (when (pos? (or discarded 0)) (str ", " discarded " discarded")))
             :fail (str " after " trials " trials")
             :exhausted (str ", " passed " of " requested " valid trials, "
                             discarded " discarded")
             "")))))

(defn- cause-line [{:keys [kind type message data]}]
  (case kind
    :falsified "the property returned a falsy value"
    :thrown (if-let [origin (:vibe.check/origin data)]
              (str message " [" origin "]")
              (str "threw " type (when message (str ": " message))))
    (show kind)))

(defn details
  "Lines that explain `run` beyond its headline: evidence for a failure, the
  refusal for an unsupported run, the problem for an error, and warnings."
  [run]
  (let [lines
        (case (:status run)
          :fail
          (let [{:keys [original minimal]} (:failure run)
                seed (get-in run [:engine-data :seed])]
            (cond-> [(str "minimal: " (show (:bindings minimal)))
                     (str "cause: " (cause-line (:cause minimal)))]
              (not= (:bindings original) (:bindings minimal))
              (conj (str "original: " (show (:bindings original))))
              (some? seed) (conj (str "seed: " seed))
              (evidence/portable-example run)
              (conj "replay: (vibe.check/replay-portable prop (vibe.check/portable-example run))")))

          :exhausted
          [(str "discards: " (name (get-in run [:exhausted :discard]))
                " (assume! or a such-that generator rejected too many inputs)")]

          :unsupported
          (let [{:keys [phase capabilities operation generator reason]} (:unsupported run)]
            (cond-> [(str "the engine lacks " (if (seq capabilities) (show capabilities) "a generator")
                          " (" (name phase) ")")]
              operation (conj (str "operation: " operation))
              generator (conj (str "generator: " (show generator)))
              reason (conj (str "reason: " (show reason)))))

          :error
          (let [{:keys [phase message data]} (:error run)]
            (cond-> [(str "error (" (some-> phase name) "): " message)]
              (seq data) (conj (str "data: " (show data)))))

          [])]
    (into lines
          (for [{:keys [kind capabilities]} (:warnings run)]
            (str "warning: " (name kind) " " (show capabilities))))))

(defn explain
  "A readable, multi-line explanation of `run`."
  [run]
  (str/join "\n" (cons (headline run) (map #(str "  " %) (when (map? run) (details run))))))

;; ---------------------------------------------------------------------------
;; Counting runner

(defn- default-reporter [{:keys [description result exception]}]
  (if exception
    (println "ERROR" description (or (ex-message exception) (str exception))
             (show (ex-data exception)))
    (println (str description ": " (explain result)))))

(defn counting-runner
  "An isolated runner that counts outcomes without stopping at a failure.

  opts:
    :reporter        receives {:description :outcome :result} for every run,
                     or {:description :outcome :error :exception} when the
                     thunk threw; default prints `explain`
    :on-unsupported  :fail (default) or :skip"
  ([] (counting-runner {}))
  ([opts]
   (validation/reject-unknown-keys! ::invalid-option "counting-runner options"
                                    #{:reporter :on-unsupported} opts)
   (on-unsupported opts)
   (let [reporter (or (:reporter opts) default-reporter)]
     (when-not (fn? reporter)
       (validation/usage-error! ::invalid-option "counting-runner :reporter must be a function"
                                {:reporter reporter}))
     {:counts (atom {:runs 0 :pass 0 :fail 0 :error 0 :skip 0})
      :reporter reporter
      :options (select-keys opts [:on-unsupported])})))

(defn counts
  "{:runs :pass :fail :error :skip} so far."
  [runner]
  @(:counts runner))

(defn run-count [runner] (:runs (counts runner)))

(defn failure-count
  "Runs that failed or errored, including thunks that threw."
  [runner]
  (let [{:keys [fail error]} (counts runner)] (+ fail error)))

(defn passed?
  "True when the runner has recorded no failure and no error."
  [runner]
  (zero? (failure-count runner)))

(defn run!
  "Run one thunk that returns a run result (usually a call to
  vibe.check/check), report it and keep going. Returns the run result, or nil
  when the thunk threw."
  [runner description thunk]
  (when-not (fn? thunk)
    (validation/usage-error! ::invalid-run "counting runner needs a thunk that returns a run result"
                             {:description description}))
  (let [outcome* (host/try-catch-all {:result (thunk)} e {:exception e})
        event (if-let [e (:exception outcome*)]
                {:description description :outcome :error :exception e}
                {:description description
                 :outcome (outcome (:result outcome*) (:options runner))
                 :result (:result outcome*)})]
    (swap! (:counts runner) #(-> % (update :runs inc) (update (:outcome event) inc)))
    ((:reporter runner) event)
    (:result outcome*)))
