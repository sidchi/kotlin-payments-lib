package io.github.sidchi.payments.retry.scheduler

import io.github.sidchi.payments.retry.scheduler.testing.retryJobStoreContract
import io.kotest.core.spec.style.FunSpec

class InMemoryRetryJobStoreSpec : FunSpec({
    include(retryJobStoreContract { clock -> InMemoryRetryJobStore(clock) })
})
