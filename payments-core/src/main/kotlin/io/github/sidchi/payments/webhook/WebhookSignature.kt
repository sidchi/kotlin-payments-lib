package io.github.sidchi.payments.webhook

import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One shared secret a processor signs webhooks with.
 *
 * To rotate, add the new secret alongside the old one, give the old one an [expiresAt], switch the processor over,
 * and remove the old one once [SignatureVerification.Verified.secretId] stops naming it.
 */
public class WebhookSecret(
    /** Name for logs and rotation; not secret and never sent. */
    public val id: String,
    value: String,
    /** When this secret stops being accepted; `null` for no end date. */
    public val expiresAt: Instant? = null,
) {
    private val key: SecretKeySpec

    init {
        require(id.isNotBlank()) { "Secret id must not be blank" }
        val bytes = value.toByteArray()
        require(bytes.size >= MIN_SECRET_BYTES) { "Webhook secret '$id' must be at least $MIN_SECRET_BYTES bytes" }
        key = SecretKeySpec(bytes, ALGORITHM)
    }

    /** True while the secret may verify deliveries. */
    public fun isActive(at: Instant): Boolean = expiresAt == null || at.isBefore(expiresAt)

    /** HMAC-SHA256 over `"<timestamp>."` followed by the raw body. */
    internal fun sign(timestamp: Long, body: ByteArray): ByteArray {
        val mac = Mac.getInstance(ALGORITHM).apply { init(key) }
        mac.update("$timestamp.".toByteArray())
        return mac.doFinal(body)
    }

    /** Never includes the secret value. */
    override fun toString(): String = "WebhookSecret(id=$id, expiresAt=$expiresAt)"

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val MIN_SECRET_BYTES = 16
    }
}

/**
 * Produces the signature header [WebhookVerifier] checks: `t=<epoch seconds>,v1=<hex>[,v1=<hex>]`, one `v1` per
 * secret. Processors do this on their side; here it serves mocks and tests.
 */
public class WebhookSigner(
    private val secrets: List<WebhookSecret>,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(secrets.isNotEmpty()) { "A signer needs at least one secret" }
    }

    /** The header value for [body], stamped with the current time. */
    public fun header(body: ByteArray): String {
        val timestamp = clock.instant().epochSecond
        val signatures = secrets.joinToString(",") { "v1=" + it.sign(timestamp, body).toHex() }
        return "t=$timestamp,$signatures"
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/** Why a delivery's signature was refused. */
public enum class SignatureRejection {
    /** The header is missing a timestamp or signature, or can't be parsed. */
    MALFORMED_HEADER,

    /** The signed timestamp is too old or too far in the future: a replay, or a badly skewed clock. */
    OUTSIDE_TOLERANCE,

    /** No active secret produces any of the presented signatures. */
    NO_MATCHING_SIGNATURE,
}

/** Result of [WebhookVerifier.verify]. */
public sealed interface SignatureVerification {
    /** The body was signed with a known secret, recently. */
    public data class Verified(
        /** Which secret matched. */
        public val secretId: String,
        /** The signed time. */
        public val signedAt: Instant,
    ) : SignatureVerification

    /** Do not act on the delivery. */
    public data class Refused(
        /** Why. */
        public val reason: SignatureRejection,
    ) : SignatureVerification
}

/**
 * Verifies `t=...,v1=...` HMAC-SHA256 webhook signatures.
 *
 * The timestamp is inside the signed content, so a captured delivery can only be replayed within [tolerance]; dedup by
 * event id ([WebhookEventStore]) covers replays inside the window. Verify the **raw** request bytes: re-serializing a
 * parsed body changes them. Signatures are compared in constant time.
 */
public class WebhookVerifier(
    private val secrets: List<WebhookSecret>,
    private val clock: Clock = Clock.systemUTC(),
    /** How far the signed timestamp may differ from the local clock, in either direction. */
    private val tolerance: Duration = DEFAULT_TOLERANCE,
) {
    init {
        require(secrets.isNotEmpty()) { "A verifier needs at least one secret" }
        require(secrets.map { it.id }.toSet().size == secrets.size) { "Secret ids must be unique" }
        require(!tolerance.isNegative && !tolerance.isZero) { "Tolerance must be positive" }
    }

    /** Checks [header] against [body]. Never throws for bad input. */
    public fun verify(header: String, body: ByteArray): SignatureVerification {
        val parsed = parse(header)
            ?: return SignatureVerification.Refused(SignatureRejection.MALFORMED_HEADER)
        val now = clock.instant()
        val signedAt = Instant.ofEpochSecond(parsed.timestamp)
        val match = secrets.filter { it.isActive(now) }.firstOrNull { secret ->
            val expected = secret.sign(parsed.timestamp, body)
            parsed.signatures.any { MessageDigest.isEqual(expected, it) }
        }
        return when {
            match == null -> SignatureVerification.Refused(SignatureRejection.NO_MATCHING_SIGNATURE)
            Duration.between(signedAt, now).abs() > tolerance ->
                SignatureVerification.Refused(SignatureRejection.OUTSIDE_TOLERANCE)
            else -> SignatureVerification.Verified(match.id, signedAt)
        }
    }

    /** `null` unless there is exactly one sane timestamp and 1..[MAX_SIGNATURES] well-formed `v1` signatures. */
    private fun parse(header: String): Header? {
        if (header.length > MAX_HEADER_LENGTH) return null
        val fields = header.split(',').map { it.trim().split('=', limit = 2) }
        val timestamps = fields.filter { it.size == 2 && it[0] == "t" }.map { it[1].toLongOrNull() }
        // Fields with other names are skipped, so a processor can add a `v2` scheme without breaking us.
        val hex = fields.filter { it.size == 2 && it[0] == "v1" }.map { it[1] }
        val timestamp = timestamps.singleOrNull()?.takeIf { it in 0..MAX_TIMESTAMP }
        val wellFormed = hex.size in 1..MAX_SIGNATURES && hex.all { SIGNATURE_HEX.matches(it) }
        return if (timestamp != null && wellFormed) Header(timestamp, hex.map(::decodeHex)) else null
    }

    private fun decodeHex(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(HEX_RADIX).toByte() }

    private class Header(val timestamp: Long, val signatures: List<ByteArray>)

    /** Defaults. */
    public companion object {
        /** Wide enough for delivery delay and clock skew, narrow enough to bound replay. */
        public val DEFAULT_TOLERANCE: Duration = Duration.ofMinutes(5)

        private const val MAX_HEADER_LENGTH = 1024
        private const val MAX_SIGNATURES = 8
        private const val MAX_TIMESTAMP = 99_999_999_999L
        private const val HEX_RADIX = 16
        private val SIGNATURE_HEX = Regex("[0-9a-fA-F]{64}")
    }
}
