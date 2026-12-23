# Changelog

## Unreleased

- `modules/engine-hegel` pins jolt-hegel at commit `85be444`, which compiles
  with shadow-cljs. The Hegel engine is now qualified on ClojureScript
  compiled by shadow-cljs for Node, unoptimized and with `:advanced`, on
  Linux, macOS and Windows, and `qualified-hosts` includes `:cljs`.
- `gen/vector` and `gen/set` no longer drop options they don't know: a typo
  such as `{:size 3}` is a compile error, as it is for the other generators.
- `just` and `elements` accept any value. A character, UUID, instant, regex or
  host object used to make `check` throw while computing the fingerprint.
  Existing fingerprints are unchanged.
- A `recursive` branch is validated and compiled before the run on every
  engine. test.check and hegel-clj could find a broken one mid-run, or miss it.
- The test.check engine stops generating once the requested trials have
  passed, so an unused input can no longer end a passing run as `:error` or
  `:exhausted`.
- `{:seed nil}` means no seed on JavaScript hosts too.
- `defspec` evaluates its options once per run.
- Portable replay treats `ex-info` as the same exception type on every host.
- Encoding a journal or history with thousands of small collections no longer
  takes quadratic time or overflows the stack.
- A journal's `:max-entries` defaults to the machine's `:max-steps`, between 64
  and 256.
- The hegel-clj engine offers `:native-replay` only when hegel-clj and
  hegel-java record their versions, which they don't when loaded from source.
- The exported clj-kondo hook for `try-catch-all` also lints ClojureScript.

## v0.1.0

The first release. vibe.check is one property-testing interface for the
Clojure family: properties, generators and results are written once, and any
engine runs them with what it can do on its host. Its scope and rules are in
[the contract](docs/CONTRACT.md); which engine offers what on which host is in
[backends](docs/BACKENDS.md).

### Core (`vibe.check`, no dependencies)

- Generator descriptions: `integer`, `boolean`, `double`, `string`,
  `elements`, `just`, `one-of`, `optional`, `tuple`, `vector`, `set`,
  `hash-map`, `map-of`, `recursive`, `fmap`, `bind`, `such-that` and
  `native`. Each description is checked in full before any trial runs.
- Properties: `prop/for-all` and `prop/property`, with trial operations
  `draw!`, `assume!`, `target!`, `event!` and `observe!`. Each operation is
  a capability. `for-all` infers the capabilities a body needs from var
  metadata, and an engine without one refuses the property as `:unsupported`
  instead of reporting a failure.
- Run results (version 1) with the statuses `:pass`, `:fail`, `:exhausted`,
  `:unsupported` and `:error`, separate trial and attempt budgets, and the
  minimal failure with its cause.
- Replay: portable examples that any engine replays, and native replay
  references for engines that offer `:native-replay`.
- `vibe.check.clojure-test`: `check!`, `defspec` and `options-fixture`.
- `vibe.check.trace`, `vibe.check.history`, `vibe.check.event-contract`
  (the `hegel.operation-events` format, revision 1) and `vibe.check.report`.
- `vibe.check.stateful`: sequential state machines with rules, invariants,
  command journals and `:hegel/stateful-history` histories, on engines with
  `:state-machine`.
- Asynchronous trials on ClojureScript: `check-async` runs properties whose
  bodies return promises.
- The conformance suite (`vibe.check.conformance.suite`), which qualifies
  every engine against the contract.

### Engines

| Module | Backend | Hosts in CI |
| --- | --- | --- |
| `modules/engine-test-check` | test.check 1.1.1 | Babashka, Jolt, JVM, nbb, shadow-cljs (Node) |
| `modules/engine-hegel` | jolt-hegel at commit `11e3473` (libhegel 0.53.7) | Babashka, Jolt, JVM, nbb |
| `modules/engine-hegel-clj` | hegel-clj 0.1.1 (hegel-java 0.11.1) | JVM, Java 22 or later |

### Integrations

- `modules/malli`: Malli 0.20.4 schemas as generators for every engine. It
  supports the same subset as jolt-hegel's `hegel.malli`.
- `modules/writ`: Writ laws and behaviour plans as properties on every
  engine, Writ state graphs as state machines, and stateful evidence as Writ
  traces. It uses the same data contracts as jolt-hegel's `hegel.writ`.

### Known limits

- ClojureCLR and jank are expected hosts, but CI does not qualify them yet.
- test.check offers no mid-trial draws, so it has no `:draw-during-trial`,
  `:target`, `:events`, `:observations` or `:state-machine`. It has no
  native replay either.
- The Hegel engine is not yet tested compiled by shadow-cljs.
- Not in this release: value pools, concurrent state machines, a portable
  engine and a test.check compatibility facade.
- jolt-hegel's own copies of the pieces above are unchanged. They will be
  deprecated in jolt-hegel only after this release ([roadmap](docs/ROADMAP.md)).
