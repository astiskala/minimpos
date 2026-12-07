package app.minimpos.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.minimpos.app.FakeDevice
import app.minimpos.app.FakeManagement
import app.minimpos.app.FakePaymentsApp
import app.minimpos.app.FakeTerminal
import app.minimpos.app.R
import app.minimpos.app.TestEnvironment
import app.minimpos.app.await
import app.minimpos.app.awaitCondition
import app.minimpos.app.data.security.RecoveryJournal
import app.minimpos.app.data.security.Secret
import app.minimpos.app.data.security.TransferSeal
import app.minimpos.app.feature.home.HomeScreen
import app.minimpos.app.feature.settings.SettingsSectionScreen
import app.minimpos.app.feature.settings.SettingsSections
import app.minimpos.app.feature.transfer.ImportUiState
import app.minimpos.app.feature.transfer.TransferImportScreen
import app.minimpos.app.feature.transfer.TransferImportViewModel
import app.minimpos.app.terminal.SetupQuestion
import app.minimpos.app.ui.components.LocalAppContainer
import app.minimpos.app.ui.components.SetupGateHost
import app.minimpos.app.ui.navigation.Navigator
import app.minimpos.app.ui.navigation.Route
import app.minimpos.app.ui.theme.MiniMposTheme
import app.minimpos.core.codec.QrChunks
import app.minimpos.core.codec.SealedSecrets
import app.minimpos.core.codec.Transfer
import app.minimpos.core.codec.TransferCodec
import app.minimpos.terminal.paymentsapp.ManagementResult
import app.minimpos.terminal.transport.AdyenRole
import app.minimpos.terminal.transport.CredentialLookup
import app.minimpos.terminal.transport.CredentialRoles
import app.minimpos.terminal.transport.DiscoveredKey
import app.minimpos.terminal.transport.Fault
import app.minimpos.terminal.transport.MalformedPart
import app.minimpos.terminal.transport.SharedKeyLookup
import app.minimpos.terminal.transport.SharedKeyUpdate
import app.minimpos.terminal.transport.TerminalDetails
import app.minimpos.terminal.transport.TerminalDetailsApi
import app.minimpos.terminal.transport.TerminalEnvironment
import app.minimpos.terminal.transport.TerminalListing
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import app.minimpos.app.createRecordingComposeRule as createComposeRule

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rAU-w320dp-h460dp-hdpi")
class AutomaticSetupUiTest {
    private var lookupAvailable = true
    private var sharedKeyAvailable = true
    private var sharedKeyFailure: Fault? = null
    private var emptyListing = false
    private val device = FakeDevice()
    private val navigator = Navigator(NavBackStack<NavKey>(Route.Home, Route.TransferImport))
    private val paymentsApp = FakePaymentsApp()
    private val management = FakeManagement()
    private val searches = mutableListOf<TerminalEnvironment>()
    private var keyLookups = 0
    private val terminal = FakeTerminal()
    private var generatedKey: DiscoveredKey? = null
    private var activateKey = true
    private var creations = 0
    private var verificationRelease: CompletableDeferred<Unit>? = null
    private val details: TerminalDetailsApi =
        object : TerminalDetailsApi {
            override suspend fun credential(environment: TerminalEnvironment): CredentialLookup {
                verificationRelease?.await()
                return CredentialLookup.Allowed(CredentialRoles(AdyenRole.required(), emptyList()))
            }

            override suspend fun terminals(
                environment: TerminalEnvironment,
                id: String?,
            ): TerminalListing {
                searches += environment
                return if (lookupAvailable) {
                    TerminalListing.Listed(
                        if (emptyListing) emptyList() else listOf(TerminalDetails(POI_ID, "Merchant", "192.168.1.42")),
                        environment,
                    )
                } else {
                    TerminalListing.Failed(Fault.AdyenUnavailable(503))
                }
            }

