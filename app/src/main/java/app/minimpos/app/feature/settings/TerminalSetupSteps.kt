package app.minimpos.app.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Api
import androidx.compose.material.icons.filled.Contactless
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyOff
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PhonelinkErase
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.minimpos.app.R
import app.minimpos.app.data.db.SetupProblem
import app.minimpos.app.data.security.Secret
import app.minimpos.app.data.settings.TerminalMode
import app.minimpos.app.data.settings.TerminalSettings
import app.minimpos.app.feature.ActionState
import app.minimpos.app.feature.text
import app.minimpos.app.terminal.DestinationRules
import app.minimpos.app.terminal.PaymentsAppDestination
import app.minimpos.app.terminal.SetupMerchantChoice
import app.minimpos.app.terminal.SetupProgress
import app.minimpos.app.terminal.SetupStep
import app.minimpos.app.terminal.SetupStepKind
import app.minimpos.app.terminal.SetupStoreChoice
import app.minimpos.app.terminal.SetupTerminalChoice
import app.minimpos.app.terminal.SetupVisit
import app.minimpos.app.terminal.TerminalSetupPlan
import app.minimpos.app.terminal.TerminalState
import app.minimpos.app.ui.components.AccountMismatchDialog
import app.minimpos.app.ui.components.ActionMessage
import app.minimpos.app.ui.components.CompactTertiaryButton
import app.minimpos.app.ui.components.Description
import app.minimpos.app.ui.components.LabeledValue
import app.minimpos.app.ui.components.PickerDialog
import app.minimpos.app.ui.components.PrimaryButton
import app.minimpos.app.ui.components.SecondaryButton
import app.minimpos.app.ui.components.SharedKeyDialog
import app.minimpos.app.ui.components.StepHeader
import app.minimpos.app.ui.components.currentSetupGate
import app.minimpos.app.ui.components.openUrl
import app.minimpos.app.ui.theme.IconSize
import app.minimpos.app.ui.theme.LocalDimens
import app.minimpos.app.ui.theme.MinTouchTarget
import app.minimpos.app.ui.theme.Spacing
import app.minimpos.terminal.transport.TerminalEnvironment
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Changes the terminal settings with a transform of the stored ones. */
private typealias TerminalUpdate = ((TerminalSettings) -> TerminalSettings) -> Unit

/**
 * What Settings › Terminal asks for wherever payments go but the simulator, as numbered steps in the order they are
 * done. Network, cloud and Tap to Pay destinations first ask for the environment, before API access. On-device terminals read
 * their certificate; Tap to Pay then checks the selected environment's Payments app:
 * - this terminal: Adyen API, shared key, connection;
 * - a terminal on the network: environment, Adyen API, address and POIID, shared key, connection;
 * - a terminal in the cloud: environment, Adyen API, terminal, connection;
 * - Tap to Pay: environment, Payments app, Adyen API, boarding, shared key, connection.
 *
 * API testing unlocks subsequent steps in this visit; a later step stays hidden until then. Revealed steps stay available
 * for editing, so retesting or clearing an earlier field cannot discard an unsaved secret in a later step. A step's
 * number turns into a tick once it is done (every step once the setup is verified), and its actions follow one order:
 * the main action, then removals; outcomes show in a dialog instead, one at a time. Supplied helper details are not
 * tested.
 * The API key typed is kept here only in memory and cleared once stored. Discovery resets field editing state after
 * its saved settings have reached the screen, without resetting fields during ordinary typing.
 */
@Composable
internal fun ColumnScope.TerminalSteps(
    status: TerminalState,
    rules: DestinationRules,
    state: SettingsUiState,
    actions: SettingsActions,
    setup: TerminalSetupActions,
    events: SettingsEvents,
    setupEvents: TerminalSetupEvents,
) {
    var apiKey by remember { mutableStateOf("") }
    LaunchedEffect(actions.apiKeyStored, setup.apiKeyStored) { if (actions.apiKeyStored || setup.apiKeyStored) apiKey = "" }
    val api =
        ApiEntry(
            terminal = state.settings.terminal,
            environment = status.environment,
            keySaved = Secret.ADYEN_API_KEY in state.secrets,
            keyHint = state.secretHints[Secret.ADYEN_API_KEY],
            key = apiKey,
            onKey = { apiKey = it },
            problem = status.apiProblem,
        )
    val update: TerminalUpdate = { transform -> events.onUpdate { it.copy(terminal = transform(it.terminal)) } }
    key(status.mode, status.environment) {
        // Outlives discovery imports (the revision), which refresh the fields but must not forget a passed API test.
        val apiTest = remember { ApiTestMemory() }
        key(setup.revision) {
            DestinationSteps(status, rules, state, actions, setup, events, setupEvents, api, apiTest, update)
        }
    }
}

