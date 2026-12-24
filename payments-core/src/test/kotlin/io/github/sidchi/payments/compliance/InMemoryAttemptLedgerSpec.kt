package io.github.sidchi.payments.compliance

import io.github.sidchi.payments.compliance.testing.attemptLedgerContract
import io.kotest.core.spec.style.FunSpec

class InMemoryAttemptLedgerSpec : FunSpec({
    include(attemptLedgerContract { InMemoryAttemptLedger() })
})
