(ns vibe.check.clojure-test
  "clojure.test integration: `check!` inside a deftest, and `defspec`.

    (require '[clojure.test :refer [deftest is use-fixtures]]
             '[vibe.check.clojure-test :as vct :refer [check! defspec]])

    (use-fixtures :once (vct/options-fixture {:engine test-check/engine}))

    (defspec roundtrip 200
      (prop/for-all {:id \"codec/roundtrip\"} [x (gen/integer 0 9)]
        (= x (decode (encode x)))))

    (deftest codec
      (check! {:trials 50}
        (prop/for-all {:id \"codec/sorted\"} [v (gen/vector (gen/integer 0 9))]
          (is (= (sort v) (decode (encode (sort v))))))))

  The engine comes from the options, or from vibe.check/with-options; the
  fixture above binds it for a whole namespace.

  clojure.test assertions inside a property body decide each trial. While a
  trial runs, its assertions are captured instead of reported: a failing `is`
  fails the trial, so the engine shrinks it, and only the minimal trial's
  failing assertions reach clojure.test. When a body makes no assertions, its
  return value decides as usual; when it makes any, the assertions decide and
  the return value is ignored. This capture happens through `check!`,
  `defspec` and `capture-assertions`; a property with `is` in it run through
  plain vibe.check/check reports every trial's assertions directly.

  Each run becomes clojure.test events as vibe.check.report/outcome says: one
  :pass, the minimal failing assertions (or one :fail) for a failure, a :fail
  for an exhausted or unsupported run, and an :error for an error run. Give
  {:on-unsupported :skip} to report an unsupported run as skipped instead."
  #?(:cljs (:require-macros [vibe.check.clojure-test]))
  (:require [clojure.string :as str]
            [clojure.test :as ct]
            [vibe.check :as check]
            [vibe.check.internal.validation :as validation]
            [vibe.check.report :as report]))

;; ---------------------------------------------------------------------------
;; Capturing assertions

(defn- nonpassing [reports]
  (filterv #(not= :pass (:type %)) reports))

(defn assertion-origin
  "A stable origin for the first failing assertion: where it is and what it
  asserts. Never :actual or :message, which can hold generated values and would
  split one bug into many."
  [reports]
  (let [[index event] (first (keep-indexed (fn [i e] (when (not= :pass (:type e)) [i e])) reports))
        assertion (cond
                    (contains? event :expected) (:expected event)
                    (contains? event :form) (:form event)
                    :else (symbol (str "assertion-" index)))]
    (str "vibe.check.clojure-test/"
         (when-let [line (:line event)] (str (:file event) ":" line ":"))
         (pr-str assertion))))

(defn capture-assertions
  "`prop` with a body whose clojure.test assertions decide each trial. A
  failing assertion throws ex-info with :vibe.check/origin and the trial's
  events under ::reports, so the failure shrinks like any other."
  [prop]
  (if (::captures? prop)
    prop
    (let [f (:fn prop)]
      (assoc prop
             ::captures? true
             :fn (fn [bindings]
                   (let [reports (atom [])
                         value (binding [ct/report (fn [event] (swap! reports conj event))]
                                 (f bindings))
                         events @reports]
                     (cond
                       (empty? events) value
                       (empty? (nonpassing events)) true
                       :else
                       (throw (ex-info "clojure.test assertion failed"
                                       {:type ::assertion-failed
                                        :vibe.check/origin (assertion-origin events)
                                        ::reports events})))))))))

;; ---------------------------------------------------------------------------
;; Reporting

(def report-keys
  "Options that shape reporting; they are not passed to the engine."
  #{:on-unsupported :file :line})

(defn- minimal-reports [run]
  (nonpassing (get-in run [:failure :minimal :cause :data ::reports])))

(defn- with-context [message run]
  (str (when-not (str/blank? message) (str message "\n")) (report/explain run)))

(defn- print-skip [run]
  (println "SKIP" (report/headline run))
  (doseq [line (report/details run)] (println " " line)))

(defn- skip! [run]
  ;; cljs.test has no *test-out*: its reports print through *print-fn*.
  #?(:cljs (print-skip run)
     :default (binding [*out* ct/*test-out*] (print-skip run))))

(defn report!
  "Publish `run` to clojure.test and return it. opts: :on-unsupported, and
  :file and :line for the events vibe.check reports itself."
  ([run] (report! {} run))
  ([opts run]
   (let [opts (merge check/*options* opts)
         where (select-keys opts [:file :line])
         event (fn [type actual]
                 (merge where
                        {:type type
                         :message (report/explain run)
                         :expected '(vibe.check/pass? run)
                         :actual actual}))]
     (case (report/outcome run opts)
       :pass (ct/report (merge where {:type :pass :message (report/headline run)}))
       :skip (skip! run)
       :fail (if-let [assertions (seq (minimal-reports run))]
               (doseq [e assertions]
                 (ct/report (update e :message with-context run)))
               (ct/report (event :fail (case (:status run)
                                         :fail (get-in run [:failure :minimal :bindings])
                                         :exhausted (select-keys run [:status :counts :exhausted])
                                         (select-keys run [:status :unsupported])))))
       :error (ct/report (event :error (if (map? run) (select-keys run [:status :error]) run))))
     run)))

;; ---------------------------------------------------------------------------
;; Running

(defn run
  "Run `prop` with its clojure.test assertions captured, without reporting.
  opts are vibe.check/check options; reporting options are dropped."
  [opts prop]
  (check/check (apply dissoc opts report-keys) (capture-assertions prop)))

(defn check-and-report!
  "Implementation of `check!`; public for its expansion."
  [opts prop]
  (report! opts (run opts prop)))

(defn- source-location
  "Where a macro call is, for the events vibe.check reports itself. `env` is
  the macro's &env: compiled ClojureScript expands macros on the JVM, where
  the file being compiled is the ClojureScript compiler's, not *file*."
  [env form]
  {:file (if (contains? env :ns)
           #?(:clj (some-> (resolve 'cljs.analyzer/*cljs-file*) deref str)
              :default nil)
           #?(:org.babashka/nbb (if (= *file* "NO_SOURCE_PATH") (str (ns-name *ns*)) *file*)
              :cljs nil
              :default (if (= *file* "NO_SOURCE_PATH") (str (ns-name *ns*)) *file*)))
   :line (or (:line (meta form)) 0)})

(defmacro check!
  "Check `prop` inside a deftest, report the run to clojure.test and return
  it. opts are vibe.check/check options plus :on-unsupported."
  ([prop] `(check-and-report! ~(source-location &env &form) ~prop))
  ([opts prop]
   `(check-and-report! (merge ~(source-location &env &form) ~opts) ~prop)))

(defn spec-options
  "Normalise defspec options: nil, a number of trials, or a map of check
  options. Public for `defspec` expansions."
  [x]
  (cond
    (nil? x) {}
    (integer? x) {:trials x}
    (map? x) x
    :else (validation/usage-error! ::invalid-options
                                   "defspec options must be nil, a number of trials or a map"
                                   {:options x})))

(defn run-spec
  "Run a defspec and return the run result, reporting it only when `overrides`
  has ::report, the location for its events. Public for `defspec` expansions:
  running and reporting here lets one evaluation of `options` serve both."
  [options prop overrides]
  (let [overrides (spec-options overrides)
        where (::report overrides)
        opts (merge (spec-options options) (dissoc overrides ::report))
        result (run opts prop)]
    (when where (report! (merge where opts) result))
    result))

(defn- defspec-form [where name options prop]
  `(defn ~(vary-meta name assoc
                      ::defspec true
                      :test `(fn [] (~name {::report ~where})))
     ([] (run-spec ~options ~prop nil))
     ([overrides#] (run-spec ~options ~prop overrides#))))

(defmacro defspec
  "Define a property as a clojure.test test, with test.check's defspec shape.

    (defspec name prop)
    (defspec name 500 prop)                  ; trials
    (defspec name {:trials 500 :seed 1} prop) ; any check options

  The result is a function: (name) or (name overrides) runs the property and
  returns the run result without reporting, where overrides is a number of
  trials or an options map. clojure.test runs it as a test and reports the
  run."
  ([name prop] (defspec-form (source-location &env &form) name nil prop))
  ([name options prop] (defspec-form (source-location &env &form) name options prop)))

(defn options-fixture
  "A clojure.test fixture that runs tests with `opts` as default check
  options, for example to choose the engine for a namespace:

    (use-fixtures :once (options-fixture {:engine test-check/engine}))"
  [opts]
  (fn [f] (check/with-options opts (f))))