/**
 * What this visit to the steps remembers about the API test, for one destination and environment: the merchant
 * account and live URL prefix the latest test or discovery started with, and whether a test of them succeeded.
 */
@Stable
private class ApiTestMemory {
    var testedFields by mutableStateOf<Pair<String, String>?>(null)
    var complete by mutableStateOf(false)
}

@Composable
private fun ColumnScope.SharedKeyActions(
    setup: TerminalSetupActions,
    events: TerminalSetupEvents,
) {
    val offer = setup.sharedKeyOffer
    var review by remember(offer) { mutableStateOf(false) }
    offer?.let {
        SettingActions {
            SecondaryButton(
                stringResource(if (it.resume) R.string.settings_resume_shared_key else R.string.settings_create_shared_key),
                { review = true },
                loading = setup.keyResult.running,
                modifier = Modifier.testTag("createSharedKey"),
            )
        }
        if (review) {
            SharedKeyDialog(it, {
                review = false
                events.onSharedKeyConfirm(it)
            }, { review = false })
        }
    }
    if (setup.keyPending) {
        DisposableEffect(Unit) {
            events.onSharedKeyFollow(true)
            onDispose { events.onSharedKeyFollow(false) }
        }
        SettingActions {
            SecondaryButton(
                stringResource(R.string.settings_shared_key_check_again),
                events::onSharedKeyCheck,
                loading = setup.keyResult.running,
                modifier = Modifier.testTag("checkSharedKey"),
            )
        }
    }
}

/** Destination-specific steps after the selected or device-supplied environment is available. */
@Composable
private fun ColumnScope.DestinationSteps(
    status: TerminalState,
    rules: DestinationRules,
    state: SettingsUiState,
    actions: SettingsActions,
    setup: TerminalSetupActions,
    events: SettingsEvents,
    setupEvents: TerminalSetupEvents,
    api: ApiEntry,
    apiTest: ApiTestMemory,
    update: TerminalUpdate,
) {
    // An immediate retest can conflate running and success; new tested fields must still recheck completion.
    LaunchedEffect(actions.api, api.problem, api.key, apiTest.testedFields) {
        if (api.testCompleted(actions.api, apiTest.testedFields)) apiTest.complete = true
    }
    val terminal = state.settings.terminal
    val progress =
        SetupProgress(
            onTerminal = status.onTerminal,
            environmentChosen = status.environment != null,
            paymentsApps = status.paymentsApps,
            terminal = terminal,
            secrets = state.secrets,
            verified = !currentSetupGate().pending,
            visit = rememberSetupVisit(terminal, apiTested = apiTest.complete),
        )
    val plan = TerminalSetupPlan.steps(rules, progress)

    fun step(kind: SetupStepKind) = plan.firstOrNull { it.kind == kind }
    step(SetupStepKind.ENVIRONMENT)?.let { EnvironmentStep(it.number, it.done, status.environment, update) }
    step(SetupStepKind.PAYMENTS_APP)?.let { PaymentsAppStep(it, status.paymentsApps, status.environment) }
    val apiStep = step(SetupStepKind.ADYEN_API) ?: return
    AdyenApiStep(
        number = apiStep.number,
        done = apiStep.done,
        discovers = status.mode != TerminalMode.PAYMENTS_APP,
        api = api,
        actions = actions,
        setup = setup,
        events = events,
        setupEvents = setupEvents,
        update = update,
        onFind = {
            apiTest.testedFields = api.terminal.merchantAccount to api.terminal.liveUrlPrefix
            events.onSaveAndTest(Secret.ADYEN_API_KEY, api.key, SettingsTest.API) { setupEvents.onTerminalsFind("") }
        },
        onTest = {
            apiTest.testedFields = api.terminal.merchantAccount to api.terminal.liveUrlPrefix
            events.onSaveAndTest(Secret.ADYEN_API_KEY, api.key, SettingsTest.API)
        },
    )
    ConnectionSteps(plan, status, state, actions, setup, events, setupEvents, api.key, update)
}

