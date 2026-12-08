package app.minimpos.core.receipt

import app.minimpos.core.cart.AppliedTax
import app.minimpos.core.cart.TaxBreakdown
import app.minimpos.core.logo.MonoBitmap
import app.minimpos.core.money.CurrencySpec
import app.minimpos.core.money.MoneyFormatter
import app.minimpos.core.receipt.ReceiptElement.Blank
import app.minimpos.core.receipt.ReceiptElement.Divider
import app.minimpos.core.receipt.ReceiptElement.Qr
import app.minimpos.core.receipt.ReceiptElement.Row
import app.minimpos.core.receipt.ReceiptElement.Text
import app.minimpos.core.tax.TaxAmounts
import app.minimpos.core.tax.TaxMode
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test
import java.util.Locale

class ReceiptBuilderTest {
    private val money = MoneyFormatter(CurrencySpec("AUD", 2), Locale.forLanguageTag("en-AU"))
    private val gst = AppliedTax("GST", 10_000)
    private val free = AppliedTax("GST-free", 0)
    private val branding =
        ReceiptBranding(
            businessName = "Corner Cafe",
            addressLines = listOf("1 Main St", " ", "Sydney NSW"),
            taxIdLabel = "ABN",
            taxId = "12 345 678 901",
            phone = "02 9999 0000",
            title = "TAX INVOICE",
            footer = "Thank you!\n\n  Come again ",
        )
    private val cardLines =
        listOf(
            CardReceiptLine(key = "header1", name = "ADYEN CAFE"),
            CardReceiptLine(key = "filler"),
            CardReceiptLine(key = "txtype", name = "PAYMENT", bold = true),
            CardReceiptLine(key = "pan", name = "Card", value = "**** 9999"),
        )

    private fun sale(
        mode: TaxMode = TaxMode.INCLUSIVE,
        approved: Boolean = true,
        cardSaved: Boolean = false,
        customer: String? = "CUST-1",
    ) = SaleReceipt(
        reference = "MP-1",
        customerReference = customer,
        dateTime = "29/09/2026 21:03",
        mode = mode,
        items = listOf(ReceiptItem("Flat white", 2, 450, 900), ReceiptItem("Milk", 1, 300, 300)),
        amounts = TaxAmounts(1118, 82, 1200),
        breakdown = listOf(TaxBreakdown(gst, TaxAmounts(818, 82, 900)), TaxBreakdown(free, TaxAmounts(300, 0, 300))),
        approved = approved,
        cardReceipt = cardLines,
        refundQr = "MPR1*abc.def*1*1200*AUD",
        cardSaved = cardSaved,
    )

    private fun builder(options: ReceiptOptions = ReceiptOptions()) = ReceiptBuilder(branding, options, ReceiptLabels(), money)

    @Test
    fun `logo heads the receipt above the business name`() {
        val logo = MonoBitmap(1, 1, byteArrayOf(0x80.toByte()))
        val builder = ReceiptBuilder(branding.copy(logo = logo), ReceiptOptions(), ReceiptLabels(), money)
        assertThat(builder.sale(sale()).elements.take(2))
            .containsExactly(ReceiptElement.Image(logo), Text("Corner Cafe", Align.CENTER, TextStyle.BOLD))
            .inOrder()
    }

    @Test
    fun `logo also heads refund and gift card receipts`() {
        val logo = MonoBitmap(1, 1, byteArrayOf(0x80.toByte()))
        val builder = ReceiptBuilder(branding.copy(logo = logo), ReceiptOptions(), ReceiptLabels(), money)
        val refund = builder.refund(RefundReceipt("R-1", "MP-1", "date", emptyList(), 500, cardLines))
        val gift = builder.giftCard(GiftCardReceipt("GIFT CARD", "G-1", "date", null, emptyList(), null, null, listOf(cardLines)))
        for (receipt in listOf(refund, gift)) {
            assertThat(receipt.elements.take(2))
                .containsExactly(
                    ReceiptElement.Image(logo),
                    Text("Corner Cafe", Align.CENTER, TextStyle.BOLD),
                ).inOrder()
            assertThat(receipt.elements).doesNotContain(Text("ADYEN CAFE", Align.CENTER))
        }
    }