            override suspend fun sharedKey(
                id: String,
                environment: TerminalEnvironment,
            ): SharedKeyLookup {
                keyLookups++
                return sharedKeyFailure?.let(SharedKeyLookup::Failed) ?: generatedKey?.let(SharedKeyLookup::Found)
                    ?: if (sharedKeyAvailable) {
                        SharedKeyLookup.Found(
                            DiscoveredKey("store-key", 2, "correct horse battery staple"),
                        )
                    } else {
                        SharedKeyLookup.Missing
                    }
            }

            override suspend fun createSharedKey(
                id: String,
                environment: TerminalEnvironment,
                key: DiscoveredKey,
            ): SharedKeyUpdate {
                creations++
                generatedKey = key
                if (activateKey) terminal.passphrase = key.passphrase
                return SharedKeyUpdate.Ready(key)
            }
        }

    @get:Rule(order = 0)
    val env = TestEnvironment(device, terminal = terminal, paymentsApp = paymentsApp, management = management, terminalDetails = details)

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private fun waitForTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 15_000)

    /** Opens Terminal settings after an import and waits for the field tagged [tag]. */
    private fun openTerminal(tag: String) {
        compose.runOnIdle { navigator.push(Route.SettingsSection(SettingsSections.TERMINAL)) }
        waitForTag(tag)
    }

    private fun importAutomatic(
        destination: String = "network",
        environment: TerminalEnvironment = TerminalEnvironment.TEST,
        automatic: Boolean = true,
        manualDetails: String = "",
        secrets: String = """{"ADYEN_API_KEY":"imported-key"}""",
        succeeds: Boolean = true,
        register: Boolean = false,
        awaitKey: Boolean = false,
        awaitSetUpAgain: Boolean = false,
    ): TransferImportViewModel {
        val container = env.container
        container.start()
        val seal = TransferSeal(iterations = 1_000)
        val code = seal.newCode()
        val account = if (destination == "tapToPay") """"merchantAccount":"Merchant",""" else ""
        val connection =
            """{"destination":"$destination","environment":"$environment","automatic":$automatic,""" +
                """"importReceiptName":false,"importReceiptAddress":false,"importReceiptPhone":false,""" +
                """$account$manualDetails"liveUrlPrefix":"1797a841fbb37ca7-AdyenDemo"}"""
        val public = Transfer(connection = connection)
        val encrypted = seal.seal(secrets.toByteArray(), code, TransferCodec.authenticationData(public))
        val transfer = public.copy(sealedSecrets = SealedSecrets(encrypted))
        val vm = TransferImportViewModel("AUD", container.setupImport)
        compose.awaitCondition("Opening scanner") { vm.state.value is ImportUiState.Scanning }
        QrChunks.split(TransferCodec.encode(transfer), "AUTO").forEach { vm.onCode(it.encode()) }
        compose.setContent {
            MiniMposTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    SetupGateHost(onSetUp = {}) {
                        when (val route = navigator.current) {
                            is Route.SettingsSection -> SettingsSectionScreen(route.section, navigator)
                            Route.Home -> HomeScreen(navigator)
                            else -> TransferImportScreen(navigator, vm = vm)
                        }
                    }
                }
            }
        }
        waitForTag("import")
        compose.onNodeWithTag("transferCodeInput").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("import").performClick()
        if (verificationRelease != null) {
            compose.awaitCondition("Candidate verification is running") { vm.state.value == ImportUiState.Importing }
        } else if (awaitKey) {
            compose.awaitCondition("Explicit key creation is offered") {
                (vm.state.value as? ImportUiState.Ready)?.question is SetupQuestion.KeyConfirmation
            }
            waitForTag("confirmSharedKey")
        } else if (awaitSetUpAgain) {
            compose.awaitCondition("Setting up Tap to Pay again is offered") {
                (vm.state.value as? ImportUiState.Ready)?.setUpAgain == true
            }
            waitForTag("reboardTapToPay")
            compose.onNodeWithTag("import").assertDoesNotExist()
        } else if (!succeeds) {
            compose.awaitCondition("Rejected candidate remains editable") { (vm.state.value as? ImportUiState.Ready)?.outcome != null }
        } else {
            finishImport(register)
        }
        return vm
    }

    private fun finishImport(register: Boolean) {
        waitForTag("importDone")
        if (register) compose.onNodeWithText(env.context.getString(R.string.transfer_tap_checked)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("importFinished").performClick()
        compose.awaitCondition("Verified setup returns Home") { navigator.current == Route.Home }
        waitForTag("newSale")
        compose.onNodeWithTag("importFinished").assertDoesNotExist()
    }

    @Test
    fun `verification spinner and message have breathing room on AMS1`() = verificationSpacing()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese verification message has breathing room on AMS1`() = verificationSpacing()

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese verification message has breathing room on AMS1`() = verificationSpacing()

    private fun verificationSpacing() {
        verificationRelease = CompletableDeferred()
        importAutomatic()
        val message = compose.onNodeWithText(env.context.getString(R.string.transfer_verifying)).assertIsDisplayed().fetchSemanticsNode()
        val spinner = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).fetchSemanticsNode()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val sidePadding = with(compose.density) { 24.dp.toPx() }
        val gap = with(compose.density) { 16.dp.toPx() }
        try {
            assertThat(message.boundsInRoot.top - spinner.boundsInRoot.bottom).isAtLeast(gap)
            assertThat(message.boundsInRoot.left - root.left).isAtLeast(sidePadding)
            assertThat(root.right - message.boundsInRoot.right).isAtLeast(sidePadding)
        } finally {
            checkNotNull(verificationRelease).complete(Unit)
        }
        finishImport(register = false)
    }

    @Test
    fun `Automatic import verifies before saving and keeps all obtained sections visible`() {
        importAutomatic()
        openTerminal("host")
        compose.onNodeWithTag("host").performScrollTo().assertTextContains("192.168.1.42", substring = true)
        compose.onNodeWithTag("merchantAccount").performScrollTo().assertTextContains("Merchant", substring = true)
        compose.onNodeWithTag("keyIdentifier").performScrollTo().assertTextContains("store-key", substring = true)
        compose.onNodeWithTag("testConnection").assertExists()
        compose.onNodeWithTag("apiKey").assertExists()
        assertThat(await { env.container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isEqualTo("correct horse battery staple")
        assertThat(searches).isNotEmpty()
    }

    @Test
    fun `Automatic LIVE cloud setup keeps prefix and terminal visible without retesting API`() {
        importAutomatic("cloud", TerminalEnvironment.LIVE)
        openTerminal("livePrefix")
        compose.onNodeWithTag("livePrefix").performScrollTo().assertTextContains("1797a841fbb37ca7-AdyenDemo", substring = true)
        compose.onNodeWithTag("poiId").performScrollTo().assertTextContains(POI_ID, substring = true)
        assertThat(env.container.settingsState.value.terminal.environment).isEqualTo(TerminalEnvironment.LIVE)
        assertThat(searches).doesNotContain(TerminalEnvironment.TEST)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `unavailable lookup rejects import without saving credentials or offering manual bypass`() {
        lookupAvailable = false
        importAutomatic(succeeds = false)
        compose
            .onNodeWithText(
                env.context.getString(R.string.fault_adyen_unavailable),
                substring = true,
            ).performScrollTo()
            .assertIsDisplayed()
        assertThat(await { env.container.secrets.get(Secret.ADYEN_API_KEY) }).isNull()
        assertThat(env.container.settingsState.value.terminal.merchantAccount).isEmpty()
    }

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `empty terminal list reports account access rather than offering an empty selector`() {
        emptyListing = true
        importAutomatic(succeeds = false)
        compose.onNodeWithText(env.context.getString(R.string.setup_terminal_access)).performScrollTo().assertIsDisplayed()
        assertThat(await { env.container.secrets.get(Secret.ADYEN_API_KEY) }).isNull()
    }

    @Test
    fun `unreadable terminal settings explain why key creation is blocked`() =
        sharedKeyError(Fault.Malformed(MalformedPart.SETTINGS), R.string.setup_terminal_settings_unreadable)

    @Test
    fun `invalid key version explains why import cannot replace the key`() =
        sharedKeyError(Fault.Malformed(MalformedPart.KEY_VERSION), R.string.setup_shared_key_invalid)

    @Test
    fun `incomplete shared key is not presented as missing or a network failure`() =
        sharedKeyError(Fault.Malformed(MalformedPart.KEY), R.string.setup_shared_key_incomplete)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese incomplete key error is readable on AMS1`() =
        sharedKeyError(Fault.Malformed(MalformedPart.KEY), R.string.setup_shared_key_incomplete)

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese incomplete key error is readable on AMS1`() =
        sharedKeyError(Fault.Malformed(MalformedPart.KEY), R.string.setup_shared_key_incomplete)

    private fun sharedKeyError(
        reason: Fault,
        message: Int,
    ) {
        sharedKeyFailure = reason
        val before = await { env.container.settings.current() }
        importAutomatic(succeeds = false)
        compose.onNodeWithText(env.context.getString(message)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(env.context.getString(R.string.fault_adyen_unavailable), substring = true).assertDoesNotExist()
        compose.onNodeWithTag("confirmSharedKey").assertDoesNotExist()
        assertThat(await { env.container.settings.current() }).isEqualTo(before)
        assertThat(await { env.container.secrets.get(Secret.ADYEN_API_KEY) }).isNull()
        assertThat(await { env.container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isNull()
        assertThat(creations).isEqualTo(0)
    }

    @Test
    fun `missing automatic key requires visible terminal confirmation and cancellation writes nothing`() = cancelMissingKey()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese missing key confirmation fits AMS1 and cancellation writes nothing`() = cancelMissingKey()

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese missing key confirmation fits AMS1 and cancellation writes nothing`() = cancelMissingKey()

    private fun cancelMissingKey() {
        sharedKeyAvailable = false
        val vm = importAutomatic(awaitKey = true)
        compose
            .onNodeWithTag(
                "sharedKeyConfirmation",
            ).assertTextContains(POI_ID, substring = true)
            .assertTextContains("TEST", substring = true)
        compose.onNodeWithTag("confirmSharedKey").assertIsDisplayed()
        assertThat(creations).isEqualTo(0)
        assertThat(
            await {
                env.container.secrets
                    .hasJournal(RecoveryJournal.KEY_CREATION)
                    .first()
            },
        ).isFalse()
        compose.onNodeWithText(env.context.getString(R.string.action_cancel)).performClick()
        compose.awaitCondition("Confirmation dismissed") { (vm.state.value as? ImportUiState.Ready)?.question == null }
        assertThat(await { env.container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isNull()
        assertThat(env.container.settingsState.value.terminal.host).isEmpty()
        assertThat(creations).isEqualTo(0)
    }

    @Test
    fun `created key remains recoverable until terminal activation and Check again completes import`() = pendingKeyCompletes()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese key update action fits AMS1 and completes setup`() = pendingKeyCompletes()

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese key update action fits AMS1 and completes setup`() = pendingKeyCompletes()

    private fun pendingKeyCompletes() {
        sharedKeyAvailable = false
        activateKey = false
        val vm = importAutomatic(awaitKey = true)
        compose.onNodeWithTag("confirmSharedKey").assertIsDisplayed().performClick()
        compose.awaitCondition("Created key awaits terminal activation") { (vm.state.value as? ImportUiState.Ready)?.keyPending == true }
        compose
            .onNodeWithTag(
                "import",
            ).assertIsDisplayed()
            .assertTextContains(env.context.getString(R.string.settings_shared_key_check_again))
        compose.onNodeWithTag("keyUpdateCallout").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(env.context.getString(R.string.setup_key_update_title)).assertIsDisplayed()
        compose.onNodeWithText(env.context.getString(R.string.setup_key_connection_pending)).assertIsDisplayed()
        compose.onNodeWithText(env.context.getString(R.string.transfer_key_not_imported)).performScrollTo().assertIsDisplayed()
        assertThat(creations).isEqualTo(1)
        assertThat(await { env.container.secrets.get(Secret.ADYEN_API_KEY) }).isNull()
        assertThat(
            await {
                env.container.secrets
                    .hasJournal(RecoveryJournal.KEY_CREATION)
                    .first()
            },
        ).isTrue()
        terminal.passphrase = checkNotNull(generatedKey).passphrase
        compose.onNodeWithTag("import").performClick()
        waitForTag("importFinished")
        compose.onNodeWithTag("importFinished").performClick()
        compose.awaitCondition("Updated terminal completes setup and returns Home") { navigator.current == Route.Home }
        assertThat(creations).isEqualTo(1)
        assertThat(
            await {
                env.container.secrets
                    .hasJournal(RecoveryJournal.KEY_CREATION)
                    .first()
            },
        ).isFalse()
        assertThat(await { env.container.secrets.get(Secret.TERMINAL_PASSPHRASE) }).isEqualTo(checkNotNull(generatedKey).passphrase)
    }

    @Test
    fun `complete Tap to Pay QR visibly requires explicit registration before committing`() {
        device.paymentsApps = setOf(TerminalEnvironment.TEST)
        importAutomatic(
            "tapToPay",
            manualDetails = """"keyIdentifier":"manual-key","keyVersion":3,""",
            secrets = """{"ADYEN_API_KEY":"imported-key","TERMINAL_PASSPHRASE":"manual secret"}""",
            register = true,
        )
        openTerminal("keyIdentifier")
        compose.onNodeWithTag("keyIdentifier").performScrollTo().assertTextContains("manual-key", substring = true)
        compose.onNodeWithTag("paymentsAppKey").assertDoesNotExist()
        assertThat(searches).isEmpty()
        assertThat(paymentsApp.opened).isNotEmpty()
    }

    @Test
    fun `Payments app boarded for another account is set up again from the import`() = setUpAgain()

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h460dp-hdpi")
    fun `Chinese set up again fits AMS1 and completes the import`() = setUpAgain()

    @Test
    @Config(qualifiers = "ja-w320dp-h460dp-hdpi")
    fun `Japanese set up again fits AMS1 and completes the import`() = setUpAgain()

    private fun setUpAgain() {
        device.paymentsApps = setOf(TerminalEnvironment.TEST)
        paymentsApp.boarded = true
        management.registrationResult = ManagementResult.NotBoarded
        importAutomatic(
            "tapToPay",
            manualDetails = """"keyIdentifier":"manual-key","keyVersion":3,""",
            secrets = """{"ADYEN_API_KEY":"imported-key","TERMINAL_PASSPHRASE":"manual secret"}""",
            awaitSetUpAgain = true,
        )
        compose.onNodeWithText(env.context.getString(R.string.transfer_board_again)).performScrollTo().assertIsDisplayed()
        assertThat(paymentsApp.opened.none { "reboard=true" in it }).isTrue()
        management.registrationResult = ManagementResult.Done()
        compose.onNodeWithTag("reboardTapToPay").assertIsDisplayed().performClick()
        finishImport(register = true)
        assertThat(paymentsApp.opened.any { "reboard=true" in it }).isTrue()
    }

    @Test
    fun `incomplete Tap to Pay QR does not open registration or save partial setup`() {
        device.paymentsApps = setOf(TerminalEnvironment.TEST)
        importAutomatic("tapToPay", automatic = false, succeeds = false)
        assertThat(paymentsApp.opened).isEmpty()
        assertThat(await { env.container.secrets.get(Secret.ADYEN_API_KEY) }).isNull()
        compose.onNodeWithText(env.context.getString(R.string.transfer_missing_fields)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `Manual helper imports tested complete fields expanded without retrieving a shared key`() {
        importAutomatic(
            automatic = false,
            manualDetails = """"merchantAccount":"Merchant","host":"192.168.1.42","poiId":"$POI_ID","keyIdentifier":"manual-key",""",
            secrets = """{"ADYEN_API_KEY":"imported-key","TERMINAL_PASSPHRASE":"correct horse battery staple"}""",
        )
        openTerminal("host")
        compose.onNodeWithTag("host").performScrollTo().assertTextContains("192.168.1.42", substring = true)
        compose.onNodeWithTag("passphrase").assertExists()
        assertThat(keyLookups).isEqualTo(0)
    }

    private companion object {
        const val POI_ID = "S1F2-000158213605014"
    }
}
