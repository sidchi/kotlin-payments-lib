package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.TokenizedCard
import java.time.Instant

private val IDENTIFIER = Regex("""[A-Za-z0-9_.:\-]{1,64}""")

private const val VISIBLE_TOKEN_SUFFIX = 4

private fun redact(token: String): String =
    if (token.length <= VISIBLE_TOKEN_SUFFIX) "****" else "****" + token.takeLast(VISIBLE_TOKEN_SUFFIX)

private fun requireIdentifier(value: String, name: String) {
    require(IDENTIFIER.matches(value)) { "$name must be 1-64 characters of [A-Za-z0-9_.:-], was '$value'" }
}

/** Identifies a batch file: who sent it, which batch it is, and when it was written. */
public data class BatchHeader(
    /** Merchant's identifier with the updater service. */
    public val merchantId: String,
    /** Merchant-assigned batch identifier; a response file echoes its inquiry's. */
    public val batchId: String,
    /** When the file was written (the inquiry) or processed (the response). */
    public val timestamp: Instant,
) {
    init {
        requireIdentifier(merchantId, "merchantId")
        requireIdentifier(batchId, "batchId")
    }
}

/** One card the merchant asks about, under the merchant's own [merchantReference] (e.g. a subscription id). */
public data class InquiryRecord(
    /** Merchant's reference for the card on file, echoed in the response. Unique within a batch. */
    public val merchantReference: String,
    /** The card as currently stored. */
    public val card: TokenizedCard,
) {
    init {
        requireIdentifier(merchantReference, "merchantReference")
    }
}

/**
 * A batch of Account Updater inquiries, typically every card due to renew in the next billing cycle, submitted a few
 * days ahead so responses arrive before the renewals run.
 */
public data class InquiryBatch(
    /** File header. */
    public val header: BatchHeader,
    /** One record per card; merchant references are unique. */
    public val records: List<InquiryRecord>,
) {
    init {
        requireUniqueReferences(records.map { it.merchantReference })
    }
}

/** The updater's answer for one [InquiryRecord]. */
public data class ResponseRecord(
    /** Echo of [InquiryRecord.merchantReference]. */
    public val merchantReference: String,
    /** Token of the card that was inquired about. */
    public val inquiredToken: String,
    /** What changed, relative to the inquired card. */
    public val update: AccountUpdate,
) {
    init {
        requireIdentifier(merchantReference, "merchantReference")
        require(inquiredToken.isNotBlank()) { "inquiredToken must not be blank" }
    }

    /**
     * Decides what [current], the card stored under [merchantReference] now, should become. Responses describing a
     * card that was replaced since the inquiry are ignored; see [AccountUpdate.applyTo].
     */
    public fun applyTo(current: TokenizedCard): CardOnFileDecision = update.applyTo(current, inquiredToken)

    /** Redacts the inquired token so response records are safe to log. */
    override fun toString(): String =
        "ResponseRecord(merchantReference=$merchantReference, inquiredToken=${redact(inquiredToken)}, " +
            "update=$update)"
}

/** A processed batch: one [ResponseRecord] per inquiry, in inquiry order. */
public data class ResponseBatch(
    /** File header; [BatchHeader.batchId] matches the inquiry's. */
    public val header: BatchHeader,
    /** One record per inquiry. */
    public val records: List<ResponseRecord>,
) {
    init {
        requireUniqueReferences(records.map { it.merchantReference })
    }

    /** Number of records per response code, e.g. `{A=3, E=41, V=950, N=6}`. Useful for batch-level monitoring. */
    public val countsByCode: Map<Char, Int> get() = records.groupingBy { it.update.code }.eachCount()
}

private fun requireUniqueReferences(references: List<String>) {
    val duplicates = references.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    require(duplicates.isEmpty()) { "Duplicate merchant references in batch: ${duplicates.sorted()}" }
}
