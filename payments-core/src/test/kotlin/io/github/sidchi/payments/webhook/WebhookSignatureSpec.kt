package io.github.sidchi.payments.webhook

import io.github.sidchi.payments.idempotency.testing.MutableClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.time.Duration
import java.time.Instant

private val OLD = WebhookSecret("2026-a", "whsec_synthetic_old_0000000000")
private val NEW = WebhookSecret("2026-b", "whsec_synthetic_new_1111111111")
private val BODY = "type=charge.approved&event_id=evt_1".toByteArray()

class WebhookSignatureSpec : FunSpec({
    fun refused(reason: SignatureRejection) = SignatureVerification.Refused(reason)

    test("a signature made with a known secret verifies and names the secret") {
        val clock = MutableClock()
        val header = WebhookSigner(listOf(OLD), clock).header(BODY)
        WebhookVerifier(listOf(OLD), clock).verify(header, BODY) shouldBe
            SignatureVerification.Verified("2026-a", clock.instant())
    }

    test("matches the HMAC-SHA256 of \"<timestamp>.<body>\"") {
        // Reference vector: printf '1700000000.hello' | openssl dgst -sha256 -hmac whsec_synthetic_old_0000000000
        val clock = MutableClock(Instant.ofEpochSecond(1_700_000_000))
        WebhookSigner(listOf(OLD), clock).header("hello".toByteArray()) shouldBe
            "t=1700000000,v1=6c4a63318b97a8822ed39c75fcf07325123edcd719bb15b28465c90959c973ee"
    }

    test("a changed body, a changed timestamp or an unknown secret is refused") {
        val clock = MutableClock()
        val header = WebhookSigner(listOf(OLD), clock).header(BODY)
        val verifier = WebhookVerifier(listOf(OLD), clock)
        val later = header.replace("t=${clock.instant().epochSecond}", "t=${clock.instant().epochSecond + 1}")

        verifier.verify(header, BODY + 'x'.code.toByte()) shouldBe
            refused(SignatureRejection.NO_MATCHING_SIGNATURE)
        verifier.verify(later, BODY) shouldBe refused(SignatureRejection.NO_MATCHING_SIGNATURE)
        WebhookVerifier(listOf(NEW), clock).verify(header, BODY) shouldBe
            refused(SignatureRejection.NO_MATCHING_SIGNATURE)
    }

    test("deliveries outside the tolerance are refused in both directions, the edge is accepted") {
        val clock = MutableClock()
        val signedAt = clock.instant()
        val header = WebhookSigner(listOf(OLD), clock).header(BODY)
        fun verifyAt(offset: Duration) =
            WebhookVerifier(listOf(OLD), MutableClock(signedAt.plus(offset))).verify(header, BODY)

        verifyAt(Duration.ofMinutes(5)) shouldBe SignatureVerification.Verified("2026-a", signedAt)
        verifyAt(Duration.ofMinutes(-5)) shouldBe SignatureVerification.Verified("2026-a", signedAt)
        verifyAt(Duration.ofSeconds(301)) shouldBe refused(SignatureRejection.OUTSIDE_TOLERANCE)
        verifyAt(Duration.ofSeconds(-301)) shouldBe refused(SignatureRejection.OUTSIDE_TOLERANCE)
    }

    test("rotation: both secrets verify during the overlap, the old one stops at its expiry") {
        val clock = MutableClock()
        val retiring = WebhookSecret("2026-a", "whsec_synthetic_old_0000000000", clock.instant().plusSeconds(60))
        val verifier = WebhookVerifier(listOf(NEW, retiring), clock)

        listOf(listOf(OLD), listOf(NEW), listOf(OLD, NEW)).forEach { signingWith ->
            val result = verifier.verify(WebhookSigner(signingWith, clock).header(BODY), BODY)
            (result is SignatureVerification.Verified) shouldBe true
        }

        clock.advance(Duration.ofSeconds(60))
        verifier.verify(WebhookSigner(listOf(OLD), clock).header(BODY), BODY) shouldBe
            refused(SignatureRejection.NO_MATCHING_SIGNATURE)
    }

    test("malformed headers are refused without throwing") {
        val clock = MutableClock()
        val good = WebhookSigner(listOf(OLD), clock).header(BODY)
        val signature = good.substringAfter("v1=")
        val now = clock.instant().epochSecond
        val verifier = WebhookVerifier(listOf(OLD), clock)

        listOf(
            "",
            "garbage",
            "t=$now",
            "v1=$signature",
            "t=abc,v1=$signature",
            "t=-1,v1=$signature",
            "t=${Long.MAX_VALUE},v1=$signature",
            "t=$now,t=$now,v1=$signature",
            "t=$now,v1=zz",
            "t=$now,v1=${signature.dropLast(1)}",
            "t=$now" + ",v1=$signature".repeat(9),
            "t=$now,v1=$signature,x=" + "a".repeat(2000),
        ).forEach { header ->
            verifier.verify(header, BODY) shouldBe refused(SignatureRejection.MALFORMED_HEADER)
        }
    }

    test("unknown header fields are skipped and hex may be upper case") {
        val clock = MutableClock()
        val header = WebhookSigner(listOf(OLD), clock).header(BODY)
        val extended = header.substringBefore("v1=") + "v2=future, v1=" + header.substringAfter("v1=").uppercase()
        WebhookVerifier(listOf(OLD), clock).verify(extended, BODY) shouldBe
            SignatureVerification.Verified("2026-a", clock.instant())
    }

    test("secrets are validated and never printed") {
        shouldThrow<IllegalArgumentException> { WebhookSecret("short", "too-short") }
        shouldThrow<IllegalArgumentException> { WebhookVerifier(emptyList()) }
        shouldThrow<IllegalArgumentException> { WebhookVerifier(listOf(OLD, OLD)) }
        OLD.toString() shouldNotContain "whsec"
    }
})
