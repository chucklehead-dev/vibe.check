# vibe.check Writ integration

`vibe.check.writ` checks [Writ](https://github.com/casselc/writ) specs with
any vibe.check engine, and projects vibe.check stateful evidence as Writ
traces. It is a port of jolt-hegel's `hegel.writ`, and speaks the same data
contracts, which the `casselc/writ` fork's seams produce.

The module depends only on vibe.check. It does not require Writ: Writ hands
over data descriptors and plans (graph descriptors v1, state-graph explorer
plans v1 to v3, law execution plans v1 to v3 and behaviour execution plans
v1), and this namespace turns them into ordinary vibe.check machines and
properties. The callbacks in Writ's plans keep Writ's own semantics, and
Writ's checks stay authoritative: generated evidence is never a proof, and
every result's `:provenance` names what it does not check.

```clojure
{:deps {io.github.chucklehead-dev/vibe.check.writ
        {:git/url "https://github.com/chucklehead-dev/vibe.check.git"
         :git/tag "v0.1.0"
         :deps/root "modules/writ"}}}
```

Run `clojure -X:deps git-resolve-tags` to add the tag's `:git/sha` (see
[installation](../../README.md#installation)).

## What it offers

| Function | Gives | Engines |
| --- | --- | --- |
| `law-properties` | one property per Writ law, with generators derived from Writ types | every engine |
| `law-coverage` | non-vacuity evidence for one law, from a generation-only run | every engine |
| `behavior-property` | one property that runs a real executor and Writ's trace checker | every engine |
| `value-state-machine` | a `vibe.check.stateful` machine for a Writ value-state graph | `:state-machine` |
| `type-state-machine` | a machine for a Writ explorer plan; v3 plans draw generated arguments | `:state-machine`, plus `:draw-during-trial` for generated arguments |
| `history->trace`, `failure->trace` | a command history or a failure journal as a Writ v1 path | no engine |

```clojure
(require '[vibe.check :as check]
         '[vibe.check.property :as prop]
         '[vibe.check.stateful :as sm]
         '[vibe.check.writ :as writ]
         '[vibe.check.engine.hegel :as hegel])

;; Laws: run each property on any engine.
(let [{:keys [properties]} (writ/law-properties law-plan {})]
  (doseq [{:keys [property]} properties]
    (check/check {:engine (hegel/engine) :trials 200} property)))

;; A value-state graph: the machine runs inside a property body.
(let [{:keys [machine requires]}
      (writ/value-state-machine descriptor {:resolve-operation resolve-op})]
  (check/check {:engine (hegel/engine)}
               (prop/property {:id "turnstile/graph" :bindings [] :requires requires}
                              (fn [_] (sm/run! {:journal true} machine) true))))
```

The machine functions return `:requires`, the capabilities running the
machine needs. Pass it to the property: a v3 explorer plan draws arguments
inside Writ's callbacks, where `for-all` cannot infer the requirement. An
engine without a capability refuses the property as `:unsupported`.

## Types to generators

Law bindings and behaviour inputs get generators from their Writ types:
`Int` (64-bit, or JavaScript's safe integers on ClojureScript), `Nat`, `Bool`,
`String`, `Char`, `Keyword`, `Unit`, literals, `Opt`, `Tuple`, `Or`, `Vec`,
`List`, `Set`, `Map`, fixed maps, v2 data descriptors (constructor fields,
type parameters, direct recursion with the same arguments) and v3
refinements (finite `Double` ranges, and `:base` refinements that reuse their
base type). Collections hold at most 20 elements. Anything else is refused
when the property is built, naming the law and binding; supply
`:input-generators` (a whole binding vector) or `:binding-generators` (some
bindings) as vibe.check generator descriptions.

## Failures

Failures carry `:vibe.check/origin`:

| Origin | Failure |
| --- | --- |
| `vibe.check.writ/law-failed/<spec>/<law>` | Writ's evaluator returned `:fail`; `:input` maps binding names to values |
| `vibe.check.writ/value-state-mismatch` | an operation landed in another state than the graph says |
| `vibe.check.writ/value-state-operation` | an operation threw |
| `vibe.check.writ/type-state-mismatch` | Writ reported an invalid landing |
| `vibe.check.writ/type-state-operation` | the target threw inside Writ's callback |
| `vibe.check.writ/behaviour-mismatch` | Writ's checker did not accept the executor's trace |

Malformed plans and options are usage errors
(`:vibe.check/usage-error? true`, with a `:reason`) raised before any
callback runs; inside a run they end it as `:error`, never `:fail`.

## Differences from hegel.writ

- Error keys are vibe.check's: `:vibe.check/origin`, `:vibe.check/usage-error?`
  and `:vibe.check.writ/*` types.
- Explorer machines carry `:max-steps` in the machine instead of returning
  Hegel run options.
- `law-coverage` takes run options and runs its own generation-only check,
  instead of reading Hegel observations from a finished run. Every recorded
  evaluation must be one of that run's passed trials.
- Argument and input generators are vibe.check descriptions.
- On JavaScript hosts a behaviour's cleanup error is not attached to the
  execution failure (there is no `addSuppressed`).

## Tests

The suite in `test/vibe/check/writ/suite.cljc` runs on every engine and host:

```bash
bb test                                # Babashka, test.check
bb setup-native && bb test-hegel       # Babashka, Hegel
jolt -M:test
jolt -M:setup-native && jolt -M:hegel
clojure -M:test
clojure -M:jvm:setup-native && clojure -M:jvm:hegel
clojure -M:hegel-clj                   # Java 22+
cd test/nbb && npm ci && npm test      # nbb, test.check and Hegel
```
