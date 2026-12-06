package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import java.time.Instant
import java.time.format.DateTimeParseException

/** A batch file that can't be parsed, with the 1-based [line] where parsing stopped. */
public class AccountUpdaterFileException(
    /** 1-based line number of the offending record. */
    public val line: Int,
    message: String,
    cause: Throwable? = null,
) : RuntimeException("line $line: $message", cause)

/**
 * Reads and writes Account Updater batch files.
 *
 * The format is this library's own pipe-delimited stand-in for the networks' fixed-width layouts, with the same
 * header / detail / trailer structure and integrity checks. Files carry vault tokens, never card numbers:
 *
 * ```
 * H|AUQ|1|merchant_042|batch-2026-12-01|2026-12-01T02:00:00Z     header: inquiry file, format version 1
 * D|sub_1001|tok_visa_a1|VISA|4242|03/27                         detail: reference, token, brand, last4, expiry
 * T|1                                                            trailer: number of detail records
 *
 * H|AUR|1|merchant_042|batch-2026-12-01|2026-12-03T05:00:00Z     header: response file
 * D|sub_1001|tok_visa_a1|A|tok_visa_b7|VISA|8812|09/30           detail: reference, inquired token, code, then the
 * T|1                                                              replacement's token, brand, last4 and expiry
 * ```
 *
 * Response codes are [AccountUpdate.code]. Replacement fields are filled for `A`, only the expiry for `E`, and left
 * empty otherwise. Parsing is strict: a wrong record count, unknown code, duplicate reference or anything that looks
 * like a card number rejects the **whole file** with an [AccountUpdaterFileException], because silently applying
 * part of a batch is worse than asking for the file again.
 */
public object AccountUpdaterFileFormat {
    /** Current file format version. */
    public const val VERSION: Int = 1

    private const val INQUIRY_TYPE = "AUQ"
    private const val RESPONSE_TYPE = "AUR"
    private const val SEPARATOR = '|'
    private const val HEADER_FIELDS = 6
    private const val INQUIRY_DETAIL_FIELDS = 6
    private const val RESPONSE_DETAIL_FIELDS = 8
    private const val TRAILER_FIELDS = 2

    /** Writes [batch] as an inquiry file. */
    public fun writeInquiry(batch: InquiryBatch): String =
        buildFile(INQUIRY_TYPE, batch.header, batch.records) { record ->
            val card = record.card
            listOf("D", record.merchantReference, card.token, card.brand.name, card.last4, card.expiry.toString())
        }

    /** Writes [batch] as a response file. */
    public fun writeResponse(batch: ResponseBatch): String =
        buildFile(RESPONSE_TYPE, batch.header, batch.records) { record ->
            val update = record.update
            val replacement = (update as? AccountUpdate.NewAccount)?.replacement
            val expiry = replacement?.expiry ?: (update as? AccountUpdate.NewExpiry)?.expiry
            listOf(
                "D",
                record.merchantReference,
                record.inquiredToken,
                update.code.toString(),
                replacement?.token.orEmpty(),
                replacement?.brand?.name.orEmpty(),
                replacement?.last4.orEmpty(),
                expiry?.toString().orEmpty(),
            )
        }

    /** Parses an inquiry file. */
    public fun parseInquiry(text: String): InquiryBatch =
        parseFile(text, INQUIRY_TYPE, INQUIRY_DETAIL_FIELDS, ::InquiryBatch) { f ->
            val card = TokenizedCard(
                token = f[Inquiry.TOKEN],
                brand = parseBrand(f[Inquiry.BRAND]),
                last4 = f[Inquiry.LAST4],
                expiry = CardExpiry.parse(f[Inquiry.EXPIRY]),
            )
            InquiryRecord(f[Inquiry.REFERENCE], card)
        }

    /** Parses a response file. */
    public fun parseResponse(text: String): ResponseBatch =
        parseFile(text, RESPONSE_TYPE, RESPONSE_DETAIL_FIELDS, ::ResponseBatch) { f ->
            ResponseRecord(f[Response.REFERENCE], f[Response.INQUIRED_TOKEN], parseUpdate(f))
        }

    private fun <T> buildFile(
        type: String,
        header: BatchHeader,
        records: List<T>,
        detail: (T) -> List<String>,
    ): String {
        val lines = buildList {
            add(listOf("H", type, VERSION.toString(), header.merchantId, header.batchId, header.timestamp.toString()))
            records.forEach { add(detail(it)) }
            add(listOf("T", records.size.toString()))
        }
        return buildString {
            lines.forEach { fields ->
                require(fields.none { SEPARATOR in it || '\n' in it || '\r' in it }) {
                    "Batch fields must not contain '$SEPARATOR' or line breaks"
                }
                fields.joinTo(this, separator = SEPARATOR.toString())
                append('\n')
            }
        }
    }