    @Test
    fun `hidden business name and logo still replace Adyen header lines`() {
        val logo = MonoBitmap(1, 1, byteArrayOf(0x80.toByte()))
        for (name in listOf("", "Corner Cafe")) {
            val builder =
                ReceiptBuilder(
                    branding.copy(businessName = name, logo = logo, printBusinessName = false),
                    ReceiptOptions(),
                    ReceiptLabels(),
                    money,
                )
            val elements = builder.sale(sale()).elements
            assertThat(elements.first()).isEqualTo(ReceiptElement.Image(logo))
            assertThat(elements).doesNotContain(Text("Corner Cafe", Align.CENTER, TextStyle.BOLD))
            assertThat(elements).doesNotContain(Text("ADYEN CAFE", Align.CENTER))
        }
    }

    @Test
    fun `customer copy has header, items, inclusive tax, card data, footer and QR`() {
        val doc = builder().sale(sale())
        assertThat(doc.elements)
            .containsExactly(
                Text("Corner Cafe", Align.CENTER, TextStyle.BOLD),
                Text("1 Main St", Align.CENTER),
                Text("Sydney NSW", Align.CENTER),
                Text("ABN 12 345 678 901", Align.CENTER),
                Text("02 9999 0000", Align.CENTER),
                Blank,
                Text("TAX INVOICE", Align.CENTER, TextStyle.BOLD),
                Blank,
                Row("Date", "29/09/2026 21:03"),
                Row("Reference", "MP-1"),
                Row("Customer", "CUST-1"),
                Divider,
                Row("Flat white", "$9.00"),
                Text("  2 x $4.50"),
                // Items follow each other without an empty line between them.
                Row("Milk", "$3.00"),
                Divider,
                Row("TOTAL", "$12.00", TextStyle.BOLD),
                Row("Includes GST 10%", "$0.82"),
                Blank,
                Divider,
                Blank,
                Text("PAYMENT", Align.CENTER, TextStyle.BOLD),
                Row("Card", "**** 9999"),
                Blank,
                Text("Thank you!", Align.CENTER),
                Text("Come again", Align.CENTER),
                Qr("MPR1*abc.def*1*1200*AUD", "Scan this code for returns"),
            ).inOrder()
    }

    @Test
    fun `terminal thanks replaces only the matching merchant footer line`() {
        val lines = listOf(CardReceiptLine(name = "Retain for your records"), CardReceiptLine(value = "Thank you"))
        val elements = builder().sale(sale().copy(cardReceipt = lines)).elements
        assertThat(
            elements,
        ).containsAtLeast(Text("Retain for your records", Align.CENTER), Row("", "Thank you"), Text("Come again", Align.CENTER))
            .inOrder()
        assertThat(elements).doesNotContain(Text("Thank you!", Align.CENTER))
    }

    @Test
    fun `exclusive receipts show subtotal and tax lines`() {
        val doc = builder().sale(sale(mode = TaxMode.EXCLUSIVE))
        assertThat(
            doc.elements,
        ).containsAtLeast(
            Row("Subtotal", "$11.18"),
            Row("GST 10%", "$0.82"),
            Row("TOTAL", "$12.00", TextStyle.BOLD),
        ).inOrder()
        val hidden = builder(ReceiptOptions(showTaxBreakdown = false)).sale(sale(mode = TaxMode.EXCLUSIVE))
        assertThat(hidden.elements).contains(Row("Tax", "$0.82"))
        assertThat(hidden.elements).doesNotContain(Row("GST 10%", "$0.82"))
    }

