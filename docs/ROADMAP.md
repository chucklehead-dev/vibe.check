# Relationship with jolt-hegel

vibe.check is the common testing interface; jolt-hegel is one of its backends
(see [backends](BACKENDS.md)).

The dependency runs one way and stays that way: vibe.check's Hegel engine
module (`modules/engine-hegel`) depends on jolt-hegel. jolt-hegel never depends
on vibe.check.

jolt-hegel's long-term role is a cross-platform, Clojure-syntax surface for
libhegel: generators, `hegel.core` runs, native shrinking, replay bundles and
the FFI hosts. The testing semantics built on top of it belong in vibe.check.

## Pieces expected to move into vibe.check

| jolt-hegel today | Intended home | Status in vibe.check |
| --- | --- | --- |
| `hegel.trace`, `hegel.history` | `vibe.check.trace`, `vibe.check.history` | has its own version |
| `hegel.event-contract` | `vibe.check.event-contract`, same `hegel.operation-events` id and revision ([details](EVENT_CONTRACT.md)) | has its own version |
| `hegel.report` | `vibe.check.report` | has its own version |
| `hegel.check.results` | `vibe.check.result` | has its own version |
| `hegel.clojure-test`, `hegel.check.clojure-test` | `vibe.check.clojure-test` (`check!`, `defspec`) | has its own version |
| `hegel.stateful`, `hegel.stateful.journal`, `hegel.stateful.history` (sequential machines) | `vibe.check.stateful`, same `:hegel/stateful-history` format | has its own version |
| `hegel.malli` | `vibe.check.malli` (`modules/malli`), same supported subset, for every engine | has its own version |
| `hegel.writ` | `vibe.check.writ` (`modules/writ`), same Writ data contracts; laws and behaviour plans on every engine, state graphs on engines with `:state-machine` | has its own version |
| `hegel.check.generators`, `hegel.check.properties` | the optional test.check compatibility façade | not started |
| `hegel.host`, `hegel.validation` and similar portable helpers | vibe.check's host seam, where testing code needs them | `vibe.check.host`, `vibe.check.internal.validation` |

The order of a move:

1. vibe.check gains its own version. It generalizes the code and gives errors
   vibe.check keys, and the conformance suite covers it.
2. jolt-hegel keeps its version unchanged until vibe.check's version has
   shipped.
3. Only then are jolt-hegel's copies deprecated, with a migration note. Callers
   match on keys such as `:hegel.trace/*` and `:hegel/origin`, so deprecation
   cannot silently change them. They are removed in a later jolt-hegel release.

Where vibe.check has its own version, the error keys are vibe.check's own:
`:vibe.check/origin` instead of `:hegel/origin`, `:vibe.check.trace/*` and
`:vibe.check.history/*` instead of `:hegel.trace/*` and `:hegel.history/*`,
`:vibe.check.stateful/*` instead of `:hegel.stateful/*`,
`:vibe.check.malli/*` instead of `:hegel.malli/*`,
`:vibe.check.writ/*` instead of `:hegel.writ/*`,
and `:vibe.check/usage-error?` and `:vibe.check/inconclusive?` instead of the
`:hegel/` markers. Rule and search semantics are unchanged.

Nothing in jolt-hegel is deprecated yet. jolt-hegel keeps its `hegel.core`
characterization suite. The Hegel engine module pins a jolt-hegel commit and
runs the full conformance suite whenever that pin moves.