@Composable
private fun ColumnScope.ConnectionSteps(
    plan: List<SetupStep>,
    status: TerminalState,
    state: SettingsUiState,
    actions: SettingsActions,
    setup: TerminalSetupActions,
    events: SettingsEvents,
    setupEvents: TerminalSetupEvents,
    apiKey: String,
    update: TerminalUpdate,
) {
    var passphrase by remember { mutableStateOf("") }
    LaunchedEffect(actions.passphraseStored) { if (actions.passphraseStored) passphrase = "" }
    val terminal = state.settings.terminal

    fun step(kind: SetupStepKind) = plan.firstOrNull { it.kind == kind }
    step(SetupStepKind.NETWORK_TERMINAL)?.let { NetworkTerminalStep(it.number, it.done, terminal, update) }
    step(SetupStepKind.CLOUD_TERMINAL)?.let { cloud ->
        CloudTerminalStep(
            number = cloud.number,
            done = cloud.done,
            poiId = state.settings.terminal.poiIdOverride,
            onPoiId = { id -> update { it.copy(poiIdOverride = id) } },
        )
    }
    step(SetupStepKind.TAP_TO_PAY)?.let { TapToPayEntry(it.number, state, setup, setupEvents, update) }

    fun testConnection() {
        if (!actions.connection.running) {
            if (status.mode == TerminalMode.CLOUD) {
                events.onSaveAndTest(Secret.ADYEN_API_KEY, apiKey, SettingsTest.CLOUD)
            } else {
                events.onSaveAndTest(Secret.TERMINAL_PASSPHRASE, passphrase, SettingsTest.CONNECTION)
            }
        }
    }
    step(SetupStepKind.SHARED_KEY)?.let { key ->
        SharedKeyStep(key.number, key.done, state, events, setupEvents, update, passphrase, { passphrase = it }, ::testConnection)
        if (terminal.mode == TerminalMode.PAYMENTS_APP) {
            SettingActions {
                SecondaryButton(
                    stringResource(R.string.settings_find_shared_key),
                    setupEvents::onSharedKeyCheck,
                    loading = setup.keyResult.running,
                    modifier = Modifier.testTag("findSharedKey"),
                )
            }
        }
    }
    SharedKeyActions(setup, setupEvents)
    step(SetupStepKind.CONNECTION)?.let {
        StepHeader(it.number, stringResource(R.string.settings_test_connection), done = it.done)
        SettingNote(stringResource(R.string.settings_connection_final_hint))
        SettingActions {
            TestButton(
                typed = passphrase.isNotEmpty(),
                save = R.string.settings_save_and_test,
                test = R.string.settings_test_connection,
                running = actions.connection.running,
                onClick = ::testConnection,
                tag = "testConnection",
            )
            actions.secretError?.let { error -> ActionMessage(error.text(), isError = true) }
        }
    }
}

/**
 * What this visit unlocked: [apiTested], and once entered in this visit a network terminal's address and POIID, or this
 * phone's registration; kept until the visit ends even if those details are removed again.
 */
@Composable
private fun rememberSetupVisit(
    terminal: TerminalSettings,
    apiTested: Boolean,
): SetupVisit {
    var terminalEntered by remember { mutableStateOf(false) }
    LaunchedEffect(terminal.host, terminal.poiIdOverride) {
        if (terminal.host.isNotBlank() && terminal.poiIdOverride.isNotBlank()) terminalEntered = true
    }
    var boarded by remember { mutableStateOf(false) }
    LaunchedEffect(terminal.paymentsAppInstallationId) {
        if (terminal.paymentsAppInstallationId.isNotBlank()) boarded = true
    }
    return SetupVisit(apiTested = apiTested, terminalEntered = terminalEntered, boarded = boarded)
}

/** The environment chosen off-terminal; no default silently opts into real payments. */
@Composable
private fun ColumnScope.EnvironmentStep(
    number: Int,
    done: Boolean,
    environment: TerminalEnvironment?,
    update: TerminalUpdate,
) {
    StepHeader(number, stringResource(R.string.settings_environment), done = done)
    SettingNote(stringResource(R.string.settings_environment_hint), Modifier.testTag("environmentHint"))
    Column(Modifier.selectableGroup().testTag("environment")) {
        TerminalEnvironment.entries.forEach { value ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = environment == value,
                        role = Role.RadioButton,
                        onClick = { update { it.selectEnvironment(value) } },
                    ).heightIn(min = MinTouchTarget)
                    .padding(horizontal = LocalDimens.current.rowHorizontalPadding)
                    .testTag("environment_$value"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = environment == value, onClick = null)
                Spacer(Modifier.width(Spacing.Medium))
                Text(stringResource(if (value == TerminalEnvironment.TEST) R.string.settings_env_test else R.string.settings_env_live))
            }
        }
    }
}

/**
 * The Checkout API as Settings › Terminal enters it.
 *
 * @property terminal The stored terminal settings (merchant account, live URL prefix).
 * @property environment Where payments go; the live URL prefix is asked for once it is LIVE.
 * @property keySaved Whether an API key is saved.
 * @property keyHint The saved key's last characters, when it has them; see [SecretField].
 * @property key The API key typed and not saved yet; empty when none is.
 * @property onKey Takes what is typed into the API key field.
 * @property problem What the Checkout API is still missing; null once it is set up.
 */
private class ApiEntry(
    val terminal: TerminalSettings,
    val environment: TerminalEnvironment?,
    val keySaved: Boolean,
    val keyHint: String?,
    val key: String,
    val onKey: (String) -> Unit,
    val problem: SetupProblem?,
)

