# vibe.check

A Clojure-family property-testing API with a small common contract and explicit
engine capabilities. A property author picks an engine; the engine compiles the
property's generators, runs trials, and returns structured evidence as plain
data.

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

The same property runs unchanged on any engine that supports what it uses.
Operations inside a trial that only some engines can do, such as drawing a
value mid-test with `prop/draw!`, are declared with `:requires` and refused
clearly by an engine that lacks them, never reported as a failure.

## Engines

| Engine | Namespace | Ships in |
| --- | --- | --- |
| test.check | `vibe.check.engine.test-check` | this library (needs `org.clojure/test.check`; Babashka bundles it) |
| Hegel | `vibe.check.engine.hegel` | [`modules/engine-hegel`](modules/engine-hegel) (depends on [jolt-hegel](https://github.com/chucklehead-dev/jolt-hegel)) |

Hegel adds mid-trial draws, `target!`, events, observations and native replay.

## Status

v0.1 in progress: generators, properties, results, portable and native replay,
and a conformance suite that every engine adapter runs. Runs on Babashka, Jolt
and JVM Clojure. `clojure.test` reporting, trace and history checks, stateful
models and Malli generators come next. See [the contract](docs/CONTRACT.md) and
[how vibe.check relates to jolt-hegel](docs/ROADMAP.md).

## Development

```bash
bb test
jolt -M:test
clojure -M:test

cd modules/engine-hegel && bb setup-native && bb test   # Hegel engine
```

## License

EPL-2.0
