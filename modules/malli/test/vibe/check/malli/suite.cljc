(ns vibe.check.malli.suite
  "The Malli module's tests, written once and run against every engine a
  runner passes in `:engines`. Expectations depend only on what an engine
  reports: shrinking is checked on engines that offer :shrinking, and the
  leaf budget only on Hegel, the one engine that counts leaves exactly."
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [vibe.check :as check]
            [vibe.check.gen :as gen]
            [vibe.check.malli :as vm]
            [vibe.check.property :as p]
            [vibe.check.result :as r]))

(defn- caught [f]
  (try (f) nil (catch #?(:cljs :default :default Throwable) e e)))

(def refused-schemas
  [{:description "intersection schemas" :form [:and :int [:> 0]]
    :type ::vm/unsupported-schema :path []}
   {:description "regex schemas" :form [:* :int]
    :type ::vm/unsupported-schema :path []}
   {:description "predicate schemas" :form 'string?
    :type ::vm/unsupported-schema :path []}
   {:description "nonrecursive references" :form [:ref {:registry {::node :int}} ::node]
    :type ::vm/unsupported-schema :path [:registry ::node]}
   {:description "properties on a direct recursive reference"
    :form [:ref {:registry {::node [:or :nil [:vector [:ref ::node]]]} :title "node"} ::node]
    :type ::vm/unsupported-property :path [:properties :title]}
   {:description "properties on an outer recursive schema"
    :form [:schema {:registry {::node [:or :nil [:vector [:ref ::node]]]} :title "node"} [:ref ::node]]
    :type ::vm/unsupported-property :path [:properties :title]}
   {:description "properties on a recursive schema's root reference"
    :form [:schema {:registry {::node [:or :nil [:vector [:ref ::node]]]}} [:ref {:title "node"} ::node]]
    :type ::vm/unsupported-property :path [:child :properties :title]}
   {:description "properties on a recursive definition root"
    :form [:schema {:registry {::node [:or {:title "node"} :nil [:vector [:ref ::node]]]}} [:ref ::node]]
    :type ::vm/unsupported-property :path [:registry ::node :properties :title]}
   {:description "mutually recursive registries"
    :form [:schema {:registry {::left [:or :nil [:ref ::right]] ::right [:or :nil [:ref ::left]]}} [:ref ::left]]
    :type ::vm/unsupported-schema :path [:registry]}
   {:description "recursive definitions without a base branch"
    :form [:schema {:registry {::node [:or [:vector [:ref ::node]]]}} [:ref ::node]]
    :type ::vm/unsupported-schema :path [:registry ::node]}
   {:description "recursive definitions without a recursive branch"
    :form [:schema {:registry {::node [:or :nil :int]}} [:ref ::node]]
    :type ::vm/unsupported-schema :path [:registry ::node]}
   {:description "recursive definitions whose root is not :or"
    :form [:schema {:registry {::node [:vector [:ref ::node]]}} [:ref ::node]]
    :type ::vm/unsupported-schema :path [:registry ::node]}
   {:description "references outside the active recursive definition"
    :form [:schema {:registry {::node [:or :nil [:ref {:registry {::foreign :int}} ::foreign]
                                       [:vector [:ref ::node]]]}}
           [:ref ::node]]
    :type ::vm/unsupported-schema :path [:registry ::node :children 1]}
   {:description "unsupported schemas inside a recursive branch"
    :form [:schema {:registry {::node [:or :nil [:vector [:and :int [:ref ::node]]]]}} [:ref ::node]]
    :type ::vm/unsupported-schema :path [:registry ::node :children 1 :child]}
   {:description "custom generator properties" :form [:vector [:string {:gen/elements ["x"]}]]
    :type ::vm/unsupported-property :path [:child :properties :gen/elements]}
   {:description "registries on otherwise supported schemas" :form [:int {:registry {::value :int}}]
    :type ::vm/unsupported-property :path [:properties :registry]}
   {:description "open maps" :form [:map [:x :int]]
    :type ::vm/unsupported-schema :path []}
   {:description "default map entries" :form [:map {:closed true} [::m/default :int]]
    :type ::vm/unsupported-schema :path [:keys ::m/default]}
   {:description "integer bounds no engine can draw" :form [:int {:min 0 :max 9223372036854775808N}]
    :type ::vm/invalid-property :path []}
   {:description "negative collection bounds" :form [:vector {:min -1} :boolean]
    :type ::vm/invalid-property :path []}
   {:description "inverted string bounds" :form [:string {:min 3 :max 2}]
    :type ::vm/invalid-property :path []}])

(defn unsupported-schemas-are-refused-when-the-generator-is-built []
  (doseq [{:keys [description form type path]} refused-schemas]
    (testing description
      (let [data (ex-data (caught #(vm/generator form)))]
        (is (= {:type type :path path :form (m/form form)}
               (select-keys data [:type :path :form])))))))

(defn adapter-config-is-validated []
  (is (= {:type ::vm/invalid-config :path [:config :size]}
         (select-keys (ex-data (caught #(vm/generator [:vector :int] {:size 4}))) [:type :path])))
  (is (= {:type ::vm/invalid-config :path [:config :max-depth]}
         (select-keys (ex-data (caught #(vm/generator [:vector :int] {:max-depth -1}))) [:type :path])))
  (is (= {:type ::vm/invalid-config :path [:config :max-leaves]}
         (select-keys (ex-data (caught #(vm/generator [:vector :int] {:max-leaves 0}))) [:type :path])))
  (is (= ::vm/invalid-schema (:type (ex-data (caught #(vm/generator [:no-such-schema])))))))

(defn generators-are-descriptions []
  (let [d (vm/generator [:tuple :int [:string {:max 3}]])]
    (is (gen/generator? d))
    (is (= d (gen/check-description! d)))))

;; -- Runs on each engine ------------------------------------------------------

(defn- run [config engine prop]
  (check/check (merge {:trials 100 :seed 20260805} (:run-opts config) {:engine engine}) prop))

(defn- passes? [result]
  (and (= [] (r/explain-run result)) (= :pass (:status result))))

(def nested
  [:map {:closed true}
   [:id [:int {:min 1 :max 9}]]
   [:payload [:tuple [:enum :left :right]
              [:vector {:min 1 :max 4} [:or :nil [:string {:min 1 :max 5}]]]]]
   [:flags [:set {:min 1 :max 2} :boolean]]
   [:attributes {:optional true} [:map-of {:max 2} [:enum :x :y] [:double {:min -1.0 :max 1.0}]]]])

(defn nested-values-are-valid [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (let [valid? (m/validator nested)
            seen (atom 0)]
        (is (passes? (run config engine
                          (p/for-all {:id "malli/nested"} [v (vm/generator nested)]
                            (swap! seen inc)
                            (valid? v)))))
        (is (pos? @seen))))))

(defn bounds-are-honoured [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (is (passes? (run config engine
                        (p/for-all {:id "malli/bounds"}
                          [v (vm/generator [:tuple
                                                      [:int {:min -3 :max 7}]
                                                      [:double {:min -2.5 :max 4.5}]
                                                      [:string {:min 2 :max 6}]
                                                      [:sequential {:min 1 :max 3} :boolean]
                                                      [:map-of {:min 1 :max 2} [:enum :a :b] :nil]])]
                          (let [[i d s q mo] v
                                cps (gen/string->codepoints s)]
                            (and (<= -3 i 7) (<= -2.5 d 4.5)
                                 (<= 2 (count cps) 6) (every? #(<= % 0xFFFF) cps)
                                 (<= 1 (count q) 3) (<= 1 (count mo) 2))))))))))

(defn default-max-size-bounds-unbounded-collections [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (is (passes? (run config engine
                        (p/for-all {:id "malli/default-max-size"}
                          [v (vm/generator [:vector :boolean] {:default-max-size 3})]
                          (<= (count v) 3))))))))

(defn absent-optional-keys-differ-from-present-nil [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (let [seen (atom #{})]
        (is (passes? (run config engine
                          (p/for-all {:id "malli/optional"}
                            [v (vm/generator [:map {:closed true} [:value {:optional true} [:maybe [:= :present]]]])]
                            (swap! seen conj (cond (not (contains? v :value)) :absent
                                                   (nil? (:value v)) :present-nil
                                                   :else :present-value))
                            true))))
        (is (= #{:absent :present-nil :present-value} @seen))))))

(defn engines-shrink-through-the-adapter [config]
  (doseq [engine (:engines config)
          :when (contains? (:capabilities engine) :shrinking)]
    (testing (str "on " (:id engine))
      (let [result (run config engine
                        (p/for-all {:id "malli/shrink"} [x (vm/generator [:int {:min 0 :max 100}])]
                          (< x 10)))]
        (is (= [] (r/explain-run result)))
        (is (= :fail (:status result)))
        (is (= {:x 10} (get-in result [:failure :minimal :bindings])))))))

(def tree
  [:schema {:registry {::tree [:or [:= :leaf] [:tuple [:= :node] [:ref ::tree] [:ref ::tree]]]}}
   [:ref ::tree]])

(defn- depth [t] (if (vector? t) (inc (max (depth (nth t 1)) (depth (nth t 2)))) 0))

(defn recursive-schemas-generate-bounded-trees [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (let [valid? (m/validator tree)
            depths (atom #{})]
        (is (passes? (run config engine
                          (p/for-all {:id "malli/leaf-only"} [t (vm/generator tree {:max-depth 0})]
                            (= :leaf t)))))
        (is (passes? (run (assoc-in config [:run-opts :trials] 200) engine
                          (p/for-all {:id "malli/tree"} [t (vm/generator tree {:max-depth 5 :max-leaves 64})]
                            (swap! depths conj (depth t))
                            (and (valid? t) (<= (depth t) 5))))))
        (is (some pos? @depths) "some trees nest")))))

(defn hegel-honours-the-leaf-budget [config]
  (doseq [engine (:engines config)
          :when (= :hegel (:id engine))]
    (is (passes? (run config engine
                      (p/for-all {:id "malli/leaf-budget"} [t (vm/generator tree {:max-depth 5 :max-leaves 1})]
                        (= :leaf t)))))))

(defn failures-replay-portably [config]
  (doseq [engine (:engines config)]
    (testing (str "on " (:id engine))
      (let [prop (p/for-all {:id "malli/replay"} [v (vm/generator [:vector [:int {:min 0 :max 9}]])]
                   (< (reduce + 0 v) 20))
            result (run config engine prop)]
        (is (= :fail (:status result)))
        (is (= :reproduced (:status (check/replay-portable prop (check/portable-example result)))))))))

(def checks
  [#'unsupported-schemas-are-refused-when-the-generator-is-built
   #'adapter-config-is-validated
   #'generators-are-descriptions])

(def engine-checks
  [#'nested-values-are-valid
   #'bounds-are-honoured
   #'default-max-size-bounds-unbounded-collections
   #'absent-optional-keys-differ-from-present-nil
   #'engines-shrink-through-the-adapter
   #'recursive-schemas-generate-bounded-trees
   #'hegel-honours-the-leaf-budget
   #'failures-replay-portably])

(defmacro deftests
  "One deftest per check, the engine checks run against `config`."
  [config]
  `(do
     ~@(for [v checks :let [n (:name (meta v))]]
         `(deftest ~(symbol (str "malli-" n))
            (~(symbol "vibe.check.malli.suite" (str n)))))
     ~@(for [v engine-checks :let [n (:name (meta v))]]
         `(deftest ~(symbol (str "malli-" n))
            (~(symbol "vibe.check.malli.suite" (str n)) ~config)))))
