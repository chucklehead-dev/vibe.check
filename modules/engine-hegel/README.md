# vibe.check Hegel engine

`vibe.check.engine.hegel` runs vibe.check properties on
[Hegel](https://github.com/hegeldev/hegel) through
[jolt-hegel](https://github.com/chucklehead-dev/jolt-hegel). It is a separate
module so the vibe.check core has no native dependency: this module depends on
vibe.check and on jolt-hegel, and jolt-hegel does not depend on vibe.check.

```clojure
;; deps.edn
{:deps {io.github.chucklehead-dev/vibe.check.engine-hegel
        {:git/url "https://github.com/chucklehead-dev/vibe.check.git"
         :git/tag "v0.1.0"
         :deps/root "modules/engine-hegel"}}}
```

Run `clojure -X:deps git-resolve-tags` to add the tag's `:git/sha` (see
[installation](../../README.md#installation)).

```clojure
(require '[vibe.check :as check]
         '[vibe.check.gen :as gen]
         '[vibe.check.property :as prop]
         '[vibe.check.engine.hegel :as hegel])

(check/check {:engine (hegel/engine) :trials 500}
             (prop/for-all {:id "cache/keys" :requires #{:draw-during-trial}}
               [n (gen/integer 0 5)]
               (let [ks (vec (repeatedly n #(prop/draw! (gen/integer 0 9) "key")))]
                 (= n (count ks)))))
```

Install libhegel once with jolt-hegel's installer (`bb setup-native`,
`jolt -M:setup-native` or `clojure -M:jvm:setup-native` in this directory).

| Capability | Through |
| --- | --- |
| `:assume` | `hegel.core/assume!` |
| `:draw-during-trial` | `hegel.core/draw!` |
| `:target` | `hegel.core/target!` |
| `:events`, `:observations` | `hegel.core/event!`, `observe!` (switched on when the property declares them) |
| `:state-machine` | `hegel.stateful/run!`: libhegel chooses rules (swarm testing) and shrinks whole steps |
| `:shrinking` | Hegel's native shrinking |
| `:portable-replay` | vibe.check's engine-independent example evaluator |
| `:native-replay` | jolt-hegel replay bundles, only when the engine has a deployment identity |
| `:async-trial` | `hegel.core/run-test-async!`, on ClojureScript only; awaited failures carry no native replay reference |

`(hegel/engine)` offers everything except native replay.
`(hegel/engine {:hegel-sha "<40-hex>" :runtime {:version … :os … :arch …}})`
also records a replay bundle for each failure. The property identity maps onto
bundle provenance (`:property-id` from `:origin`, `:generator-revision` from
`:fingerprint`, `:model-revision` from `:revision`), so Hegel's own provenance
check guards replay as well as vibe.check's.

Hegel's `:test-cases` counts valid cases and its `FilterTooMuch` health check
ends a run that rejects too much, so `:exhausted` comes from Hegel's own budget.
A property with no inputs passes with `:completion :search-space`.

## Tests

`bb test`, `jolt -M:test` or `clojure -M:jvm:test` run vibe.check's conformance
suite on Hegel and test.check together, plus Hegel-specific checks.
jolt-hegel keeps its own `hegel.core` characterization suite.

On Node, `vibe.check.engine.hegel-node-runner` runs the conformance suite on
Hegel alone, plus Node-specific checks such as awaited properties. `test/nbb`
runs it on nbb, and `test/shadow` compiles it with shadow-cljs (`npm test`
without optimizations, `npm run test:release` with `:advanced`). Both load
jolt-hegel from source, so point `JOLT_HEGEL` at a jolt-hegel checkout (by
default, `jolt-hegel` beside this repository) at the commit `deps.edn` pins:

```sh
cd test/nbb && npm ci && JOLT_HEGEL=../../../../../jolt-hegel npm test
cd test/shadow && npm ci && JOLT_HEGEL=../../../../../jolt-hegel npm test
```

`test/shadow/shadow.mjs` passes the checkout's `src` and `resources` to
`shadow-cljs.edn` as `JOLT_HEGEL_SRC` and `JOLT_HEGEL_RESOURCES`.

Before the suite runs, `check_jolt_hegel.mjs` refuses a checkout at another
commit, so a local run can't qualify the engine against code it doesn't depend
on. Set `JOLT_HEGEL_ANY_COMMIT=1` to run against another commit, or a
checkout that is not a git repository, on purpose.