    private fun <T, B> parseFile(
        text: String,
        type: String,
        detailFields: Int,
        batch: (BatchHeader, List<T>) -> B,
        detail: (List<String>) -> T,
    ): B {
        val lines = text.split('\n').map { it.removeSuffix("\r") }.dropLastWhile { it.isEmpty() }
        if (lines.size < 2) fail(lines.size.coerceAtLeast(1), "a file needs at least a header and a trailer")

        val header = parseRecord(lines, 0, "H", HEADER_FIELDS) { f ->
            require(f[Header.TYPE] == type) { "expected file type $type, was ${f[Header.TYPE]}" }
            require(f[Header.VERSION] == VERSION.toString()) { "unsupported format version ${f[Header.VERSION]}" }
            BatchHeader(f[Header.MERCHANT_ID], f[Header.BATCH_ID], Instant.parse(f[Header.TIMESTAMP]))
        }
        val records = (1 until lines.lastIndex).map { index -> parseRecord(lines, index, "D", detailFields, detail) }
        val declared = parseRecord(lines, lines.lastIndex, "T", TRAILER_FIELDS) { f -> f[1].toInt() }
        if (declared != records.size) fail(lines.size, "trailer declares $declared records, file has ${records.size}")

        // Batch-wide rules (unique references) live in the batch constructors; report them against the trailer.
        return try {
            batch(header, records)
        } catch (e: IllegalArgumentException) {
            throw AccountUpdaterFileException(lines.size, e.message ?: "invalid batch", e)
        }
    }

    private fun <T> parseRecord(
        lines: List<String>,
        index: Int,
        kind: String,
        fieldCount: Int,
        parse: (List<String>) -> T,
    ): T {
        val line = index + 1
        val fields = lines[index].split(SEPARATOR)
        if (fields.first() != kind) fail(line, "expected a '$kind' record")
        if (fields.size != fieldCount) fail(line, "a '$kind' record needs $fieldCount fields, has ${fields.size}")
        return try {
            parse(fields)
        } catch (e: IllegalArgumentException) { // incl. NumberFormatException and domain checks such as the PAN guard
            throw AccountUpdaterFileException(line, e.message ?: "invalid '$kind' record", e)
        } catch (e: DateTimeParseException) {
            throw AccountUpdaterFileException(line, "invalid timestamp '${e.parsedString}'", e)
        }
    }

    private fun fail(line: Int, message: String): Nothing = throw AccountUpdaterFileException(line, message)

    /** Field positions in a header record. */
    private object Header {
        const val TYPE = 1
        const val VERSION = 2
        const val MERCHANT_ID = 3
        const val BATCH_ID = 4
        const val TIMESTAMP = 5
    }

    /** Field positions in an inquiry detail record. */
    private object Inquiry {
        const val REFERENCE = 1
        const val TOKEN = 2
        const val BRAND = 3
        const val LAST4 = 4
        const val EXPIRY = 5
    }

    /** Field positions in a response detail record. */
    private object Response {
        const val REFERENCE = 1
        const val INQUIRED_TOKEN = 2
        const val CODE = 3
        const val NEW_TOKEN = 4
        const val NEW_BRAND = 5
        const val NEW_LAST4 = 6
        const val NEW_EXPIRY = 7
    }

    private fun parseBrand(name: String): CardBrand =
        requireNotNull(CardBrand.entries.find { it.name == name }) { "unknown card brand '$name'" }

    private fun parseUpdate(f: List<String>): AccountUpdate {
        val newToken = f[Response.NEW_TOKEN]
        val newBrand = f[Response.NEW_BRAND]
        val newLast4 = f[Response.NEW_LAST4]
        val newExpiry = f[Response.NEW_EXPIRY]
        val code = f[Response.CODE]
        if (code != "A") {
            require(newToken.isEmpty() && newBrand.isEmpty() && newLast4.isEmpty()) {
                "response code $code must not carry a replacement card"
            }
        }
        if (code != "A" && code != "E") require(newExpiry.isEmpty()) { "response code $code must not carry an expiry" }
        return when (code) {
            "A" -> AccountUpdate.NewAccount(
                TokenizedCard(newToken, parseBrand(newBrand), newLast4, CardExpiry.parse(newExpiry)),
            )
            "E" -> AccountUpdate.NewExpiry(CardExpiry.parse(newExpiry))
            "C" -> AccountUpdate.AccountClosed
            "Q" -> AccountUpdate.ContactCardholder
            "V" -> AccountUpdate.NoChange
            "N" -> AccountUpdate.NoMatch
            else -> throw IllegalArgumentException("unknown response code '$code'")
        }
    }
}
