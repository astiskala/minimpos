package app.minimpos.app.ui

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.minimpos.app.GST_RATES
import app.minimpos.app.MiniMposApp
import app.minimpos.app.R
import app.minimpos.app.TestEnvironment
import app.minimpos.app.await
import app.minimpos.app.awaitCondition
import app.minimpos.app.data.db.ProductEntity
import app.minimpos.app.data.security.Secret
import app.minimpos.app.data.security.TransferSeal
import app.minimpos.app.data.settings.AppSettings
import app.minimpos.app.data.transfer.TransferredSettings
import app.minimpos.app.feature.settings.SettingsSections
import app.minimpos.app.feature.transfer.ImportUiState
import app.minimpos.app.feature.transfer.TransferCodeGroups
import app.minimpos.app.feature.transfer.TransferCodeInput
import app.minimpos.app.feature.transfer.TransferImportScreen
import app.minimpos.app.feature.transfer.TransferImportViewModel
import app.minimpos.app.ui.components.LocalAppContainer
import app.minimpos.app.ui.navigation.Navigator
import app.minimpos.app.ui.navigation.Route
import app.minimpos.app.ui.theme.MiniMposTheme
import app.minimpos.core.codec.QrChunks
import app.minimpos.core.codec.SealedSecrets
import app.minimpos.core.codec.Transfer
import app.minimpos.core.codec.TransferCodec
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import app.minimpos.app.createRecordingComposeRule as createComposeRule

