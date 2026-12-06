package io.github.sidchi.payments.accountupdater

import io.github.sidchi.payments.domain.CardBrand
import io.github.sidchi.payments.domain.CardExpiry
import io.github.sidchi.payments.domain.TokenizedCard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.alphanumeric
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll

class AccountUpdaterFileFormatSpec : FunSpec({
    val inquiryFile = """
        H|AUQ|1|merchant_042|batch-2026-12-01|2026-12-01T02:00:00Z
        D|sub_1001|tok_synthetic_a1|VISA|4242|03/27
        D|sub_1002|tok_synthetic_c3|MASTERCARD|5100|11/26
        T|2

    """.trimIndent()

    val responseFile = """
        H|AUR|1|merchant_042|batch-2026-12-01|2026-12-03T05:00:00Z
        D|sub_1001|tok_synthetic_a1|A|tok_synthetic_b7|VISA|8812|09/30
        D|sub_1002|tok_synthetic_c3|E||||11/29
        D|sub_1003|tok_synthetic_d4|C||||
        D|sub_1004|tok_synthetic_e5|Q||||
        D|sub_1005|tok_synthetic_f6|V||||
        D|sub_1006|tok_synthetic_g7|N||||
        T|6

    """.trimIndent()

    /** Parses [text] expecting failure and returns the error. */
    fun rejected(text: String, parse: (String) -> Any = AccountUpdaterFileFormat::parseResponse) =
        shouldThrow<AccountUpdaterFileException> { parse(text) }

    context("inquiry files") {
        test("parse into records with tokenized cards") {
            val batch = AccountUpdaterFileFormat.parseInquiry(inquiryFile)

            batch.header shouldBe BatchHeader("merchant_042", "batch-2026-12-01", at("2026-12-01T02:00:00Z"))
            batch.records shouldBe listOf(
                InquiryRecord("sub_1001", card("tok_synthetic_a1", expiry = "03/27", last4 = "4242")),
                InquiryRecord(
                    "sub_1002",
                    card("tok_synthetic_c3", expiry = "11/26", last4 = "5100", brand = CardBrand.MASTERCARD),
                ),
            )
        }

        test("write back byte for byte") {
            AccountUpdaterFileFormat.writeInquiry(AccountUpdaterFileFormat.parseInquiry(inquiryFile)) shouldBe
                inquiryFile
        }

        test("accept CRLF line endings") {
            AccountUpdaterFileFormat.parseInquiry(inquiryFile.replace("\n", "\r\n")).records.size shouldBe 2
        }

        test("reject anything that looks like a card number, naming the line") {
            val withPan = inquiryFile.replace("tok_synthetic_c3", "5100000000000008")
            val error = rejected(withPan, AccountUpdaterFileFormat::parseInquiry)

            error.line shouldBe 3
            error.message shouldContain "raw card number"
            error.message shouldNotContain "5100000000000008"
        }

        test("reject a response file passed as an inquiry") {
            rejected(responseFile, AccountUpdaterFileFormat::parseInquiry).message shouldContain
                "expected file type AUQ, was AUR"
        }
    }

    context("response files") {
        test("parse every response code") {
            val batch = AccountUpdaterFileFormat.parseResponse(responseFile)

            batch.records.map { it.update } shouldBe listOf(
                AccountUpdate.NewAccount(card("tok_synthetic_b7", expiry = "09/30", last4 = "8812")),
                AccountUpdate.NewExpiry(CardExpiry.parse("11/29")),
                AccountUpdate.AccountClosed,
                AccountUpdate.ContactCardholder,
                AccountUpdate.NoChange,
                AccountUpdate.NoMatch,
            )
            batch.records.first().inquiredToken shouldBe "tok_synthetic_a1"
            batch.countsByCode shouldBe mapOf('A' to 1, 'E' to 1, 'C' to 1, 'Q' to 1, 'V' to 1, 'N' to 1)
        }

        test("write back byte for byte") {
            AccountUpdaterFileFormat.writeResponse(AccountUpdaterFileFormat.parseResponse(responseFile)) shouldBe
                responseFile
        }

        test("reject a trailer whose count doesn't match") {
            val error = rejected(responseFile.replace("T|6", "T|7"))

            error.line shouldBe 8
            error.message shouldContain "declares 7 records, file has 6"
        }

        test("reject unknown codes") {
            rejected(responseFile.replace("|V|", "|X|")).line shouldBe 6
        }

        test("reject replacement data on codes that don't carry it") {
            rejected(responseFile.replace("|C||||", "|C|tok_synthetic_z9|VISA|1111|01/30")).message shouldContain
                "must not carry a replacement card"
            rejected(responseFile.replace("|V||||", "|V||||01/30")).message shouldContain "must not carry an expiry"
        }

        test("reject an A record without a replacement card") {
            rejected(responseFile.replace("|A|tok_synthetic_b7|VISA|8812|09/30", "|A||||09/30")).line shouldBe 2
        }

        test("reject duplicate references against the trailer line") {
            val error = rejected(responseFile.replace("sub_1006", "sub_1005"))

            error.line shouldBe 8
            error.message shouldContain "sub_1005"
        }
    }

    context("file structure") {
        test("needs a header and a trailer") {
            rejected("").line shouldBe 1
            rejected(responseFile.lines().first()).message shouldContain "header and a trailer"
            rejected(responseFile.replace("T|6", "D|sub_1007|tok_synthetic_h8|V||||")).message shouldContain
                "expected a 'T' record"
        }

        test("rejects unknown versions, bad timestamps and wrong field counts") {
            rejected(responseFile.replace("H|AUR|1|", "H|AUR|2|")).message shouldContain "unsupported format version 2"
            rejected(responseFile.replace("2026-12-03T05:00:00Z", "yesterday")).line shouldBe 1
            rejected(responseFile.replace("|N||||", "|N|||")).message shouldContain "needs 8 fields, has 7"
        }

        test("writers refuse fields that would break the format") {
            val pipe = TokenizedCard("tok|synthetic", CardBrand.VISA, "4242", CardExpiry.parse("03/27"))

            shouldThrow<IllegalArgumentException> {
                AccountUpdaterFileFormat.writeInquiry(InquiryBatch(header(), listOf(InquiryRecord("sub_1", pipe))))
            }
        }
    }

    test("any response batch survives a write and parse round trip") {
        val tokens = Arb.string(1..24, codepoints = Codepoint.alphanumeric())
            .let { arb -> arbitrary { "tok_" + arb.bind() } }
        val cards = arbitrary {
            TokenizedCard(
                tokens.bind(),
                Arb.element(CardBrand.entries).bind(),
                Arb.int(0..9999).bind().toString().padStart(4, '0'),
                CardExpiry(Arb.int(1..12).bind(), Arb.int(2026..2040).bind()),
            )
        }
        val updates = arbitrary {
            when (Arb.int(0..5).bind()) {
                0 -> AccountUpdate.NewAccount(cards.bind())
                1 -> AccountUpdate.NewExpiry(cards.bind().expiry)
                2 -> AccountUpdate.AccountClosed
                3 -> AccountUpdate.ContactCardholder
                4 -> AccountUpdate.NoChange
                else -> AccountUpdate.NoMatch
            }
        }
        val batches = arbitrary {
            val records = Arb.list(updates, 0..20).bind().mapIndexed { i, update ->
                ResponseRecord("sub_$i", tokens.bind(), update)
            }
            ResponseBatch(header(), records)
        }

        checkAll(batches) { batch ->
            AccountUpdaterFileFormat.parseResponse(AccountUpdaterFileFormat.writeResponse(batch)) shouldBe batch
        }
    }
})
