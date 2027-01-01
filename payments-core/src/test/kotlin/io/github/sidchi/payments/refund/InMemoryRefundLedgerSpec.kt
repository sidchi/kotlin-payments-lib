package io.github.sidchi.payments.refund

import io.github.sidchi.payments.refund.testing.refundLedgerContract
import io.kotest.core.spec.style.FunSpec

class InMemoryRefundLedgerSpec : FunSpec({
    include(refundLedgerContract { clock -> InMemoryRefundLedger(clock) })
})
