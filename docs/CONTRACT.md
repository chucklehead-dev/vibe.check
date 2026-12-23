# vibe.check contract

This is version 1 of the contract between vibe.check properties, the engines
that run them, and the results they return. It began as jolt-hegel's
pre-extraction acceptance test (jolt-hegel PR 172) and moved here with the code.
vibe.check depends on no engine; engine modules depend on vibe.check and on
their engine, never the other way round.

| Piece | Namespace |
| --- | --- |
| Public entry point | `vibe.check` |
| Result schema and predicates | `vibe.check.result` |
| Generator descriptions | `vibe.check.gen` |
| Properties, `for-all`, trial context, control signals | `vibe.check.property` |
| Engine contract, preflight, native replay | `vibe.check.engine` |
| Portable examples and their replay | `vibe.check.evidence` |
| Replay identity | `vibe.check.identity` (SHA-256 in `vibe.check.digest`) |
| test.check engine | `vibe.check.engine.test-check`, in `modules/engine-test-check` |
| Hegel engine | `vibe.check.engine.hegel`, in `modules/engine-hegel` (depends on jolt-hegel) |
| State machines and command journals | `vibe.check.stateful` |
| Conformance corpus and suite | `vibe.check.conformance.{corpus,suite}` |

The core's tests (`bb test`, `jolt -M:test`, `clojure -M:test`) cover every
engine-independent rule with a stub engine. Each module under `modules/`
qualifies its engine with the conformance suite; `modules/engine-hegel` runs
Hegel and test.check together. See [backends](BACKENDS.md).

## Running a property

```clojure
(require '[vibe.check :as check]
         '[vibe.check.gen :as gen]
         '[vibe.check.property :as prop]
         '[vibe.check.engine.test-check :as test-check])

(check/check {:engine test-check/engine :trials 200}
             (prop/for-all {:id "codec/roundtrip"} [x (gen/integer 0 9)]
               (= x (decode (encode x)))))
```

`check` returns a run result. The engine is explicit, per call or for a
dynamic scope with `check/with-options`; loading an adapter namespace never
sets a default, and a call with no engine is a usage error.

## Properties

A property is a plain map. Its body receives one argument: a map from keyword
binding names to generated values.

```clojure
(require '[vibe.check.gen :as gen]
         '[vibe.check.property :as p :refer [for-all]])

(def roundtrip
  (for-all {:id "codec/roundtrip"}
    [user (gen/hash-map {:id (gen/integer 1 99)
                         :roles (gen/set (gen/elements [:reader :admin]))})]
    (= user (decode (encode user)))))
;; => {:vibe.check/property 1 :id "codec/roundtrip"
;;     :bindings [[:user [:hash-map ...]]] :requires #{} :fn ...}
```

`for-all` binds symbols, and the binding map keys are the matching keywords.
`:id` is required: it is the stable property origin used for replay. A falsy
return value is a failure (`:falsified`); a thrown exception is a failure
(`:thrown`). Property definitions are validated when they are built: unknown
capabilities in `:requires`, non-keyword or duplicate binding names, and values
that are not generator descriptions are usage errors.

### Generators

A generator is a structural description such as `[:integer 0 10]`. The v0.1
set is `integer`, `boolean`, `double`, `string`, `elements`, `just`, `one-of`
(and `optional`, built on it), `tuple`, `vector`, `set`, `hash-map` (fixed
keys), `map-of`, `recursive`, `fmap`, `bind`, `such-that`, and `native`. Each engine
compiles descriptions itself and may refuse one it cannot implement faithfully;
`native` wraps an engine-specific generator that only that engine compiles;
adapters build their `:native` compiler with `gen/native-compiler`, which
refuses another engine's generator with reason `:foreign-native-generator`.

