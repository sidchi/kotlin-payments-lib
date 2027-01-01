# kotlin-payments-lib

[![CI](https://github.com/sidchi/kotlin-payments-lib/actions/workflows/ci.yml/badge.svg)](https://github.com/sidchi/kotlin-payments-lib/actions/workflows/ci.yml)

A Kotlin library for **resilient recurring payments**: idempotent charges, decline-aware retries, fallback across
processors, multi-currency money, and an Account Updater simulator. Gateways are mocked; there are no real processor
credentials or proprietary code, and every card number in this repo is synthetic.

> **Status:** v1.0. Core domain model, multi-currency conversion, idempotent charge execution (in-memory and Postgres
> stores), the gateway abstraction with two mock processors, the decline-aware retry engine, processor fallback with
> per-processor circuit breakers, the Account Updater simulator, suspend APIs, and Micrometer/SLF4J observability,
> with a sample Ktor service, a k6 load test, API docs and a design write-up. See [CHANGELOG.md](CHANGELOG.md) and
> [ROADMAP.md](ROADMAP.md).

- **API docs (KDoc):** https://sidchi.github.io/kotlin-payments-lib/
- **Design write-up:** [docs/retry-fallback-design.md](docs/retry-fallback-design.md), on why retry, routing and
  idempotency are separate layers and what each trade-off costs.
- **Runnable examples:** [`payments-examples`](payments-examples/src/main/kotlin/io/github/sidchi/payments/examples),
  compiled and tested in CI.

## Install

Artifacts are published to GitHub Packages, which requires a token with `read:packages` even for public packages:

```kotlin
// build.gradle.kts
repositories {
    mavenCentral()
    maven {
        url = uri("https://maven.pkg.github.com/sidchi/kotlin-payments-lib")
        credentials {
            username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
            password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    implementation("io.github.sidchi:payments-core:1.0.0")
    implementation("io.github.sidchi:payments-idempotency-postgres:1.0.0")   // optional
    implementation("io.github.sidchi:payments-observability:1.0.0")          // optional
}
```

## Why

Subscription businesses lose a surprising share of revenue to *involuntary churn*: renewals that fail for reasons
that have nothing to do with the customer wanting to leave — an expired card, a processor timeout, a soft decline
that would have succeeded an hour later. Recovering those charges safely needs a few things to be right at once:

- **Idempotency** — a retried request must never charge the customer twice.
- **Decline-aware retry** — retry a `do_not_honor` with backoff, but never retry a `stolen_card`.
- **Processor fallback** — route eligible failures to a secondary processor, with a circuit breaker per processor.
- **Fresh credentials** — apply Account Updater results (new PAN/expiry, closed account) before the next attempt.
- **Money that can't lie** — currency-aware minor units (JPY 0, USD 2, KWD 3) and explicit rounding.

This library packages those pieces behind small, testable interfaces.

## Architecture

```
              ChargeRequest (idempotency key, money, payment method)
                                   │
                                   ▼
                        ┌─────────────────────┐
                        │  IdempotencyStore   │──► replay stored ChargeResult
                        └──────────┬──────────┘
                                   ▼
                        ┌─────────────────────┐
                        │    RetryEngine      │  decline taxonomy → retry / stop
                        └──────────┬──────────┘
                                   ▼
                        ┌─────────────────────┐
                        │  ProcessorRouter    │  primary → fallback, circuit breaker each
                        └─────┬──────────┬────┘
                              ▼          ▼
                        Gateway A    Gateway B      (mock processors)
                                   ▲
                 AccountUpdater ───┘  refreshes PAN/expiry before attempts

        every layer ──► PaymentEvent ──► PaymentObserver ──► Micrometer meters, SLF4J logs
```

## Domain model

Everything lives in `io.github.sidchi.payments.domain` and is immutable.

| Type | What it models |
|------|----------------|
| `Money`, `Currency` | Exact amounts as a `Long` of minor units (JPY 0, USD 2, KWD 3, CLF 4 digits). No implicit rounding, no silent overflow, no cross-currency arithmetic. `allocate()` splits an amount by ratios without losing a minor unit. `Currency` is a curated ISO 4217 table (alphabetic + numeric codes) verified against the JDK in tests. |
| `ExchangeRate`, `Conversion` | A directional, timestamped, sourced rate; `convert(money, roundingMode)` returns a `Conversion` recording the input, output, rate and rounding mode, so every FX result is auditable. |
| `PaymentMethod` | Sealed: `TokenizedCard` (brand, last4, `CardExpiry`) or `Wallet` (Apple Pay, Google Pay, PayPal). Tokens only: anything that looks like a raw PAN is rejected and `toString` redacts tokens. |
| `ChargeRequest` | Idempotency key, positive **presentment** amount, payment method, customer, `ChargeInitiator` (customer- vs. merchant-initiated, which changes SCA and retry rules), and an optional **settlement** currency. |
| `ChargeResult` | Sealed: `Approved` (with an optional settlement `Conversion`), `Declined(Decline)`, or `Failed(FailureReason)`. `FailureReason.outcomeKnown` separates "definitely not charged" from "maybe charged" (timeouts), which must be retried with the same key. |
| `DeclineReason` | Sealed **soft vs. hard** taxonomy (`DeclineReason.Soft` / `DeclineReason.Hard`), each reason carrying a default `RecoveryAction`: retry later, authenticate the customer, update the payment method, or stop. |
| `Iso8583DeclineCodes` | Maps common ISO 8583 response codes (`05`, `51`, `54`, `1A`, `R0`, ...) to reasons. Unknown codes fail closed as hard declines. |

```kotlin
val request = ChargeRequest(
    idempotencyKey = IdempotencyKey("sub_123:renewal:2026-12"),
    amount = Money.of("19.99", Currency.USD),
    paymentMethod = TokenizedCard("tok_synthetic_visa", CardBrand.VISA, "4242", CardExpiry.parse("12/27")),
    customerId = "cus_123",
)

when (val result = gateway.charge(request)) {          // any PaymentGateway, e.g. a MockProcessor
    is ChargeResult.Approved -> markPaid(result.chargeId)
    is ChargeResult.Declined -> when (result.decline.recoveryAction) {
        RecoveryAction.RETRY_LATER -> scheduleRetry(request)            // same idempotency key
        RecoveryAction.AUTHENTICATE_CUSTOMER -> emailCustomerToConfirm()
        RecoveryAction.UPDATE_PAYMENT_METHOD -> requestAccountUpdate(request.paymentMethod)
        RecoveryAction.DO_NOT_RETRY -> stopDunning()
    }
    is ChargeResult.Failed ->
        if (result.reason.outcomeKnown) scheduleRetry(request) else reconcileThenRetry(request)
}
```

## Multi-currency

Exchange-rate plumbing lives in `io.github.sidchi.payments.fx`:

| Type | Role |
|------|------|
| `RateSnapshot` | A consistent set of rates published at one instant, quoted against one base currency. Cross rates are derived through the base, so `A -> B -> A` multiplies back to 1 and a snapshot can't contain arbitrage. |
| `ExchangeRateProvider` | `fun interface` returning the newest snapshot. All conversions in a batch should use one snapshot. |
| `InMemoryExchangeRateProvider` | Thread-safe mock/source for tests and simulations; refuses to publish a snapshot older than the current one. |
| `CurrencyConverter` | Converts with a required `RoundingMode` and refuses rates older than `maxRateAge` (`StaleExchangeRateException`). Same-currency conversion never touches the provider. |

```kotlin
val converter = CurrencyConverter(provider, maxRateAge = Duration.ofHours(26))

val request = ChargeRequest(
    idempotencyKey = IdempotencyKey("sub_123:renewal:2026-12"),
    amount = Money.of("12.00", Currency.GBP),          // presented to the customer
    paymentMethod = wallet,
    customerId = "cus_123",
    settlementCurrency = Currency.USD,                 // paid out to the merchant
)

val fx = converter.convert(request.amount, request.settlementCurrency, RoundingMode.HALF_EVEN)
val approved = ChargeResult.Approved(request.idempotencyKey, chargeId, request.amount, settlementConversion = fx)
approved.settlementAmount   // USD amount, with the rate, source and timestamp kept in `fx`
```

Design notes:

- **Rounding is always explicit.** `HALF_EVEN` for neutral reporting, `DOWN` for a customer quote you must honor,
  `UP` when collecting enough to cover a settlement amount. A default would hide a business decision.
- **ISO exponents, not processor exponents.** A few processors treat ISO two-decimal currencies (e.g. HUF, TWD) as
  zero-decimal on the wire; that belongs in the gateway adapter, not in `Currency`.
- **Stale rates fail loudly.** Converting on yesterday's rate is how a merchant silently eats an FX move; the caller
  decides whether to fail, settle in presentment currency, or alert.

Property-based tests (Kotest) check that conversion is monotonic, symmetric around zero, within half a minor unit of
the exact product, and that floor/ceiling bracket half-even by at most one minor unit, across every currency pair.
All rates in tests are synthetic.

## Idempotency

`io.github.sidchi.payments.idempotency` makes "charge at most once" a property of the library rather than of every
caller. A store grants a **lease** per idempotency key; only the lease holder may call the processor.

| Type | Role |
|------|------|
| `IdempotencyStore` | `tryAcquire` / `complete` / `release` / `find` / `purgeCompletedBefore`. Exactly one concurrent caller acquires a key; the rest see `InProgress`, the stored result, or a `FingerprintMismatch`. |
| `RequestFingerprint` | SHA-256 of what decides the money movement (amount, currencies, token, customer, initiator, description, metadata). A key reused for a *different* request is a client bug and is rejected, not replayed. Display-only card data is excluded so an Account Updater expiry refresh doesn't break a retry. |
| `IdempotentChargeExecutor` | Drives the protocol around a `charge` function and decides what each result means for retries (table below). |
| `InMemoryIdempotencyStore` | Lock-free per key via `ConcurrentHashMap.compute`; for tests and single-instance services. |
| `PostgresIdempotencyStore` | In `payments-idempotency-postgres`. One `INSERT ... ON CONFLICT DO UPDATE ... WHERE` per acquire; results stored as flat, queryable `jsonb` via `ChargeResultCodec`. |

| Result | Store action | A retry with the same key… |
|---|---|---|
| `Approved`, `Declined` | complete | replays the stored result |
| `Failed(INVALID_REQUEST)` | complete | replays it; the same request fails the same way |
| `Failed`, outcome known (503, 429) | release | calls the processor again immediately |
| `Failed`, outcome unknown (timeout), or an exception | leave the lease to expire | waits, then **takes over** (`lease.isTakeover`) |

```kotlin
val executor = IdempotentChargeExecutor(PostgresIdempotencyStore(dataSource), leaseDuration = Duration.ofSeconds(60))

when (val outcome = executor.execute(request) { req, lease -> gateway.charge(req) }) {   // forwards req.idempotencyKey
    is IdempotentOutcome.Executed -> respond(outcome.result)
    is IdempotentOutcome.Replayed -> respond(outcome.result)              // retry of a finished charge
    is IdempotentOutcome.InProgress -> conflict(retryAfter = outcome.retryAfter)   // HTTP 409
    is IdempotentOutcome.KeyReused -> unprocessable("Idempotency key reused")      // HTTP 422
}
```

Design notes:

- **No transaction spans the processor call.** Holding a row lock (or an open transaction) across a network call to a
  processor ties database connections to the processor's latency and turns a processor brown-out into a pool
  exhaustion. A lease is a plain row with an expiry, written and read in single auto-committed statements.
- **Unknown outcomes wait out the lease instead of releasing it.** After a timeout the charge may exist at the
  processor. Releasing would let an immediate retry race the processor; waiting for expiry gives it time to settle, and
  the takeover re-sends the *same* key so the processor's own idempotency turns it into a lookup.
- **Lease length must exceed the processor timeout.** Otherwise a slow-but-alive holder can be taken over mid-call. If
  that happens anyway, the late holder's write fails (`LeaseLostException`, surfaced as `Persistence.LEASE_LOST`) and
  the processor-side key still prevents a double charge.
- **App clock, not database `now()`.** Lease arithmetic uses the injected `Clock`, which keeps both stores identical and
  testable; hosts need NTP-synchronized clocks, and lease durations should dwarf any skew.
- **One contract, every store.** `idempotencyStoreContract` (in `payments-core` test fixtures) runs the same suite,
  including a 16-thread race over 25 keys, against the in-memory store and a real Postgres.

## Gateways and mock processors

`io.github.sidchi.payments.gateway` is the adapter boundary. Everything above it (retry engine, router, dunning)
sees only normalized `ChargeResult`s; everything processor-specific lives below it.

| Type | Role |
|------|------|
| `PaymentGateway` | One processor connection: `charge(request)` makes **one** attempt and never throws for processor outcomes; `lookup(key)` asks what happened to an earlier attempt without charging. |
| `ProcessorId` | Slug naming a *connection* (`meridian-us`), the key for per-processor circuit breakers and metrics. |
| `GatewayCapabilities` | Presentment/settlement currencies, card brands and wallets a connection accepts; `supports(request)` lets a router skip guaranteed rejections. |
| `MockProcessor` | Seeded, thread-safe fake processor (below). |
| `ProcessorDialect` | A processor's raw decline codes and id formats, and their mapping to the `DeclineReason` taxonomy. |
| `MockTokens` | Magic tokens that force an outcome: `APPROVE`, `decline("51")`, `TIMEOUT`, `TIMEOUT_AFTER_PROCESSING`, `NETWORK_ERROR`, `UNAVAILABLE`, `RATE_LIMITED`. |

Two deliberately different fictional processors come ready-made in `MockProcessors`:

| | Meridian | Tessera |
|---|---|---|
| Decline codes | ISO 8583 (`51`, `05`, `54`) | snake_case (`insufficient_funds`, `card_declined`) |
| Cards / wallets | Visa, Mastercard, Amex, Discover / — | Visa, Mastercard / Apple Pay, Google Pay |
| Presentment / settlement | USD, EUR, GBP / USD, EUR, GBP | + JPY, INR, KWD / USD, EUR |

```kotlin
val flaky = MockProcessors.tessera(
    config = MockProcessorConfig(
        capabilities = MockProcessors.TESSERA_CAPABILITIES,
        latency = LatencyModel.Spiky(
            base = LatencyModel.Uniform(Duration.ofMillis(80), Duration.ofMillis(250)),
            spike = LatencyModel.Fixed(Duration.ofSeconds(15)),     // long tail -> timeouts
            spikeProbability = 0.02,
        ),
        timeout = Duration.ofSeconds(5),
        faults = FaultRates(unavailable = 0.03, rateLimited = 0.01, networkError = 0.005),
        declineRate = 0.12,
        declineCodes = mapOf("insufficient_funds" to 5, "card_declined" to 3, "expired_card" to 1),
        processedWhenResponseLost = 0.5,                           // a lost response may still have charged
    ),
    seed = 2026,
)
```

Each call draws, in order: an infrastructure fault (503/429 before processing, or a dropped connection), then a
decision (decline with a code from the mix, or approve), then latency (over the timeout means `Failed(TIMEOUT)` after
waiting exactly the timeout). Design notes:

- **Processor-side idempotency is simulated, not assumed.** The mock records results per key: a same-key retry replays
  the original charge, a key reused with different parameters is `INVALID_REQUEST`. Paired with
  `IdempotentChargeExecutor`, a takeover calls `lookup` first, so "timed out but charged" ends as exactly one charge
  (see `GatewayIdempotencySpec`).
- **Timeouts are emergent.** They come from the latency model's tail crossing the client deadline, not from a separate
  "timeout rate", so tightening a timeout in a test changes the failure rate the way it would in production.
- **Raw codes stay in the processor's dialect.** Configs and magic tokens use the processor's own codes, and the
  dialect owns the mapping. A code from the wrong dialect (`"51"` sent to Tessera) normalizes to `Unknown`, which fails
  closed as a hard decline — the safe default for a code an adapter has never seen.
- **Synchronous for now.** `charge` blocks for the simulated latency through an injectable `Sleeper` (shared with the
  retry engine, in `io.github.sidchi.payments.time`), so tests run in microseconds and assert exact waits. Suspend APIs arrive with the coroutines roadmap item.
- **Reproducible.** One seed drives every draw; the same seed, config and requests give the same results.

## Retry engine

`io.github.sidchi.payments.retry` decides whether, when and under which key to try a charge again.

| Type | Role |
|------|------|
| `RetryPolicy` | Maps the last result to a `RetryDecision`: hard declines, `AuthenticationRequired` and `INVALID_REQUEST` stop; soft declines follow a per-reason schedule; processor errors and timeouts back off in milliseconds; 429s get their own backoff. Two run-wide budgets on top: `maxAttempts` requests sent and a `window` from the first attempt. |
| `Backoff` | `ExponentialBackoff` (capped, with `Jitter.FULL` / `EQUAL` / `NONE`) for failures that clear in seconds; `FixedSchedule` (with a random `spread`) for declines that clear in days. Each knows its own retry cap. |
| `RetryEngine` | Runs attempts against a `PaymentGateway`. Short waits are slept in-process; long ones return `RetryOutcome.Scheduled` so a job scheduler can resume the run later. |
| `RetryHistory` | Immutable record of the run (attempts, keys, next attempt time, stop reason). It is all the state a scheduled retry needs to persist. |
| `RetryKeys` | Same key after a failure, a new derived key (`<key>:retry-n`) after each decline. |

Default schedules (starting points for renewals, not network rules):

| Result | Retries |
|---|---|
| `InsufficientFunds` | +1, +3, +5, +7 days (each with up to 2 h of spread) |
| `DoNotHonor`, `ExceedsLimit` | +1, +3, +7 days |
| `IssuerUnavailable` | 5 s doubling to 15 min, 5 retries |
| `ProcessingError` | 1 s doubling to 30 s, 3 retries |
| `Failed`: 503, timeout, dropped connection | 250 ms doubling to 4 s, 4 retries, full jitter |
| `Failed`: 429 | 1 s doubling to 8 s, 3 retries, full jitter |
| hard decline, `AuthenticationRequired`, `INVALID_REQUEST` | none |
| run-wide | at most 15 requests, all within 30 days of the first |

```kotlin
val engine = RetryEngine(gateway, RetryPolicy(), maxInlineDelay = Duration.ofSeconds(10))

val history = loadHistory(request) ?: RetryHistory.start(request.idempotencyKey)

when (val outcome = engine.execute(request, history)) {
    is RetryOutcome.Succeeded -> markPaid(outcome.result.chargeId)
    is RetryOutcome.Scheduled -> {                                   // e.g. insufficient funds: back in 1 day
        saveHistory(outcome.history)
        jobs.schedule(at = outcome.nextAttemptAt) { /* call engine.execute(request, history) again */ }
    }
    is RetryOutcome.GaveUp -> when (outcome.reason) {
        StopReason.HARD_DECLINE -> requestAccountUpdate(request.paymentMethod)   // or stop dunning; see recoveryAction
        StopReason.AUTHENTICATION_REQUIRED -> emailCustomerToConfirm()
        else -> stopDunning(outcome.reason)
    }
}
```

Design notes:

- **The key rule is the subtle part.** Processors remember the result of a key, declines included, so re-sending a
  declined request under the same key replays the old decline without asking the issuer. After a *decline* the engine
  moves to a derived key; after a *failure* (no issuer answer) it keeps the key, so a retry of a request that did reach
  the processor resolves to the original charge.
- **Look up before re-sending an unknown outcome.** After a timeout the engine calls `gateway.lookup(key)` first. If the
  processor already recorded an approval or decline, that is the answer and nothing is sent; if not, the same key is
  re-sent. Lookups don't count against `maxAttempts`, which caps requests that reach the network.
- **Two time scales, one policy.** A 503 is worth retrying 250 ms later; insufficient funds is worth retrying after
  payday. Instead of two retry systems, every decision is a delay, and `maxInlineDelay` decides whether to sleep or to
  hand back a `Scheduled` outcome with the history to persist. A resumed run re-checks the budgets (the job may have
  run days late) and an early trigger returns the same `Scheduled` outcome without calling the processor.
- **Full jitter by default.** Renewal batches start at the same minute and processor brown-outs fail many calls at once;
  un-jittered exponential backoff makes all of them retry in lockstep. `FixedSchedule.spread` does the same for
  day-scale retries. All randomness comes from an injectable `Random`, so schedules are reproducible in tests.
- **Fail closed.** Unknown decline codes are hard declines, soft reasons without a configured schedule stop with
  `NO_RETRY_RULE`, and a policy that tries to auto-retry `AuthenticationRequired` is rejected at construction.
- **Per-attempt idempotency.** Concurrent runs for one business event must still be prevented by the caller, e.g. by
  wrapping each `execute` in `IdempotentChargeExecutor` under `history.nextKey`; the engine itself holds no locks.

## Processor fallback and circuit breakers

`io.github.sidchi.payments.routing` decides *where* a charge goes; the retry engine still decides *when*.
`ProcessorRouter` is itself a `PaymentGateway`, so it slots in under `RetryEngine` unchanged.

| Type | Role |
|------|------|
| `ProcessorRouter` | Walks processor connections in preference order. Skips those that can't take the request (`GatewayCapabilities`) or whose circuit is open, and cascades to the next on results the `FallbackPolicy` allows. `route(request)` returns a `RoutingOutcome` with every step (attempted or skipped, and why). |
| `FallbackPolicy` | Which results cascade: 503 / 429 and issuer-path soft declines (`IssuerUnavailable`, `ProcessingError`) by default, at most 2 processors per charge. Refuses unknown outcomes at construction. |
| `CircuitBreaker` | Count-based closed → open → half-open breaker per `ProcessorId`, with injectable `Clock` and a transition listener. |
| `CircuitBreakerRegistry` | One breaker per connection, with per-processor config overrides; share one per process. |
| `RoutePins` | Remembers which processor holds an unresolved (timed-out) attempt for a key; `InMemoryRoutePins` for single-process use, `PostgresRoutePins` when more than one instance retries (see [Shared routing state](#shared-routing-state)). |

| Result at a processor | Router | Breaker |
|---|---|---|
| `Approved` | stop | success |
| any decline | stop, except issuer unavailable / processing error, which cascade | success |
| `Failed` 503 / 429 | cascade | failure |
| `Failed` timeout / dropped connection | stop and **pin the key** to this processor | failure |
| `Failed(INVALID_REQUEST)` | stop | ignored |
| unsupported currency / brand / wallet | skip, no breaker permit used | — |
| circuit open | skip | — |

```kotlin
val breakers = CircuitBreakerRegistry(
    defaultConfig = CircuitBreakerConfig(failureRateThreshold = 0.5, slidingWindowSize = 20, minimumCalls = 10),
    listener = { t -> log.warn("circuit ${t.processorId}: ${t.from} -> ${t.to}") },
)
val router = ProcessorRouter(listOf(meridianUs, tesseraUs), breakers)   // preference order
val engine = RetryEngine(router, RetryPolicy())                         // retries go through the router too

val routed = router.route(request)                                      // or engine.execute(request)
routed.steps  // [Attempted(meridian-us, Failed(PROCESSOR_UNAVAILABLE)), Attempted(tessera-us, Approved(...))]
```

Design notes:

- **Never move a key that might have charged.** Idempotency keys are unique *per processor*, so sending a timed-out
  key to a second processor can charge the customer twice. The policy refuses to cascade on unknown outcomes, and the
  router pins the key to the processor that timed out: later charges and lookups for that key go only there, even
  once the preferred processor is healthy again, until it returns an approval or decline. If the pinned processor's
  circuit is open, the router fails fast rather than failing over. Pins must outlive the retry run and be visible to
  every instance, so use `PostgresRoutePins` when retries resume in another process.
- **Declines are processor health successes.** The processor did its job; the issuer said no. Counting declines
  would let a renewal-day wave of insufficient-funds declines trip a perfectly healthy processor. 429s *do* count:
  shedding load to another processor is exactly what helps.
- **Cascade declines sparingly.** Re-sending a declined card through another acquirer is still a re-attempt under
  card-network retry rules, and the issuer usually answers the same way. Only declines about the *path* to the issuer
  cascade by default; insufficient funds goes back to the retry engine's day-scale schedule.
- **Return the most useful result.** When a 503 at the fallback follows an issuer decline at the primary, the router
  returns the decline, so the retry engine moves to a fresh key and the decline's own backoff instead of hammering
  the same key.
- **Permits are generation-stamped.** A slow call started while closed that finishes during half-open is discarded,
  not counted as a probe; a call that throws frees its probe slot. Open → half-open happens lazily on the clock, so
  breakers need no background threads.
- **Capability-aware routing.** An Amex charge on a Meridian outage is not "failed over" to Tessera, which doesn't
  take Amex: it is skipped (no breaker permit used) and the 503 is returned for the retry engine to back off.

## Account Updater

`io.github.sidchi.payments.accountupdater` keeps cards on file current. Card networks run updater services (Visa
Account Updater, Mastercard Automatic Billing Updater) that tell merchants about reissued, renewed and closed cards
before the next renewal declines. This package simulates one, batch and real-time, and decides how each answer
changes the card on file. Formats and codes follow the public concepts, simplified; nothing here is a network spec.

| Type | Role |
|------|------|
| `AccountUpdate` | Sealed result per card: `NewAccount` (`A`, replacement card), `NewExpiry` (`E`), `AccountClosed` (`C`), `ContactCardholder` (`Q`), `NoChange` (`V`), `NoMatch` (`N`). |
| `applyTo(current, inquiredToken)` | Turns an update into a `CardOnFileDecision`: `KeepCharging(card, changed)` or `RequestNewPaymentMethod`. Ignores updates for a card that was already replaced, and expiries that would move backwards. |
| `InquiryBatch` / `ResponseBatch` | A batch of cards to check (merchant reference + `TokenizedCard`) and the per-card answers; `countsByCode` for batch monitoring. |
| `AccountUpdaterFileFormat` | Pipe-delimited header / detail / trailer files. Strict: a bad count, unknown code, duplicate reference or anything that looks like a PAN rejects the whole file, with the line number. |
| `SimulatedCardNetwork` | Synthetic issuer events (`reissue`, `renew`, `close`, `optOut`) with effective dates. Answers inquiries as of a date, following reissue chains; pushes every event to `AccountUpdateListener`s. |
| `AccountUpdaterSimulator` | Processes an inquiry file into a response file as of a processing time. |
| `RealTimeAccountUpdater` | On-demand inquiry for one card, e.g. right after an expired-card decline. The network implements it. |

```
H|AUQ|1|merchant_042|batch-2026-12-01|2026-12-01T02:00:00Z      inquiry: one line per card on file, tokens only
D|sub_1001|tok_visa_a1|VISA|4242|03/27
T|1

H|AUR|1|merchant_042|batch-2026-12-01|2026-12-03T05:00:00Z      response: code, then the replacement card if any
D|sub_1001|tok_visa_a1|A|tok_visa_b7|VISA|8812|09/30
T|1
```

```kotlin
// Nightly: inquire about every card that renews in the next cycle, a few days ahead.
val inquiry = InquiryBatch(header, dueForRenewal.map { InquiryRecord(it.subscriptionId, it.card) })
upload(AccountUpdaterFileFormat.writeInquiry(inquiry))

// Later: apply the response.
AccountUpdaterFileFormat.parseResponse(download()).records.forEach { record ->
    when (val decision = record.applyTo(cardsOnFile.get(record.merchantReference))) {
        is CardOnFileDecision.KeepCharging -> if (decision.changed) cardsOnFile.save(record.merchantReference, decision.card)
        is CardOnFileDecision.RequestNewPaymentMethod -> emailCustomerToUpdateCard(record.merchantReference)
    }
}

// Real time: listen for pushes, and inquire after an expired-card decline before giving up.
network.subscribe { event -> applyPush(event.update.applyTo(cardOnFileFor(event.token), inquiredToken = event.token)) }
if (outcome is RetryOutcome.GaveUp && lastDecline.recoveryAction == RecoveryAction.UPDATE_PAYMENT_METHOD) {
    val decision = realTimeUpdater.inquire(card).applyTo(card)   // new card -> new retry run with a new key
}
```

Design notes:

- **Tokens in, tokens out.** Real updater files carry card numbers; here the vault is assumed to have done that
  exchange, so files carry tokens and the PAN guard on `TokenizedCard` rejects anything that looks like a card number,
  at parse time with the line number (without echoing the digits).
- **Batch and real time race; the newer card wins.** A batch response is days old by the time it arrives and can
  describe a card already replaced by a real-time push. Every response says which token it was about, and `applyTo`
  ignores responses for a token that is no longer on file, even a closure (the *old* number closing after a reissue is
  routine). Expiries only move forward, so a stale renewal can't shorten a card.
- **Reject the whole file.** A trailer count mismatch usually means a truncated transfer. Applying the parsed half
  would leave the rest silently stale, so parsing is all-or-nothing and the file is requested again.
- **No match is not no change.** `N` means the issuer or brand doesn't participate; it says nothing about the card.
  Monitoring `countsByCode` per batch shows when match rates drop, which usually means a file or enrolment problem.
- **A new token is a new charge.** `RequestFingerprint` includes the token, so a charge with a replacement card is a
  different request: start a new retry run under a new idempotency key rather than re-sending the declined one.
  A new expiry keeps the token, so it doesn't change the fingerprint.
- **Simulated issuer chains.** The network follows reissues (`tok_a` → `tok_b` → `tok_c`), applies renewals along the
  way, and stops at a closure or opt-out; replacement tokens must be new, which keeps chains acyclic. Effective dates
  let tests submit on the 1st, reissue on the 2nd and process on the 3rd.

## Card-network reattempt limits

`RetryPolicy` bounds one retry run. Card networks limit reattempts on the *card*, so two subscriptions on one card, or
next month's renewal after this month's dunning gave up, spend the same allowance.
`io.github.sidchi.payments.compliance` enforces that.

| Type | Role |
|------|------|
| `ReattemptGuard` | `PaymentGateway` decorator for one processor connection. Admits each merchant-initiated charge through the ledger; a refused charge is not sent and returns `Failed(REATTEMPT_BLOCKED)`. |
| `AttemptLedger` | Atomic check-and-reserve per credential (a SHA-256 of the token). `InMemoryAttemptLedger` for single-process use, `PostgresAttemptLedger` to share one allowance across instances. |
| `ReattemptLimits` | Rolling-window limits per card brand. `SAMPLE` is illustrative; take real numbers from your acquirer. |

```kotlin
val ledger = InMemoryAttemptLedger()
val router = ProcessorRouter(listOf(meridianUs, tesseraUs).map { it.withReattemptGuard(ledger) })
val engine = RetryEngine(router, RetryPolicy())   // gives up with StopReason.REATTEMPT_BLOCKED
```

Design notes:

- **Guard below the router.** A cascade to a second acquirer is a second authorization request to the issuer, so it has
  to be a second entry in the ledger.
- **Reserve, then settle.** Counting first and recording afterwards would let 16 concurrent renewals all see the last
  free slot. The slot is taken before the send and returned only if the issuer provably never saw it; a timeout, an
  exception or a crash leaves it counted.
- **Same-key resends always pass.** Resending a timed-out key is how an unknown outcome gets resolved, so it is admitted
  even at the limit, and a 503 on the resend doesn't return the slot the timed-out send used.
- **Blocked is not final.** `IdempotentChargeExecutor` releases a blocked key, so the same renewal can run once the
  window has moved on, and circuit breakers ignore the result.

## Shared routing state

Two safety mechanisms hold state that has to be the same on every instance: *which processor may hold this key* and
*how much of this card's reattempt allowance is spent*. With in-memory implementations, each pod has its own answer, so
a charge that timed out on one pod can be failed over by another, and a card can be retried once per pod.
`payments-idempotency-postgres` has Postgres implementations of both, applied with migration
`V3__create_payment_routing_state.sql` (or `PostgresRoutingSchema.create(dataSource)` in tests).

```kotlin
val pins = PostgresRoutePins(dataSource)
val ledger = PostgresAttemptLedger(dataSource)
val breakers = CircuitBreakerRegistry()
val router = ProcessorRouter(
    listOf(meridianUs, tesseraUs).map { it.withReattemptGuard(ledger) },
    breakers,
    pins = pins,
)
```

| Type | Role |
|------|------|
| `PostgresRoutePins` | One row per key, upserted. A pin is durable when `pin` returns, so no other instance can route the key elsewhere afterwards. `purgePinnedBefore` sweeps unresolved pins. |
| `PostgresAttemptLedger` | Admission and settlement each run in one transaction that first takes a per-credential advisory lock, so limit check and slot reservation are one step across instances. `purgeAttemptsBefore` trims old attempts. |
| `AdmissionPolicy` | The rolling-window arithmetic, shared by every ledger so the in-memory and Postgres versions cannot drift apart. |
| `routePinsContract`, `attemptLedgerContract` | Test fixtures (`testFixtures(project(":payments-core"))`): one behavioural suite that the in-memory and Postgres implementations both pass, and that yours can too. |

Design notes:

- **One contract, several stores.** The suites that used to test only the in-memory ledger now live in test fixtures and
  run against both implementations, so "the Postgres version behaves the same" is a test result, not a claim.
- **Advisory lock, not `SERIALIZABLE`.** The invariant is an aggregate over rows that may not exist yet (the last free
  slot), so row locks have nothing to lock and serializable isolation would turn contention into retried
  transactions. `pg_advisory_xact_lock` keyed by the credential queues only operations on the same card.
- **Fail loudly.** A database error propagates. A router that could not record a pin must not carry on treating the key
  as freely routable.

## Processor webhooks

After a timeout the processor knows what happened and you don't. `WebhookHandler` takes its webhook, closes the
idempotency key so retries replay the decision, and removes the route pin.

```kotlin
val handler = WebhookHandler(
    endpoints = mapOf(
        ProcessorId("meridian") to WebhookEndpoint(
            WebhookVerifier(listOf(currentSecret, retiringSecret)),
            MockWebhookCodec(MeridianDialect), // a real adapter decodes its processor's payload here
        ),
    ),
    store = PostgresIdempotencyStore(dataSource),
    pins = PostgresRoutePins(dataSource),
    events = PostgresWebhookEventStore(dataSource),
)

// In the HTTP layer: the processor id comes from the URL, and the body is the raw bytes.
val outcome = handler.handle(ProcessorId("meridian"), request.header("X-Signature"), rawBody)
if (outcome is WebhookOutcome.Conflict) alert(outcome)
respond(
    when {
        outcome.acknowledge -> 200
        outcome is WebhookOutcome.Rejected -> 400
        else -> 503 // deferred: redeliver
    },
)
```

| Concern | How it is handled |
|---|---|
| Forgery | HMAC-SHA256 over `"<timestamp>.<raw body>"`, constant-time comparison, one set of secrets per processor. |
| Replay | The signed timestamp must be within 5 minutes (configurable); event ids are deduplicated inside that window and beyond. |
| Key rotation | Several secrets verify at once, the retiring one with an `expiresAt`; the result names the secret that matched. |
| Redelivery and crashes | An event is recorded after it is applied, so a crash repeats harmless work instead of losing the event. |
| Out-of-order delivery | No timestamps are compared. Decisions are first-writer-wins and never overwritten; pending events change nothing. |
| Cascades | A decline closes a key only if the key is pinned to the sender, otherwise a second processor could still approve it. |
| Contradictions | A second approval, or money moving for a recorded decline, returns `WebhookOutcome.Conflict` for a person. |

Not covered: a webhook doesn't update the reattempt ledger, and `MockWebhookCodec` sends no FX conversion, so an
approval recorded from a webhook has no `settlementConversion`. Apply `V4__create_payment_webhook_events.sql` (or
`PostgresWebhookSchema.create(dataSource)` in tests) for the Postgres event store.

## Refunds and voids

`io.github.sidchi.payments.refund` gives money back without giving it back twice.

```kotlin
val service = RefundService(listOf(meridianRefunds), PostgresRefundLedger(dataSource))
val charge = OriginalCharge.of(meridian.processorId, approval)

when (val outcome = service.reverse(ReversalRequest(IdempotencyKey("cancel_8841"), charge))) {
    is ReversalOutcome.Succeeded -> receipt(outcome.record.type, outcome.record.amount)   // VOID or REFUND
    is ReversalOutcome.Rejected -> explain(outcome.reason)
    is ReversalOutcome.Unresolved -> retrySameRequestAfter(outcome.record.leaseExpiresAt)
    is ReversalOutcome.InProgress -> retrySameRequestAfter(outcome.retryAfter)
    is ReversalOutcome.NotAttempted -> retryLater()
    ReversalOutcome.KeyReused -> unprocessable("Idempotency key reused")
}
```

| Concern | How it is handled |
|---|---|
| Over-refunding | The amount is reserved before it is sent. Succeeded plus pending reversals never exceed the charge, across instances (`SELECT ... FOR UPDATE` on the charge's row). |
| Void or refund | Unsettled and the whole charge, with nothing else reserved: void. Settled: refund. A partial refund of an unsettled charge is `NOT_SETTLED`. |
| Settlement batch closes mid-call | A void answered `ALREADY_SETTLED` is switched to a refund under a different processor key. The new type is stored first. |
| Timeout or dropped connection | The amount stays reserved. A retry of the same request looks the reversal up, then resends the same processor key. |
| 503 or 429 | A first attempt returns its reservation. After a takeover it does not, since the earlier send may have arrived. |
| Stalled worker | Leases and attempt numbers stop an old holder from freeing what a newer one holds. |

Limits to know about: an `Unresolved` reversal holds its amount until the same request is sent again, so callers must
persist and retry them. Refunds are in the presentment currency; the FX difference against the original settlement is
not tracked. Real adapters need a processor that honours idempotency keys on voids and refunds.

## Durable retry scheduler

`RetryEngine` returns `RetryOutcome.Scheduled` when the next attempt is days away (insufficient funds: try again in
three days). `RetryScheduler` is the job runner that outcome asks for: it parks the run in a `RetryJobStore` and resumes
it when due, from as many worker processes as you like.

```kotlin
val store = PostgresRetryJobStore(dataSource)           // or InMemoryRetryJobStore() in tests
val scheduler = RetryScheduler(store, engine, leaseDuration = Duration.ofMinutes(5))

val outcome = engine.execute(request)
if (outcome is RetryOutcome.Scheduled) scheduler.schedule(request, outcome)   // idempotent per base key

// on a timer, in every worker:
val report = scheduler.runDue()   // RunReport(claimed, succeeded, gaveUp, rescheduled, lost, errored)
```

| Failure | What happens |
|---|---|
| Worker crashes mid-run | Nothing was persisted; the lease expires, another worker claims the job (higher fence) and resumes from the last saved history. The in-flight attempt keeps its idempotency key and the engine looks it up before re-sending, so the customer is not charged twice. |
| Worker stalls, then wakes after a takeover | Its `reschedule`/`finish` throws `StaleClaimException` (fencing token mismatch), counted in `RunReport.lost`. The newer claim's result stands. |
| A run throws | Counted in `RunReport.errored` and passed to `onError`; the job is retried after its lease. `RetryJob.claims` shows jobs that keep doing this. |

`PostgresRetryJobStore` claims with one `UPDATE ... FROM (SELECT ... FOR UPDATE SKIP LOCKED)` statement, so workers
never wait on each other or receive the same job; settling is `UPDATE ... WHERE fence = ? AND lease_expires_at IS NOT
NULL`. The schema is `db/migration/V2__create_payment_retry_jobs.sql` (or `PostgresRetrySchema.create(dataSource)`).
Request and history are stored as flat `jsonb` (`RetryJobCodec`), so `SELECT history->>'attempts' ...` works in `psql`.
`retryJobStoreContract` in the `payments-core` test fixtures is the shared behaviour suite both stores pass.

## Coroutines and observability

`payments-core` offers suspending twins of the gateway and retry engine, and reports what it does as `PaymentEvent`s;
`payments-observability` turns those events into Micrometer metrics and SLF4J structured logs. Details, metric and
log-field reference, and alert examples: [docs/observability.md](docs/observability.md).

| Type | Role |
|------|------|
| `SuspendPaymentGateway`, `PaymentGateway.asSuspending()` | Suspending gateway contract; adapter that runs a blocking gateway on `Dispatchers.IO`. Charges run `NonCancellable` so a cancelled caller never loses the result of a charge the processor may have approved. |
| `SuspendRetryEngine` | Same loop as `RetryEngine` (shared `inline` implementation), with `delay()` backoff: cancellable, no parked threads, virtual time in tests. |
| `PaymentEvent`, `PaymentObserver` | Sealed events (gateway call, retry attempt, retry outcome, route, circuit transition) and a `fun interface` to receive them. Observer exceptions are swallowed. |
| `gateway.observed(observer)` | Times each charge and lookup per processor connection on a monotonic clock. |
| `MicrometerPaymentObserver` | Bounded-cardinality meters: gateway latency histograms, retry attempts/backoff/runs, cascades, skips, circuit transitions and state. |
| `LoggingPaymentObserver` | SLF4J 2 key-value log lines whose fields match the metric tags; WARN for failures, give-ups and open circuits. |

```kotlin
val observer = PaymentObserver.of(MicrometerPaymentObserver(meterRegistry), LoggingPaymentObserver())
val router = ProcessorRouter(
    listOf(meridianUs.observed(observer), tesseraUs.observed(observer)),
    CircuitBreakerRegistry(listener = observer.asCircuitBreakerListener()),
    observer = observer,
)
val engine = SuspendRetryEngine(router.asSuspending(), RetryPolicy(), observer = observer)

val outcome = engine.execute(request)   // suspends through backoff instead of blocking a thread
```

A sample Grafana dashboard for these metrics is in
[`observability/grafana/payments-dashboard.json`](observability/grafana/payments-dashboard.json); a test fails the
build if it queries a series the observer doesn't emit.

## Sample service and load test

`payments-sample-service` is a small Ktor service over the library: `POST /v1/charges` with an `Idempotency-Key`
header runs the idempotency lease and the processor router against two mock processors, and `GET /metrics` serves the
meters the sample Grafana dashboard reads. It has no authentication and binds to loopback by default.

```bash
./gradlew :payments-sample-service:run

curl -i http://127.0.0.1:8080/v1/charges \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: sub_123:renewal:2026-12' \
  -d '{"amountMinor":1999,"currency":"USD","customerId":"cus_123",
       "card":{"token":"tok_synthetic_visa","brand":"visa","last4":"4242","expiry":"12/29"}}'
```

`./loadtest/run.sh` drives it with k6. On a 4 vCPU CI runner with 256 charge threads, 1,000 new charges per second ran
at a p99 of 555 ms, of which the mock processors' latency model alone accounts for about 550 ms. With 64 threads the
same load saturates the service. Method, full results and their limits are in
[docs/load-testing.md](docs/load-testing.md).

## Modules

| Module          | Purpose                                                        |
|-----------------|----------------------------------------------------------------|
| `payments-core` | Domain model, FX, idempotency, gateway abstraction and mock processors, processor webhooks, refunds and voids, blocking and suspending retry engines, processor fallback and circuit breakers, Account Updater simulator, `PaymentEvent` observer SPI (only runtime dependency: `kotlinx-coroutines-core`) |
| `payments-idempotency-postgres` | `PostgresIdempotencyStore`, `PostgresRetryJobStore`, routing state, `PostgresWebhookEventStore` and `PostgresRefundLedger` + schema migrations (`db/migration/V1__...` to `V5__...`); plain JDBC, bring your own driver and pool |
| `payments-observability` | `MicrometerPaymentObserver` and `LoggingPaymentObserver` (depends on `micrometer-core` and `slf4j-api`; bring your own registry and logging backend) |
| `payments-examples` | Runnable usage examples (router cascade, idempotent replay, dunning, FX), tested in CI; not published |
| `payments-sample-service` | Sample Ktor service used as the load-test target; not part of the library |

## Build

Requires JDK 21 (bytecode targets Java 17). The Gradle wrapper downloads everything else.

```bash
./gradlew build          # compile, detekt (incl. ktlint rules), unit tests
./gradlew test           # tests only
./gradlew detekt         # static analysis only; HTML report in payments-core/build/reports/detekt/
```

The Postgres store's integration tests run when `PAYMENTS_TEST_POSTGRES_URL` points at a disposable database (CI
provides one as a service container; without it they're skipped locally and fail on CI):

```bash
docker run --rm -d -p 5432:5432 -e POSTGRES_PASSWORD=payments -e POSTGRES_USER=payments \
  -e POSTGRES_DB=payments_test postgres:16-alpine
PAYMENTS_TEST_POSTGRES_URL='jdbc:postgresql://localhost:5432/payments_test?user=payments&password=payments' \
  ./gradlew :payments-idempotency-postgres:test
```

## API docs and releases

```bash
./gradlew dokkaGeneratePublicationHtml   # one KDoc site for the three library modules -> build/dokka/html
```

The `API docs` workflow builds the site on every pull request and publishes it to GitHub Pages from `main`
(Settings → Pages → Source: GitHub Actions). Pushing a tag such as `v1.0.0` runs the `Release` workflow: it checks that
the tag matches `version` in `gradle.properties`, runs the full build, publishes the three library modules to GitHub
Packages and creates the GitHub release.

## Tooling

- **Kotlin 2.1** with [explicit API mode](https://kotlinlang.org/docs/whatsnew14.html#explicit-api-mode-for-library-authors)
  — every public declaration states its visibility and type, so the library's API surface is deliberate.
- **Gradle (Kotlin DSL)** with a version catalog in `gradle/libs.versions.toml`.
- **JUnit 5 + Kotest** on the JUnit Platform: Kotest for specs and property-based tests, JUnit where it reads better.
- **detekt** with the `detekt-formatting` (ktlint) rule set; config in `config/detekt/detekt.yml`, zero issues allowed.
- **GitHub Actions** runs `./gradlew build` on every push and pull request.

## Roadmap

See [ROADMAP.md](ROADMAP.md). Each item ships as one reviewed pull request.
