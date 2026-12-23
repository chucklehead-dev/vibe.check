(ns vibe.check.engine.hegel-clj
  "The hegel-clj engine for vibe.check: Hegel on the JVM through Kyle
  Kingsbury's hegel-clj (https://github.com/aphyr/hegel-clj), which wraps
  hegel-java.

    (require '[vibe.check :as check]
             '[vibe.check.engine.hegel-clj :as hegel-clj])

    (check/check {:engine hegel-clj/engine :trials 500} prop)

  hegel-clj runs only on the JVM and needs Java 22 or later, because hegel-java
  reaches libhegel through the Foreign Function and Memory API. hegel-java
  0.11.1 bundles libhegel 0.51.0 for Linux amd64/arm64, Windows amd64/arm64 and
  macOS arm64, so nothing needs installing there. On any other platform,
  Intel macOS included, set HEGEL_LIBHEGEL_PATH to a libhegel 0.51.0 library
  file; see the module README.

  This is the first backend that was not extracted from jolt-hegel. It shares
  Hegel's search and shrinking with the jolt-hegel engine, but not its
  bindings: hegel-java 0.11 has no events or observations, so the engine does
  not offer them, and its native replay uses hegel-java's reproduce blobs, not
  jolt-hegel replay bundles."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hegel-clj.core :as h]
            [hegel-clj.generator :as g]
            [vibe.check.engine :as engine]
            [vibe.check.gen :as gen]
            [vibe.check.property :as property]
            [vibe.check.stateful :as stateful])
  (:import (dev.hegel AssumeRejected Database Generators HegelException Hegel Reporter
                      RunStatus Settings TestCase Verbosity)
           (dev.hegel.generators TextGenerator)
           (java.util Properties)))

;; ---------------------------------------------------------------------------
;; Generators

(defn- composite
  "A hegel-java composite generator. hegel-clj's composite-fn logs every
  exception a draw throws, including hegel-java's ordinary StopTest when a
  test case runs out of data, so build one directly."
  [f]
  (Generators/composite (reify java.util.function.Function
                          (apply [_ tc] (f tc)))))

(defn- recursive
  "hegel-java has no bounded recursive generator, so draw the tree from
  composites: a node at depth max-depth, or once max-leaves leaves are drawn,
  is a leaf; any other node is a leaf or a branch, as Hegel chooses (shrinking
  towards leaves). The leaf count lives in a thread-local for the value being
  drawn, so nested and concurrent draws keep their own counts."
  [leaf branch-fn {:keys [max-depth max-leaves]}]
  (let [leaves (ThreadLocal.)
        nodes (atom {})
        node (fn node [depth]
               (or (get @nodes depth)
                   (let [branch (delay (branch-fn (node (inc depth))))
                         n (composite
                            (fn [^TestCase tc]
                              (let [count (.get leaves)]
                                (if (or (>= depth max-depth) (>= @count max-leaves)
                                        (not (.draw tc (g/boolean))))
                                  (do (vswap! count inc) (.draw tc leaf))
                                  (.draw tc @branch)))))]
                     (swap! nodes assoc depth n)
                     n)))
        root (node 0)]
    (composite
     (fn [^TestCase tc]
       (let [outer (.get leaves)]
         (.set leaves (volatile! 0))
         (try (.draw tc root)
              (finally (.set leaves outer))))))))

(def compilers
  {;; g/integer is 32-bit; vibe.check integers are 64-bit.
   :integer (fn [[_ lo hi] _] (g/long lo hi))
   :boolean (fn [_ _] (g/boolean))
   :double (fn [[_ {:keys [min max nan? infinity?]}] _]
             (g/double (cond-> {:nan? (boolean nan?) :infinity? (boolean infinity?)}
                         (some? min) (assoc :min min)
                         (some? max) (assoc :max max))))
   ;; hegel-java's text never contains surrogates.
   :string (fn [[_ {:keys [min-codepoint max-codepoint] :as opts}] _]
             (.codepoints ^TextGenerator (g/string (select-keys opts [:min-size :max-size]))
                          (int (or min-codepoint 0))
                          (int (or max-codepoint gen/max-codepoint))))
   :elements (fn [[_ values] _] (g/sampled-from values))
   :just (fn [[_ value] _] (g/just value))
   :one-of (fn [[_ ds] walk] (g/one-of (mapv walk ds)))
   :map-of (fn [[_ kd vd opts] walk] (g/map opts (walk kd) (walk vd)))
   :recursive (fn [[_ leaf branch-fn opts] walk]
                (recursive (walk leaf)
                           (fn [subtree] (walk (branch-fn (gen/native :hegel-clj subtree))))
                           (merge gen/default-recursion opts)))
   :tuple (fn [[_ & ds] walk] (g/tuple* (mapv walk ds)))
   :vector (fn [[_ d opts] walk] (g/vector (or opts {}) (walk d)))
   :set (fn [[_ d opts] walk] (g/set (or opts {}) (walk d)))
   :hash-map (fn [[_ m] walk]
               (if (empty? m)
                 (g/just {})
                 (g/hmap (into {} (map (fn [[k d]] [k (walk d)])) m))))
   :fmap (fn [[_ f d] walk] (g/fmap f (walk d)))
   :bind (fn [[_ d f] walk] (g/bind (fn [v] (walk (f v))) (walk d)))
   :such-that (fn [[_ pred d] walk] (g/filter (fn [v] (boolean (pred v))) (walk d)))
   :native (gen/native-compiler :hegel-clj)})