/** A successful test of the current account fields, with no missing setup or unsaved replacement key. */
private fun ApiEntry.testCompleted(
    result: ActionState,
    testedFields: Pair<String, String>?,
): Boolean {
    val matches = testedFields == (terminal.merchantAccount to terminal.liveUrlPrefix)
    val settled = result.done && key.isBlank()
    return matches && settled
}

/** Setting up Tap to Pay on this phone with an automatically provisioned credential. */
@Composable
private fun ColumnScope.TapToPayEntry(
    number: Int,
    state: SettingsUiState,
    setup: TerminalSetupActions,
    setupEvents: TerminalSetupEvents,
    update: TerminalUpdate,
) {
    val terminal = state.settings.terminal
    TapToPayStep(
        number = number,
        installationId = terminal.paymentsAppInstallationId,
        storeId = terminal.storeId,
        setup = setup,
        onStoreId = { id -> update { it.copy(storeId = id) } },
        onFindStores = setupEvents::onStoresFind,
        onChooseStore = setupEvents::onStoreChoose,
        onSetUp = setupEvents::onTapToPaySetUp,
        onRemove = setupEvents::onTapToPayRemove,
    )
}

/** The IP address and POIID of a terminal on the network; a terminal running the app knows both itself. */
@Composable
private fun ColumnScope.NetworkTerminalStep(
    number: Int,
    done: Boolean,
    terminal: TerminalSettings,
    update: TerminalUpdate,
) {
    StepHeader(number, stringResource(R.string.settings_step_terminal), done = done)
    SettingTextField(
        stringResource(R.string.settings_host),
        terminal.host,
        { value -> update { it.copy(host = value.trim()) } },
        description = stringResource(R.string.settings_host_hint),
        placeholder = stringResource(R.string.settings_host_placeholder),
        keyboardType = KeyboardType.Uri,
        autoCorrect = false,
        imeAction = ImeAction.Next,
        tag = "host",
    )
    SettingTextField(
        label = stringResource(R.string.settings_poiid),
        value = terminal.poiIdOverride,
        onCommit = { value -> update { it.copy(poiIdOverride = value.trim()) } },
        description = stringResource(R.string.settings_poiid_help),
        placeholder = stringResource(R.string.settings_poiid_hint),
        autoCorrect = false,
        imeAction = ImeAction.Next,
        tag = "poiId",
    )
}

/**
 * Shared-key fields and removal. The following connection step saves the in-memory passphrase and verifies setup.
 */
@Composable
private fun ColumnScope.SharedKeyStep(
    number: Int,
    done: Boolean,
    state: SettingsUiState,
    events: SettingsEvents,
    setupEvents: TerminalSetupEvents,
    update: TerminalUpdate,
    passphrase: String,
    onPassphrase: (String) -> Unit,
    onTest: () -> Unit,
) {
    val terminal = state.settings.terminal
    val saved = Secret.TERMINAL_PASSPHRASE in state.secrets
    StepHeader(number, stringResource(R.string.settings_shared_key), done = done)
    if (terminal.mode == TerminalMode.PAYMENTS_APP) {
        SettingNote(stringResource(R.string.settings_payments_app_shared_key_hint))
    }
    SettingNote(stringResource(R.string.settings_shared_key_hint))
    // Next moves on to the passphrase, whose Done key saves and tests.
    SettingTextField(
        stringResource(R.string.settings_key_identifier),
        terminal.keyIdentifier,
        { value -> update { it.copy(keyIdentifier = value.trim()) } },
        autoCorrect = false,
        imeAction = ImeAction.Next,
        tag = "keyIdentifier",
    )
    SecretField(
        label = stringResource(R.string.settings_passphrase),
        isSet = saved,
        value = passphrase,
        onValueChange = onPassphrase,
        onSubmit = onTest,
        tag = "passphrase",
        onDraft = { setupEvents.onSecretDraft(Secret.TERMINAL_PASSPHRASE, it) },
    )
    SettingNumberField(stringResource(R.string.settings_key_version), terminal.keyVersion, TerminalSettings.KEY_VERSIONS, { version ->
        update { it.copy(keyVersion = version) }
    }, tag = "keyVersion")
    SettingActions {
        if (saved) ForgetPassphrase(events)
    }
}

/** Removing a supplied shared-key passphrase, once confirmed. */
@Composable
private fun ForgetPassphrase(events: SettingsEvents) =
    ConfirmedRemoval(
        text = stringResource(R.string.settings_forget_passphrase),
        confirmTitle = stringResource(R.string.settings_forget_passphrase_title),
        confirmMessage = stringResource(R.string.settings_forget_passphrase_message),
        onConfirm = { events.onSecretChange(Secret.TERMINAL_PASSPHRASE, null) },
        icon = Icons.Default.KeyOff,
        modifier = Modifier.testTag("forgetPassphrase"),
    )

