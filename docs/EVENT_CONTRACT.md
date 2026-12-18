# Operation-event contracts

`vibe.check.event-contract` checks events against a named, revisioned
contract. vibe.check is the steward of the existing `hegel.operation-events`
revision `"1"` contract, which it took over from jolt-hegel's
`hegel.event-contract`.

## Identity

A contract id names a wire contract, not the library that implements its
rules. The id and revision are therefore unchanged, and journals, fixtures,
replay artifacts and consumers that already carry them stay valid:

```clojure
{:contract-id "hegel.operation-events"
 :contract-revision "1"          ; a string on the wire
 :events [...]}
```

- The revision changes only when acceptance semantics change (required
  fields, id ordering, what is accepted), with an explicit migration.
- A genuinely more general schema gets a new id, such as
  `vibe.check.operation-events`, with its own revisions and an explicit
  converter from `hegel.operation-events`.
- Ids are never aliases. An envelope whose identity differs from the contract
  it is validated against is refused, and the error names the identity
  supplied and the one expected.

## Checking

Trace rules (`vibe.check.trace`) are format-agnostic: they never assume a
contract. Validating against a contract is a separate, explicit step:

```clojure
(require '[vibe.check.event-contract :as events])

;; an envelope that names its contract
(events/validate! events/hegel-operation-events journal)

;; a bare event vector whose contract is known out of band
(events/check-events! events/hegel-operation-events
                      [{:seq 1 :operation-id :request :phase :invoke :operation :read
                        :parent-operation-id nil :context-id nil :causal-links []}
                       {:seq 2 :operation-id :request :phase :return :value :ok}])
```

Both return their input unchanged. Options are a closed map:

| Option | Contract |
| --- | --- |
| `:max-events` | Positive integer, default 256. Bounds the complete input before any rule runs. |
| `:sequence-start` | Integer, default 1. The start the producer promises, not the first event of a possibly truncated journal. |

A contract is a plain map, so other contracts can be defined the same way:

```clojure
{:contract-id       "hegel.operation-events"
 :contract-revision "1"
 :defaults          {:max-events 256 :sequence-start 1}
 :rules             (fn [opts] [trace-rule ...])}
```

## `hegel.operation-events` revision "1"

Every event is a map with an integer `:seq`, a scalar `:operation-id`
(integer, string, keyword or symbol) and a `:phase` of `:invoke`, `:return` or
`:throw`. Sequence numbers are contiguous from `:sequence-start`. Every id has
exactly one invocation followed by exactly one terminal event. An empty vector
is valid; incomplete operations are not dropped, completed or repaired.

Invocations contain `:operation`, `:parent-operation-id`, `:context-id` and
`:causal-links`. The operation key must be present; domain models decide its
values. Root parent ids are nil. A non-nil parent id names exactly one earlier
invocation, and the child has the same context. A parent can finish before its
child begins: parentage is causal, not synchronous nesting.

Links are unique vectors of earlier invocation ids, sorted by tagged scalar
spelling: integers, strings, keywords, then symbols, each in string order of
its canonical key, so `[10 2]` is sorted and `[2 10]` is not. Empty links are
`[]`. The checker verifies the order; it never sorts or deduplicates. Terminal
events need not repeat parent, context or links.

The contract is not an authenticated assertion, a digest check or a transport
validator. Extra fields and payloads are preserved, not redacted. Application
models still validate operation names, payloads and results.

## Errors

| Problem | ex-data `:type` | Kind |
| --- | --- | --- |
| invalid options | `:vibe.check.event-contract/invalid-options` | usage error |
| not a contract | `:vibe.check.event-contract/invalid-contract` | usage error |
| envelope without exactly the three keys | `:vibe.check.event-contract/invalid-envelope` | usage error |
| envelope naming another contract | `:vibe.check.event-contract/unsupported-contract`, with `:supplied` and `:expected` | usage error |
| not a vector | `:vibe.check.trace/invalid-trace` | failure |
| too many events | `:vibe.check.trace/event-bound`, no event vector | failure |
| a rule fails | `:vibe.check.trace/rule-failed`, origin `vibe.check.trace/hegel.operation-events/<rule>`, the bounded events | failure |

Usage errors carry `:vibe.check/usage-error? true`: inside a property the run
ends as `:error`, never as a shrinkable failure. Envelope errors never echo
the events.

## Coming from jolt-hegel

| jolt-hegel | vibe.check |
| --- | --- |
| `(hegel.event-contract/check! events opts)` | `(check-events! hegel-operation-events events opts)` |
| `(hegel.event-contract/check-envelope! envelope opts)` | `(validate! hegel-operation-events envelope opts)` |
| `contract-id`, `contract-revision` | `(contract-identity hegel-operation-events)` |
| `:hegel.event-contract/invalid-envelope` for any wrong identity | `::invalid-envelope` for the shape, `::unsupported-contract` for the identity |
| `:hegel/origin "hegel.trace/hegel.operation-events/..."` | `:vibe.check/origin "vibe.check.trace/hegel.operation-events/..."` |

Acceptance semantics are identical. jolt-hegel keeps its version unchanged.