/** Sharing a terminal's setup on the AMS1's small screen, and importing it on another. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rAU-w320dp-h460dp-hdpi")
class TransferScreensTest {
    @get:Rule(order = 0)
    val env = TestEnvironment()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private val container = env.container
    private val fixtureCode = "KMPQ-HZRD-WRXM"

    private fun protect(
        transfer: Transfer,
        values: String = "{}",
        code: String = fixtureCode,
    ): Transfer =
        transfer.copy(
            sealedSecrets =
                SealedSecrets(
                    TransferSeal(iterations = 1_000).seal(values.toByteArray(), code, TransferCodec.authenticationData(transfer)),
                ),
        )

    @Before
    fun setUp() {
        env.useSimulator {
            it.copy(
                payment = it.payment.copy(currencyCode = "AUD"),
                receipt = it.receipt.copy(businessName = "Corner Cafe"),
            )
        }
        await {
            container.catalog.seedDefaults(GST_RATES)
            val rate =
                container.catalog.taxRates
                    .first()
                    .first()
            container.catalog.saveProduct(ProductEntity(name = "Latte", priceMinor = 450, taxRateId = rate.id))
        }
    }

    private fun waitForTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 15_000)

    @Test
    fun `import guidance keeps manual entry available without changing settings`() {
        val vm = TransferImportViewModel("AUD", container.setupImport)
        val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.TransferImport))
        val settings = container.settingsState.value
        compose.setContent {
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("setupCodesIntro")
        compose.onNodeWithText("From a computer").assertIsDisplayed()
        compose.onNodeWithText("From another device").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("startSetupScan").assertIsDisplayed()
        compose.onNodeWithTag("manualSetup").assertIsDisplayed().performClick()
        assertThat(navigator.current).isEqualTo(Route.SettingsSection(SettingsSections.TERMINAL))
        assertThat(container.settingsState.value).isEqualTo(settings)
    }

    @Test
    fun `scanner opens only after choosing codes and Back returns to guidance`() {
        val vm = TransferImportViewModel("AUD", container.setupImport)
        val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.TransferImport))
        lateinit var back: OnBackPressedDispatcher
        compose.setContent {
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("startSetupScan")
        compose.onNodeWithTag("startSetupScan").performClick()
        compose.onNodeWithTag("setupCodesIntro").assertDoesNotExist()
        compose.onNodeWithText(env.context.getString(R.string.transfer_import_hint)).assertIsDisplayed()
        compose.runOnUiThread { back.onBackPressed() }
        compose.onNodeWithTag("setupCodesIntro").assertExists()
        compose.onNodeWithTag("startSetupScan").performClick()
        compose.onNodeWithTag("back").performClick()
        compose.onNodeWithTag("setupCodesIntro").assertExists()
        assertThat(navigator.current).isEqualTo(Route.TransferImport)
    }

    @Test
    fun `settings share the catalogue, settings and secrets, with a transfer code`() {
        compose.setContent { MiniMposApp(container) }
        compose.onNodeWithTag("settings").performClick()
        waitForTag("section_about")
        compose.onNodeWithTag("section_data").performScrollTo().performClick()
        waitForTag("shareToTerminal")
        compose.onNodeWithTag("shareToTerminal").performScrollTo().performClick()
        waitForTag("showCodes")
        compose.onNodeWithTag("shareCatalogue").assertIsOn()
        compose.onNodeWithTag("shareSettings").assertIsOn()
        // Nothing secret is set yet.
        compose
            .onNodeWithTag("shareSecrets")
            .performScrollTo()
            .assertIsOff()
            .assertIsNotEnabled()
        compose.onNodeWithText("None set on this device").assertExists()
        compose.onNodeWithTag("shareCatalogue").performClick()
        compose.onNodeWithTag("shareSettings").performClick()
        compose.onNodeWithTag("showCodes").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("back").performClick()
        waitForTag("shareToTerminal")

        await { container.secrets.set(Secret.SMTP_PASSWORD, "pw") }
        compose.onNodeWithTag("shareToTerminal").performScrollTo().performClick()
        waitForTag("showCodes")
        compose.waitUntilAtLeastOneExists(hasTestTag("shareSecrets") and isOn(), 15_000)
        compose.onNodeWithTag("showCodes").performClick()
        waitForTag("exportQr")
        compose.onNodeWithTag("transferCode").assertTextContains("-", substring = true)
        compose.onNodeWithTag("exportQr").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("SMTP password").performScrollTo().assertIsDisplayed()
        // Back returns to the choice, and the next codes get a new transfer code.
        compose.onNodeWithTag("back").performClick()
        waitForTag("showCodes")
        compose.onNodeWithTag("back").performClick()
        waitForTag("shareToTerminal")
    }

    @Test
    fun `the import shows what was scanned, asks for the transfer code and imports`() {
        // Export/import round trips belong to SetupTransferTest; this UI fixture needs no second database or DataStore.
        val settings = AppSettings().let { it.copy(receipt = it.receipt.copy(businessName = "Harbour Coffee Co.", footer = "Ta!")) }
        val seal = TransferSeal(iterations = 1_000)
        val code = seal.newCode()
        val payload =
            TransferCodec.encode(
                protect(
                    Transfer(settings = TransferredSettings(settings.shared(), null).encode()),
                    """{"TERMINAL_PASSPHRASE":"correct horse"}""",
                    code,
                ),
            )
        val vm = TransferImportViewModel("AUD", container.setupImport)
        compose.awaitCondition(
            "Opening scanner",
        ) { vm.state.value is ImportUiState.Scanning }
        QrChunks.split(payload, "TEST").forEach { vm.onCode(it.encode()) }
        val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.SettingsSection(SettingsSections.DATA), Route.TransferImport))
        compose.setContent {
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("import")
        compose.onNodeWithText("Ready to import").assertIsDisplayed()
        compose.onNodeWithTag("merge").assertDoesNotExist()
        compose.onNodeWithTag("import").assertIsDisplayed()
        compose.onNodeWithTag("transferCodeInput").performScrollTo().performTextInput("AAAA AAAA AAAA")
        // The screen holds the code as typed into the other device; the field only shows it in groups.
        compose.awaitCondition("Taking the code") { (vm.state.value as? ImportUiState.Ready)?.code == "AAAAAAAAAAAA" }
        compose.onNodeWithTag("transferCodeInput").assertTextContains("AAAA-AAAA-AAAA")
        compose.onNodeWithTag("import").performClick()
        compose.waitUntilAtLeastOneExists(hasText("That transfer code is wrong", substring = true), 15_000)
        compose.onNodeWithText("Scan again").assertDoesNotExist()
        compose.onNodeWithTag("transferCodeInput").performTextReplacement(code.lowercase())
        compose.onNodeWithTag("import").performClick()
        waitForTag("importDone")
        val summarySizes =
            listOf("Settings", "Imported", "Passwords and keys", "Shared key passphrase").map { text ->
                val layouts = mutableListOf<TextLayoutResult>()
                compose
                    .onNodeWithText(text)
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertThat((0..<layout.lineCount).any(layout::isLineEllipsized)).isFalse()
                layouts
                    .single()
                    .layoutInput.style.fontSize
            }
        assertThat(summarySizes.distinct()).hasSize(1)
        compose.onNodeWithTag("importFinished").assertIsDisplayed()
        compose.awaitCondition("Applying the settings") { container.settingsState.value.receipt.businessName == "Corner Cafe" }
        assertThat(container.settingsState.value.receipt.footer).isEqualTo("Ta!")
        assertThat(await { container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isEqualTo("correct horse")
        compose.onNodeWithTag("importFinished").performClick()
        assertThat(navigator.current).isEqualTo(Route.SettingsSection(SettingsSections.DATA))
    }

    @Test
    fun `system Back after a first-run import finishes onboarding just like Done`() {
        val payload = TransferCodec.encode(protect(Transfer(settings = TransferredSettings(AppSettings().shared(), null).encode())))
        val vm = TransferImportViewModel("AUD", container.setupImport)
        compose.awaitCondition(
            "Opening scanner",
        ) { vm.state.value is ImportUiState.Scanning }
        QrChunks.split(payload, "INIT").forEach { vm.onCode(it.encode()) }
        compose.awaitCondition("Decoding transfer") { vm.state.value is ImportUiState.Ready }
        vm.setCode(fixtureCode)
        val stack = NavBackStack<NavKey>(Route.Onboarding, Route.TransferImport)
        val navigator = Navigator(stack)
        lateinit var back: OnBackPressedDispatcher
        compose.setContent {
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("import")
        compose.onNodeWithTag("import").performClick()
        waitForTag("importFinished")
        compose.runOnUiThread { back.onBackPressed() }
        assertThat(navigator.current).isEqualTo(Route.Home)
        assertThat(stack).containsExactly(Route.Home)
    }

    @Test
    fun `the setup helper's codes set up the connection and its keys`() {
        val seal = TransferSeal(iterations = 1_000)
        val code = seal.newCode()
        val payload =
            TransferCodec.encode(
                protect(
                    Transfer(connection = """{"merchantAccount":"HarbourCoffeeCOM"}"""),
                    """{"ADYEN_API_KEY":"AQE-key"}""",
                    code,
                ),
            )
        val vm = TransferImportViewModel("AUD", container.setupImport)
        compose.awaitCondition(
            "Opening scanner",
        ) { vm.state.value is ImportUiState.Scanning }
        QrChunks.split(payload, "WEB1").forEach { vm.onCode(it.encode()) }
        val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.TransferImport))
        compose.setContent {
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("import")
        compose.onNodeWithText("Connection").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("From the setup helper", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Automatic lookup resolves", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Included, with a transfer code").assertDoesNotExist()
        compose.onNodeWithText("Dashes are automatic.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Scan again").assertDoesNotExist()
        assertImportSummary()
        compose.onNodeWithTag("transferCodeInput").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("import").performClick()
        waitForTag("importFinished")
        compose.onNodeWithText("HarbourCoffeeCOM").assertExists()
        compose.onNodeWithTag("importFinished").performClick()
        compose.awaitCondition("Verified helper setup returns Home") { navigator.current == Route.Home }
        compose.awaitCondition("Applying the connection") { container.settingsState.value.terminal.merchantAccount == "HarbourCoffeeCOM" }
        // The other settings stay as they were.
        assertThat(container.settingsState.value.receipt.businessName).isEqualTo("Corner Cafe")
        assertThat(await { container.secrets.get(Secret.ADYEN_API_KEY) }).isEqualTo("AQE-key")
    }

    @Test
    fun `LIVE destination is reviewed before import and scanning alone changes nothing`() = reviewLiveDestination()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese QR preview shows details in two columns`() = reviewLiveDestination()

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese QR preview shows details in two columns`() = reviewLiveDestination()

    @Test
    @Config(qualifiers = "zh-rHK-w320dp-h460dp-hdpi")
    fun `Traditional Chinese QR preview shows details in two columns`() = reviewLiveDestination()

    @Test
    fun `on-terminal QR previews TEST without certificate instructions`() =
        reviewLiveDestination(destinationName = "thisTerminal", environmentName = "TEST")

    @Test
    fun `on-terminal QR previews LIVE with its payment warning`() = reviewLiveDestination(destinationName = "thisTerminal")

    @Test
    fun `omitted QR environment stays unchanged without guessing TEST or LIVE`() =
        reviewLiveDestination(destinationName = "thisTerminal", environmentName = null)

    @Test
    fun `the transfer code is normalized where it is typed and shown in groups of four`() {
        val code = TextFieldState()
        compose.setContent {
            BasicTextField(
                code,
                Modifier.testTag("code"),
                inputTransformation = TransferCodeInput,
                outputTransformation = TransferCodeGroups,
            )
        }
        compose.onNodeWithTag("code").performTextInput("abcd efgh-ij")
        compose.runOnIdle { assertThat(code.text.toString()).isEqualTo("ABCDEFGHIJ") }
        compose
            .onNodeWithTag(
                "code",
            ).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("ABCD-EFGH-IJ")))
        // A character typed in the middle is normalized in place, leaving the cursor after it.
        compose.onNodeWithTag("code").performTextInputSelection(TextRange(2))
        compose.onNodeWithTag("code").performTextInput("x")
        compose.runOnIdle {
            assertThat(code.text.toString()).isEqualTo("ABXCDEFGHIJ")
            assertThat(code.selection).isEqualTo(TextRange(3))
        }
    }

    private fun assertImportSummary() {
        compose.onNodeWithTag("transferCodeInput").performScrollTo()
        val summary = compose.onNodeWithTag("transferSummary").fetchSemanticsNode().boundsInRoot
        val input = compose.onNodeWithTag("transferCodeInput").fetchSemanticsNode().boundsInRoot
        assertThat(input.top - summary.bottom).isAtLeast(0f)
        assertThat(input.top - summary.bottom).isLessThan(32f)
        compose
            .onNode(
                hasText(env.context.getString(R.string.transfer_part_secrets)) and
                    hasAnySibling(hasText(env.context.getString(R.string.transfer_included))),
            ).assertExists()
    }

    private fun reviewLiveDestination(
        destinationName: String = "cloud",
        environmentName: String? = "LIVE",
    ) {
        val environmentField = environmentName?.let { ""","environment":"$it"""" }.orEmpty()
        val payload = TransferCodec.encode(protect(Transfer(connection = """{"destination":"$destinationName"$environmentField}""")))
        val vm = TransferImportViewModel("AUD", container.setupImport)
        compose.awaitCondition(
            "Opening scanner",
        ) { vm.state.value is ImportUiState.Scanning }
        QrChunks.split(payload, "LIVE").forEach { vm.onCode(it.encode()) }
        compose.awaitCondition("Decoding transfer") { vm.state.value is ImportUiState.Ready }
        vm.setCode(fixtureCode)
        val before = await { container.settings.current() }
        val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.TransferImport))
        compose.setContent {
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    TransferImportScreen(navigator, vm = vm)
                }
            }
        }
        waitForTag("connectionPreview")
        val label = compose.onNodeWithText(env.context.getString(R.string.settings_mode)).fetchSemanticsNode().boundsInRoot
        val destinationLabel = if (destinationName == "cloud") R.string.settings_mode_cloud else R.string.settings_mode_terminal
        val destination = compose.onNodeWithText(env.context.getString(destinationLabel)).fetchSemanticsNode().boundsInRoot
        assertThat(destination.left).isAtLeast(label.right)
        assertThat(destination.top).isEqualTo(label.top)
        assertThat(label.width).isGreaterThan(0f)
        val environmentLabel =
            compose
                .onNodeWithText(
                    env.context.getString(R.string.settings_environment),
                ).fetchSemanticsNode()
                .boundsInRoot
        val environmentValue =
            when (environmentName) {
                "LIVE" -> R.string.settings_env_live
                "TEST" -> R.string.settings_env_test
                else -> R.string.transfer_unchanged
            }
        val environment = compose.onNodeWithText(env.context.getString(environmentValue)).fetchSemanticsNode().boundsInRoot
        assertThat(environment.left).isAtLeast(environmentLabel.right)
        assertThat(environment.right).isEqualTo(destination.right)
        assertThat(environment.top).isEqualTo(environmentLabel.top)
        compose.onNodeWithTag("importLiveWarning").assertDoesNotExist()
        assertImportSummary()
        compose.onNodeWithTag("import").assertIsDisplayed()
        assertThat(await { container.settings.current() }).isEqualTo(before)
        if (destinationName != "cloud") return
        compose.onNodeWithTag("import").performClick()
        compose.waitUntilAtLeastOneExists(
            hasText(env.context.getString(R.string.transfer_missing_fields)),
            15_000,
        )
        compose.onNodeWithTag("back").performClick()
        assertThat(navigator.current).isEqualTo(Route.Home)
        assertThat(await { container.settings.current() }).isEqualTo(before)
    }
}
