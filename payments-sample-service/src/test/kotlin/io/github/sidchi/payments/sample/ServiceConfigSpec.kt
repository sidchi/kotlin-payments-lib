package io.github.sidchi.payments.sample

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ServiceConfigSpec : FunSpec({
    test("defaults to loopback") {
        ServiceConfig.fromEnvironment(emptyMap()) shouldBe ServiceConfig("127.0.0.1", 8080, 256)
    }

    test("reads each variable") {
        val environment = mapOf("HOST" to "0.0.0.0", "PORT" to "9000", "CHARGE_THREADS" to "64")

        ServiceConfig.fromEnvironment(environment) shouldBe ServiceConfig("0.0.0.0", 9000, 64)
    }

    test("rejects values that aren't usable, naming the variable") {
        listOf("PORT" to "http", "PORT" to "0", "CHARGE_THREADS" to "0").forEach { (name, value) ->
            val error = shouldThrow<IllegalArgumentException> {
                ServiceConfig.fromEnvironment(mapOf(name to value))
            }
            error.message shouldContain name
        }
    }
})
