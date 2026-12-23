# Backends

vibe.check is one testing interface with many implementations. A backend is
an engine module: a map of functions that compiles vibe.check generators, runs
properties and returns results of the shape in [the contract](CONTRACT.md). The
core depends on no backend, and every backend depends on the core and on its
own library. Backends are interchangeable wherever their capabilities overlap.
Full parity is not expected: each engine reports what it can do on the host it
runs on, and a property that needs something missing is refused at preflight
with `:unsupported`. It is never reported as a failure.

| Engine module | Backend library | Status |
| --- | --- | --- |
| `modules/engine-test-check` (`vibe.check.engine.test-check`) | test.check | in this repository |
| `modules/engine-hegel` (`vibe.check.engine.hegel`) | [jolt-hegel](https://github.com/chucklehead-dev/jolt-hegel), Hegel through libhegel | in this repository |
| `modules/engine-hegel-clj` (`vibe.check.engine.hegel-clj`) | [hegel-clj](https://github.com/aphyr/hegel-clj), Hegel on the JVM through hegel-java | in this repository |

## Capabilities vary by engine and by host

An engine value is built on and for the host it runs on, so its
`:capabilities` set can differ between hosts as well as between engines. For
example, jolt-hegel on jank may offer less than jolt-hegel on the JVM. Each run
result records the host under `[:engine :host]`. Configuration can matter too:
the Hegel engine offers `:native-replay` only when it is given a deployment
identity.

## Matrix

Cells show the capabilities that a module's CI qualifies through the
conformance suite. "Planned" and "not qualified" mean the suite has not run
there.

| Capability | test.check: bb, Jolt, JVM | jolt-hegel: bb, Jolt, JVM | jolt-hegel: ClojureCLR, jank | jolt-hegel: ClojureScript (nbb, shadow-cljs) | test.check: ClojureScript (nbb, shadow-cljs) | hegel-clj: JVM (CI: Linux amd64) |
| --- | --- | --- | --- | --- | --- | --- |
| generated bindings, `assume!` | yes | yes | not qualified | yes | yes | yes |
| `:shrinking` | yes | yes (Hegel native) | not qualified | yes (Hegel native) | yes | yes (Hegel native) |
| `:portable-replay` | yes | yes | not qualified | yes | yes | yes |
| `:draw-during-trial` | no | yes | not qualified | yes | no | yes |
| `:target` | no | yes | not qualified | yes | no | yes |
| `:events`, `:observations` | no | yes | not qualified | yes | no | no (hegel-java 0.11 has neither) |
| `:native-replay` | no | with a deployment identity | not qualified | with a deployment identity | no | yes (hegel-java reproduce blobs) |
| `:state-machine` | no (no mid-trial draws) | yes (Hegel native) | not qualified | yes (Hegel native) | no | yes (portable driver over draws) |
| every generator description, `recursive` included | yes | yes | not qualified | yes | yes | yes |
| `recursive` `:max-leaves` | approximate (bounded by size) | exact (Hegel native) | not qualified | exact (Hegel native) | approximate (bounded by size) | approximate (stops branching at the budget) |
| `:async-trial` | no (no promises) | no | not qualified | yes (no `:native-replay` for awaited properties) | yes | no (no promises) |

The core itself runs on Babashka, Jolt, JVM Clojure, nbb and compiled
ClojureScript for Node (shadow-cljs, with and without `:advanced`; see
`test/shadow`). It is written in portable `.cljc`, including its SHA-256, so
that ClojureCLR, jank and other ClojureScript hosts can follow. Compiled
ClojureScript expands `for-all` and `defhelper` on the JVM, where they infer
`:requires` from the ClojureScript compiler's analysis; `infer-requires`
called at run time finds nothing there.

cherry (experimental) compiles the core, and its tests run on Node in CI (see
`test/cherry`), but no engine runs there yet, so it has no column in the
matrix. Three gaps remain. First, cherry has no var metadata: `for-all` and
`defhelper` infer nothing, so properties declare `:requires`. Second, cherry
loads every namespace that defines macros into an interpreter that has no
clojure.test, `Math` or Google Closure library. That keeps out
`vibe.check.clojure-test`, the conformance suite, test.check's generators
and jolt-hegel. Third, cherry has no `defrecord`.

On Node, jolt-hegel reaches libhegel through
koffi. This repository's CI runs it on nbb on Linux (`modules/engine-hegel/test/nbb`)
and compiled by shadow-cljs on Linux, macOS and Windows
(`modules/engine-hegel/test/shadow`), with the same tests through the same
runner. There, 64-bit draws past 2^53 arrive as the nearest double. jolt-hegel awaits promise-returning properties with
`hegel.core/run-test-async!`; their failures carry portable evidence but no
native replay reference, because Hegel replays bundles synchronously.

test.check runs on nbb from its source, with one namespace replaced (see
`modules/engine-test-check/README.md`), and compiled by shadow-cljs as itself. For a given seed within JavaScript's
safe integers (±(2^53−1); larger seeds are refused there) it draws the same
values as on Babashka and the JVM, and the conformance suite passes with the
same counts as on Babashka, nbb and compiled alike.

The two Hegel engines share Hegel's search and shrinking but not their
bindings, so they agree on verdicts and differ in detail. jolt-hegel records
native failures as replay bundles with deployment provenance. hegel-clj
records hegel-java's reproduce blob, and its references are tied to the
hegel-clj and hegel-java versions in the engine's `:version`, which
`replay-native` checks. hegel-clj 0.1.1 pins hegel-java 0.11.1 (libhegel
0.51.0), while jolt-hegel follows newer libhegel releases. hegel-clj runs only
on the JVM, on Java 22 or later. hegel-java bundles libhegel only for Linux
amd64 and arm64, Windows amd64 and arm64, and macOS arm64. Other platforms,
Intel macOS included, need a libhegel 0.51.0 supplied through
`HEGEL_LIBHEGEL_PATH` (see [the module README](../modules/engine-hegel-clj/README.md#platforms)).
The hegel-clj column is qualified by CI on Linux amd64 only.

## Adding a backend

Write a module under `modules/` that builds an engine map: `:id`, `:version`,
`:capabilities` for the current host and configuration, `:compile`, `:run`
and optionally `:replay-native`. Then qualify it by running
`(vibe.check.conformance.suite/deftests {:engines [...]})` in the module's
tests. Expectations follow the capabilities the engine reports, so an engine is
never penalized for what it says it lacks, only for misreporting it.

An adapter may also define engine-specific trial operations. Give each one a
namespace-qualified capability (`:hegel/span`), offer it in the engine's
`:capabilities` and trial `:ops`, build the operation on
`vibe.check.property/trial-op!`, and declare it in the var's
`:vibe.check/requires` metadata. `for-all` then infers it like a core
operation, and other engines refuse a property that uses it at preflight. See
"Declaring and inferring requirements" in [the contract](CONTRACT.md).