/**
 * The merchant account used with the saved Adyen API key and, once payments are known to go to LIVE, the live URL
 * prefix. These fields remain editable when discovery is unavailable.
 */
@Composable
private fun ColumnScope.ApiFields(
    api: ApiEntry,
    update: TerminalUpdate,
) {
    SettingTextField(
        stringResource(R.string.settings_merchant_account),
        api.terminal.merchantAccount,
        { value -> update { it.copy(merchantAccount = value.trim()) } },
        description =
            stringResource(
                if (api.terminal.mode ==
                    TerminalMode.PAYMENTS_APP
                ) {
                    R.string.settings_api_phone_hint
                } else {
                    R.string.settings_api_hint
                },
            ),
        descriptionTag = "merchantAccountHint",
        autoCorrect = false,
        imeAction = ImeAction.Next,
        tag = "merchantAccount",
    )

    // Until the environment is known, the Checkout API cannot be used anyway (SetupProblem.ENVIRONMENT).
    if (api.environment == TerminalEnvironment.LIVE || (api.environment == null && api.terminal.liveUrlPrefix.isNotBlank())) {
        SettingTextField(
            stringResource(R.string.settings_live_prefix),
            api.terminal.liveUrlPrefix,
            { value -> update { it.copy(liveUrlPrefix = value.trim()) } },
            description = stringResource(R.string.settings_live_prefix_hint),
            descriptionTag = "livePrefixHint",
            autoCorrect = false,
            tag = "livePrefix",
        )
    }
}

/**
 * One Adyen API step for every real destination: key and account together, then one action. Where it [discovers]
 * terminals, [onFind] tests API access first and is the only action, since a terminal entered by hand is tested by
 * the final connection test; elsewhere (Tap to Pay) [onTest]. Saved helper fields are never marked tested.
 */
@Composable
private fun ColumnScope.AdyenApiStep(
    number: Int,
    done: Boolean,
    discovers: Boolean,
    api: ApiEntry,
    actions: SettingsActions,
    setup: TerminalSetupActions,
    events: SettingsEvents,
    setupEvents: TerminalSetupEvents,
    update: TerminalUpdate,
    onTest: () -> Unit,
    onFind: () -> Unit,
) {
    fun saveAndTest() {
        if (!actions.api.running) {
            if (discovers) onFind() else onTest()
        }
    }
    StepHeader(number, stringResource(R.string.settings_api), done = done)
    SecretField(
        label = stringResource(R.string.settings_api_key),
        description = stringResource(R.string.settings_adyen_key_hint),
        isSet = api.keySaved,
        value = api.key,
        hint = api.keyHint,
        onValueChange = api.onKey,
        onSubmit = ::saveAndTest,
        tag = "apiKey",
        onDraft = { setupEvents.onSecretDraft(Secret.ADYEN_API_KEY, it) },
        content = { ApiKeyRoles() },
    )
    ApiFields(api, update)
    SettingActions {
        if (!discovers) {
            TestButton(
                typed = api.key.isNotBlank(),
                save = R.string.settings_save_and_test_api,
                test = R.string.settings_test_api,
                running = actions.api.running,
                onClick = ::saveAndTest,
                tag = "testApi",
                icon = Icons.Default.Api,
            )
        }
        actions.secretError?.let { ActionMessage(it.text(), isError = true) }
        if (setup.keyRolesAdded) SettingNote(stringResource(R.string.settings_key_roles_added))
        if (discovers) KeyDiscoveryActions(api, setup, actions.api.running, onFind)
        if (api.keySaved) ForgetApiKey(events)
    }
    setup.connectedTerminals?.let { TerminalChoiceDialog(it, setupEvents::onTerminalChoose) }
    setup.accountMismatch?.let {
        AccountMismatchDialog(it.mismatch, { setupEvents.onAccountReview(true) }, { setupEvents.onAccountReview(false) })
    }
}

/**
 * The common required roles that new primary credentials lack by default; identical for every real destination. It
 * sits inside the API key field, between its description and the input, so it adds no horizontal inset of its own.
 */
@Composable
private fun ApiKeyRoles() {
    Column {
        var expanded by rememberSaveable { mutableStateOf(false) }
        CompactTertiaryButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("apiRoles"),
            contentPadding = PaddingValues(vertical = Spacing.Small),
        ) {
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(IconSize.Inline).testTag("apiRolesArrow"),
            )
            Spacer(Modifier.width(Spacing.Small))
            Text(stringResource(if (expanded) R.string.settings_hide_roles else R.string.settings_show_roles))
        }
        if (expanded) {
            Description(stringResource(R.string.settings_adyen_roles_hint), Modifier.padding(vertical = Spacing.XSmall))
            Description(
                listOf(
                    R.string.settings_adyen_role_cloud,
                    R.string.settings_adyen_role_terminals,
                    R.string.settings_adyen_role_settings,
                    R.string.settings_adyen_role_shared_key,
                    R.string.settings_adyen_role_tokens,
                ).map { "• " + stringResource(it) }.joinToString("\n"),
                Modifier.padding(vertical = Spacing.XSmall).testTag("roleCloud"),
            )
        }
    }
}

