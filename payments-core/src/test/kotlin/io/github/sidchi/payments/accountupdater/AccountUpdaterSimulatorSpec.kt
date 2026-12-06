package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class AccountUpdaterSimulatorSpec : FunSpec({
    val processedAt = at("2026-12-03T05:00:00Z")

    test("a batch round trip updates the cards on file") {
        // The merchant's vault: subscription id -> card on file.
        val cardsOnFile = mutableMapOf(
            "sub_1001" to card("tok_synthetic_a1", expiry = "12/26"),
            "sub_1002" to card("tok_synthetic_c3", expiry = "01/27", brand = CardBrand.MASTERCARD),
            "sub_1003" to card("tok_synthetic_d4"),
            "sub_1004" to card("tok_synthetic_e5"),
            "sub_1005" to card("tok_synthetic_f6"),
            "sub_1006" to card("tok_synthetic_g7", brand = CardBrand.OTHER),
        )
        val network = SimulatedCardNetwork()
        val replacement = card("tok_synthetic_b7", expiry = "09/30", last4 = "8812")
        network.reissue(cardsOnFile.getValue("sub_1001"), replacement, effectiveOn = day("2026-12-02"))
        network.renew(cardsOnFile.getValue("sub_1002"), CardExpiry.parse("01/30"), effectiveOn = day("2026-11-15"))
        network.close(cardsOnFile.getValue("sub_1003"), effectiveOn = day("2026-11-30"))
        network.optOut(cardsOnFile.getValue("sub_1004"), effectiveOn = day("2026-11-30"))
        network.renew(cardsOnFile.getValue("sub_1005"), CardExpiry.parse("03/31"), effectiveOn = day("2026-12-10"))

        val inquiry = InquiryBatch(header(), cardsOnFile.map { (reference, card) -> InquiryRecord(reference, card) })
        val responseFile = AccountUpdaterSimulator(network).processFile(
            AccountUpdaterFileFormat.writeInquiry(inquiry),
            processedAt,
        )
        val response = AccountUpdaterFileFormat.parseResponse(responseFile)

        response.header shouldBe header(processedAt)
        response.countsByCode shouldBe mapOf('A' to 1, 'E' to 1, 'C' to 1, 'Q' to 1, 'V' to 1, 'N' to 1)

        val needNewMethod = mutableListOf<String>()
        response.records.forEach { record ->
            when (val decision = record.applyTo(cardsOnFile.getValue(record.merchantReference))) {
                is CardOnFileDecision.KeepCharging -> cardsOnFile[record.merchantReference] = decision.card
                is CardOnFileDecision.RequestNewPaymentMethod -> needNewMethod += record.merchantReference
            }
        }

        cardsOnFile.getValue("sub_1001") shouldBe replacement
        cardsOnFile.getValue("sub_1002").expiry shouldBe CardExpiry.parse("01/30")
        cardsOnFile.getValue("sub_1005").expiry shouldBe CardExpiry.parse("03/27") // renewal not effective yet
        needNewMethod shouldBe listOf("sub_1003", "sub_1004")
    }

    test("a late batch response doesn't undo a real-time update") {
        val original = card("tok_synthetic_a1", expiry = "12/26")
        val replacement = card("tok_synthetic_b7", expiry = "09/30", last4 = "8812")
        var onFile: TokenizedCard = original
        val network = SimulatedCardNetwork()
        // Real-time push: apply each event to the card on file as it arrives.
        network.subscribe { event ->
            val decision = event.update.applyTo(onFile, inquiredToken = event.token)
            if (decision is CardOnFileDecision.KeepCharging) onFile = decision.card
        }

        // Inquiry goes out with the original card; then the issuer reissues and closes the old number.
        val inquiry = InquiryBatch(header(), listOf(InquiryRecord("sub_1001", original)))
        network.reissue(original, replacement, effectiveOn = day("2026-12-02"))
        network.close(original, effectiveOn = day("2026-12-02"))
        onFile shouldBe replacement

        // The batch reports the reissue for the original card: already applied, nothing to do.
        val response = AccountUpdaterSimulator(network).process(inquiry, processedAt)
        response.records.single().applyTo(onFile) shouldBe CardOnFileDecision.KeepCharging(replacement, changed = false)
    }

    test("a batch can't be processed before it was written") {
        shouldThrow<IllegalArgumentException> {
            AccountUpdaterSimulator(SimulatedCardNetwork())
                .process(InquiryBatch(header(), emptyList()), at("2026-11-30T00:00:00Z"))
        }
    }

    test("a malformed inquiry file is rejected whole") {
        val file = AccountUpdaterFileFormat.writeInquiry(
            InquiryBatch(header(), listOf(InquiryRecord("sub_1001", card("tok_synthetic_a1")))),
        ).replace("T|1", "T|2")

        shouldThrow<AccountUpdaterFileException> {
            AccountUpdaterSimulator(SimulatedCardNetwork()).processFile(file, processedAt)
        }
    }
})