    @Test
    fun `taxable totals can be enabled independently of tax amounts and breakdown`() {
        val labels = ReceiptLabels(taxableGrossFormat = "%s対象（税込）", taxableNetFormat = "%s対象（税抜）")
        val taxed =
            sale().copy(
                breakdown =
                    listOf(
                        TaxBreakdown(AppliedTax("消費税", 10_000), TaxAmounts(1000, 100, 1100)),
                        TaxBreakdown(AppliedTax("消費税", 8000), TaxAmounts(1000, 80, 1080)),
                        TaxBreakdown(AppliedTax("税率0%", 0), TaxAmounts(300, 0, 300)),
                    ),
                amounts = TaxAmounts(2300, 180, 2480),
            )
        val builder = ReceiptBuilder(branding, ReceiptOptions(showTaxRateTotals = true, showTaxBreakdown = false), labels, money)
        assertThat(builder.sale(taxed).elements)
            .containsAtLeast(
                Row("10%対象（税込）", "$11.00"),
                Row("8%対象（税込）", "$10.80"),
                Row("0%対象（税込）", "$3.00"),
            ).inOrder()
        assertThat(builder.sale(taxed.copy(mode = TaxMode.EXCLUSIVE)).elements)
            .containsAtLeast(
                Row("10%対象（税抜）", "$10.00"),
                Row("8%対象（税抜）", "$10.00"),
                Row("0%対象（税抜）", "$3.00"),
            ).inOrder()
        val hidden = ReceiptBuilder(branding, ReceiptOptions(showTaxBreakdown = false), labels, money).sale(taxed)
        assertThat(hidden.elements.filterIsInstance<Row>().map { it.left }).doesNotContain("10%対象（税込）")
        val hiddenNet = ReceiptBuilder(branding, ReceiptOptions(), labels, money).sale(taxed.copy(mode = TaxMode.EXCLUSIVE))
        assertThat(hiddenNet.elements.filterIsInstance<Row>().map { it.left }).doesNotContain("10%対象（税抜）")
    }

    @Test
    fun `rate-only receipts combine numeric rates and omit tax amounts in both price styles`() {
        val labels = ReceiptLabels(taxableGrossFormat = "%s対象（税込）", taxableNetFormat = "%s対象（税抜）")
        val receipt =
            sale().copy(
                items = listOf(ReceiptItem("A", 1, 50, 50, 10_000), ReceiptItem("B", 1, 50, 50, 10_000)),
                amounts = TaxAmounts(90, 10, 100),
                breakdown =
                    listOf(
                        TaxBreakdown(AppliedTax("Wrong 8% label", 10_000), TaxAmounts(45, 5, 50)),
                        TaxBreakdown(AppliedTax("Another name", 10_000), TaxAmounts(45, 5, 50)),
                        TaxBreakdown(free, TaxAmounts(0, 0, 0)),
                    ),
            )
        val options = ReceiptOptions(showTaxAmounts = false, showTaxRateTotals = true)
        val builder = ReceiptBuilder(branding, options, labels, money)
        val inclusive = builder.sale(receipt).elements.filterIsInstance<Row>()
        assertThat(inclusive).containsAtLeast(Row("TOTAL", "$1.00", TextStyle.BOLD), Row("10%対象（税込）", "$1.00"))
        assertThat(inclusive.count { it.left == "10%対象（税込）" }).isEqualTo(1)
        assertThat(inclusive.map { it.left }).containsNoneOf("Includes Wrong 8% label", "Includes Another name 10%", "Tax")
        val exclusive = builder.sale(receipt.copy(mode = TaxMode.EXCLUSIVE)).elements.filterIsInstance<Row>()
        assertThat(exclusive).containsAtLeast(Row("Subtotal", "$0.90"), Row("10%対象（税抜）", "$0.90"))
        assertThat(exclusive.map { it.left }).containsNoneOf("Tax", "Wrong 8% label", "Another name 10%")
        TaxMode.entries.forEach { mode ->
            val hidden = ReceiptBuilder(branding, options.copy(showTaxRateTotals = false), labels, money).sale(receipt.copy(mode = mode))
            assertThat(hidden.elements.filterIsInstance<Row>().map { it.left })
                .containsNoneOf("Tax", "10%対象（税込）", "10%対象（税抜）")
        }
    }