/** Optional terminal discovery, with its manual-entry fallback kept beside the API-key action. */
@Composable
private fun ColumnScope.KeyDiscoveryActions(
    api: ApiEntry,
    setup: TerminalSetupActions,
    testingApi: Boolean,
    onSave: () -> Unit,
) {
    TestButton(
        typed = api.key.isNotBlank(),
        save = if (testingApi) R.string.settings_testing_api else R.string.settings_save_and_discover,
        test =
            if (testingApi) {
                R.string.settings_testing_api
            } else if (setup.terminals.running) {
                R.string.settings_finding_setup
            } else {
                R.string.settings_discover
            },
        running = testingApi || setup.terminals.running,
        onClick = onSave,
        tag = "discoverSetup",
        icon = Icons.Default.Search,
    )
    if (setup.terminals.done || setup.terminals.isError || setup.manualDetails) {
        SettingNote(stringResource(R.string.settings_discovery_manual))
    }
}

/** Removing the saved Adyen API key, once confirmed. */
@Composable
private fun ForgetApiKey(events: SettingsEvents) =
    ConfirmedRemoval(
        text = stringResource(R.string.settings_forget_api_key),
        confirmTitle = stringResource(R.string.settings_forget_api_key_title),
        confirmMessage = stringResource(R.string.settings_forget_api_key_message),
        onConfirm = { events.onSecretChange(Secret.ADYEN_API_KEY, null) },
        icon = Icons.Default.KeyOff,
        modifier = Modifier.testTag("forgetApiKey"),
    )

/**
 * A test that first saves what was [typed]: then the primary [save] action, else the secondary [test] one, both
 * tagged [tag] and showing a spinner while [running].
 */
@Composable
private fun TestButton(
    typed: Boolean,
    @StringRes save: Int,
    @StringRes test: Int,
    running: Boolean,
    onClick: () -> Unit,
    tag: String,
    icon: ImageVector = Icons.Default.NetworkCheck,
) {
    val modifier = Modifier.testTag(tag)
    if (typed) {
        PrimaryButton(stringResource(save), onClick, modifier, loading = running, icon = icon)
    } else {
        SecondaryButton(stringResource(test), onClick, modifier, loading = running, icon = icon)
    }
}

/**
 * Terminal POIID, typed or chosen through the API step's discovery. Verification follows in its own step.
 */
@Composable
private fun ColumnScope.CloudTerminalStep(
    number: Int,
    done: Boolean,
    poiId: String,
    onPoiId: (String) -> Unit,
) {
    StepHeader(number, stringResource(R.string.settings_step_terminal), done = done)
    SettingTextField(
        label = stringResource(R.string.settings_poiid),
        value = poiId,
        onCommit = { onPoiId(it.trim()) },
        description = stringResource(R.string.settings_cloud_poiid_help),
        placeholder = stringResource(R.string.settings_poiid_hint),
        autoCorrect = false,
        imeAction = ImeAction.Done,
        tag = "poiId",
    )
}

/**
 * The terminals connected in the cloud, to choose one; [onChoose] gets null when the dialog is dismissed. An account
 * can have hundreds, so more than [TERMINAL_SEARCH_FROM] add a search field matching any part of the POIID, ignoring
 * case, and the list is lazy.
 */
@Composable
internal fun TerminalChoiceDialog(
    terminals: List<SetupTerminalChoice>,
    onChoose: (poiId: String?) -> Unit,
) {
    val details = terminals.associate { it.id to terminalDetail(it) }
    if (terminals.size <= TERMINAL_SEARCH_FROM) {
        ChoiceDialog(
            R.string.settings_choose_terminal,
            R.string.settings_no_terminals,
            terminals.map { it.id to it.id },
            "terminal",
            onChoose,
            hint = R.string.settings_terminal_choice_hint,
            detail = details::get,
        )
        return
    }
    var query by rememberSaveable { mutableStateOf("") }
    val shown =
        remember(terminals, query) {
            val text = query.trim()
            terminals.filter { terminal ->
                listOf(terminal.id, terminal.merchantAccount, terminal.storeId).any { it.contains(text, ignoreCase = true) }
            }
        }
    PickerDialog(
        title = stringResource(R.string.settings_choose_terminal),
        query = query,
        onQueryChange = { query = it.take(MAX_TERMINAL_QUERY_LENGTH) },
        searchHint = stringResource(R.string.settings_terminal_search),
        searchTag = "terminalSearch",
        noMatches = stringResource(R.string.settings_terminal_search_none),
        isEmpty = shown.isEmpty(),
        onDismiss = { onChoose(null) },
        options = {
            items(shown, key = { it.id }) { terminal ->
                CompactTertiaryButton(
                    { onChoose(terminal.id) },
                    Modifier.fillMaxWidth().padding(horizontal = Spacing.Medium).testTag("terminal_${terminal.id}"),
                ) {
                    ChoiceLabel(terminal.id, details[terminal.id])
                }
            }
        },
    ) { SettingNote(stringResource(R.string.settings_terminal_choice_hint)) }
}

