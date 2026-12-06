package io.github.sidchi.payments.accountupdater

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The batch side of a simulated Account Updater service: takes an inquiry file, answers every record from a
 * [SimulatedCardNetwork] as of the processing date, and returns the response file.
 *
 * Real services answer batches hours or days after submission; here [processedAt] says when the batch is processed,
 * so a test can submit on the 1st, register a reissue on the 2nd and process on the 3rd.
 */
public class AccountUpdaterSimulator(private val network: SimulatedCardNetwork) {
    /**
     * Answers [inquiry] as of [processedAt] (events effective on or before that UTC date count).
     *
     * @throws IllegalArgumentException if [processedAt] is before the inquiry was written.
     */
    public fun process(inquiry: InquiryBatch, processedAt: Instant): ResponseBatch {
        require(!processedAt.isBefore(inquiry.header.timestamp)) { "A batch can't be processed before it was written" }
        val asOf = LocalDate.ofInstant(processedAt, ZoneOffset.UTC)
        return ResponseBatch(
            header = inquiry.header.copy(timestamp = processedAt),
            records = inquiry.records.map { record ->
                ResponseRecord(record.merchantReference, record.card.token, network.inquire(record.card, asOf))
            },
        )
    }

    /**
     * File-to-file variant of [process].
     *
     * @throws AccountUpdaterFileException if [inquiryFile] is malformed; nothing is processed in that case.
     */
    public fun processFile(inquiryFile: String, processedAt: Instant): String =
        AccountUpdaterFileFormat.writeResponse(process(AccountUpdaterFileFormat.parseInquiry(inquiryFile), processedAt))
}
