# Retry and fallback: design and trade-offs

A failed renewal charge raises three separate questions, and most of the design follows from keeping them separate:

| Question | Answered by | Time scale |
|---|---|---|
| **Is it safe to send this again?** | `IdempotentChargeExecutor`, processor-side keys, `RoutePins` | per request |
| **Where should it go?** | `ProcessorRouter`, `FallbackPolicy`, `CircuitBreaker` | milliseconds |
| **Should it be tried again, and when?** | `RetryPolicy`, `RetryEngine`, `RetryHistory` | milliseconds to weeks |

The layers compose as `RetryEngine -> ProcessorRouter -> PaymentGateway`; the router is itself a `PaymentGateway`, so
neither layer knows the other exists. A runnable version is in
[`RenewalExample`](../payments-examples/src/main/kotlin/io/github/sidchi/payments/examples/RenewalExample.kt).

## The core constraint: an unknown outcome is not a failure

Every decision below is shaped by one fact. When a request times out or the connection drops, the processor may or
may not have charged the card. The library models this in the type system: `FailureReason.outcomeKnown` is `false`
for `TIMEOUT` and `NETWORK_ERROR`, `true` for 503, 429 and invalid requests.

- **Known failure** (the processor said no before doing anything): safe to retry immediately, safe to try another
  processor.
- **Unknown outcome**: the only safe actions are to ask (`lookup`) or to repeat the *same* request under the *same*
  key to the *same* processor, so the processor's own idempotency turns it into a lookup.

An engine that treats a timeout like a 503 and fails over to a second processor can charge a customer twice. Idempotency
keys are scoped per processor; the second processor has never seen this one.

## Decision 1: decline-aware retries instead of "retry N times"

A single retry counter conflates failures that clear in a second with declines that clear on payday. The policy maps
each result to a *delay*, and the engine treats every delay the same way:

- `Failed` (503, timeout): 250 ms doubling to 4 s, full jitter.
- `Declined(InsufficientFunds)`: +1, +3, +5, +7 days with a couple of hours of spread.
- `Declined(hard)`, `AuthenticationRequired`, `INVALID_REQUEST`: stop. Retrying a stolen card is worse than useless.

If the delay is shorter than `maxInlineDelay` the engine sleeps; otherwise it returns `RetryOutcome.Scheduled` with the
`RetryHistory` to persist, and a job scheduler resumes the run later.

**Alternative considered: two retry systems**, an in-process one for transient errors and a dunning scheduler for
declines. It is simpler per component, but the boundary is where bugs live: who owns a decline that follows a timeout,
whose budget counts it, which key does it use. One policy with one `RetryHistory` has no such boundary.

**Cost**: the history is state the caller must persist and resume correctly. The engine re-checks budgets on resume
(a job may run days late) and returns `Scheduled` again, without calling the processor, if it is triggered early.

### Keys: same after a failure, new after a decline

Processors remember the result of a key, declines included. Re-sending a declined request under the same key replays
the old decline without asking the issuer, so a "retry" would never reach the bank. After a decline the engine moves to a
derived key (`<key>:retry-n`). After a *failure* it keeps the key, so a request that did reach the processor resolves to
the original charge.

### Budgets: attempts and a window

`maxAttempts` (default 15) counts requests that reached the network; lookups do not count. `window` (default 30 days)
bounds the whole run from the first attempt. Both exist because a retry policy without a budget is an unbounded retry
storm waiting for the right processor outage, and card-network rules limit re-attempts on declined cards. The defaults are
starting points for subscription renewals, not network rules.

### Jitter

Renewal batches start at the same minute, and a processor brown-out fails many calls at once. Un-jittered exponential
backoff retries all of them in lockstep, which is the thundering herd the backoff was meant to avoid. Full jitter is the
default; `FixedSchedule.spread` applies the same idea to day-scale schedules.

## Decision 2: fallback is for path failures, not for declines

The router walks processors in preference order and cascades only when the `FallbackPolicy` allows it:

| Result at a processor | Router |
|---|---|
| `Approved` | stop |
| 503 / 429 | cascade |
| `IssuerUnavailable`, `ProcessingError` declines | cascade |
| other declines (insufficient funds, do not honor, hard) | stop |
| timeout / dropped connection | stop, **pin the key** to this processor |
| `INVALID_REQUEST` | stop |

**Why not cascade every decline?** Sending a declined card through another acquirer is still a re-attempt under card
network rules, and the issuer usually gives the same answer. Only declines about the *path* to the issuer say something a
second processor might fix. Insufficient funds goes back to the retry engine's day-scale schedule.

