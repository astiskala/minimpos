package app.minimpos.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import app.minimpos.app.FakeDevice
import app.minimpos.app.FakeTerminal
import app.minimpos.app.GST_RATES
import app.minimpos.app.MiniMposApp
import app.minimpos.app.R
import app.minimpos.app.TestEnvironment
import app.minimpos.app.await
import app.minimpos.app.awaitCondition
import app.minimpos.app.clickWhenEnabled
import app.minimpos.app.data.db.CaptureStatus
import app.minimpos.app.data.db.ProductEntity
import app.minimpos.app.data.db.SaleEntity
import app.minimpos.app.data.db.SaleKind
import app.minimpos.app.data.db.SaleStatus
import app.minimpos.app.data.db.TaxRateEntity
import app.minimpos.app.data.security.Secret
import app.minimpos.app.data.settings.PrinterMode
import app.minimpos.app.data.settings.ReceiptTipping
import app.minimpos.app.items
import app.minimpos.core.receipt.ReceiptElement
import app.minimpos.terminal.transport.TerminalEnvironment
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.minimpos.app.createRecordingComposeRule as createComposeRule

/**
 * The app on an Adyen AMS1: a 4" 480×800 px screen, of which the status bar and Adyen's navigation bar leave about
 * 320×460 dp. The main flows must work without scrolling to their primary action; some are also tried on the P630's
 * 320×456 dp and the S1F2's 360×568 dp.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rAU-w320dp-h460dp-hdpi")
class SmallScreenTest {
    private val terminal = FakeTerminal(passphrase = "correct horse battery staple")

    @get:Rule(order = 0)
    val env = TestEnvironment(FakeDevice(detectedPoiId = "AMS1-000168223606144"), terminal)

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private val container = env.container

    @Before
    fun setUp() {
        env.updateSettings { it.copy(payment = it.payment.copy(currencyCode = "AUD")) }
        await { container.catalog.seedDefaults(GST_RATES) }
    }

    private fun waitForTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 15_000)

    private fun waitForText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 15_000)

    /** The shared key and the Checkout API are entered, so payments can go to the terminal. */
    private fun configureKey() {
        env.updateSettings { it.copy(terminal = it.terminal.copy(keyIdentifier = "mini-key")) }
        await { container.secrets.set(Secret.TERMINAL_PASSPHRASE, "correct horse battery staple") }
        env.useCheckoutApi()
    }

    @Test
    fun `physical AMS1 audio guidance enabled in Settings needs no confirmation and keeps Pay visible`() {
        configureKey()
        await { container.terminalStatus.check() }
        env.updateSettings { it.copy(payment = it.payment.copy(audioGuidance = true)) }
        container.session(SaleKind.SALE).addCustom("Item", 1200, TaxRateEntity(name = "No tax", rateMilliPercent = 0))
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        waitForTag("charge")
        compose.clickWhenEnabled("charge")
        waitForTag("pay")
        compose.onNodeWithTag("audioGuidance").performScrollTo().performClick()
        waitForTag("audioGuidanceNotice")
        compose
            .onNodeWithTag("audioGuidanceNotice")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(env.context.getString(R.string.checkout_audio_conflicts))
        compose.waitUntilAtLeastOneExists(hasTestTag("pay") and isEnabled(), 15_000)
        compose.onNodeWithTag("pay").assertIsDisplayed().assert(isEnabled())
    }

    @Test
    fun `audio guidance stays off checkout until enabled in Settings`() {
        configureKey()
        container.session(SaleKind.SALE).addCustom("Item", 1200, TaxRateEntity(name = "No tax", rateMilliPercent = 0))
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        waitForTag("charge")
        compose.clickWhenEnabled("charge")
        waitForTag("pay")
        compose.onNodeWithTag("audioGuidance").assertDoesNotExist()
    }

    @Test
    fun `hundreds of checkout lines stay lazy and Pay remains visible on AMS1`() {
        configureKey()
        val session = container.session(SaleKind.SALE)
        val tax = TaxRateEntity(name = "No tax", rateMilliPercent = 0)
        repeat(300) { session.addCustom("Long cart item $it", 100, tax) }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        compose.onNodeWithTag("cartButton").performClick()
        compose.awaitCondition("cart sheet opens with Charge visible") { compose.onNodeWithTag("cartCharge").isDisplayed() }
        compose.onNodeWithTag("cartList").performScrollToNode(hasText("Long cart item 299"))
        compose.onNodeWithText("Long cart item 299").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove Long cart item 299").assertIsDisplayed()
        compose.onNodeWithTag("cartCharge").assertIsDisplayed().performClick()
        waitForTag("pay")
        compose.onNodeWithTag("pay").assertIsDisplayed()
        compose.onAllNodesWithText("1 × Long cart item 299").assertCountEquals(0)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1 × Long cart item 299"))
        compose.onNodeWithText("1 × Long cart item 299").assertIsDisplayed()
        compose.onNodeWithTag("pay").assertIsDisplayed()
    }

    @Test
    fun `receipt tax display and item marks are configurable on the smallest terminal`() {
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("section_receipts")
        compose.onNodeWithTag("section_receipts").performScrollTo().performClick()
        waitForTag("showTaxAmounts")
        compose.onNodeWithTag("showTaxAmounts").performScrollTo().performClick()
        compose.awaitCondition("tax amounts are hidden") { !container.settingsState.value.receipt.showTaxAmounts }
        compose.waitUntilDoesNotExist(hasTestTag("showTaxBreakdown"), 15_000)
        compose.onNodeWithTag("showTaxRateTotals").performScrollTo().performClick()
        compose.awaitCondition("taxable totals are enabled") { container.settingsState.value.receipt.showTaxRateTotals }
        compose.onNodeWithTag("markedTaxRate").performScrollTo().performTextReplacement("5.5")
        compose.awaitCondition("the marked rate is saved") { container.settingsState.value.receipt.markedTaxRateMilliPercent == 5_500 }
        compose.onNodeWithTag("markedTaxRate").performTextReplacement("101")
        assertThat(container.settingsState.value.receipt.markedTaxRateMilliPercent).isEqualTo(5_500)
        compose.onNodeWithTag("markedTaxRate").performTextReplacement("5.5")
        waitForTag("taxMarker")
        compose.onNodeWithTag("taxMarker").performScrollTo().performTextReplacement("*")
        compose.awaitCondition("the marker is saved") { container.settingsState.value.receipt.markedTaxRateMarker == "*" }
        compose.onNodeWithTag("taxMarkerNote").performScrollTo().performTextReplacement("* Reduced rate")
        compose.awaitCondition("the marker explanation is saved") {
            container.settingsState.value.receipt.markedTaxRateNote ==
                "* Reduced rate"
        }
        val document = container.sampleReceipt(container.settingsState.value)
        assertThat(document.elements).containsAtLeast(
            ReceiptElement.Row("Custom item *", "$3.00"),
            ReceiptElement.Text("* Reduced rate"),
            ReceiptElement.Row("5.5% taxable (incl. tax)", "$3.00"),
        )
        compose.onNodeWithTag("markedTaxRate").performScrollTo().performTextReplacement("")
        compose.awaitCondition("item marking is disabled") { container.settingsState.value.receipt.markedTaxRateMilliPercent == null }
        compose.waitUntilDoesNotExist(hasTestTag("taxMarker"), 15_000)
        compose.onNodeWithTag("showTaxAmounts").performScrollTo().performClick()
        compose.awaitCondition("tax amounts are enabled") { container.settingsState.value.receipt.showTaxAmounts }
        waitForTag("showTaxBreakdown")
        compose.onNodeWithTag("showTaxBreakdown").performScrollTo().performClick()
        compose.awaitCondition("the tax breakdown is hidden") { !container.settingsState.value.receipt.showTaxBreakdown }
    }

    @Test
    fun `quick setup is available after the steps on the smallest terminal and opens the import screen`() {
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("terminalSetup").performClick()
        waitForTag("quickSetupImport")
        compose.onNodeWithTag("step_1").assertIsDisplayed().assertTextContains("Adyen API")
        compose
            .onNodeWithTag("quickSetupImport")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTag("startSetupScan")
        compose.onNodeWithTag("setupCodesIntro").assertExists()
        compose.onNodeWithTag("startSetupScan").assertIsDisplayed().performClick()
        waitForText("Point the camera")
        compose.onNodeWithText("Scan setup codes").assertIsDisplayed()
    }

    @Test
    fun `configured payments do not show quick setup`() {
        configureKey()
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("section_terminal")
        compose.onNodeWithTag("section_terminal").performClick()
        waitForTag("terminalMode")
        compose.onNodeWithTag("quickSetupImport").assertDoesNotExist()
    }

    @Test
    fun `home guides terminal setup through the Adyen API test before the shared key`() {
        env.updateSettings { it.copy(terminal = it.terminal.copy(environment = TerminalEnvironment.TEST)) }
        compose.setContent { MiniMposApp(container) }
        // Under the setup tile, the tiles keep their icons above their labels, scrolling rather than shrinking below their
        // own minimum, and Settings remains in the top-right corner.
        listOf("newSale", "preAuth", "savedCard", "refund", "history", "reconciliation").forEach {
            compose.onNodeWithTag(it).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("settings").assertIsDisplayed()
        compose
            .onNodeWithTag("terminalSetup")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTag("apiKey")
        compose.onNodeWithTag("keyIdentifier").assertDoesNotExist()
        compose.onNodeWithTag("merchantAccount").performScrollTo().performTextInput("HarbourCoffeeCOM")
        compose.awaitCondition("Saving the merchant account") {
            container.settingsState.value.terminal.merchantAccount == "HarbourCoffeeCOM"
        }
        compose.onNodeWithTag("apiKey").performScrollTo().performTextInput("AQE-secret")
        compose
            .onNodeWithTag("discoverSetup")
            .performScrollTo()
            .assertTextContains("Save and find setup")
            .performClick()
        // Finding the terminal's setup tests the API first, then asks for whatever it did not find.
        compose.waitUntilAtLeastOneExists(hasText(env.context.getString(R.string.settings_discovery_manual)), 15_000)
        waitForTag("keyIdentifier")
        // On the terminal itself its ID, address and environment are known, so they are not asked for.
        compose.onNodeWithTag("host").assertDoesNotExist()
        compose.onNodeWithTag("poiId").assertDoesNotExist()
        compose.onNodeWithText("Environment").assertDoesNotExist()

        compose.onNodeWithTag("keyIdentifier").performScrollTo().performTextInput("mini-key")
        compose.awaitCondition("Saving the key identifier") { container.settingsState.value.terminal.keyIdentifier == "mini-key" }
        compose.onNodeWithTag("passphrase").performTextInput("wrong passphrase")
        compose
            .onNodeWithTag("testConnection")
            .performScrollTo()
            .assertTextContains("Save and test")
            .performClick()
        waitForText("Could not connect")
        compose.onNodeWithTag("connectionResult").assertTextContains("shared key", substring = true)
        compose.onNodeWithTag("connectionResultOk").performClick()
        compose.onNodeWithTag("connectionStatus").assertTextContains("Not connected", substring = true)

        // The keyboard's Done key saves and tests too, and the result shows however far the screen is scrolled.
        compose.onNodeWithTag("passphrase").performTextInput("correct horse battery staple")
        compose.onNodeWithTag("passphrase").performImeAction()
        waitForText("Connected (OK")
        // The currency was chosen, so the result does not need to name it.
        compose.onNodeWithText("Payments are taken in", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("connectionResultOk").performClick()
        compose.onNodeWithTag("connectionStatus").assertTextContains("AMS1-000168223606144", substring = true)
        assertThat(await { container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isEqualTo("correct horse battery staple")
        compose.onNodeWithTag("testConnection").assertTextContains("Test connection")
        assertThat(terminal.hosts.distinct()).containsExactly("localhost")

        compose.onNodeWithTag("back").performClick()
        waitForTag("newSale")
        compose.onNodeWithTag("terminalSetup").assertDoesNotExist()
    }

    @Test
    fun `a successful connection test names a currency that follows the device's region`() {
        configureKey()
        env.updateSettings { it.copy(payment = it.payment.copy(currencyCode = "")) }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("section_terminal")
        compose.onNodeWithTag("section_terminal").performClick()
        waitForTag("discoverSetup")
        compose.onNodeWithTag("discoverSetup").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("step_1") and hasContentDescription(", Done", substring = true), 15_000)
        waitForTag("testConnection")
        compose
            .onNodeWithTag("testConnection")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForText("Connected (OK")
        compose.onNodeWithTag("connectionResult").assertTextContains("Payments are taken in AUD", substring = true)
    }

    @Test
    fun `wallet checkout and its offline scan fit AMS1 without hiding primary actions`() {
        env.useSimulator()
        await {
            val tax =
                container.catalog.taxRates
                    .first()
                    .first { it.rateMilliPercent == 0 }
            container.session(SaleKind.SALE).addCustom("Wallet demo", 1_250, tax)
            container.walletDiscovery.refresh()
        }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("charge") and isEnabled(), 15_000)
        compose.clickWhenEnabled("charge")
        compose.onNodeWithTag("paymentOptions").performClick()
        waitForTag("scanWallet")
        compose.onNodeWithTag("sendLink").performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithTag("scanWallet")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTag("wallet_pick_wechatpay_pos")
        compose.onNodeWithTag("wallet_pick_wechatpay_pos").performScrollTo().performClick()
        waitForTag("walletDemo")
        compose.onNodeWithTag("walletDemo").assertIsDisplayed().performClick()
        waitForTag("newSaleAfter")
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()
        compose.onNodeWithText("WeChat Pay", substring = true).assertExists()
    }

    @Test
    fun `a sale fits the screen from home to the result`() = saleFitsTheScreen()

    /** The P630: 320×480 px at mdpi, less the status bar (it has keys instead of a navigation bar). */
    @Test
    @Config(qualifiers = "en-rAU-w320dp-h456dp-mdpi")
    fun `a sale fits the P630 screen`() = saleFitsTheScreen()

    /** The S1F2: 720×1280 px at xhdpi, less both bars; the medium sizes still need the compact layouts. */
    @Test
    @Config(qualifiers = "en-rAU-w360dp-h568dp-xhdpi")
    fun `a sale fits the S1F2 screen`() = saleFitsTheScreen()

    @Test
    fun `the PIN pad scrolls to every key with the largest text`() {
        await { container.pinManager.setPin("1357") }
        RuntimeEnvironment.setFontScale(2f)
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("pin_1")
        listOf(1, 3, 5, 7).forEach {
            compose
                .onNodeWithTag("pin_$it")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
        }
        compose
            .onNodeWithTag("pinDots")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("4 digits entered")))
        compose
            .onNodeWithTag("pin_OK")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        waitForTag("section_terminal")
    }

    @Test
    fun `the search field only takes room once asked for`() {
        configureKey()
        await {
            val rate =
                container.catalog.taxRates
                    .first()
                    .first()
            (1..9).forEach {
                container.catalog.saveProduct(
                    ProductEntity(name = "Product $it", priceMinor = 100L * it, taxRateId = rate.id),
                )
            }
        }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Product 1"), 15_000)
        compose.onNodeWithTag("search").assertDoesNotExist()

        compose.onNodeWithTag("openSearch").performClick()
        compose.onNodeWithTag("search").assertIsDisplayed().performTextInput("Product 3")
        compose.waitUntilDoesNotExist(hasText("Product 1"), 15_000)
        compose.onNodeWithText("Product 1").assertDoesNotExist()
        compose.onNode(hasText("Product 3") and hasTestTag("search").not()).assertIsDisplayed()

        // Closing the search clears it too.
        compose.onNodeWithTag("openSearch").performClick()
        compose.onNodeWithTag("search").assertDoesNotExist()
        compose.waitUntilAtLeastOneExists(hasText("Product 1"), 15_000)
        compose.onNodeWithText("Product 1").assertIsDisplayed()
    }

    @Test
    fun `the history search opens from the app bar and says when nothing matches`() {
        configureKey()
        await {
            container.database.saleDao().insert(
                SaleEntity(
                    id = "s1",
                    createdAt = System.currentTimeMillis(),
                    currency = "AUD",
                    taxMode = "INCLUSIVE",
                    netMinor = 3091,
                    taxMinor = 309,
                    totalMinor = 3400,
                    status = SaleStatus.APPROVED,
                    merchantReference = "261001-072245-W2HT",
                    authCode = "654321",
                    paymentBrand = "visa",
                ),
            )
        }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("history").performClick()
        waitForText("W2HT")
        compose.onNodeWithTag("search").assertDoesNotExist()
        compose.onNodeWithTag("paymentMethod").assertIsDisplayed()

        compose.onNodeWithTag("openSearch").performClick()
        compose.onNodeWithTag("search").assertIsDisplayed().performTextInput("654321")
        compose.onNodeWithText("261001-072245-W2HT").assertIsDisplayed()
        compose.onNodeWithTag("search").performTextInput("9")
        waitForText("No matching transactions")
        compose.onNodeWithTag("showAll").assertIsDisplayed().performClick()
        waitForText("W2HT")
        // The field stays open, empty, for another search; the app-bar icon closes it.
        compose
            .onNodeWithTag("search")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithTag("openSearch").performClick()
        compose.onNodeWithTag("search").assertDoesNotExist()
    }

    private fun saleFitsTheScreen() {
        configureKey()
        env.updateSettings { it.copy(terminal = it.terminal.copy(environment = TerminalEnvironment.TEST)) }
        await { container.terminalStatus.state.first { it.environment == TerminalEnvironment.TEST } }
        compose.setContent { MiniMposApp(container) }
        listOf("newSale", "preAuth", "savedCard", "refund", "history", "reconciliation", "settings").forEach {
            compose.onNodeWithTag(it).assertIsDisplayed()
        }
        compose.onNodeWithTag("terminalSetup").assertDoesNotExist()
        // A test terminal already says TEST in its own status bar, so the app adds no banner.
        compose.onNodeWithTag("modeBanner").assertDoesNotExist()

        compose.onNodeWithTag("newSale").performClick()
        waitForTag("addCustom")
        // The custom item keypad fits without scrolling.
        compose.onNodeWithTag("addCustom").assertIsDisplayed()
        compose.onNodeWithTag("key_00").assertIsDisplayed()
        listOf(1, 2, 5, 0).forEach { compose.onNodeWithTag("key_$it").performClick() }
        compose.onNodeWithTag("addCustom").performClick()
        compose.onNodeWithTag("charge").assertIsDisplayed()
        compose.clickWhenEnabled("charge")

        // Pay stays in reach below the checkout form.
        waitForTag("pay")
        compose
            .onNodeWithTag("pay")
            .assertIsDisplayed()
            .assertTextContains("Pay $12.50")
            .performClick()
        waitForTag("newSaleAfter")
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.onNodeWithTag("resultStatus").assertTextContains("Approved")

        val sale = await { container.history.items().first { it.isNotEmpty() } }.single()
        val record = await { container.sales.get(sale.id)!! }
        assertThat(record.sale.status).isEqualTo(SaleStatus.APPROVED)
        assertThat(record.sale.poiId).isEqualTo("AMS1-000168223606144")
    }

    @Test
    fun `a payment link fits the screen, with emailing and printing but no share sheet on a terminal`() {
        configureKey()
        env.useLinks()
        env.updateSettings {
            it.copy(
                receipt = it.receipt.copy(printerMode = PrinterMode.ON),
                email = it.email.copy(host = "smtp.example.com", fromAddress = "shop@example.com"),
            )
        }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        waitForTag("addCustom")
        listOf(1, 2, 5, 0).forEach { compose.onNodeWithTag("key_$it").performClick() }
        compose.onNodeWithTag("addCustom").performClick()
        compose.clickWhenEnabled("charge")
        // The footer keeps payment and its alternatives reachable without scrolling the form.
        compose.onNodeWithTag("paymentOptions").performClick()
        waitForTag("sendLink")
        compose
            .onNodeWithTag("sendLink")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("linkStatus") and hasText("Awaiting payment"), 15_000)
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.onNodeWithTag("linkQr").assertExists()
        listOf(
            "emailLink",
            "printLink",
            "checkLink",
            "cancelLink",
        ).forEach { tag ->
            // The automatic print's outcome can appear under Print link meanwhile and move the rest down.
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed() }.isSuccess }
        }
        compose.onNodeWithTag("shareLink").assertDoesNotExist()
        compose.onNodeWithTag("emailLink").performScrollTo().performClick()
        waitForTag("dialogInput")
        compose.onNode(hasText("Email link") and !hasTestTag("emailLink")).assertIsDisplayed()
        compose.onNodeWithText("Email receipt").assertDoesNotExist()
    }

    @Test
    fun `a pre-authorisation fits the screen from home to its cancellation`() = preAuthFitsTheScreen()

    @Test
    @Config(qualifiers = "en-rAU-w320dp-h456dp-mdpi")
    fun `a pre-authorisation fits the P630 screen`() = preAuthFitsTheScreen()

    @Test
    @Config(qualifiers = "en-rAU-w360dp-h568dp-xhdpi")
    fun `a pre-authorisation fits the S1F2 screen`() = preAuthFitsTheScreen()

    private fun preAuthFitsTheScreen() {
        configureKey()
        await {
            val rate =
                container.catalog.taxRates
                    .first()
                    .first()
            container.catalog.saveProduct(ProductEntity(name = "Flat white", priceMinor = 450, taxRateId = rate.id))
            container.catalog.saveProduct(
                ProductEntity(name = "Catering deposit", priceMinor = 20_000, taxRateId = rate.id, kind = SaleKind.PRE_AUTHORISATION),
            )
        }
        compose.setContent { MiniMposApp(container) }
        // The sale tile and every other tile fit.
        waitForTag("preAuth")
        listOf("newSale", "preAuth", "savedCard", "refund", "history", "reconciliation", "settings").forEach {
            compose.onNodeWithTag(it).assertIsDisplayed()
        }

        compose.onNodeWithTag("preAuth").performClick()
        waitForText("Catering deposit")
        // Tapping the product goes straight to checkout.
        compose.onNodeWithText("Catering deposit").performClick()
        waitForTag("pay")
        compose
            .onNodeWithTag("pay")
            .assertIsDisplayed()
            .assertTextContains("Pre-authorize $200.00")
            .performClick()
        waitForTag("newSaleAfter")
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.onNodeWithTag("resultStatus").assertTextContains("Pre-authorized")

        val preAuth = await { container.history.items().first { it.isNotEmpty() } }.single()
        compose.onNodeWithTag("home").performClick()
        waitForTag("history")
        compose.onNodeWithTag("history").performClick()
        waitForText("Pre-authorized")
        compose.onNodeWithText("Pre-authorized", useUnmergedTree = true).performClick()
        waitForTag("cancelPreAuth")
        compose.onNodeWithTag("cancelPreAuth").assertIsDisplayed()
        assertThat(await { container.sales.get(preAuth.id)!! }.sale.kind).isEqualTo(SaleKind.PRE_AUTHORISATION)
    }

    @Test
    fun `a tip on the receipt fits the screen, and is captured`() = tipFitsTheScreen()

    @Test
    @Config(qualifiers = "en-rAU-w320dp-h456dp-mdpi")
    fun `a tip on the receipt fits the P630 screen`() = tipFitsTheScreen()

    private fun tipFitsTheScreen() {
        // The simulator stands in for the Checkout API that captures the tip. The AMS1 has no printer of its own;
        // tipping on the receipt needs one.
        env.useSimulator {
            it.copy(
                receipt = it.receipt.copy(printerMode = PrinterMode.ON, autoPrint = false),
                payment = it.payment.copy(receiptTipping = ReceiptTipping.DEFAULT_OFF),
            )
        }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("newSale").performClick()
        waitForTag("addCustom")
        listOf(4, 0, 0, 0).forEach { compose.onNodeWithTag("key_$it").performClick() }
        compose.onNodeWithTag("addCustom").performClick()
        compose.clickWhenEnabled("charge")
        waitForTag("pay")
        compose.onNodeWithTag("tipOnReceipt").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("tipOnReceipt") and isOn(), 15_000)
        compose.onNodeWithTag("pay").assertIsDisplayed()
        compose.clickWhenEnabled("pay")
        compose.waitUntilAtLeastOneExists(hasTestTag("resultStatus") and hasText("Awaiting tip"), 15_000)
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()

        compose.onNodeWithTag("enterTip").performScrollTo().performClick()
        waitForTag("addTip")
        // The keypad and both actions fit without scrolling.
        listOf("addTip", "noTip", "key_00", "tipInput_TOTAL").forEach { compose.onNodeWithTag(it).assertIsDisplayed() }
        listOf(6, 0, 0).forEach { compose.onNodeWithTag("key_$it").performClick() }
        compose.onNodeWithTag("addTip").performClick()
        compose.onNodeWithText("$46.00 is captured now", substring = true).assertExists()
        compose.onNodeWithTag("confirm").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("resultStatus") and hasText("Capture requested"), 15_000)
        compose.onNodeWithTag("newSaleAfter").assertIsDisplayed()
        val sale = await { container.history.items().first { it.isNotEmpty() } }.single()
        assertThat(await { container.sales.get(sale.id)!! }.sale.captureStatus).isEqualTo(CaptureStatus.REQUESTED)
    }

    @Test
    fun `the Checkout API is set up under Terminal settings, and says what is still missing`() {
        env.updateSettings { it.copy(terminal = it.terminal.copy(keyIdentifier = "mini-key")) }
        await { container.secrets.set(Secret.TERMINAL_PASSPHRASE, "correct horse battery staple") }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("section_terminal")
        compose.onNodeWithTag("section_terminal").performClick()
        waitForTag("step_1")
        compose.onNodeWithTag("step_1").assertTextContains("Adyen API")
        compose.onNodeWithTag("step_2").assertExists()
        compose.onNodeWithTag("merchantAccount").performScrollTo().performTextInput("HarbourCoffeeCOM")
        compose.awaitCondition(
            "Saving the merchant account",
        ) { container.settingsState.value.terminal.merchantAccount == "HarbourCoffeeCOM" }
        compose.onNodeWithTag("apiKey").performScrollTo().performTextInput("AQE-secret")
        compose
            .onNodeWithTag("discoverSetup")
            .performScrollTo()
            .assertTextContains("Save and find setup")
            .performClick()
        // The device certificate supplies TEST before credential validation, without a shared-key probe. Finding the
        // terminal's setup tests the key first, without a popup of its own.
        compose.waitUntilAtLeastOneExists(hasText(env.context.getString(R.string.settings_discovery_manual)), 15_000)
        assertThat(await { container.secrets.get(Secret.ADYEN_API_KEY) }).isEqualTo("AQE-secret")
        // The live URL prefix is only asked for once the terminal is known to be LIVE.
        compose.onNodeWithTag("livePrefix").assertDoesNotExist()
        env.updateSettings { it.copy(terminal = it.terminal.copy(environment = TerminalEnvironment.LIVE)) }
        waitForTag("livePrefix")
        // Removing the saved key asks first.
        compose.onNodeWithTag("forgetApiKey").performScrollTo().performClick()
        compose.onNodeWithText("Remove the saved API key?").assertIsDisplayed()
        compose.onNodeWithTag("confirm").performClick()
        compose.awaitCondition("Removing the API key") { await { container.secrets.get(Secret.ADYEN_API_KEY) } == null }
    }

    @Test
    fun `the PIN pad fits the screen`() = pinPadFitsTheScreen()

    @Test
    @Config(qualifiers = "en-rAU-w320dp-h456dp-mdpi")
    fun `the PIN pad fits the P630 screen`() = pinPadFitsTheScreen()

    @Test
    @Config(qualifiers = "en-rAU-w360dp-h568dp-xhdpi")
    fun `the PIN pad fits the S1F2 screen`() = pinPadFitsTheScreen()

    private fun pinPadFitsTheScreen() {
        configureKey()
        await { container.pinManager.setPin("1357") }
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("pin_OK")
        listOf("pin_1", "pin_0", "pin_<", "pin_OK", "pinMessage").forEach { compose.onNodeWithTag(it).assertIsDisplayed() }
        listOf(1, 3, 5, 7).forEach { compose.onNodeWithTag("pin_$it").performClick() }
        compose.onNodeWithTag("pin_OK").performClick()
        waitForTag("section_terminal")
        compose.onNodeWithTag("section_terminal").assertTextContains("Checking", substring = true)
    }
}