`for-all` checks only that each binding is a description (its head is known).
The whole tree is validated before any engine compiler runs: arity, integer
bounds, size options (`:min-size`/`:max-size` only, non-negative, ordered),
non-empty `elements`, function arguments, and every nested description. A
`bind` result and a description passed to `draw!` are only known while
generating, so they are validated then. Every validation failure is an
`:error` result at `:phase :compile` naming the description and a `:reason`
(with `:during :generation` for the late ones). If an engine's compiler still
throws, the run is `:error` at `:compile` with `:reason :compiler-exception`.

`double` values are finite unless the description allows NaN (only with no
bounds) or infinity (only on a side without a bound). `string` sizes count
code points, and no engine generates a surrogate code point. `recursive`
passes its branch function a description standing for a subtree; engines
compile the branch with their own subtree generator in that place. The
function must be pure: `gen/compile-with` calls it with the leaf description to
validate and compile one branch before the run, and an engine may call it again
while generating. Every engine keeps values within
`:max-depth` nested branches. `:max-leaves` is exact on the Hegel engine;
test.check bounds trees by its size and hegel-clj stops branching once the
budget is spent, so their trees can have a few more leaves.

The common guarantee is domain validity and property semantics. Generated
values, frequencies, size schedules, shrink paths and exact minima are not
promised to match across engines.

### Trial context and capabilities

Operations that run inside a property body go through the engine running the
trial, and each needs a capability:

| Operation | Capability | Hegel | test.check |
| --- | --- | --- | --- |
| `assume!` | `:assume` | yes | yes |
| `draw!` | `:draw-during-trial` | yes | no |
| `target!` | `:target` | yes | no |
| `event!` | `:events` | yes | no |
| `observe!` | `:observations` | yes | no |
| `vibe.check.stateful/run!`, `history!` | `:state-machine` | yes (native) | no |