(defn compile-generator [d] (gen/compile-with :hegel-clj compilers d))

;; ---------------------------------------------------------------------------
;; Version

(defn- maven-version
  "The version a library's jar records, or nil when it was loaded from source."
  [group artifact]
  (when-let [r (io/resource (str "META-INF/maven/" group "/" artifact "/pom.properties"))]
    (with-open [in (io/input-stream r)]
      (.getProperty (doto (Properties.) (.load in)) "version"))))

(def ^:private library-versions
  {:hegel-clj (maven-version "com.aphyr" "hegel-clj")
   :hegel-java (maven-version "dev.hegel" "hegel")})

(def engine-version
  "hegel-clj and hegel-java versions. Native replay refuses a reference recorded
  under another version, because a reproduce blob is only meaningful to the
  hegel-java that wrote it."
  (str "hegel-clj/" (or (:hegel-clj library-versions) "unknown")
       " hegel-java/" (or (:hegel-java library-versions) "unknown")))

(defn- capabilities-for
  "What the engine offers with these library versions. A library loaded from
  source records no version, and two \"unknown\" builds cannot be told apart,
  so native replay is offered only when both versions are known."
  [versions]
  (cond-> #{:draw-during-trial :target :assume :state-machine :shrinking :portable-replay}
    (and (:hegel-clj versions) (:hegel-java versions)) (conj :native-replay)))

(def capabilities (capabilities-for library-versions))

;; ---------------------------------------------------------------------------
;; Running

(defn- control?
  "hegel-java's own control flow, which a property body must not turn into a
  failing trial: assumption rejections, the end of a test case's data, and
  engine errors."
  [e]
  (or (instance? AssumeRejected e)
      (instance? HegelException e)
      (= "dev.hegel.StopTest" (.getName (class e)))))

