# Coroutines and observability

This page covers the suspend APIs in `payments-core` and the metrics and logging in `payments-observability`.

## Suspend APIs

| Type | Role |
|------|------|
| `SuspendPaymentGateway` | The coroutine form of `PaymentGateway`: same contract, suspending `charge` and `lookup`. |
| `PaymentGateway.asSuspending(dispatcher)` | Runs an existing blocking adapter on `Dispatchers.IO` (or the dispatcher you pass). |
| `SuspendRetryEngine` | The coroutine twin of `RetryEngine`. In-process backoff is `delay()`, so thousands of runs backing off cost no threads. |

Both retry engines run **the same loop** (`RetryLoop`, an internal `inline` function whose gateway calls and wait are
lambdas). The safety rules (key generations, lookup before re-sending an unknown outcome, budget checks) therefore
can't drift between the blocking and coroutine versions; a parity test runs both against the same script and seed.

### Cancellation, and why charges ignore it

Cancelling a coroutine can't recall an HTTP request that has already reached the processor. If a charge were cancelled
mid-flight, the caller would lose an approval the processor may already have granted and record an unknown outcome
instead. So:

- **Charges run `NonCancellable`.** An in-flight charge completes and its result is returned; the coroutine is then
  cancelled at its next suspension point (usually the backoff `delay`). `asSuspending` nests the contexts as
  `withContext(NonCancellable) { withContext(dispatcher) { … } }`: the other way round, `withContext(dispatcher)`
  would hand the result back through a cancellation check and drop it.
- **Lookups and backoff are cancellable.** They create nothing, so abandoning them is free.
- **Cancelling never risks a double charge.** Attempt keys come from the `RetryHistory` the caller persisted, so a
  later `execute` with that history re-sends under the same key (which the processor replays) or looks the unknown
  outcome up first.

```kotlin
val engine = SuspendRetryEngine(router.asSuspending(), RetryPolicy(), observer = observer)

suspend fun renew(request: ChargeRequest, saved: RetryHistory?): RetryOutcome =
    engine.execute(request, saved ?: RetryHistory.start(request.idempotencyKey))
```

Under `kotlinx-coroutines-test`, `delay` runs on virtual time, so a test of a 2-second backoff finishes instantly and can
assert the exact virtual time that passed.

## Events

Everything observable is a `PaymentEvent`:

| Event | Emitted by | Carries |
|-------|-----------|---------|
| `GatewayCall` | `gateway.observed(observer)` | processor, charge/lookup, key, normalized result, latency (monotonic clock) |
| `RetryAttempted` | `RetryEngine`, `SuspendRetryEngine` | base key, the attempt (number, key, result, charge or lookup), the decision (retry after *d* / stop and why) |
| `RetryExecuted` | both retry engines | the `RetryOutcome` (`Succeeded`, `GaveUp`, `Scheduled`) |
| `Routed` | `ProcessorRouter` | the `RoutingOutcome`, including skipped processors and why |
| `CircuitTransitioned` | `observer.asCircuitBreakerListener()` | processor, from, to, at |

A `PaymentObserver` is a `fun interface`. Observers run synchronously on the calling thread and must be cheap; anything
they throw is swallowed, because a broken metrics backend must never fail, retry or double a charge.
`PaymentObserver.of(a, b)` fans out to several.

Events carry identifiers and normalized outcomes, never card data.

## Wiring

```kotlin
val observer = PaymentObserver.of(
    MicrometerPaymentObserver(meterRegistry),
    LoggingPaymentObserver(),
)
val breakers = CircuitBreakerRegistry(listener = observer.asCircuitBreakerListener())
val router = ProcessorRouter(
    listOf(meridianUs.observed(observer), tesseraUs.observed(observer)),   // per-processor latency and outcomes
    breakers,
    observer = observer,                                                    // cascades and skips
)
val engine = RetryEngine(router, RetryPolicy(), observer = observer)       // attempts, backoff, run results
```

Wrap each processor connection with `observed()`, not the router: the router is a `PaymentGateway` too, but timing it
would blend two processors' latency into one series.

## Metrics (`MicrometerPaymentObserver`)

