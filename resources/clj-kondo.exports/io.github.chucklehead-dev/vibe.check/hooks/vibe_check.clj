(ns hooks.vibe-check
  (:require [clj-kondo.hooks-api :as api]))

(defn for-all
  "Expose (for-all opts [binding generator ...] body) as the function over a
  keyword binding map that the real macro builds."
  [{:keys [node]}]
  (let [[_ opts bindings & body] (:children node)
        pairs (partition 2 (:children bindings))
        property (api/list-node
                  (list* (api/token-node 'fn)
                         (api/vector-node
                          [(api/map-node [(api/keyword-node :keys)
                                          (api/vector-node (map first pairs))])])
                         ;; A property may ignore some generated inputs.
                         [(api/list-node
                           (list* (api/token-node 'let)
                                  (api/vector-node [(api/token-node '_)
                                                    (api/vector-node (map first pairs))])
                                  body))]))]
    {:node
     (api/list-node
      (list* (api/list-node
              [(api/token-node 'fn)
               (api/vector-node [(api/token-node '_opts) (api/token-node '&)
                                 (api/token-node '_generators)])
               property])
             opts
             (map second pairs)))}))

(defn try-catch-all
  "Expose the portable catch binding as an ordinary catch of the language's
  broadest type."
  [{:keys [node lang]}]
  (let [[_ try-form binding & catch-forms] (:children node)]
    {:node
     (api/list-node
      [(api/token-node 'try)
       try-form
       (api/list-node
        (list* (api/token-node 'catch)
               (if (= :cljs lang) (api/keyword-node :default) (api/token-node 'Throwable))
               binding
               catch-forms))])}))

(defn defspec
  "Expose (defspec name options? prop) as a def of a function, as the real
  macro defines one."
  [{:keys [node]}]
  (let [[_ name & args] (:children node)]
    {:node
     (api/list-node
      [(api/token-node 'def)
       name
       (api/list-node
        [(api/token-node 'fn)
         (api/vector-node [(api/token-node '&) (api/token-node '_overrides)])
         (api/list-node (list* (api/token-node 'do) args))])])}))