    @Test
    fun `reduced-rate items have a mark and one legend on sales and refunds`() {
        val labels = ReceiptLabels(markedTaxRateNote = "※は軽減税率対象商品")
        val items =
            listOf(
                ReceiptItem("Food", 2, 100, 200, 8_000),
                ReceiptItem("Drink", 1, 100, 100, 8_000),
                ReceiptItem("Standard", 1, 100, 100, 10_000),
                ReceiptItem("Free", 1, 100, 100),
            )
        val builder = ReceiptBuilder(branding, ReceiptOptions(markedTaxRateMilliPercent = 8_000), labels, money)
        val sale = builder.sale(sale().copy(items = items))
        val refund = builder.refund(RefundReceipt("R-1", "MP-1", "date", items, 500, emptyList()))
        listOf(sale, refund).forEach { document ->
            assertThat(document.elements).containsAtLeast(
                Row("Food ※", "$2.00"),
                Row("Drink ※", "$1.00"),
                Row("Standard", "$1.00"),
                Row("Free", "$1.00"),
            )
            assertThat(document.elements.filterIsInstance<Text>().count { it.text == labels.markedTaxRateNote }).isEqualTo(1)
        }
        val unmarked = builder.sale(sale().copy(items = items.drop(2)))
        assertThat(unmarked.elements).doesNotContain(Text(labels.markedTaxRateNote))
        val disabled = this.builder().sale(sale().copy(items = items))
        assertThat(disabled.elements.filterIsInstance<Row>().map { it.left }).containsAtLeast("Food", "Drink")
    }

    @Test
    fun `any configured rate can use a custom marker and an optional explanation`() {
        val items = listOf(ReceiptItem("Reduced", 1, 100, 100, 5_500), ReceiptItem("Other", 1, 100, 100, 8_000))
        val options = ReceiptOptions(markedTaxRateMilliPercent = 5_500, markedTaxRateMarker = "*")
        val labels = ReceiptLabels(markedTaxRateNote = "* Reduced rate")
        val document = ReceiptBuilder(branding, options, labels, money).sale(sale().copy(items = items))
        assertThat(document.elements).containsAtLeast(Row("Reduced *", "$1.00"), Row("Other", "$1.00"), Text("* Reduced rate"))
        val noLegend = ReceiptBuilder(branding, options, labels.copy(markedTaxRateNote = ""), money).sale(sale().copy(items = items))
        assertThat(noLegend.elements).contains(Row("Reduced *", "$1.00"))
        assertThat(noLegend.elements).doesNotContain(Text(""))
    }

    @Test
    fun `exclusive receipts without tax omit the tax line`() {
        val untaxed = sale(mode = TaxMode.EXCLUSIVE).copy(amounts = TaxAmounts(300, 0, 300), breakdown = emptyList())
        val doc = builder(ReceiptOptions(showTaxBreakdown = false)).sale(untaxed)
        assertThat(doc.elements.filterIsInstance<Row>().map { it.left }).doesNotContain("Tax")
    }

    @Test
    fun `receipts awaiting a tip have lines to fill in, and the merchant copy a line to sign`() {
        val write = "_".repeat(14)
        val customer = builder().sale(sale().copy(tip = TipLines.Blank))
        assertThat(customer.elements)
            .containsAtLeast(
                Row("AMOUNT", "$12.00", TextStyle.BOLD),
                Row("Includes GST 10%", "$0.82"),
                Blank,
                Row("TIP", write),
                Blank,
                Row("TOTAL", write, TextStyle.BOLD),
                Divider,
            ).inOrder()
        assertThat(customer.elements.filterIsInstance<Row>().map { it.left }).doesNotContain("SIGNATURE")
        assertThat(customer.qrCodes).hasSize(1)
        val merchant = builder().sale(sale().copy(tip = TipLines.Blank), ReceiptCopy.MERCHANT)
        assertThat(merchant.elements)
            .containsAtLeast(Row("TOTAL", write, TextStyle.BOLD), Blank, Blank, Row("SIGNATURE", "_".repeat(20)), Divider)
            .inOrder()
    }