| Meter | Type | Tags | Prometheus series |
|-------|------|------|-------------------|
| `payments.gateway.calls` | timer, percentile histogram | `processor`, `operation`, `outcome`, `reason` | `payments_gateway_calls_seconds_{bucket,count,sum}` |
| `payments.retry.attempts` | counter | `source`, `outcome`, `decision`, `category` | `payments_retry_attempts_total` |
| `payments.retry.backoff` | timer | `category` | `payments_retry_backoff_seconds_{count,sum}` |
| `payments.retry.runs` | counter | `result`, `stop_reason` | `payments_retry_runs_total` |
| `payments.retry.run.attempts` | distribution summary | `result` | `payments_retry_run_attempts_{count,sum}` |
| `payments.router.routes` | counter | `processor`, `outcome`, `cascaded` | `payments_router_routes_total` |
| `payments.router.skips` | counter | `processor`, `reason` | `payments_router_skips_total` |
| `payments.circuit.transitions` | counter | `processor`, `from`, `to` | `payments_circuit_transitions_total` |
| `payments.circuit.state` | gauge (0 closed, 1 half-open, 2 open) | `processor` | `payments_circuit_state` |

Label values are snake_case and come from closed sets: `outcome` is `approved`, `declined`, `failed` or `not_found`;
`reason` is a normalized decline (`insufficient_funds`, `expired_card`, …) or failure (`timeout`, `rate_limited`, …).
Idempotency keys and customer ids are never tags, so cardinality is bounded by processors × reasons.

**Why a percentile histogram on gateway calls?** Client-side percentiles can't be averaged across instances; histogram
buckets can be summed and fed to `histogram_quantile`, which gives a true fleet-wide p99. It costs one series per
bucket per tag combination, so it's on for the one latency that matters and off for backoff. Pass
`latencyHistograms = false` to turn it off.

## Structured logs (`LoggingPaymentObserver`)

SLF4J 2 fluent API with key-value pairs. With a JSON encoder (e.g. logstash-logback-encoder) each pair is a field:

```json
{"level":"WARN","message":"charge meridian-us failed (timeout) in 3000 ms","event":"gateway_call",
 "processor":"meridian-us","operation":"charge","idempotency_key":"sub_synthetic_1:renewal:2026-12",
 "outcome":"failed","reason":"timeout","latency_ms":3000}
```

| Level | When |
|-------|------|
| `WARN` | processor failure, retry run gave up, circuit opened |
| `INFO` | decline (with `raw_code`), retry scheduled or retrying, cascade or no processor available, other breaker transitions |
| `DEBUG` | approval, lookup, routine stop, first-choice route |

The fields reuse the metric label values, so the query behind a dashboard spike (`reason="timeout"`,
`processor="meridian-us"`) works unchanged against the logs. The idempotency key is the correlation id across log
lines, the retry history and the processor's own dashboard. Disabled levels cost one `isEnabledForLevel` check.

## Grafana dashboard

[`observability/grafana/payments-dashboard.json`](../observability/grafana/payments-dashboard.json) is a sample
dashboard for a Prometheus data source (import it and pick the data source). Rows:

- **Overview:** charge approval rate, fleet p99 charge latency, retry run success rate, open circuits.
- **Processors:** calls by outcome, p50/p99 by processor, declines by reason, failures by reason.
- **Retries:** retry attempts by category, run results by stop reason, average backoff.
- **Routing and circuit breakers:** cascaded charges, skipped processors, circuit state timeline.

`DashboardContractSpec` reads the dashboard and fails the build if it queries a series the observer doesn't emit.

Alerts worth starting from:

```promql
# A processor's charge failure ratio above 5% for 5 minutes
sum by (processor) (rate(payments_gateway_calls_seconds_count{operation="charge",outcome="failed"}[5m]))
  / sum by (processor) (rate(payments_gateway_calls_seconds_count{operation="charge"}[5m])) > 0.05

# Any circuit open for more than 2 minutes
max_over_time(payments_circuit_state[2m]) == 2 and min_over_time(payments_circuit_state[2m]) == 2
```