Run and replay capabilities are `:shrinking` (both), `:portable-replay` (both;
it needs no engine), `:native-replay` (Hegel only) and `:async-trial`
(test.check on ClojureScript; see [asynchronous trials](#asynchronous-trials)).

Capabilities are either core
ones (the unqualified keywords in `vibe.check.result/capabilities`) or
engine-specific ones: namespace-qualified keywords, such as `:hegel/span`,
owned by the adapter that defines the operation.

#### Declaring and inferring requirements

Every gated operation declares what it needs in one way: its var's metadata
under `:vibe.check/requires`. The core operations carry it (`draw!` declares
`#{:draw-during-trial}`, and so on; `assume!` declares nothing because every
engine offers it). An adapter defines an engine-specific operation the same
way, on top of `trial-op!`:

```clojure
(defn span! {:vibe.check/requires #{:hegel/span}} [label f]
  (prop/trial-op! :hegel/span 'span! label f))
```

`for-all` reads that metadata at macro time. It walks its body, resolves each
symbol to a var in the namespace being compiled (skipping quoted forms, its own
binding names and other locals), and sets `:requires` to the union of what the
vars declare. So no declaration is needed for direct use:

```clojure
(for-all {:id "cache/keys"} [n (gen/integer 0 5)]
  (let [ks (vec (repeatedly n #(p/draw! (gen/integer 0 9) "key")))]
    ...))
;; :requires => #{:draw-during-trial}
```

Helpers carry requirements the same way. `defhelper` is `defn` that infers the
metadata from its own body, so requirements compose through helpers that call
helpers; a plain `defn` can declare it by hand:

```clojure
(p/defhelper draw-keys [n] (vec (repeatedly n #(p/draw! (gen/integer 0 9) "key"))))
(defn score! {:vibe.check/requires #{:target}} [x] (p/target! x "score"))
```

An explicit `:requires` in the options replaces the inferred set (and an
explicit `:vibe.check/requires` on a `defhelper` replaces its inference). Use it
to add what inference cannot see or to drop a false positive. `property`, the
function, does no inference.

Inference is static, so it misses a gated operation reached through a value it
cannot name: a function taken from a map or passed as an argument, `apply` on
such a value, `resolve`, a plain helper without metadata, or a macro whose
expansion introduces the call. A symbol that names a declaring var counts
wherever it appears, even in an untaken branch, so inference can over-declare
but never mislabels a capability. No trial is ever run to probe for operations.

#### Checking requirements

The `:requires` set is checked before anything else. An engine that lacks a
required capability returns `:unsupported` with `:phase :preflight` and never
calls the body. If an operation inference missed reaches an incapable engine,
the operation throws a control signal (`:vibe.check.property/unsupported`), and
the runner turns it into `:unsupported` with `:phase :trial`. It is never a
`:fail`, and the run carries no failure evidence. A capable engine runs an
undeclared operation but reports it under `:warnings` as
`:undeclared-capabilities`.

#### Where inference runs

Inference needs a macro to resolve symbols to vars, with their metadata, while
it expands. Hosts:

| Host | Macro-time var resolution | Status |
| --- | --- | --- |
| JVM Clojure | `resolve` in the compiling namespace | qualified in CI |
| Babashka (SCI) | same | qualified in CI |
| Jolt | same | qualified in CI |
| ClojureCLR | `resolve` exists; same code path | expected, not qualified |
| jank | `resolve` and var metadata exist | not yet checked |
| nbb (SCI) | `resolve` in the compiling namespace | qualified in CI |
| compiled ClojureScript (shadow-cljs) | macros run in Clojure on the JVM and resolve cljs vars through `cljs.analyzer.api/resolve`; `infer-requires` called at run time finds nothing | qualified in CI |

## Results

Results are plain versioned maps. Nothing extends a protocol to `Object`; use
the predicates in `vibe.check.result` (`explain-run`, `run?`, `trial?`, `pass?`,
`fail?`, `verdict?`, `semantic-outcome`).

### Trial outcome

```clojure
{:outcome  :pass | :fail | :discard
 :bindings {:x 500}                 ; keyword keys: this is the portable example
 :cause    {:kind :falsified}       ; :fail only
           ;; or {:kind :thrown :type "class ..." :message "..." :data {...}}
 :discard  :assumption | :generator} ; :discard only
```

### Run result (version 1)

```clojure
{:vibe.check/result 1
 :status            :pass | :fail | :exhausted | :unsupported | :error
 :engine            {:id :hegel :version "jolt-hegel/0.11.0 libhegel/0.53.7" :host :jolt}
 :property          {:origin "codec/roundtrip" :fingerprint "<sha256>" :revision "2"?}
 :requires          #{...}          ; declared
 :capabilities-used #{...}          ; actually exercised
 :counts            {:requested n   ; valid trials asked for (:trials option, default 100)
                     :trials n :passed n :discarded n} ; engine-specific, never compared
 :discards          :none | :some | :all
 ;; exactly one of these, matching :status
 :completion  :trials | :search-space                                 ; :pass
 :failure     {:original trial :minimal trial}                       ; :fail
 :exhausted   {:discard :assumption | :generator}                     ; :exhausted
 :unsupported {:phase :preflight | :trial | :compile
               :capabilities #{...} :operation draw!?                 ; :preflight/:trial
               :generator [...] :reason ...}                          ; :compile
 :error       {:phase :compile | :run :message "..." :data {...}} ; :error
 ;; optional
 :replay      {:native reference}   ; when the engine has native replay
 :warnings    [{:kind :undeclared-capabilities :capabilities #{...}}]
 :engine-data {...}}                ; engine-specific, never compared
```

Only `:pass`, `:fail` and `:exhausted` are verdicts about the property.
`:unsupported` means the property asked for something the engine cannot do, and
`:error` means the property definition or the engine is broken. An invalid
generator description is `:error` at `:compile`; a valid description an engine
cannot honour (another engine's `native` generator) is `:unsupported` at
`:compile`.

### Stop signals

Some errors raised inside a property body end the whole run without becoming
a verdict (`vibe.check.property/stop-signal?`):

| Signal | Run result |
| --- | --- |
| an undeclared operation the engine lacks | `:unsupported` at `:trial` |
| a broken generator description reached during generation | `:error` at `:compile` |
| another engine's `native` description reached during generation | `:unsupported` at `:compile` |
| a usage error (`:vibe.check/usage-error? true` in ex-data), such as invalid trace or history options | `:error` at `:run`, `:data {:reason :usage}` |
| an inconclusive check (`:vibe.check/inconclusive? true`), such as a history search that ran out of budget | `:error` at `:run`, `:data {:reason :inconclusive}` |

Adapters turn every one of them into a run result with
`vibe.check.engine/stop-result`. Callbacks that run inside a body, such as
trace rules and history models, let these signals, `assume!` discards and the
engine's own control signals through unchanged
(`vibe.check.property/control-signal?`).

A failure may name itself with a stable `:vibe.check/origin` string in its
ex-data (trace and history checks, captured `clojure.test` assertions). It
must not contain generated values; engines that keep distinct failures apart,
such as Hegel, use it to do so.

### Asynchronous trials

On ClojureScript a property body may return a promise. Its resolved value
decides the trial, and a rejection is a thrown failure, or a discard or control
signal when it carries one. Awaiting needs the `:async-trial` capability and
the asynchronous entry point:

```clojure
(def fetches
  (for-all {:id "client/roundtrip" :async? true} [id (gen/integer 1 99)]
    (.then (fetch-user id) (fn [user] (= id (:id user))))))

(.then (check/check-async {:engine test-check/engine} fetches)
       (fn [result] (check/pass? result)))
```

* `:async? true` adds `:async-trial` to `:requires`, inferred or explicit.
  Inference cannot see that a body returns a promise, so declare it.
* `check-async` returns a promise of the run result. On an engine with
  `:async-trial` it calls the engine's `:run-async`; on any other engine it is
  `check`, settled as a promise, so the same test code runs on every engine.
* `check` never awaits, so it offers no `:async-trial` on any engine: a
  declared property is `:unsupported` at `:preflight`, and a body that returns
  a promise ends the run as `:unsupported` at `:trial`, with `:operation
  promise`. A promise is never read as a truthy `:pass`, and its rejection is
  never left unhandled.
* Under `check-async`, a capable engine awaits an undeclared promise and warns
  with `:undeclared-capabilities #{:async-trial}`, as for any other operation.
* Trial operations (`assume!`, `draw!` and the rest) work before and after the
  body's awaits. Each asynchronous trial runs in its own async context
  (`AsyncLocalStorage`, in Node and so nbb, Bun and Deno): code the body did
  not start, such as an unrelated timer, gets no trial context, nor does work
  the body leaves running after its trial settles; runs may overlap or nest. A JavaScript host without it keeps one shared context: there
  a second `check-async` while one is in flight rejects at once with
  `:vibe.check.engine/concurrent-async-run`, and code that runs while a trial
  awaits can reach its context.
* On JavaScript hosts a `:seed` must be a safe integer (within ±(2^53−1));
  `check` and `check-async` throw `:vibe.check.engine/invalid-seed` for any
  other, because a larger number would be rounded to a different seed.
* Portable replay does not await: replaying an asynchronous example is
  `:unsupported`, as it is for `draw!`.

On nbb an error thrown inside a promise callback arrives wrapped in a
`:sci/error`; the runner unwraps it, so assertions and signals behave as they do
synchronously.

## Test suites

`vibe.check.clojure-test` runs properties as `clojure.test` tests:
`(check! opts prop)` inside a `deftest`, `(defspec name options? prop)` in
test.check's shape, and `options-fixture` to choose an engine for a namespace.
`clojure.test` assertions inside a body are captured per trial: a failing `is`
fails the trial, which shrinks, and only the minimal trial's failing
assertions are reported. A body that makes no assertions is decided by its
return value; one that makes any is decided by them.

`vibe.check.report/outcome` says how a run counts in a suite: `:pass` passes;
`:fail` and `:exhausted` fail; `:error` is an error; `:unsupported` fails
unless `{:on-unsupported :skip}` is given. `vibe.check.report/explain` gives a
readable explanation, and `counting-runner` counts outcomes for suites with no
test framework.

`vibe.check.trace` and `vibe.check.history` check event traces and bounded
operation histories inside a property, on any engine. Trace rules assume no
event format; `vibe.check.event-contract` validates events against a named,
revisioned contract as a separate step (see [event contracts](EVENT_CONTRACT.md)).

## Trial and attempt budgets

`:trials` requests a number of **valid** trials: trials that were neither
discarded by `assume!` nor rejected by a filtering generator. A run is `:pass`
only when

* `:completion :trials`: at least `:requested` valid trials passed; or
* `:completion :search-space`: the engine proved it had tried every distinct
  input first. Hegel does this for a property with no inputs; test.check never
  does.

Discards do not count toward the request. Each engine has a separate attempt
budget, and when it runs out before the request is met, the run is
`:exhausted`, never a thin `:pass`:

* Hegel's budget is its own: its `:test-cases` already counts valid cases, and
  its `FilterTooMuch` health check ends a run that rejects too much.
* The test.check adapter allows `:max-discard-ratio` discarded attempts per
  requested trial (default 10). It asks test.check for that many attempts and
  ends the run, generating nothing more, once the request is met.

Budgets are engine-defined, so a property near the boundary can be `:pass` on
one engine and `:exhausted` on the other. The corpus uses discard rates that sit
clearly on one side (about 50% and about 1%).

## Discards

Engines count discards differently: Hegel counts invalid cases against a health
check (`FilterTooMuch` after 50 rejections with no valid case), while
test.check's `such-that` retries inside generation and fails after 10 tries.
The contract therefore compares discard behaviour, not counts or budgets:

* `:none`: no trial was discarded;
* `:some`: some trials were discarded and the run reached a verdict;
* `:all`: the run was `:exhausted`, with the class of the discard that caused
  it: `:assumption` (`assume!`) or `:generator` (`such-that`).

## Replay

There are two replay paths.

A **portable example** is a failing run's minimal bindings, the expected cause,
and the property identity. `replay-portable` re-runs it against the property
with no engine, so an example found by either engine can be kept as a
regression whichever engine the suite uses.
`assume!` is honoured; `target!`, `event!` and `observe!` are accepted and
ignored because they cannot change a verdict. `draw!` is `:unsupported`, since
a concrete example records no mid-trial choices. A `:thrown` example is
reproduced only by the same exception type. `ex-info` is the same type on every
host; any other type is compared by its host's name, so an example that threw
`IllegalArgumentException` on the JVM is `:not-reproduced` on ClojureScript.

A **native replay reference** asks the originating engine to reproduce its own
search. For Hegel it wraps a `hegel.replay-bundle`. It makes no cross-engine
promise.

```clojure
{:vibe.check/native-reference 1
 :engine   {:id :hegel :version "jolt-hegel/0.11.0 libhegel/0.53.7"}
 :property {:origin "..." :fingerprint "..." :revision "..."?}
 :bundle   {:format :hegel/replay-bundle ...}}
```

### Identity

A replay reference is accepted only by the property it came from:

* `:origin` is the property's `:id`, chosen by its author and stable across
  edits and file moves;
* `:fingerprint` is the SHA-256 of a canonical text of the binding structure
  and `:requires`. Map keys and set members are sorted, so every host computes
  the same digest (the test pins one). The digest is computed in portable Clojure
(`vibe.check.digest`), so no host library can change it. A character counts as
  a one-character string and an instant as its milliseconds;
* `:revision` is optional and author-maintained.

Functions inside `fmap`, `bind` and `such-that`, `native` generators, and
values in `just` or `elements` with no portable text (functions, regexes, host
objects) are opaque to the fingerprint. When one changes meaning, bump
`:revision`.

Native replay also checks the engine id and version. Any mismatch returns
`{:status :incompatible :mismatches [...]}` before the property runs. The Hegel
adapter maps identity onto bundle provenance (`:property-id` from `:origin`,
`:generator-revision` from `:fingerprint`, `:model-revision` from `:revision`),
so Hegel's own provenance check is a second guard.

## State machines

`vibe.check.stateful` runs a state machine inside a property body. A machine
is a map of an `:initial-state`, `:rules` made by `rule`, optional
`:invariants` made by `invariant`, and an optional `:max-steps` (default 50
applied rules per trial). It is ported from jolt-hegel's `hegel.stateful`,
`hegel.stateful.journal` and `hegel.stateful.history`, with vibe.check's error
keys; value pools and concurrent machines are not ported.

```clojure
(require '[vibe.check.stateful :as sm])

(prop/for-all {:id "counter/model"} [start (gen/integer 0 3)]
  (sm/run! {:initial-state start
            :rules [(sm/rule :inc inc)
                    (sm/rule :dec {:precondition pos?} dec)]
            :invariants [(sm/invariant :non-negative #(<= 0 %))]})
  true)
```

`run!` and `history!` need `:state-machine`, which `for-all` infers. The
engine decides only which rule runs next and how many steps a trial takes,
and shrinks failing sequences. Everything else is the core's, so it is the
same on every engine:

- A step returns the next state and may use any trial operation the engine
  offers, such as `draw!` for its arguments (which then also needs
  `:draw-during-trial`). Preconditions may be called for rules that are not
  chosen, so they must have no effects.
- `assume!` inside a step rejects that rule only: the state is kept and the
  machine goes on. Elsewhere it discards the trial as usual. A rejected rule
  never discards the trial.
- Invariants are checked on the initial state and after every applied rule.
- A failing step, precondition, invariant or final check fails the trial with
  a `:thrown` cause whose data has `:vibe.check/origin`
  (`"vibe.check.stateful/invariant:<name>"`, `".../rule:<name>"`, or an origin
  thrown from inside the step), `::sm/phase`, `::sm/name` and `::sm/trace`,
  the applied rule names ending with the failing one. `sm/failure-trace`
  reads it from a run result.
- With `{:journal true}` (or journal options `:max-entries`, `:max-bytes`,
  `:redact`), entries that rules record with `sm/entry!` are kept, bounded and
  checked to be portable data, and attached to a failure under `::sm/journal`
  (`sm/failure-journal`). A rejected rule's entries are dropped.
  `:max-entries` defaults to the machine's `:max-steps`, at least 64 and at
  most 256.
- `history!` returns the journal as a command history in jolt-hegel's
  `:hegel/stateful-history` format, schema version 1, unchanged. As with
  [operation events](EVENT_CONTRACT.md), the format id names a wire contract,
  not a library. Every applied rule must record exactly one entry. A history
  holds at most 256 entries (and `:max-bytes`), and one that needs more is a
  usage error, so keep `:max-steps` within that for `history!`. `covers?`,
  `covers-by?` and `match-scenario` match ordered scenarios against it.
- Invalid machines, options and histories are usage errors: the run ends as
  `:error`.

An engine offers `:state-machine` with a trial operation that receives the
driver map from `sm/driver-machine`. Each rule there comes with an
`:enabled?` function and an `:attempt` function that reports whether the rule
applied, and each invariant with a `:check`. The Hegel engine hands them to
libhegel's native state machine, which uses swarm testing and shrinks whole
steps away. An engine that draws during trials but has no native machine can
offer the capability through `sm/run-with-draw`, which draws the step count
and each choice. hegel-clj does this. Shrinking then shortens the sequence
from the end and moves choices toward the first enabled rule; it cannot delete
a step from the middle. The driver's draws are the engine's, not the body's,
so they never show up as undeclared `:draw-during-trial` use.

## Engine contract

Engines are plain maps, not protocols, so they can be built on any host. An
engine value describes the engine on the host it was built on, so
`:capabilities` may differ by host and by configuration as well as by engine;
run results record the host under `[:engine :host]`.

```clojure
{:id :hegel
 :version "..."
 :capabilities #{...}
 :compile (fn [description] engine-generator)
 :run (fn [property compiled-bindings opts] run-result)
 :run-async (fn [property compiled-bindings opts] promise)     ; optional, with :async-trial
 :replay-native (fn [property reference opts] replay-result)} ; optional
```

`vibe.check.engine/check` owns preflight: it refuses missing capabilities and
compiles every binding before it calls `:run`. Seeds and trial counts pass
through `opts` and keep engine-specific meanings. Adapters build their results
with `engine/base-result`, `engine/finish` and `engine/stop-result`, and
compile descriptions with `gen/compile-with`, which validates the whole tree
first.

## Conformance suite

`vibe.check.conformance.suite` is the acceptance test for an adapter. It takes
a config and defines one `clojure.test` test per check:

```clojure
(ns my.engine-conformance-test
  (:require [vibe.check.conformance.suite :as suite]
            [vibe.check.engine.test-check :as test-check]
            [my.engine :as mine]))

(suite/deftests {:engines [mine/engine test-check/engine]
                 :run-opts {:trials 100 :seed 7}
                 ;; optional: a native generator the engine must compile
                 :native {:mine {:generator (mine/int 0 3) :valid? #(<= 0 % 3)}}})
```

Expectations that depend on a capability are stated for an engine that has it
and for one that lacks it, so the same corpus qualifies any engine. The suite
checks:

* every result conforms to the schema and matches its semantic outcome;
* every `:pass` reached the requested number of valid trials, discards never
  count toward it, and an early finish is only `:completion :search-space`;
* domain validity and correlated inputs (`bind`, dependent bounds);
* falsified, thrown, correlated and collection failures, where both the original
  and minimal examples must be real counterexamples in the domain (minima may
  differ);
* partial and total discards by class;
* capability refusals at preflight (the body is never called), at trial time
  (never `:fail`), and at compile time (another engine's native generator);
* malformed descriptions (nested, size options, `bind` results, `draw!`
  arguments) are `:error` at `:compile`;
* every engine's original and minimal examples still falsify the property when
  re-run with the engine-independent example evaluator. This shows the
  evidence is portable data; it does not yet run an example through another
  engine's runner;
* engines with `:native-replay` reproduce their own failures and refuse another
  origin, changed inputs, a new requirement, a bumped revision, or another
  engine or version before running the property; engines without it say so;
* a failing trace rule or non-linearizable history is a shrinkable `:thrown`
  failure with a stable origin, `assume!` inside a rule discards, and usage
  errors and inconclusive history searches are `:error` at `:run`;
* `check` refuses `:async?` properties on every engine and never reads a
  returned promise as a verdict; on ClojureScript, `check-async` awaits
  passing, falsified, rejected and discarding bodies on engines with
  `:async-trial` (real counterexamples, as above) and refuses them elsewhere;
* `clojure.test` assertions in a body decide each trial and only the minimal
  trial's failures are reported; every status becomes the expected
  `clojure.test` events; defspec options reach the engine; the counting runner
  counts every outcome.

Engine-specific behaviour stays in each adapter's own tests: the test.check
attempt budget (`:max-discard-ratio`) in `modules/engine-test-check`, and Hegel's characterization,
`:search-space` completion and replay-bundle provenance in `modules/engine-hegel`.

## Deliberately out of scope

The portable engine, value pools and concurrent state machines, the
test.check compatibility façade, test.check native (seed) replay and test.check
support for events and observations are not part of v0.1. Per-engine options such as seed and size have no shared
meaning yet.