    @Test
    fun `an entered tip is printed with the total it makes`() {
        val doc = builder().sale(sale(mode = TaxMode.EXCLUSIVE).copy(tip = TipLines.Entered(250)), ReceiptCopy.MERCHANT)
        assertThat(doc.elements)
            .containsAtLeast(
                Row("Subtotal", "$11.18"),
                Row("AMOUNT", "$12.00", TextStyle.BOLD),
                Row("TIP", "$2.50"),
                Row("TOTAL", "$14.50", TextStyle.BOLD),
            ).inOrder()
        assertThat(doc.elements.filterIsInstance<Row>().map { it.left }).doesNotContain("SIGNATURE")
    }

    @Test
    fun `an adjusted and captured pre-authorisation shows both amounts and drops the not charged note`() {
        val preAuth = sale().copy(preAuthorisation = true, heldNow = 1_500, captured = 1_450)
        val doc = builder().sale(preAuth)
        assertThat(doc.elements)
            .containsAtLeast(
                Row("AMOUNT HELD", "$12.00", TextStyle.BOLD),
                Row("HELD NOW", "$15.00"),
                Row("CAPTURED", "$14.50", TextStyle.BOLD),
            ).inOrder()
        assertThat(doc.elements).doesNotContain(Text("Held on the card, not charged yet", Align.CENTER))
        assertThat(builder().sale(sale().copy(preAuthorisation = true)).elements)
            .contains(Text("Held on the card, not charged yet", Align.CENTER))
        val cancelledHold = builder().sale(sale().copy(preAuthorisation = true, holdCancelled = true))
        assertThat(cancelledHold.elements).contains(Row("TOTAL", "$12.00", TextStyle.BOLD))
        assertThat(cancelledHold.elements).doesNotContain(Text("Held on the card, not charged yet", Align.CENTER))
        val pendingHold = builder().sale(sale().copy(preAuthorisation = true, standingNote = "Hold pending"))
        assertThat(pendingHold.elements).contains(Text("Hold pending", Align.CENTER, TextStyle.BOLD))
        assertThat(pendingHold.elements).doesNotContain(Text("Held on the card, not charged yet", Align.CENTER))
    }

    @Test
    fun `merchant copy is labelled and has no QR`() {
        val doc = builder().sale(sale(), ReceiptCopy.MERCHANT)
        assertThat(doc.elements).contains(Text("MERCHANT COPY", Align.CENTER, TextStyle.BOLD))
        assertThat(doc.qrCodes).isEmpty()
    }

    @Test
    fun `declined sales are flagged and get no QR`() {
        val doc = builder().sale(sale(approved = false))
        assertThat(doc.elements).contains(Text("PAYMENT NOT COMPLETED", Align.CENTER, TextStyle.BOLD))
        assertThat(doc.qrCodes).isEmpty()
    }

    @Test
    fun `a note the receipt already carries is printed once while Adyen's lines stay verbatim`() {
        val warning = Text("PAYMENT NOT COMPLETED", Align.CENTER, TextStyle.BOLD)
        val declined = builder().sale(sale(approved = false).copy(standingNote = "PAYMENT NOT COMPLETED", cardReceipt = emptyList()))
        assertThat(declined.elements.count { it == warning }).isEqualTo(1)
        assertThat(declined.elements.zipWithNext().none { (a, b) -> a is Text && a == b }).isTrue()
        val adyenSaysSo =
            builder().sale(sale(approved = false).copy(cardReceipt = listOf(CardReceiptLine(name = "PAYMENT NOT COMPLETED", bold = true))))
        assertThat(adyenSaysSo.elements.count { it == warning }).isEqualTo(2)
        val demo =
            ReceiptBuilder(branding, ReceiptOptions(), ReceiptLabels(paidOnline = "Simulation only."), money)
                .sale(sale().copy(cardReceipt = emptyList(), refundQr = null, paidOnline = true, notice = "Simulation only."))
        assertThat(demo.elements.first()).isEqualTo(Text("Simulation only.", Align.CENTER, TextStyle.BOLD))
        assertThat(demo.elements.filterIsInstance<Text>().count { it.text == "Simulation only." }).isEqualTo(1)
        val saved = builder().sale(sale(cardSaved = true).copy(standingNote = "Card saved for future payments"))
        assertThat(saved.elements.filterIsInstance<Text>().count { it.text == "Card saved for future payments" }).isEqualTo(1)
    }

