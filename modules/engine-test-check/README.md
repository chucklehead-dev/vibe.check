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
         :git/tag "v0.1.0"
         :deps/root "modules/engine-test-check"}}}
```

Run `clojure -X:deps git-resolve-tags` to add the tag's `:git/sha` (see
[installation](../../README.md#installation)).

test.check has no discard budget of its own. The engine allows
`:max-discard-ratio` discarded attempts per requested valid trial (default 10)
before it reports `:exhausted`.

Run the tests with `bb test`, `jolt -M:test` or `clojure -M:test` in this
directory.

## nbb

nbb bundles no test.check and cannot resolve Maven dependencies, so put
test.check's source on the classpath, with this module's `nbb/` directory
ahead of it:

```sh
nbb --classpath <vibe.check>/modules/engine-test-check/nbb:<test.check>/src/main/clojure:<vibe.check>/src:<vibe.check>/modules/engine-test-check/src your_test.cljs
```

`nbb/` holds one namespace, `clojure.test.check.random.longs`, which replaces
test.check's wrapper around `goog.math.Long`. nbb is an advanced-compiled
build, so the Closure library's method names are renamed and that wrapper
cannot call them. The replacement does the same 64-bit arithmetic on BigInt,
and a given seed draws the same values as on Babashka and the JVM. That holds
for seeds within JavaScript's safe integers, ±(2^53−1); vibe.check refuses a
larger seed on JavaScript hosts, since it would be rounded to another one. It also
supplies `goog.string/isNumeric`, which nbb lacks and test.check's symbol
generators call. It has been tested with test.check 1.1.1.

On ClojureScript the engine also offers `:async-trial`: through
`vibe.check/check-async` it awaits bodies that return promises. quick-check
calls the body synchronously, so the engine drives test.check's generators the
way quick-check does (same seed, random-state splits, sizes and shrink search).
A seed draws the same inputs and shrinks to the same example either way.

`test/nbb` runs this module's tests on nbb: `npm ci && npm test` there fetches
test.check 1.1.1 from GitHub with git and runs them.
