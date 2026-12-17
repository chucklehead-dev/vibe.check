# vibe.check

One property-testing interface for the Clojure family, with many backends.
Properties, generators and results are written once against vibe.check, and
each backend runs them with whatever it can do on its host: test.check,
jolt-hegel (Hegel on Jolt, Babashka, JVM and later jank, ClojureCLR and
ClojureScript), and later hegel-clj on the JVM. Backends differ in features,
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

The core (`vibe.check`, `gen`, `property`, results, replay, the conformance
suite) depends on nothing. Each backend is a module under `modules/`:

| Engine | Module | Depends on |
| --- | --- | --- |
| test.check | [`modules/engine-test-check`](modules/engine-test-check) | `org.clojure/test.check` (Babashka bundles it) |
| Hegel | [`modules/engine-hegel`](modules/engine-hegel) | [jolt-hegel](https://github.com/chucklehead-dev/jolt-hegel) |

See [backends](docs/BACKENDS.md) for the capability matrix by engine and host.

## Status

v0.1 in progress: generators, properties, results, portable and native replay,
and a conformance suite that every engine adapter runs. Runs on Babashka, Jolt,
JVM Clojure and nbb (ClojureScript on Node; Hegel engine only so far).
`clojure.test` reporting, trace and history checks, stateful models and Malli
generators come next. See [the contract](docs/CONTRACT.md) and
[how vibe.check relates to jolt-hegel](docs/ROADMAP.md).

## Development

```bash
bb test
jolt -M:test
clojure -M:test

cd modules/engine-test-check && bb test                 # test.check engine
cd modules/engine-hegel && bb setup-native && bb test   # Hegel engine
```

## License

EPL-2.0