    @Test
    fun `options hide references, breakdown and QR`() {
        val doc =
            builder(
                ReceiptOptions(showTaxBreakdown = false, showReferences = false, showRefundQr = false),
            ).sale(sale(cardSaved = true))
        val rows = doc.elements.filterIsInstance<Row>().map { it.left }
        assertThat(rows).containsNoneOf("Reference", "Customer", "Includes GST 10%")
        assertThat(doc.qrCodes).isEmpty()
        assertThat(doc.elements).contains(Text("Card saved for future payments", Align.CENTER))
    }

    @Test
    fun `blank customer reference is omitted`() {
        val rows =
            builder()
                .sale(sale(customer = " "))
                .elements
                .filterIsInstance<Row>()
                .map { it.left }
        assertThat(rows).doesNotContain("Customer")
        val nullCustomerRows =
            builder()
                .sale(sale(customer = null))
                .elements
                .filterIsInstance<Row>()
                .map { it.left }
        assertThat(nullCustomerRows).doesNotContain("Customer")
    }

    @Test
    fun `adyen header lines are kept when there is no own header`() {
        val bare = ReceiptBuilder(ReceiptBranding(), ReceiptOptions(), ReceiptLabels(), money)
        val doc = bare.sale(sale().copy(cardReceipt = cardLines + CardReceiptLine(name = "", value = "1234"), refundQr = null))
        assertThat(doc.elements.first()).isEqualTo(Row("Date", "29/09/2026 21:03"))
        assertThat(doc.elements).contains(Text("ADYEN CAFE", Align.CENTER))
        assertThat(doc.elements).contains(Row("", "1234"))
        assertThat(doc.qrCodes).isEmpty()
        val untitled =
            ReceiptBuilder(branding.copy(title = "", taxIdLabel = ""), ReceiptOptions(), ReceiptLabels(), money)
                .sale(sale())
        assertThat(untitled.elements).contains(Text("12 345 678 901", Align.CENTER))
        assertThat(untitled.elements).doesNotContain(Text("TAX INVOICE", Align.CENTER, TextStyle.BOLD))
    }

    @Test
    fun `refund receipts list items or a partial refund`() {
        val refund =
            RefundReceipt(
                reference = "MP-R1",
                originalReference = "MP-1",
                dateTime = "30/09/2026 10:00",
                items = listOf(ReceiptItem("Flat white", 1, 450, 450)),
                amount = 450,
                cardReceipt = cardLines,
                standingNote = "Refund pending",
            )
        val doc = builder().refund(refund)
        assertThat(doc.elements).containsAtLeast(
            Text("REFUND", Align.CENTER, TextStyle.BOLD),
            Row("Date", "30/09/2026 10:00"),
            Row("Reference", "MP-R1"),
            Row("Original sale", "MP-1"),
            Row("Flat white", "$4.50"),
            Row("REFUND TOTAL", "$4.50", TextStyle.BOLD),
            Text("Refund pending", Align.CENTER, TextStyle.BOLD),
            Row("Card", "**** 9999"),
            Text("Thank you!", Align.CENTER),
        )
        val split = builder().refund(refund.copy(amount = 154, splitTender = "Card"))
        assertThat(
            split.elements,
        ).containsAtLeast(Text("1 x Flat white"), Row("Card", "$1.54"), Row("REFUND TOTAL", "$1.54", TextStyle.BOLD))
        assertThat(split.elements).doesNotContain(Row("Flat white", "$4.50"))
        val partial =
            ReceiptBuilder(branding.copy(footer = ""), ReceiptOptions(showReferences = false), ReceiptLabels(), money)
                .refund(refund.copy(items = emptyList(), cardReceipt = emptyList(), standingNote = null))
        assertThat(partial.elements).contains(Text("Partial refund"))
        assertThat(partial.elements.filterIsInstance<Row>().map { it.right }).containsNoneOf("MP-R1", "MP-1")
        val fullEmptyItems =
            ReceiptBuilder(ReceiptBranding(), ReceiptOptions(), ReceiptLabels(refundTitle = ""), money)
                .refund(refund.copy(items = emptyList(), full = true))
        assertThat(fullEmptyItems.elements).contains(Text("Full refund"))
        // The body no longer repeats the title of a full refund made without its items.
        val titled = builder().refund(refund.copy(items = emptyList(), full = true))
        assertThat(titled.elements.filterIsInstance<Text>().count { it.text == "REFUND" }).isEqualTo(1)
        val brandedUntitledRefund =
            ReceiptBuilder(branding, ReceiptOptions(), ReceiptLabels(refundTitle = ""), money)
                .refund(refund.copy(items = emptyList(), full = true))
        assertThat(brandedUntitledRefund.elements.first()).isEqualTo(Text("Corner Cafe", Align.CENTER, TextStyle.BOLD))
    }

