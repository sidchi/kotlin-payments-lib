package io.github.sidchi.payments.examples

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.ChargeRequest
import io.github.sidchi.payments.domain.Currency
import io.github.sidchi.payments.domain.IdempotencyKey
import io.github.sidchi.payments.domain.Money
import io.github.sidchi.payments.domain.TokenizedCard
import io.github.sidchi.payments.gateway.mock.MockTokens

/** Builds synthetic charge requests for the examples. Every token and card detail here is fake. */
public object SampleRequests {
    /**
     * A renewal charge of [amount] in [currency] for a synthetic customer.
     *
     * The default [token] is an ordinary one, so the mock processors behave as configured: faults and declines are
     * drawn at random from their config. A [MockTokens] value forces a specific outcome instead, and bypasses those
     * draws.
     */
    public fun renewal(
        key: String,
        token: String = "tok_sample_visa_4242",
        amount: String = "19.99",
        currency: Currency = Currency.USD,
    ): ChargeRequest = ChargeRequest(
        idempotencyKey = IdempotencyKey(key),
        amount = Money.of(amount, currency),
        paymentMethod = TokenizedCard(token, CardBrand.VISA, "4242", CardExpiry.parse("12/30")),
        customerId = "cus_synthetic_1",
        description = "Monthly subscription renewal",
    )
}
