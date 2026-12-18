# Roadmap — kotlin-payments-lib
A Kotlin library for resilient recurring payments: idempotent charges, retry/fallback across processors, multi-currency money, and an Account Updater simulator. Gateways are mocked; no real processor credentials or proprietary code. Each item is one PR. The daily pipeline takes the first unchecked item.
- [x] 1. Scaffold: Kotlin 2.x, Gradle (Kotlin DSL), JUnit 5 + Kotest, detekt/ktlint, GitHub Actions CI, README
- [x] 2. Core domain: Money, PaymentMethod (tokenized card, wallet), ChargeRequest, ChargeResult, sealed decline taxonomy (soft vs. hard declines)
- [x] 3. Multi-currency: ISO 4217 currency metadata (minor units, e.g. JPY 0, USD 2, KWD 3), exchange-rate provider interface with timestamped rate snapshots, conversion with explicit rounding mode, presentment vs. settlement currency on charges, mock rate source with property-based tests
- [x] 4. Idempotency: idempotency-key store interface, in-memory and Postgres implementations, concurrency tests
- [x] 5. Gateway abstraction + two mock processors with configurable latency, error rates, and decline codes
- [x] 6. Retry engine: decline-code-aware retry policy, exponential backoff with jitter, max-attempt and time-window limits
- [x] 7. Processor fallback / cascading: route to secondary processor on eligible failures, circuit breaker per processor
- [x] 8. Account Updater simulator: batch file in/out (updated PAN/expiry, closed account, contact cardholder) plus a real-time update hook
- [x] 9. Coroutines + observability: suspend APIs, structured logging, Micrometer metrics, sample Grafana dashboard JSON
- [x] 10. Load test: Gatling or k6 against a sample Ktor service, documented throughput and p99 results
- [x] 11. Polish: KDoc site, usage examples, design doc on retry/fallback trade-offs, publish to GitHub Packages, v1.0 release

## Phase 2
v1.0 makes a single charge safe. Phase 2 is about running the library in production: limits that span retry runs, state that survives restarts and is shared between instances, and evidence that the safety claims hold under failure. Same rules: mocked processors, synthetic data, one PR per item.
- [x] 12. Card-network reattempt guard: per-credential rolling-window attempt ledger that caps declined reattempts across retry runs and processors, locks credentials after never-retry declines, admits atomically under concurrency, and is safe for same-key resends after a timeout
- [ ] 13. Durable retry scheduler: Postgres-backed job store for `RetryOutcome.Scheduled` runs, workers claiming with `FOR UPDATE SKIP LOCKED` under fenced leases, crash-recovery tests against a real database
- [ ] 14. Shared routing state: Postgres `RoutePins` and `AttemptLedger` behind contract test suites shared with the in-memory implementations, with multi-instance race tests
- [ ] 15. Processor webhooks: HMAC signature verification with replay window and key rotation, deduplicated and out-of-order-safe event handling that resolves unknown outcomes and clears route pins
- [ ] 16. Refunds and voids: idempotent full and partial refunds with a refundable-balance invariant, void-vs-refund selection, unknown-outcome handling, property tests over concurrent partial refunds
- [ ] 17. Settlement reconciliation: match a processor settlement report against recorded results (missing, orphaned, amount and FX mismatches), with a typed discrepancy report and golden-file tests
- [ ] 18. Deterministic simulation testing: seeded end-to-end harness injecting timeouts, crashes and lease expiry into the full stack, asserting no double charge over thousands of schedules and printing a replayable seed on failure
- [ ] 19. Tracing: OpenTelemetry module with spans for retry runs, routing decisions and gateway calls, context propagation through the suspend APIs, no tokens or customer ids in attributes
- [ ] 20. API stability: binary-compatibility validation in CI, a documented deprecation policy, and a v2 migration note for enum and sealed-type evolution