**Why pin on an unknown outcome?** Because of the core constraint. The pin routes every later charge and lookup for that
key to the processor that timed out, even after the preferred processor recovers, until it returns an approval or
decline. If the pinned processor's circuit is open the router fails fast; it never fails over. This trades availability
(a renewal waits) for correctness (no double charge). For a payments system that is the right side of the trade, and it
is the decision most worth defending in review.

**Cost**: pins must outlive the retry run and be visible to every instance. `InMemoryRoutePins` is fine for a single
process; a service with more than one instance, or whose retries resume elsewhere, must use `PostgresRoutePins`. With
per-instance pins the guarantee quietly becomes "no double charge, unless the retry lands on another pod".

**Capability-aware routing.** A processor that cannot take the request (an Amex charge on a processor without Amex, a
currency it does not support) is skipped without using a breaker permit, and the router returns the original failure for
the retry engine to back off on. Failing over to a processor that is guaranteed to reject the request would only add
latency and noise to the breaker statistics.

**The most useful result wins.** If a 503 at the fallback follows an issuer decline at the primary, the router returns the
decline. The retry engine then moves to a fresh key and the decline's own schedule instead of hammering a key that has
already been answered.

## Decision 3: a breaker per processor connection

A circuit breaker is count-based (closed, open, half-open) and keyed by `ProcessorId`, so one unhealthy connection does
not open the circuit for another.

- **Declines count as successes.** The processor did its job; the issuer said no. Counting declines would let a
  renewal-day wave of insufficient-funds responses trip a healthy processor.
- **429s count as failures.** Shedding load to another processor is exactly what helps.
- **Open to half-open happens lazily on the clock**, so the breakers need no background threads and tests control time with
  an injected `Clock`.
- **Permits are generation-stamped.** A slow call that started while closed and finished during half-open is discarded
  instead of counted as a probe, and a call that throws frees its probe slot.

**Alternative considered: time-based sliding windows.** They behave better at very uneven traffic, but need more state per
processor and are harder to reason about in tests. A count-based window with a minimum call count is easy to explain, and
the thresholds are configurable per processor.

## Decision 4: idempotency under the whole stack

`IdempotentChargeExecutor` grants a lease per key, and only the lease holder may call the processor.

- **No transaction spans the processor call.** A row lock held across a network call ties database connections to
  processor latency and turns a processor brown-out into pool exhaustion. A lease is a row with an expiry, written in single
  statements.
- **Unknown outcomes wait out the lease** instead of releasing it, so an immediate retry cannot race a charge that is still
  settling. The takeover re-sends the same key, and `lookup` runs first.
- **Lease length must exceed the processor timeout**, or a slow but alive holder can be taken over mid-call. If it
  happens anyway, the late holder's write fails with `LeaseLostException`, and the processor-side key still prevents a
  double charge.

## Decision 5: what a webhook is allowed to decide

A webhook is the processor's own answer, so it is tempting to write it straight into the idempotency record. That is
right for an approval and wrong for some declines. Under a cascade one key visits several processors:

1. Meridian declines, the router moves to Tessera.
2. Meridian's `charge.declined` webhook arrives while the call to Tessera is in flight.
3. Tessera approves.

Had step 2 completed the key, every replay would report a decline for money that moved. The handler therefore lets a
decline close a key only when the key is pinned to the sender: the pin means "outcome unknown there, go nowhere else".
An unpinned open key defers the event (non-2xx, redelivered later).

Other choices:

- **Record the event after applying it, not before.** Claiming first gives exactly-once handling until the process dies
  between claim and apply, and then the event is gone. Applying is idempotent, so at-least-once is enough and needs no
  lease.
- **Resolve without the lease.** The holder that timed out is not coming back with a better answer. A holder that is
  merely slow finds its `complete` refused (`LEASE_LOST`), which the executor already handles.
- **Don't order events by timestamp.** Delivery order and processor clocks are both unreliable. Only two states are
  final, the first one written stays, and a later contradiction is surfaced instead of applied.
- **Unpin only with proof.** An approval the store can't record leaves the pin, since dropping it would let the key
  reach a second processor.

The remaining gap: if the single deferred decline is never redelivered, the key stays open until a same-key retry or a
lookup settles it, which is the behaviour without webhooks.

## What this does not do

- **No cross-processor reconciliation.** If a processor never answers a `lookup`, the charge stays unresolved. A real
  system needs a settlement-file reconciliation job; that is outside this library.
- **No exactly-once guarantee beyond the processor's.** The guarantee holds only if the processor honors idempotency keys.
  The mock processors simulate that, and real adapters must be checked for it.
- **Decline-code mappings are illustrative.** The two mock dialects exist to show normalization, and unknown codes fail
  closed as hard declines.
- **Defaults are not network rules.** Retry caps and windows differ by card network, region and decline reason, so treat
  the defaults as a starting point and check the current rules for the networks you use.
