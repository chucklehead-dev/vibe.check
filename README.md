# vibe.check

One property-testing interface for the Clojure family, with many backends.
Properties, generators and results are written once against vibe.check, and
each backend runs them with whatever it can do on its host: test.check,
jolt-hegel (Hegel on Jolt, Babashka, JVM and later jank, ClojureCLR and
ClojureScript), and hegel-clj on the JVM. Backends differ in features,
and each one reports its capabilities, so a property that needs something a
backend lacks is refused clearly instead of failing.

```clojure
(require '[vibe.check :as check]
         '[vibe.check.gen :as gen]
         '[vibe.check.property :as prop]
         '[vibe.check.engine.test-check :as test-check])

(def user
  (gen/hash-map {:id    (gen/integer 1 9999)
                 :roles (gen/set (gen/elements [:reader :author :admin]))}))

(check/check {:engine test-check/engine :trials 500}
             (prop/for-all {:id "codec/roundtrip"} [u user]
               (= u (decode (encode u)))))
;; => {:vibe.check/result 1 :status :pass :completion :trials ...}
```

In a test suite, `defspec` and `check!` run properties as `clojure.test`
tests, and `clojure.test` assertions in a body decide each trial:

```clojure
(require '[clojure.test :refer [deftest is use-fixtures]]
         '[vibe.check.clojure-test :as vct :refer [check! defspec]]
         '[vibe.check.trace :as trace])

(use-fixtures :once (vct/options-fixture {:engine test-check/engine}))

(defspec roundtrip 500
  (prop/for-all {:id "codec/roundtrip"} [u user]
    (= u (decode (encode u)))))

(deftest sorting
  (check! {:trials 200}
    (prop/for-all {:id "sort/agrees"} [v (gen/vector (gen/integer 0 99))]
      (is (= (sort v) (my-sort v))))))

(defspec journal
  (prop/for-all {:id "queue/journal"} [ops ops-gen]
    (trace/check! (run-and-journal ops)
                  [(trace/contiguous-sequence) (trace/closed-lifecycles)])))
```

A failing run reports its minimal example, its cause and how to replay it.
`vibe.check.trace` and `vibe.check.history` check event traces and bounded
operation histories (linearizability) inside any property,
`vibe.check.event-contract` validates journals against the
`hegel.operation-events` contract ([details](docs/EVENT_CONTRACT.md)), and
`vibe.check.report` explains runs and counts them for suites with no test
framework. `vibe.check.stateful` runs state machines (rules, invariants and
command journals) on any engine that offers `:state-machine`.

The core (`vibe.check`, `gen`, `property`, results, replay, `clojure.test`
integration, trace and history checks, state machines, reporting, the
conformance suite) depends on nothing. Each backend is a module under `modules/`:

| Engine | Module | Depends on |
| --- | --- | --- |
| test.check | [`modules/engine-test-check`](modules/engine-test-check) | `org.clojure/test.check` (Babashka bundles it) |
| Hegel | [`modules/engine-hegel`](modules/engine-hegel) | [jolt-hegel](https://github.com/chucklehead-dev/jolt-hegel) |
| hegel-clj | [`modules/engine-hegel-clj`](modules/engine-hegel-clj) | [hegel-clj](https://github.com/aphyr/hegel-clj) (JVM, Java 22+) |

Integrations are modules too, and depend on no engine:

| Integration | Module | Depends on |
| --- | --- | --- |
| Malli schemas as generators (`vibe.check.malli`) | [`modules/malli`](modules/malli) | `metosin/malli` |
| Writ laws, state graphs and behaviour plans (`vibe.check.writ`) | [`modules/writ`](modules/writ) | nothing beyond vibe.check (Writ hands over data) |

See [backends](docs/BACKENDS.md) for the capability matrix by engine and host.

## Status

v0.1 in progress: generators, properties, results, portable and native replay,
`clojure.test` integration (`check!`, `defspec`), trace and history checks,
state machines, run reporting, and a conformance suite that every engine adapter runs. Runs on
Babashka, Jolt, JVM Clojure, nbb (ClojureScript on Node, with the test.check and jolt-hegel
engines; there, `check-async` runs properties whose bodies return promises) and
ClojureScript compiled by shadow-cljs for Node (with the test.check engine), and
[`modules/malli`](modules/malli) turns Malli schemas into generators for every engine, and
[`modules/writ`](modules/writ) checks Writ specs on every engine. See
[the contract](docs/CONTRACT.md) and
[how vibe.check relates to jolt-hegel](docs/ROADMAP.md).

## Development

```bash
bb test
jolt -M:test
clojure -M:test

cd modules/engine-test-check && bb test                 # test.check engine
cd modules/engine-hegel && bb setup-native && bb test   # Hegel engine
cd modules/engine-hegel-clj && clojure -M:test          # hegel-clj engine (JVM)
```

## License

EPL-2.0