(defn- stop-signal
  "The vibe.check stop signal in `e` or its causes, if any."
  [e]
  (some #(when (property/stop-signal? %) %) (take-while some? (iterate ex-cause e))))

(defn- failure-origin
  "A stable origin for a failing trial, so the error message hegel-java keeps
  does not depend on generated data."
  [{:keys [cause]}]
  (if (= :falsified (:kind cause))
    "vibe.check/falsified"
    (or (get-in cause [:data :vibe.check/origin]) (str (:type cause)))))

(defn- fresh-state []
  {:counters (atom {:trials 0 :passed 0 :discarded 0 :assumption-rejections 0})
   :used (atom #{})
   :stopped (atom nil)
   :first-failure (atom nil)})

(defn- draw [d label]
  (let [gen (compile-generator d)]
    (if label (h/draw! (str label) gen) (h/draw! gen))))

(def ^:private trial-ops
  {:draw-during-trial draw
   ;; hegel-clj has no native state machine: the portable driver draws the
   ;; steps and rule choices through hegel-java.
   :state-machine (fn [machine] (stateful/run-with-draw draw machine))
   :target (fn [score label]
             (if (some? label)
               (h/target! (double score) label)
               (h/target! (double score))))})

(defn- case-fn
  "The function hegel-clj runs once per test case."
  [prop compiled {:keys [counters used stopped first-failure]}]
  (let [ops (assoc trial-ops
                   :assume (fn [c]
                             (when-not c (swap! counters update :assumption-rejections inc))
                             (h/assume! (boolean c))))]
    (fn [_test-case]
      ;; After a stop signal the run's outcome is decided. Remaining cases pass
      ;; without work while hegel-java finishes.
      (when-not @stopped
        (swap! counters update :trials inc)
        (try
          (let [bindings (reduce (fn [m [k gen]] (assoc m k (h/draw! (name k) gen))) {} compiled)
                trial (property/evaluate-trial prop bindings
                                               {:engine :hegel-clj :ops ops
                                                :capabilities capabilities
                                                :used used :propagate? control?})]
            (case (:outcome trial)
              :pass (swap! counters update :passed inc)
              :fail (do (compare-and-set! first-failure nil trial)
                        (throw (ex-info "vibe.check trial failed"
                                        {::trial trial :vibe.check/origin (failure-origin trial)})))))
          (catch AssumeRejected e
            (swap! counters update :discarded inc)
            (throw e))
          (catch Throwable e
            (if-let [signal (stop-signal e)]
              ;; Returning normally keeps a stop out of hegel-java's shrinker.
              (reset! stopped signal)
              (throw e))))))))

(defn- settings-map [{:keys [trials seed]}]
  (cond-> {:test-cases (engine/requested-trials {:trials trials})
           :database (Database/disabled)
           :report-multiple-failures? false
           :verbosity :quiet}
    seed (assoc :seed (long seed))))

(defn- exhausted?
  "hegel-java ends a run that rejects too much with an error: the FilterTooMuch
  health check, or Unsatisfiable when no input could ever be valid."
  [{:keys [status error]}]
  (and (= :error status)
       (some? error)
       (or (str/includes? error "FilterTooMuch")
           (str/starts-with? error "Unsatisfiable"))))

(def ^:private engine-info {:id :hegel-clj :version engine-version})

(defn- native-reference [prop failure]
  (when-let [blob (when (contains? capabilities :native-replay) (:reproduce-blob failure))]
    {:vibe.check/native-reference 1
     :engine engine-info
     :property (:property (engine/base-result engine-info prop))
     :reproduce-blob blob}))

(defn- run [prop compiled opts]
  (let [{:keys [counters used stopped first-failure] :as state} (fresh-state)
        base (engine/base-result engine-info prop)
        native (try
                 (h/test-fn! (settings-map opts) (case-fn prop compiled state))
                 (catch Throwable e e))
        discard-class #(if (pos? (:assumption-rejections @counters)) :assumption :generator)
        partial
        (cond
          @stopped (engine/stop-result engine-info prop @stopped)

          (instance? Throwable native)
          (engine/error-result engine-info prop :run (or (ex-message native) (str (class native)))
                               {:type (str (class native))})

          (exhausted? native)
          (assoc base :status :exhausted :discards :all :exhausted {:discard (discard-class)})

          (= :error (:status native))
          (engine/error-result engine-info prop :run (str (:error native))
                               {:health-check-failed? (:health-check-failed? native)})

          (= :failed (:status native))
          (let [failure (first (:failures native))
                minimal (::trial (ex-data (:exception failure)))
                original (or @first-failure minimal)
                reference (native-reference prop failure)]
            (if minimal
              (cond-> (assoc base :status :fail :failure {:original original :minimal minimal})
                reference (assoc :replay {:native reference}))
              ;; The failure did not come from a property trial: a generator or
              ;; hegel-clj itself threw.
              (engine/error-result engine-info prop :run
                                   (or (some-> (:exception failure) ex-message) "run failed")
                                   {:type (some-> (:exception failure) class str)})))

          :else
          ;; hegel-java's test-cases counts valid cases, so a passing run reaches
          ;; the request unless Hegel exhausted every distinct input first.
          (assoc base :status :pass
                 :completion (if (>= (:passed @counters) (engine/requested-trials opts))
                               :trials :search-space)))
        counts (select-keys @counters [:trials :passed :discarded])]
    (engine/finish prop
                   (cond-> (assoc partial :counts counts)
                     (and (not= :all (:discards partial)) (pos? (:discarded counts)))
                     (assoc :discards :some))
                   @used)))

(defn- replay-native
  "Reproduce a failure from its hegel-java reproduce blob. hegel-clj 0.1.1's
  test-fn! accepts no reproduce option, so this calls hegel-java directly with
  the same test-case binding test-fn! makes."
  [prop {:keys [reproduce-blob]} _opts]
  (let [compiled (mapv (fn [[k d]] [k (compile-generator d)]) (:bindings prop))
        state (fresh-state)
        f (case-fn prop compiled state)
        settings (-> (Settings.)
                     (.database (Database/disabled))
                     (.verbosity Verbosity/QUIET)
                     (.reproduceFailure reproduce-blob))
        report (Hegel/run (fn [tc] (binding [h/*test-case* tc] (f tc)))
                          settings (Reporter/silent))
        trial (some-> (first (.failures report)) .exception ex-data ::trial)]
    (cond
      @(:stopped state) {:status :not-reproduced :stopped (ex-message @(:stopped state))}
      (and (= RunStatus/FAILED (.status report)) trial) {:status :reproduced :trial trial}
      :else {:status :not-reproduced})))

(def engine
  "The hegel-clj engine. Run options (:trials, :seed) go to vibe.check/check."
  {:id :hegel-clj
   :version engine-version
   :capabilities capabilities
   :compile compile-generator
   :run run
   :replay-native replay-native})
