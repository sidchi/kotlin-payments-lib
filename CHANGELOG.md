# Changelog

## Unreleased

- **Refunds and voids**: `RefundService` reverses a charge idempotently, as a void before settlement and a refund after
  it, and a `RefundLedger` keeps succeeded plus pending reversals within the charged amount (`InMemoryRefundLedger`, and
  `PostgresRefundLedger` with migration `V5__create_payment_reversals.sql`). Adds the `ReversalGateway` adapter
  interface, `MockReversalProcessor` and the `refundLedgerContract` test fixture.
- **Processor webhooks**: `WebhookHandler` verifies HMAC-SHA256 signatures (replay window, rotating secrets),
  deduplicates events and resolves unknown outcomes and route pins, tolerating late and out-of-order delivery. Adds
  `ResolvableIdempotencyStore` (implemented by both stores; `IdempotencyStore` is unchanged), `WebhookEventStore` with
  in-memory and Postgres implementations (migration `V4__create_payment_webhook_events.sql`), `MockWebhookCodec`, and
  the `resolvableStoreContract` and `webhookEventStoreContract` test fixtures.
- **Shared routing state**: `PostgresRoutePins` and `PostgresAttemptLedger` in `payments-idempotency-postgres` (migration
  `V3__create_payment_routing_state.sql`, `PostgresRoutingSchema`) so processor pins and the reattempt allowance are the
  same on every instance. Adds `AdmissionPolicy` and `HardDeclineCodes` to `payments-core`, and the `routePinsContract`
  and `attemptLedgerContract` test fixtures that the in-memory and Postgres implementations both pass.
- **Durable retry scheduler**: `RetryScheduler` and the `RetryJobStore` interface persist `RetryOutcome.Scheduled` runs
  and resume them from any number of workers under fenced leases (`InMemoryRetryJobStore`, and `PostgresRetryJobStore`
  with `FOR UPDATE SKIP LOCKED` in `payments-idempotency-postgres`). Adds migration
  `V2__create_payment_retry_jobs.sql`, `RetryJobCodec`, and the `retryJobStoreContract` test fixture.
- **Reattempt guard**: `ReattemptGuard` and `AttemptLedger` enforce per-credential, rolling-window reattempt limits
  across retry runs and processors, and lock credentials after never-retry declines.
- Adds `FailureReason.REATTEMPT_BLOCKED` and `StopReason.REATTEMPT_BLOCKED`. Code with an exhaustive `when` over either
  enum needs a new branch.

## 1.0.0

First release. Everything is built against mocked processors; there are no real processor credentials in the code.

- **Domain**: `Money` in exact minor units, ISO 4217 `Currency`, tokenized `PaymentMethod`s, `ChargeRequest` /
  `ChargeResult`, and a sealed soft/hard decline taxonomy.
- **Multi-currency**: timestamped `RateSnapshot`s, `CurrencyConverter` with explicit rounding and a staleness limit,
  presentment vs. settlement currency on charges.
- **Idempotency**: lease-based `IdempotencyStore` with in-memory and Postgres implementations, and
  `IdempotentChargeExecutor`.
- **Gateways**: `PaymentGateway` abstraction and two mock processors (Meridian, Tessera) with configurable latency,
  fault rates and decline codes.
- **Retry**: decline-aware `RetryPolicy`, exponential backoff with jitter, attempt and time-window budgets, blocking
  and suspending engines.
- **Fallback**: `ProcessorRouter` with a `FallbackPolicy`, per-processor circuit breakers and key pinning.
- **Account Updater**: batch file in/out, simulated card network, real-time update hook.
- **Observability**: `PaymentEvent` observers, Micrometer metrics, SLF4J structured logs, a sample Grafana dashboard.
- **Docs and tooling**: KDoc site, runnable examples, design doc, k6 load test, GitHub Packages publishing.