/** What tells [terminal] apart beyond its ID: account, store, last activity and whether it is in inventory. */
@Composable
private fun terminalDetail(terminal: SetupTerminalChoice): String? {
    val locale = LocalConfiguration.current.locales[0]
    val active =
        terminal.lastActivity?.let {
            val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(ZoneId.systemDefault())
            stringResource(R.string.settings_terminal_last_active, formatter.format(it))
        }
    val inventory = stringResource(R.string.settings_terminal_inventory).takeIf { terminal.inventory }
    return listOfNotNull(terminal.merchantAccount.ifBlank { null }, terminal.storeId.ifBlank { null }, active, inventory)
        .joinToString(" · ")
        .ifBlank { null }
}

/** A choice's name with its optional [detail] beneath. */
@Composable
private fun ChoiceLabel(
    label: String,
    detail: String?,
) = Column(Modifier.fillMaxWidth()) {
    Text(label)
    detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** Offers the merchant accounts an API key can reach, for a phone that has no terminal to read one from. */
@Composable
internal fun MerchantChoiceDialog(
    merchants: List<SetupMerchantChoice>,
    onChoose: (id: String?) -> Unit,
) = ChoiceDialog(
    R.string.settings_choose_merchant,
    R.string.settings_no_merchants,
    merchants.map { it.id to it.id },
    "merchant",
    onChoose,
    detail = { id -> merchants.firstOrNull { it.id == id }?.name?.ifBlank { null } },
)

/** Above this many terminals the choice offers a search field. */
private const val TERMINAL_SEARCH_FROM = 8

private const val MAX_TERMINAL_QUERY_LENGTH = 40

/** Choices of `id to label`, each tagged `<tagPrefix>_<id>`; [onChoose] gets null when the dialog is dismissed. */
@Composable
private fun ChoiceDialog(
    @StringRes title: Int,
    @StringRes empty: Int,
    choices: List<Pair<String, String>>,
    tagPrefix: String,
    onChoose: (id: String?) -> Unit,
    @StringRes hint: Int? = null,
    detail: (String) -> String? = { null },
) {
    AlertDialog(
        onDismissRequest = { onChoose(null) },
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                hint?.let { SettingNote(stringResource(it)) }
                if (choices.isEmpty()) Text(stringResource(empty))
                choices.forEach { (id, label) ->
                    CompactTertiaryButton(
                        { onChoose(id) },
                        Modifier.fillMaxWidth().testTag("${tagPrefix}_$id"),
                    ) { ChoiceLabel(label, detail(id)) }
                }
            }
        },
        confirmButton = { CompactTertiaryButton(stringResource(R.string.action_cancel), { onChoose(null) }) },
    )
}

/**
 * The installed Payments apps and, when the selected one is missing, its Google Play page. Both may be installed.
 * The app reads the device again when it comes back to the front, so an app installed meanwhile shows.
 */
@Composable
private fun ColumnScope.PaymentsAppStep(
    step: SetupStep,
    paymentsApps: Set<TerminalEnvironment>,
    environment: TerminalEnvironment?,
) {
    StepHeader(step.number, stringResource(R.string.settings_payments_app), done = step.done)
    SettingNote(stringResource(R.string.settings_payments_app_hint))
    Column(Modifier.padding(horizontal = LocalDimens.current.rowHorizontalPadding)) {
        environment?.let {
            LabeledValue(
                stringResource(
                    if (it ==
                        TerminalEnvironment.TEST
                    ) {
                        R.string.settings_payments_app_test
                    } else {
                        R.string.settings_payments_app_live
                    },
                ),
                stringResource(if (it in paymentsApps) R.string.settings_payments_app_installed else R.string.settings_payments_app_none),
            )
        }
    }
    if (environment != null && environment !in paymentsApps) {
        val context = LocalContext.current
        // Installing the app is the step's only action, so it leads.
        SettingActions {
            PrimaryButton(
                stringResource(
                    if (environment ==
                        TerminalEnvironment.TEST
                    ) {
                        R.string.settings_get_payments_app_test
                    } else {
                        R.string.settings_get_payments_app_live
                    },
                ),
                { context.openUrl(PaymentsAppDestination.storeUrl(environment)) },
                icon = Icons.Default.Download,
                modifier = Modifier.testTag(if (environment == TerminalEnvironment.TEST) "getPaymentsAppTest" else "getPaymentsAppLive"),
            )
        }
    }
}

