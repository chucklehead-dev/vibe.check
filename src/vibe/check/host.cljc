(ns vibe.check.host
  "The small host seam vibe.check needs on Jolt, Babashka, JVM Clojure, CLR,
  jank and ClojureScript (nbb, compiled): which runtime is running, and how to catch every throwable."
  #?(:cljs (:require-macros [vibe.check.host])))

(defn runtime []
  #?(:cljr :clr
     :jolt :jolt
     :bb :bb
     :jank :jank
     :org.babashka/nbb :nbb
     :cljs :cljs
     :clj :jvm))

(defmacro try-catch-all
  "Evaluate `try-form`, catching the broad throwable type for the active host.

  Catch types are compiler syntax and cannot be chosen at run time, so this
  macro expands to an ordinary try/catch with the host's type. `try-form` is
  exactly one form; wrap several steps in `do` or `let`."
  [try-form binding & catch-forms]
  (list 'try
        try-form
        (list* 'catch
               ;; Compiled ClojureScript expands macros in Clojure on the JVM,
               ;; so the target comes from the compiler's environment, which
               ;; carries :ns only when compiling ClojureScript.
               (if (:ns &env)
                 :default
                 #?(:cljr 'System.Exception
                    :jank 'cpp/jank.runtime.object_ref
                    :cljs :default
                    :default 'Throwable))
               binding
               catch-forms)))

(defn throwable?
  "True when `value` is a throwable value on the active host."
  [value]
  #?(:cljr (instance? System.Exception value)
     :jank (some? (ex-data value))
     :cljs (instance? js/Error value)
     :default (instance? Throwable value)))

(defn unwrap-error
  "The error a body threw. nbb wraps an error that leaves interpreted code
  through a JavaScript caller, such as a promise callback, in a :sci/error
  carrying the original as its cause."
  [e]
  (let [cause (ex-cause e)]
    (if (and cause (= :sci/error (:type (ex-data e))))
      (recur cause)
      e)))
