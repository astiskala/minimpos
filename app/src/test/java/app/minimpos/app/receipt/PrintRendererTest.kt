package app.minimpos.app.receipt

import app.minimpos.core.receipt.Align
import app.minimpos.core.receipt.ReceiptDocument
import app.minimpos.core.receipt.ReceiptElement
import app.minimpos.core.receipt.TextStyle
import app.minimpos.terminal.client.PrintAlign
import app.minimpos.terminal.client.PrintJob
import app.minimpos.terminal.client.PrintLine
import app.minimpos.terminal.client.PrintStyle
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PrintRendererTest {
    @Test
    fun `print renderer maps rows, dividers and QR codes to print jobs`() {
        val document =
            ReceiptDocument(
                listOf(
                    ReceiptElement.Text("Shop", Align.CENTER, TextStyle.BOLD),
                    ReceiptElement.Row("Total", "$1", TextStyle.UNDERLINE),
                    ReceiptElement.Text("right", Align.RIGHT),
                    ReceiptElement.Divider,
                    ReceiptElement.Blank,
                    ReceiptElement.Qr("MPR1*a.b*1*2*AUD", "Scan"),
                    ReceiptElement.Qr("A B"),
                ),
            )
        assertThat(PrintRenderer.jobs(document, dividerWidth = 10))
            .containsExactly(
                PrintJob.Text(
                    listOf(
                        PrintLine.Text("Shop", PrintAlign.CENTER, PrintStyle.BOLD),
                        PrintLine.Columns("Total", "$1", PrintStyle.UNDERLINE),
                        PrintLine.Text("right", PrintAlign.RIGHT),
                        PrintLine.Text("-".repeat(10), PrintAlign.CENTER),
                        PrintLine.Text(""),
                        // The caption goes above its QR code.
                        PrintLine.Text(""),
                        PrintLine.Text("Scan", PrintAlign.CENTER),
                    ),
                ),
                PrintJob.QrCode("MPR1*a.b*1*2*AUD"),
                PrintJob.QrCode("A B"),
            ).inOrder()
    }
}
