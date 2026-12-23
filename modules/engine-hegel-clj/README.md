# vibe.check hegel-clj engine

`vibe.check.engine.hegel-clj` runs vibe.check properties on
[Hegel](https://github.com/hegeldev/hegel) through
[hegel-clj](https://github.com/aphyr/hegel-clj), which wraps hegel-java. It is
a separate module so the vibe.check core has no engine dependency. It runs on
the JVM only, with Java 22 or later, because hegel-java reaches libhegel
through the Foreign Function and Memory API. Pass
`--enable-native-access=ALL-UNNAMED` to the JVM to silence its native-access
warning.

## Platforms

hegel-java 0.11.1, which hegel-clj 0.1.1 depends on, bundles libhegel 0.51.0
for these platforms only, so nothing needs installing there:

| OS | Architectures |
| --- | --- |
| Linux | amd64, arm64 |
| Windows | amd64, arm64 |
| macOS | arm64 (Apple silicon) |

Every other platform, including Intel macOS, fails at runtime when the first
run loads libhegel, unless you supply the library yourself. Build or obtain
libhegel 0.51.0 for that platform (the version hegel-java 0.11.1 binds to) and
point the `HEGEL_LIBHEGEL_PATH` environment variable at the library file
itself, not its directory:

```bash
HEGEL_LIBHEGEL_PATH=/opt/libhegel/libhegel.dylib clojure -M:test
```

hegel-java refuses a `HEGEL_LIBHEGEL_PATH` that does not name a regular file.
This repository's CI qualifies the engine on Linux amd64 only. The other
bundled platforms are expected to work but have not been run here.

```clojure
;; deps.edn
{:deps {io.github.chucklehead-dev/vibe.check.engine-hegel-clj
        {:git/url "https://github.com/chucklehead-dev/vibe.check.git"
         :git/tag "v0.1.0"
         :deps/root "modules/engine-hegel-clj"}}}
```

Run `clojure -X:deps git-resolve-tags` to add the tag's `:git/sha` (see
[installation](../../README.md#installation)).

```clojure
(require '[vibe.check :as check]
         '[vibe.check.gen :as gen]
         '[vibe.check.property :as prop]
         '[vibe.check.engine.hegel-clj :as hegel-clj])

(check/check {:engine hegel-clj/engine :trials 500 :seed 7}
             (prop/for-all {:id "cache/keys"} [n (gen/integer 0 5)]
               (let [ks (vec (repeatedly n #(prop/draw! (gen/integer 0 9) "key")))]
                 (= n (count ks)))))
```

| Capability | Through |
| --- | --- |
| `:assume` | `hegel-clj.core/assume!` |
| `:draw-during-trial` | `hegel-clj.core/draw!` |
| `:state-machine` | `vibe.check.stateful/run-with-draw`, drawing steps and rule choices through `hegel-clj.core/draw!` (hegel-clj has no native state machine) |
| `:target` | `hegel-clj.core/target!` |
| `:shrinking` | Hegel's native shrinking |
| `:portable-replay` | vibe.check's engine-independent example evaluator |
| `:native-replay` | hegel-java's reproduce blob |

`:events` and `:observations` are not offered: hegel-java 0.11 has neither, so
a property that declares them is refused at preflight with `:unsupported`.

Runs go through `hegel-clj.core/test-fn!` with the database disabled and quiet
verbosity. Native replay calls hegel-java's `Hegel/run` with
`Settings.reproduceFailure`, binding `hegel-clj.core/*test-case*` as `test-fn!`
does, because hegel-clj 0.1.1's `test-fn!` accepts no reproduce option. A
native reference records the hegel-clj and hegel-java versions in the engine
`:version`, so a blob is never replayed under another hegel-java. When either
library is loaded from source and records no version, the engine does not offer
`:native-replay`.

hegel-java's `test-cases` counts valid cases. Its `FilterTooMuch` health check,
or `Unsatisfiable` when no input can be valid, ends a run that rejects too
much, and the engine reports that as `:exhausted`. A property with no inputs
passes with `:completion :search-space`.

## Tests

`clojure -M:test` runs vibe.check's conformance suite on hegel-clj and
test.check together, plus hegel-clj-specific checks.