    @Test
    fun `unreferenced refund receipts name no original and claim no returned surcharge or tip`() {
        val doc =
            builder().refund(
                RefundReceipt(
                    reference = "MP-R2",
                    originalReference = null,
                    dateTime = "30/09/2026 10:00",
                    items = emptyList(),
                    amount = 900,
                    cardReceipt = cardLines,
                    standingNote = "Refund requested",
                    unreferencedNotes = listOf("Unreferenced refund", "Reason: Return without receipt"),
                ),
            )
        assertThat(doc.elements)
            .containsAtLeast(
                Row("Reference", "MP-R2"),
                Text("Unreferenced refund"),
                Text("Reason: Return without receipt"),
                Row("REFUND TOTAL", "$9.00", TextStyle.BOLD),
                Row("Card", "**** 9999"),
            ).inOrder()
        val rows = doc.elements.filterIsInstance<Row>().map { it.left }
        assertThat(rows).containsNoneOf("Original sale", "Surcharge", "Tip")
        assertThat(doc.elements).doesNotContain(Text("Partial refund"))
    }

    @Test
    fun `pre-authorisation receipts are titled, show the amount held and get a refund QR only once captured`() {
        val doc = builder().sale(sale().copy(preAuthorisation = true))
        assertThat(doc.elements)
            .containsAtLeast(
                Text("PRE-AUTHORIZATION", Align.CENTER, TextStyle.BOLD),
                Row("AMOUNT HELD", "$12.00", TextStyle.BOLD),
                Text("Held on the card, not charged yet", Align.CENTER),
            ).inOrder()
        assertThat(doc.elements).doesNotContain(Text("TAX INVOICE", Align.CENTER, TextStyle.BOLD))
        assertThat(doc.elements).doesNotContain(Row("TOTAL", "$12.00", TextStyle.BOLD))
        assertThat(doc.qrCodes).isEmpty()
        val captured = builder().sale(sale().copy(preAuthorisation = true, captured = 1_200))
        assertThat(captured.qrCodes).hasSize(1)
        assertThat(builder().sale(sale().copy(preAuthorisation = true, captured = 1_200), ReceiptCopy.MERCHANT).qrCodes).isEmpty()
        val exclusive = builder().sale(sale(mode = TaxMode.EXCLUSIVE).copy(preAuthorisation = true))
        assertThat(exclusive.elements).contains(Row("AMOUNT HELD", "$12.00", TextStyle.BOLD))
    }

