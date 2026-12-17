# vibe.check test.check engine

`vibe.check.engine.test-check` runs vibe.check properties on
[test.check](https://github.com/clojure/test.check). It offers generated
bindings, `assume!`, shrinking and portable replay. Mid-trial draws, `target!`,
events, observations and native replay are unsupported: a property that
declares them is refused at preflight, and an undeclared call ends the run as
`:unsupported`, never `:fail`.

```clojure
{:deps {io.github.chucklehead-dev/vibe.check.engine-test-check
        {:git/url "https://github.com/chucklehead-dev/vibe.check.git"
         :git/sha "..."
         :deps/root "modules/engine-test-check"}}}
```

test.check has no discard budget of its own. The engine allows
`:max-discard-ratio` discarded attempts per requested valid trial (default 10)
before it reports `:exhausted`.

Run the tests with `bb test`, `jolt -M:test` or `clojure -M:test` in this
directory.
