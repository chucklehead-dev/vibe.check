(ns vibe.check.test-async
  "`async` for the ClojureScript tests: cljs.test/async where clojure.test has
  it, and on cherry, whose clojure.test has no async but awaits a test that
  returns a promise, a promise that `done` resolves."
  #?(:cljs (:require-macros [vibe.check.test-async])))

(defmacro async
  "Like cljs.test/async: the test ends when the body calls `done`."
  [done & body]
  #?(:cherry `(js/Promise. (fn [~done] ~@body))
     :default `(cljs.test/async ~done ~@body)))