    @Test
    fun `cancellation receipts describe the request without claiming funds were released`() {
        val cancellation =
            RefundReceipt(
                reference = "C-1",
                originalReference = "MP-1",
                dateTime = "30/09/2026 10:00",
                items = emptyList(),
                amount = 20_000,
                cardReceipt = emptyList(),
                cancellation = true,
                standingNote = "Cancellation result unknown",
            )
        val doc = builder().refund(cancellation)
        assertThat(doc.elements)
            .containsAtLeast(
                Text("CANCELLATION", Align.CENTER, TextStyle.BOLD),
                Row("Original sale", "MP-1"),
                Row("AMOUNT", "$200.00", TextStyle.BOLD),
                Text("Cancellation result unknown", Align.CENTER, TextStyle.BOLD),
            ).inOrder()
        assertThat(doc.elements).containsNoneOf(Text("Partial refund"), Text("REFUND", Align.CENTER, TextStyle.BOLD))
    }

    @Test
    fun `a sale awaiting its payment link is unpaid, totalled as due, with the link as a QR code and an address`() {
        val url = "https://test.adyen.link/PL123"
        val doc =
            builder().sale(
                sale(approved = false).copy(cardReceipt = emptyList(), refundQr = null, unpaidLink = UnpaidLink(url, "03/10/2026 09:30")),
            )
        assertThat(doc.elements)
            .containsAtLeast(
                Row("AMOUNT DUE", "$12.00", TextStyle.BOLD),
                Blank,
                Text("UNPAID", Align.CENTER, TextStyle.BOLD),
                Qr(url, "Scan to pay"),
                Text("Or open this link:", Align.CENTER),
                ReceiptElement.Link(url, "Pay now"),
                Text("Link valid until 03/10/2026 09:30", Align.CENTER),
                Text("Thank you!", Align.CENTER),
            ).inOrder()
        assertThat(
            doc.elements,
        ).containsNoneOf(Row("TOTAL", "$12.00", TextStyle.BOLD), Text("PAYMENT NOT COMPLETED", Align.CENTER, TextStyle.BOLD))
        assertThat(doc.qrCodes).containsExactly(Qr(url, "Scan to pay"))
        val noExpiry = builder().sale(sale(approved = false).copy(unpaidLink = UnpaidLink(url, null)))
        assertThat(noExpiry.elements.filterIsInstance<Text>().map { it.text }).doesNotContain("Link valid until null")
        assertThat(noExpiry.elements.last()).isEqualTo(Text("Come again", Align.CENTER))
    }

    @Test
    fun `a sale paid through its payment link says so and has no card data`() {
        val doc = builder().sale(sale().copy(cardReceipt = emptyList(), refundQr = null, paidOnline = true))
        assertThat(doc.elements)
            .containsAtLeast(Row("TOTAL", "$12.00", TextStyle.BOLD), Text("Paid online", Align.CENTER), Text("Thank you!", Align.CENTER))
            .inOrder()
        assertThat(doc.qrCodes).isEmpty()
    }

    @Test
    fun `tax labels include the rate unless already present`() {
        assertThat(AppliedTax("VAT", 20_000).label()).isEqualTo("VAT 20%")
        assertThat(AppliedTax("GST 10%", 10_000).label()).isEqualTo("GST 10%")
        assertThat(AppliedTax("", 5_500).label()).isEqualTo("5.5%")
    }

    @Test
    fun `card receipt lines round trip through JSON with or without optional fields`() {
        val full = CardReceiptLine(key = "pan", name = "Card", value = "**** 1234", bold = true)
        assertThat(Json.decodeFromString<CardReceiptLine>(Json.encodeToString(full))).isEqualTo(full)
        assertThat(Json.decodeFromString<CardReceiptLine>("{}")).isEqualTo(CardReceiptLine())
        val defaultSale =
            SaleReceipt(
                reference = "R",
                customerReference = null,
                dateTime = "now",
                mode = TaxMode.INCLUSIVE,
                items = emptyList(),
                amounts = TaxAmounts.ZERO,
                breakdown = emptyList(),
                approved = true,
                cardReceipt = emptyList(),
                refundQr = null,
                cardSaved = false,
            )
        assertThat(defaultSale.cardSaved).isFalse()
        assertThat(defaultSale.preAuthorisation).isFalse()
        assertThat(Json.decodeFromString<CardReceiptLine>(Json.encodeToString(CardReceiptLine()))).isEqualTo(CardReceiptLine())
    }
}