/**
 * Setting up Tap to Pay on this phone: the boarded [installationId] (blank until boarded), the optional [storeId], the
 * automatically managed credential, and buttons that set it up ([onSetUp] boards afresh when true) or remove this
 * phone; their outcome shows in a dialog.
 */
@Composable
private fun ColumnScope.TapToPayStep(
    number: Int,
    installationId: String,
    storeId: String,
    setup: TerminalSetupActions,
    onStoreId: (String) -> Unit,
    onFindStores: () -> Unit,
    onChooseStore: (String?) -> Unit,
    onSetUp: (again: Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val boarded = installationId.isNotBlank()
    StepHeader(number, stringResource(R.string.settings_tap_to_pay), done = boarded)
    SettingNote(stringResource(R.string.settings_tap_to_pay_hint))
    Column(Modifier.padding(horizontal = LocalDimens.current.rowHorizontalPadding)) {
        LabeledValue(
            stringResource(R.string.settings_installation_id),
            installationId.ifBlank { stringResource(R.string.settings_not_boarded) },
        )
    }
    SettingTextField(
        label = stringResource(R.string.settings_store_id),
        value = storeId,
        onCommit = { onStoreId(it.trim()) },
        description = stringResource(R.string.settings_store_id_hint),
        autoCorrect = false,
        imeAction = ImeAction.Next,
        tag = "storeId",
    )
    val focus = LocalFocusManager.current
    SettingActions {
        SecondaryButton(
            stringResource(R.string.settings_choose_store),
            {
                // A focused Store ID draft would otherwise keep, and later re-commit, its text over the chosen store.
                focus.clearFocus()
                onFindStores()
            },
            Modifier.testTag("findStores"),
            loading = setup.stores.running,
            icon = Icons.Default.Search,
        )
    }
    setup.storeChoices?.let { StoreChoiceDialog(it, onChooseStore) }
    TapToPayButtons(boarded, setup.tapToPay, setup.reboardRequired, onSetUp, onRemove)
}

/** Store IDs with merchant reference/description; null selection closes without changing the saved store. */
@Composable
private fun StoreChoiceDialog(
    stores: List<SetupStoreChoice>,
    onChoose: (String?) -> Unit,
) {
    val choices =
        remember(stores) {
            stores.map { store ->
                store.id to listOf(store.reference, store.description, store.id).filter { it.isNotBlank() }.distinct().joinToString("\n")
            }
        }
    ChoiceDialog(R.string.settings_choose_store, R.string.settings_no_stores, choices, "store", onChoose)
}

/**
 * Set up or remove this phone, busy while [result] runs. Explicit reboarding is available once [boarded] or after a
 * failed setup: an existing Payments app registration may not belong to the selected merchant or store.
 */
@Composable
private fun TapToPayButtons(
    boarded: Boolean,
    result: ActionState,
    reboardRequired: Boolean,
    onSetUp: (again: Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    SettingActions {
        val tag = Modifier.testTag("setUpTapToPay")
        if (boarded) {
            SecondaryButton(stringResource(R.string.settings_set_up_again), {
                onSetUp(true)
            }, tag, loading = result.running, icon = Icons.Default.Refresh)
        } else if (reboardRequired) {
            PrimaryButton(
                stringResource(R.string.settings_set_up_again),
                { onSetUp(true) },
                Modifier.testTag("reboardTapToPay"),
                loading = result.running,
                icon = Icons.Default.Refresh,
            )
        } else {
            PrimaryButton(
                stringResource(R.string.settings_set_up_tap_to_pay),
                { onSetUp(false) },
                tag,
                loading = result.running,
                icon = Icons.Default.Contactless,
            )
            if (result.isError) {
                // No verified local installation ID does not establish that the Payments app is unregistered.
                SecondaryButton(
                    stringResource(R.string.settings_set_up_again),
                    { onSetUp(true) },
                    Modifier.testTag("reboardTapToPay"),
                    loading = result.running,
                    icon = Icons.Default.Refresh,
                )
            }
        }
        if (boarded) {
            ConfirmedRemoval(
                text = stringResource(R.string.settings_remove_phone),
                confirmTitle = stringResource(R.string.settings_remove_phone_title),
                confirmMessage = stringResource(R.string.settings_remove_phone_message),
                onConfirm = onRemove,
                icon = Icons.Default.PhonelinkErase,
                modifier = Modifier.testTag("removePhone"),
            )
        }
    }
}
