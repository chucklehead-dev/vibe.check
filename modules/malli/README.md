# vibe.check Malli generators

`vibe.check.malli` turns a [Malli](https://github.com/metosin/malli) schema
into a vibe.check generator. The result is an ordinary generator description,
so every engine runs it (test.check, Hegel through jolt-hegel, and hegel-clj)
on every host where Malli and that engine run, and each engine shrinks the
value with its own shrinking.

```clojure
{:deps {io.github.chucklehead-dev/vibe.check.malli
        {:git/url "https://github.com/chucklehead-dev/vibe.check.git"
         :git/tag "v0.1.0"
         :deps/root "modules/malli"}}}
```

Run `clojure -X:deps git-resolve-tags` to add the tag's `:git/sha` (see
[installation](../../README.md#installation)).

```clojure
(require '[vibe.check :as check]
         '[vibe.check.malli :as vm]
         '[vibe.check.property :as prop]
         '[vibe.check.engine.test-check :as test-check])

(def User
  [:map {:closed true}
   [:id [:int {:min 1 :max 9999}]]
   [:name [:string {:min 1 :max 40}]]
   [:roles [:set [:enum :reader :author :admin]]]
   [:manager {:optional true} [:maybe [:int {:min 1 :max 9999}]]]])

(check/check {:engine test-check/engine :trials 500}
             (prop/for-all {:id "user/roundtrip"} [u (vm/generator User)]
               (= u (decode (encode u)))))
```

## What is supported

Values are built from the schema's structure, never filtered against it, so a
schema outside the supported subset is refused when `generator` is called,
with an ex-info whose `:path` locates the problem in Malli's AST. The subset is
the one jolt-hegel's `hegel.malli` supports:

| Schema | Generator |
| --- | --- |
| `:nil`, `:boolean`, `:=`, `:enum` | `just`, `boolean`, `elements` |
| `:int` with `:min`/`:max` | `integer`; unbounded is 64-bit, or JavaScript's safe integers on ClojureScript |
| `:double` with `:min`/`:max` | `double`, finite |
| `:string` with `:min`/`:max` | `string` of Basic Multilingual Plane characters |
| `:maybe`, `:or`, `:tuple` | `optional`, `one-of`, `tuple` |
| `:vector`, `:sequential`, `:set`, `:map-of` with `:min`/`:max` | `vector`, `set`, `map-of` |
| closed `:map`, `:optional` entries | a map with absent and present optional keys |
| one self-referencing registry entry whose definition is an `:or` | `recursive` |

Strings stay in the Basic Multilingual Plane because Malli measures string
bounds in UTF-16 code units on the JVM and in code points elsewhere; with no
characters outside it, the two agree and a schema means the same everywhere.

Refused: other references, mutual recursion, `:and`, regex schemas,
predicates, functions, classes, transforms, custom generator properties such
as `:gen/elements`, open maps and default map entries.

Options (the second argument): `:default-max-size` (100) bounds strings and
collections without `:max`; `:max-depth` (32) bounds the nesting of a recursive
schema on every engine, and `:max-leaves` (100) bounds its leaves on the Hegel
engine, the one that counts them exactly. test.check also keeps trees small
through its size, and hegel-clj stops branching once the budget is spent.

Every generated value is checked against the schema. A value that fails would
be a bug in this module, and it throws with `:vibe.check/origin
"vibe.check.malli/generated-value"`.

## Tests

The suite (`test/vibe/check/malli/suite.cljc`) is written once and runs on
each engine:

```bash
bb test                                    # test.check, Babashka
jolt -M:test                               # test.check, Jolt
clojure -M:test                            # test.check, JVM
bb setup-native && bb test-hegel           # Hegel, Babashka
jolt -M:setup-native && jolt -M:hegel      # Hegel, Jolt
clojure -M:jvm:setup-native && clojure -M:jvm:hegel   # Hegel, JVM (add -J--enable-native-access=ALL-UNNAMED)
clojure -M:hegel-clj                       # hegel-clj, JVM, Java 22+
cd test/nbb && npm ci && npm test          # test.check and Hegel on nbb
```

nbb cannot resolve Maven dependencies, so npm's pretest step fetches Malli
0.20.4 and dynaload at pinned commits into `test/nbb/.malli/`, and the
test.check source the test.check module uses. The Hegel engine on nbb needs a
jolt-hegel checkout at the commit `modules/engine-hegel` pins, named by
`JOLT_HEGEL` (see `modules/engine-hegel/README.md`).
