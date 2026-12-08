package app.minimpos.app.terminal

import android.app.LocaleManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.StrictMode
import android.provider.Settings
import app.minimpos.app.BuildConfig
import app.minimpos.app.data.db.Failure
import app.minimpos.app.data.db.SetupProblem
import app.minimpos.core.payment.CardFeature
import app.minimpos.core.payment.PaymentContext
import app.minimpos.terminal.client.BarcodeScan
import app.minimpos.terminal.client.CardEntryOverride
import app.minimpos.terminal.client.DiagnosisResult
import app.minimpos.terminal.client.GiftCardAccount
import app.minimpos.terminal.client.GiftCardBalance
import app.minimpos.terminal.client.PaymentParams
import app.minimpos.terminal.client.PosApplication
import app.minimpos.terminal.client.PrintJob
import app.minimpos.terminal.client.PrintOutcome
import app.minimpos.terminal.client.RefundParams
import app.minimpos.terminal.client.RequestedPaymentAmount
import app.minimpos.terminal.client.StoredValueParams
import app.minimpos.terminal.client.TerminalClient
import app.minimpos.terminal.client.TerminalSoftware
import app.minimpos.terminal.client.TerminalTotalsOutcome
import app.minimpos.terminal.client.TransactionKind
import app.minimpos.terminal.client.TransactionOutcome
import app.minimpos.terminal.client.balance
import app.minimpos.terminal.client.storedValue
import app.minimpos.terminal.paymentsapp.PaymentsAppLinks
import app.minimpos.terminal.transport.CloudCredentials
import app.minimpos.terminal.transport.CloudDevices
import app.minimpos.terminal.transport.CloudRegion
import app.minimpos.terminal.transport.Fault
import app.minimpos.terminal.transport.TerminalEnvironment
import app.minimpos.terminal.transport.TerminalKey
import app.minimpos.terminal.transport.TerminalTls
import app.minimpos.terminal.transport.TerminalTransport
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** Facts about the device the app runs on; tests supply their own. */
interface DeviceInfo {
    /** The terminal's POIID (`<model>-<serial>`) when running on an Adyen Android terminal, else null. */
    val detectedPoiId: String?

    /** The device model (`Build.MODEL`), for display. */
    val model: String

    /** The Android version (`Build.VERSION.RELEASE`), sent to Adyen in the application info. */
    val osVersion: String

    /** Whether this is an Adyen terminal, which is decided by a POIID having been detected. */
    val isAdyenTerminal: Boolean get() = detectedPoiId != null

    /** Whether Android reports a device camera; reading this never requests camera permission or opens the camera. */
    val hasCamera: Boolean get() = false

    /**
     * The device's country (ISO 3166-1 alpha-2, possibly empty), which picks the Cloud device API's data centre and the
     * tax a new installation starts with.
     */
    val country: String get() = Locale.getDefault().country

    /**
     * The environments of the Adyen Payments apps installed (there is one app per environment). Read each time, since
     * the Payments app can be installed while the app runs.
     */
    val paymentsApps: Set<TerminalEnvironment> get() = emptySet()

    /** Installed Payments app version from Android package metadata; null when unavailable or not visible. */
    fun paymentsAppVersion(environment: TerminalEnvironment): String? = null

    /**
     * Emits whenever a default network becomes available, including once on collection when one already is, so a
     * connection check that failed while offline can be retried. It never completes; the default never emits.
     */
    val networkAvailable: Flow<Unit> get() = emptyFlow()

    /**
     * Whether the website's screenshots are being captured, which leaves the simulator banner out of them (the site
     * discloses them as simulator demos instead). Only debug builds can say so; read once, on first use.
     */
    val docsCapture: Boolean get() = false
}

/**
 * [DeviceInfo] of the real device. Adyen terminals publish their POIID as the device name
 * (`Settings.Global.DEVICE_NAME`); on other devices that name does not look like a POIID, so none is detected.
 */
class AndroidDeviceInfo(
    private val context: Context,
) : DeviceInfo {
    override val detectedPoiId: String? =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }
            .getOrNull()
            ?.trim()
            ?.takeIf { POI_ID.matches(it) }
    override val model: String = Build.MODEL.orEmpty()
    override val osVersion: String = Build.VERSION.RELEASE.orEmpty()
    override val docsCapture: Boolean by lazy {
        // First read while composing the simulator banner; this one-off debug-only check is allowed on the main thread
        // so StrictMode keeps reporting real violations.
        BuildConfig.DEBUG &&
            StrictMode.allowThreadDiskReads().let { policy ->
                try {
                    File(context.filesDir, DOCS_CAPTURE_MARKER).exists()
                } finally {
                    StrictMode.setThreadPolicy(policy)
                }
            }
    }
    override val hasCamera: Boolean get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    override val networkAvailable: Flow<Unit>
        get() =
            callbackFlow {
                val connectivity = context.getSystemService(ConnectivityManager::class.java)
                val callback =
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            trySend(Unit)
                        }
                    }
                connectivity.registerDefaultNetworkCallback(callback)
                awaitClose { connectivity.unregisterNetworkCallback(callback) }
            }

    override val country: String
        get() {
            val locales =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.getSystemService(LocaleManager::class.java)?.systemLocales
                } else {
                    null
                } ?: Resources.getSystem().configuration.locales
            return locales.get(0)?.country.orEmpty()
        }

    // The manifest's <queries> make the Payments apps visible.
    override val paymentsApps: Set<TerminalEnvironment>
        get() =
            TerminalEnvironment.entries
                .filter { context.packageManager.getLaunchIntentForPackage(PaymentsAppLinks.packageName(it)) != null }
                .toSet()

    override fun paymentsAppVersion(environment: TerminalEnvironment): String? =
        try {
            context.packageManager.getPackageInfo(PaymentsAppLinks.packageName(environment), 0).versionName
        } catch (ignored: PackageManager.NameNotFoundException) {
            null
        }

    /** The POIID format. */
    companion object {
        /** `[device model]-[serial number]`, as in the terminal certificates Adyen's library validates. */
        val POI_ID = Regex("^[A-Za-z0-9]{3,}-[A-Za-z0-9]{9,15}$")

        /** The file in the app's files directory that `scripts/docs-capture` creates to turn on [docsCapture]. */
        const val DOCS_CAPTURE_MARKER = "docs-capture"
    }
}

/**
 * Native scanner bound to the original open terminal connection, so cancellation never targets a later destination.
 * @param client Original Terminal client; retained only for this transient scan session.
 */
class NativeScanner internal constructor(
    private val client: TerminalClient,
) {
    /** Reads one code during positive [sessionId], at most 30 seconds; no financial operation or automatic retry. */
    suspend fun read(sessionId: Long): BarcodeScan = client.scanBarcode(sessionId)

    /** Best-effort end of the original [sessionId], even if the app's current destination has changed. */
    suspend fun end(sessionId: Long): Boolean = client.endBarcodeScan(sessionId)
}

/** What a connection check found out about the payment terminal. */
sealed interface TerminalConnection {
    /** No check has run yet. */
    data object Unknown : TerminalConnection

    /** A check is running. */
    data object Checking : TerminalConnection

    /**
     * The terminal (or the simulator) answered a diagnosis request.
     *
     * @property diagnosis What it reported, including whether it has a printer.
     * @property setupOnly True when only required fields were checked because no diagnostic request is supported.
     */
    data class Connected(
        val diagnosis: DiagnosisResult,
        val setupOnly: Boolean = false,
    ) : TerminalConnection

    /**
     * Something must be set up first (e.g. the shared key), so the terminal was not contacted.
     *
     * @property problem What to enter ([TerminalSetup.problem], or a saved secret that cannot be read).
     */
    data class NotSetUp(
        val problem: SetupProblem,
    ) : TerminalConnection

    /**
     * The terminal could not be reached or did not answer properly, or its credentials could not be checked.
     *
     * @property failure Why.
     */
    data class Failed(
        val failure: Failure,
    ) : TerminalConnection
}

/** Collects what the simulator "prints", so it can be shown on screen. Thread-safe. */
class VirtualPrinter {
    /** Everything printed since the last [clear], oldest first. */
    val jobs: StateFlow<List<PrintJob>>
        field = MutableStateFlow<List<PrintJob>>(emptyList())

    /** Adds [job] to [jobs]; the simulator calls this for each print request. */
    fun print(job: PrintJob) = jobs.update { it + job }

    /** Discards the printed jobs, when the operator dismisses the printout. */
    fun clear() {
        jobs.value = emptyList()
    }
}

/**
 * Where a connection found that payments go.
 *
 * @property setup The original setup that opened the connection; never a later reading of the settings.
 * @property environment TEST or LIVE: from this device's certificate, or the cloud's selected environment.
 * @property cloudRegion The Cloud device API's live data centre; null for TEST and for a terminal on the network.
 */
data class DetectedEnvironment(
    val setup: TerminalSetup,
    val environment: TerminalEnvironment,
    val cloudRegion: CloudRegion? = null,
)

/**
 * What [TerminalGateway] did with a request: sent it where payments go (or found that destination unreachable), with
 * [T] what came of it, or sent nothing because something must be set up first.
 */
sealed interface Attempt<out T> {
    /**
     * An operation outcome, including a local refusal or a destination that could not be reached.
     *
     * @param T What came of it.
     * @property result The destination's answer, or why it could not be reached, as Adyen or the client worded it.
     * @property onStored Releases transient recovery evidence after resolved settlement is durably stored; safe to call
     *   once or repeatedly.
     */
    data class Made<out T>(
        val result: T,
        val onStored: () -> Unit = {},
    ) : Attempt<T>

    /**
     * Nothing was sent.
     *
     * @property problem What must be entered, installed or fixed first.
     */
    data class NotSetUp(
        val problem: SetupProblem,
    ) : Attempt<Nothing>
}

/**
 * What a card payment was confirmed under at checkout, carried whole from its book to [TerminalGateway.pay], which
 * alone opens it and checks it again against the setup as it is when the request leaves.
 *
 * @property features The payment's card features as its start states them, including those its request cannot express.
 * @property audioGuidancePoiId Terminal checkout resolved for audio guidance; null for ordinary payments.
 * @property expected Checked destination for scanned, voucher, Mexican-routed or cash payments; null for ordinary ones.
 * @property setupIdentity Exact checked setup fingerprint [expected] was read with; null for ordinary payments.
 * @property cashbackIdentity Non-secret configuration identity confirmed for a cash request; null otherwise.
 * @property unreferencedIdentity Non-secret configuration identity confirmed for an unreferenced refund; null otherwise.
 */
data class PaymentConfirmations(
    val features: Set<CardFeature> = emptySet(),
    val audioGuidancePoiId: String? = null,
    val expected: PaymentContext? = null,
    val setupIdentity: String? = null,
    val cashbackIdentity: String? = null,
    val unreferencedIdentity: String? = null,
)

/**
 * The payment terminal as the rest of the app sees it: the Terminal API operations, sent to the [Destination] the
 * [TerminalSetup] at the time of each call says (this terminal, one on the network or in the cloud, the Adyen Payments
 * app on this phone, or the built-in simulator). What a destination can do (abort, diagnose, recover a missing answer,
 * how long payments wait) is the destination's; the gateway asks it rather than the mode.
 *
 * Missing setup (no POIID, IP address or shared key, [TerminalSetup.connectionProblem]; for payments also the Checkout
 * API, [TerminalSetup.problem]) never throws: every operation reports it typed, as [Attempt.NotSetUp] (or what a
 * connection check or status check returns without one). What terminals report
 * about themselves (the environment and whether they have a printer) is remembered in [detectedEnvironment] and
 * [printers].
 */
class TerminalGateway(
    /** Where payments go now, what is missing, and the secrets to reach it with. */
    private val setups: TerminalSetupSource,
    /** The built-in simulator, whose Checkout API simulation [AdyenApi] shares. */
    private val simulator: SimulatedTerminal,
    /** Identifies Mini mPOS to Adyen on every payment and refund. */
    private val application: PosApplication,
    /** Reaches the Adyen Payments app of an environment with a shared key; the container plugs in its App Links. */
    private val paymentsApp: (key: TerminalKey, environment: TerminalEnvironment) -> TerminalTransport,
    /** Connects to a real terminal; tests replace it. */
    private val connect: (host: String, key: TerminalKey, tls: TerminalTls) -> TerminalTransport,
    /** Reaches terminals in the cloud with an API key; tests replace it. */
    private val cloud: (CloudCredentials) -> CloudDevices,
    /** Reads this device's terminal certificate before credentials are entered; tests replace the TLS connection. */
    private val localEnvironment: suspend () -> TerminalEnvironment? = { TerminalTls().readEnvironment(TerminalSetup.LOCALHOST) },
) {
    /** Certificate environment or selected cloud endpoint from the last connection. */
    val detectedEnvironment: StateFlow<DetectedEnvironment?>
        field = MutableStateFlow<DetectedEnvironment?>(null)

    /**
     * Whether a terminal has a printer, by POIID, as far as it has told: a diagnosis reports a printer status only when
     * one is fitted, and a print request can be refused because there is none. Terminals not asked yet are absent.
     */
    val printers: StateFlow<Map<String, Boolean>>
        field = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /**
     * Diagnosis software evidence scoped to the complete payment destination, never shared across terminals or environments.
     * Missing entries and null values mean unverified software.
     */
    val softwareVersions: StateFlow<Map<PaymentContext, String?>>
        field = MutableStateFlow<Map<PaymentContext, String?>>(emptyMap())

    private val destinations = adapters { detectedEnvironment.value = it }

    /** [adapters] for a candidate's check, which an inner class reaches without a synthetic method accessor. */
    private val candidateAdapters: ((DetectedEnvironment) -> Unit) -> List<Destination> = ::adapters

    /**
     * Every destination's adapter, telling [detected] what its transport learned about the terminal it reached; the
     * gateway's own adapters and a candidate's check differ only in where that goes.
     */
    private fun adapters(detected: (DetectedEnvironment) -> Unit): List<Destination> =
        listOf(
            simulator,
            LocalTerminal(connect) { origin, environment -> detected(DetectedEnvironment(origin, environment)) },
            CloudTerminal(cloud, setups.device) { origin, endpoint ->
                detected(DetectedEnvironment(origin, endpoint.environment, endpoint.region))
            },
            PaymentsAppDestination(paymentsApp),
        )

    /**
     * Takes a card payment, see [TerminalClient.pay]. [onSending] is called with the terminal's POIID right before the
     * request is sent; [authorized] rechecks approval after setup and persistence. Without complete setup, including
     * the Checkout API, nothing is sent ([Attempt.NotSetUp]), and an unreachable destination is
     * [TransactionOutcome.NotProcessed]. [confirmed] is what checkout confirmed the payment under: for audio guidance
     * the terminal it resolved; a changed or unsupported destination, or audio guidance since turned off in the payment
     * settings, sends no payment.
     */
    suspend fun pay(
        params: PaymentParams,
        serviceId: String,
        confirmed: PaymentConfirmations = PaymentConfirmations(),
        authorized: suspend () -> Boolean = { true },
        onContext: suspend (PaymentContext) -> Unit = {},
        onSending: suspend (poiId: String) -> Unit = {},
    ): Attempt<TransactionOutcome> =
        send(
            paying = true,
            serviceId,
            onSending,
            onContext,
            confirmed.expected,
            confirmed.setupIdentity,
            authorized,
            supported = {
                !unsupported(params, confirmed, it.destination, it.client.identity.poiId) &&
                    softwareCompatible(it, params) &&
                    paymentConfigured(params, it.context(), confirmed.cashbackIdentity, confirmed.unreferencedIdentity)
            },
        ) {
            it.client.pay(params, serviceId)
        }

    private suspend fun softwareCompatible(
        open: Connection.Open,
        params: PaymentParams,
    ): Boolean {
        if (open.destination.simulatesApi) return true
        val minimums =
            buildList {
                if (params.terminalTip?.suggestions != null) add(TerminalClient.TIP_OPTIONS_MINIMUM_SOFTWARE)
                if (params.mealVoucherAccount) add(TerminalClient.MEAL_VOUCHER_MINIMUM_SOFTWARE)
                if (params.audioGuidance) add(TerminalClient.audioGuidanceMinimumSoftware(open.client.identity.poiId) ?: return false)
            }
        if (minimums.isEmpty()) return true
        if (!open.destination.diagnoses) return false
        // Recheck on the opened destination: imported settings and a downgrade must not bypass software eligibility.
        val diagnosis = open.client.diagnose()
        rememberSoftware(open, diagnosis)
        return diagnosis.reachable && minimums.all { TerminalSoftware.atLeast(diagnosis.softwareVersion, it) }
    }

    private fun rememberSoftware(
        open: Connection.Open,
        diagnosis: DiagnosisResult?,
    ) {
        softwareVersions.update { it + (open.context() to diagnosis?.softwareVersion?.takeIf { diagnosis.reachable }) }
    }

    // Recheck confirmed local options from one snapshot after waiting for terminal software verification.
    private suspend fun paymentConfigured(
        params: PaymentParams,
        context: PaymentContext,
        cashbackIdentity: String?,
        unreferencedIdentity: String?,
    ): Boolean {
        val cash = params.cashBackMinor
        if (cash == null && !params.unreferencedRefund && !params.audioGuidance) return true
        val payment =
            setups
                .current()
                .settings.payment
        val cashback =
            cash == null || (
                payment.cashback.identity == cashbackIdentity &&
                    payment.cashback.permits(cash, params.amountMinor, params.currency, context)
            )
        val refund =
            !params.unreferencedRefund || (
                payment.unreferencedRefunds.identity == unreferencedIdentity &&
                    payment.unreferencedRefunds.permits(params.amountMinor, params.currency, context)
            )
        return cashback && refund && (!params.audioGuidance || payment.audioGuidance)
    }

    // Whether [destination] cannot carry what [params] select: audio guidance for another or unsupported terminal, gift
    // cards, or Mexican routing and Brazilian voucher accounts without a [verified] store context and identity.
    private fun unsupported(
        params: PaymentParams,
        confirmed: PaymentConfirmations,
        destination: DestinationRules,
        poiId: String,
    ): Boolean {
        val supportsModel = destination.simulatesApi || TerminalClient.audioGuidanceMinimumSoftware(poiId) != null
        val compatible = destination.supportsTerminalFeatures && supportsModel && confirmed.audioGuidancePoiId == poiId
        val verified = confirmed.expected != null && confirmed.setupIdentity != null
        // What the start confirmed and what the request carries are checked together, so neither can skip a feature.
        val features = confirmed.features + params.cardFeatures
        return (params.audioGuidance && !compatible) ||
            features.any { !destination.carries(it) || (it.needsVerifiedStore && !verified) }
    }

    /** Opens native scanning only for the unchanged [expected] destination and [identity] fingerprint; null when blocked. */
    internal suspend fun nativeScanner(
        expected: PaymentContext,
        identity: String,
    ): NativeScanner? =
        (connection(paying = true, expectedIdentity = identity) as? Connection.Open)
            ?.takeIf { it.destination.scannedWallets && expected.matchesTerminal(it.context()) }
            ?.let { NativeScanner(it.client) }

    /**
     * Refunds an earlier payment, see [TerminalClient.refund]; [onSending] and missing setup are handled as for [pay],
     * except that a refund does not need the Checkout API.
     *
     * @throws IllegalArgumentException If [RefundParams.originalTimestamp] is not an XML date-time.
     */
    suspend fun refund(
        params: RefundParams,
        serviceId: String,
        expected: PaymentContext? = null,
        authorized: suspend () -> Boolean = { true },
        onContext: suspend (PaymentContext) -> Unit = {},
        onSending: suspend (poiId: String) -> Unit = {},
    ): Attempt<TransactionOutcome> =
        send(paying = false, serviceId, onSending, onContext, expected, authorized = authorized) {
            it.client.refund(params, serviceId)
        }

    /**
     * Activates, loads, undoes a load of or deactivates a gift card, see [TerminalClient.storedValue]; [onSending] and
     * missing setup are handled as for [pay]. A destination without gift cards ([DestinationRules.giftCards]) sends
     * nothing ([TransactionOutcome.NotProcessed] with [Fault.Unsupported]); an [expected] context that no longer
     * matches sends nothing either.
     */
    suspend fun storedValue(
        params: StoredValueParams,
        serviceId: String,
        expected: PaymentContext? = null,
        authorized: suspend () -> Boolean = { true },
        onContext: suspend (PaymentContext) -> Unit = {},
        onSending: suspend (poiId: String) -> Unit = {},
    ): Attempt<TransactionOutcome> =
        send(paying = true, serviceId, onSending, onContext, expected, authorized = authorized) {
            if (it.destination.giftCards) it.client.storedValue(params, serviceId) else TransactionOutcome.NotProcessed(Fault.Unsupported)
        }

    /**
     * Reads a gift card's balance, see [TerminalClient.balance]; nothing changes on the card. Missing setup sends
     * nothing ([Attempt.NotSetUp]); an unreachable destination or one without gift cards is [GiftCardBalance.Failed].
     */
    suspend fun balance(account: GiftCardAccount): Attempt<GiftCardBalance> =
        attempt(paying = true, unreachable = { GiftCardBalance.Failed(it) }) { open ->
            Attempt.Made(if (open.destination.giftCards) open.client.balance(account) else GiftCardBalance.Failed(Fault.Unsupported))
        }

    /**
     * Asks the terminal once for the result of the [kind] of transaction sent with [serviceId], see
     * [TerminalClient.status]. Without complete setup, or when the setup no longer matches the original transaction's
     * [expected] context ([SetupProblem.PAYMENT_CONTEXT]), the terminal cannot be asked ([Attempt.NotSetUp]); an
     * unreachable destination leaves the outcome [TransactionOutcome.Unknown] with its fault. A repeated payment
     * approval must agree with the frozen [payment] amount when supplied.
     */
    suspend fun status(
        serviceId: String,
        kind: TransactionKind,
        expected: PaymentContext? = null,
        payment: RequestedPaymentAmount? = null,
    ): Attempt<TransactionOutcome> =
        attempt(unreachable = { TransactionOutcome.Unknown(it) }) { open ->
            if (expected == null || expected.matchesTerminal(open.context())) {
                Attempt.Made(open.client.status(serviceId, kind, payment)) { open.acknowledge(serviceId) }
            } else {
                Attempt.NotSetUp(SetupProblem.PAYMENT_CONTEXT)
            }
        }

    /**
     * Asks the terminal to stop the [kind] of transaction sent with [serviceId], see [TerminalClient.abort]. Returns
     * whether the request was sent, which it is not without complete setup, nor to a destination that takes no abort
     * ([DestinationRules.aborts]).
     */
    suspend fun abort(
        serviceId: String,
        kind: TransactionKind = TransactionKind.PAYMENT,
    ): Boolean {
        val connection = connection() as? Connection.Open ?: return false
        if (!connection.destination.aborts) return false
        connection.client.abort(serviceId, kind)
        return true
    }

    /**
     * Prints [jobs], see [TerminalClient.print]. Without complete setup nothing is sent ([Attempt.NotSetUp]); a refusal
     * for want of a printer is remembered in [printers].
     */
    suspend fun print(jobs: List<PrintJob>): Attempt<PrintOutcome> =
        attempt(unreachable = { PrintOutcome.Failed(it, noPrinter = false) }) { open ->
            val outcome = open.client.print(jobs)
            if (outcome is PrintOutcome.Failed && outcome.noPrinter) {
                printers.update { it + (open.client.identity.poiId to false) }
            }
            Attempt.Made(outcome)
        }

    internal val candidates = CandidateChecks()

    /**
     * Checks the connection with a diagnosis request, see [TerminalClient.diagnose], and remembers whether the terminal
     * has a printer. A destination that takes no diagnosis ([DestinationRules.diagnoses]) only has its setup checked, without
     * being opened. Never [TerminalConnection.Unknown] or [TerminalConnection.Checking].
     */
    suspend fun diagnose(): TerminalConnection {
        val connection = connection()
        return candidates.diagnose(connection).also { result ->
            if (connection is Connection.Open) rememberSoftware(connection, (result as? TerminalConnection.Connected)?.diagnosis)
            if (connection is Connection.Open && result is TerminalConnection.Connected && !result.setupOnly) {
                printers.update { it + (connection.client.identity.poiId to result.diagnosis.hasPrinter) }
            }
        }
    }

    internal inner class CandidateChecks {
        suspend fun environment(): TerminalEnvironment? = localEnvironment()

        suspend fun refreshEnvironment() {
            val setup = setups.current()
            if (setup.suppliesCertificateEnvironment) {
                localEnvironment()?.let { setups.remember(DetectedEnvironment(setup, it)) }
            }
        }

        suspend fun check(unlocked: UnlockedSetup): Pair<TerminalConnection, DetectedEnvironment?> {
            val setup = unlocked.setup
            setup.connectionProblem?.let { return TerminalConnection.NotSetUp(it) to null }
            val detected = AtomicReference<DetectedEnvironment?>()
            val connection = candidateAdapters(detected::set).single { it.rules == setup.destination }.connect(unlocked, application)
            return diagnose(connection) to detected.get()
        }

        internal suspend fun diagnose(connection: Connection): TerminalConnection =
            when (connection) {
                is Connection.NotSetUp -> {
                    TerminalConnection.NotSetUp(connection.problem)
                }

                is Connection.Unreachable -> {
                    TerminalConnection.Failed(Failure.Remote(connection.fault))
                }

                is Connection.Open if !connection.destination.diagnoses -> {
                    TerminalConnection.Connected(DiagnosisResult(reachable = true, fault = null), setupOnly = true)
                }

                is Connection.Open -> {
                    val diagnosis = connection.client.diagnose()
                    if (diagnosis.reachable) {
                        TerminalConnection.Connected(diagnosis)
                    } else {
                        TerminalConnection.Failed(Failure.Remote(diagnosis.failure()))
                    }
                }
            }
    }

    /**
     * Reads current terminal totals, or closes its reconciliation period when [closePeriod].
     * Rechecks [permitsClose] immediately before sending a close; denial sends nothing.
     */
    suspend fun totals(
        closePeriod: Boolean,
        permitsClose: suspend () -> Boolean,
    ): Attempt<TerminalTotalsOutcome> =
        attempt(unreachable = { TerminalTotalsOutcome.Failed(it) }) { open ->
            when {
                closePeriod && !permitsClose() -> Attempt.NotSetUp(SetupProblem.MANAGER_APPROVAL)
                !open.destination.supportsTerminalFeatures -> Attempt.Made(TerminalTotalsOutcome.Failed(Fault.Unsupported))
                else -> Attempt.Made(if (closePeriod) open.client.reconcile() else open.client.getTotals())
            }
        }

    /** Reads and saves this device's certificate environment before setup discovery or a connection check. */
    suspend fun readEnvironment() = setups.readLocalEnvironment(localEnvironment)

    /**
     * The client for where payments go now with the stored settings, or why there is none: for a payment ([paying]) the
     * whole [TerminalSetup.problem], Checkout API included, else the [TerminalSetup.connectionProblem].
     */
    private suspend fun connection(
        paying: Boolean = false,
        expectedIdentity: String? = null,
    ): Connection {
        readEnvironment()
        val unlocked = setups.unlocked()
        val setup = unlocked.setup
        if (expectedIdentity != null &&
            expectedIdentity != unlocked.validationIdentity
        ) {
            return Connection.NotSetUp(SetupProblem.SETUP_CHANGED)
        }
        return (if (paying) setup.problem else setup.connectionProblem)?.let(Connection::NotSetUp)
            ?: destinations.single { it.rules == setup.destination }.connect(unlocked, application)
    }

    /**
     * What one operation on the current connection came to: [Attempt.NotSetUp] when nothing can be sent, else
     * [Attempt.Made] of what [unreachable] makes of a destination that could not be reached, or what [sent] did on the
     * open client ([paying] takes the whole setup problem; [expectedIdentity] requires the checked snapshot). Every
     * connection operation shares this one reading of the connection.
     */
    private suspend fun <T> attempt(
        paying: Boolean = false,
        expectedIdentity: String? = null,
        unreachable: (Fault) -> T,
        sent: suspend (Connection.Open) -> Attempt<T>,
    ): Attempt<T> =
        when (val connection = connection(paying, expectedIdentity)) {
            is Connection.Open -> {
                sent(connection)
            }

            is Connection.NotSetUp -> {
                Attempt.NotSetUp(connection.problem)
            }

            is Connection.Unreachable -> {
                Attempt.Made(unreachable(connection.fault))
            }
        }

    /**
     * Sends a payment ([paying]) or refund with [call] once [onSending] was told the POIID, or says why nothing can be
     * sent.
     */
    private suspend fun send(
        paying: Boolean,
        serviceId: String,
        onSending: suspend (poiId: String) -> Unit,
        onContext: suspend (PaymentContext) -> Unit,
        expected: PaymentContext? = null,
        expectedIdentity: String? = null,
        authorized: suspend () -> Boolean = { true },
        supported: suspend (Connection.Open) -> Boolean = { true },
        call: suspend (Connection.Open) -> TransactionOutcome,
    ): Attempt<TransactionOutcome> =
        attempt(paying, expectedIdentity, unreachable = { TransactionOutcome.NotProcessed(it) }) { open ->
            if (expected != null && !expected.matchesTerminal(open.context())) {
                Attempt.NotSetUp(SetupProblem.PAYMENT_CONTEXT)
            } else {
                onContext(open.context())
                onSending(open.client.identity.poiId)
                // Checks awaiting the terminal must finish before rechecking setup and approval.
                val compatible = supported(open)
                setups.SetupFence(open.origin, SetupFreshness.SECRETS).changed()?.let {
                    return@attempt Attempt.NotSetUp(it)
                }
                if (compatible && !authorized()) return@attempt Attempt.NotSetUp(SetupProblem.MANAGER_APPROVAL)
                val outcome = if (compatible) call(open) else TransactionOutcome.NotProcessed(Fault.Unsupported)
                onContext(open.context())
                Attempt.Made(outcome) { open.acknowledge(serviceId) }
            }
        }

    /** Fixed identities. */
    companion object {
        /** The nexo SaleID the app identifies itself with in every request. */
        const val DEFAULT_SALE_ID = "MiniMPOS"
    }
}

/** Refreshes this device's certificate environment before setup or access checks, preserving the originating settings. */
internal suspend fun TerminalGateway.refreshEnvironment() = candidates.refreshEnvironment()

/**
 * The card features this Terminal API payment request carries, as its destination, store verification and Manager
 * approval read them. A sale taken for tipping on the receipt reads as the hold it is, and meal vouchers show only
 * where the request selects a voucher account (Brazil's PAT); other voucher markets travel as ordinary card payments.
 */
internal val PaymentParams.cardFeatures: Set<CardFeature>
    get() =
        buildSet {
            if (preAuthorisation) add(CardFeature.PRE_AUTHORISATION)
            if (terminalTip != null) add(CardFeature.TERMINAL_TIP)
            if (shopperFlow != null) add(CardFeature.SHOPPER_DISPLAY)
            if (askGiving) add(CardFeature.GIVING)
            if (audioGuidance) add(CardFeature.AUDIO_GUIDANCE)
            if (allowPartialAuthorisation) add(CardFeature.PARTIAL_AUTHORISATION)
            if (recurringProcessingModel != null) add(CardFeature.TOKENIZATION)
            if (cardEntryOverride != CardEntryOverride.NORMAL) add(CardFeature.SPECIAL_ENTRY)
            if (scannedPayment != null) add(CardFeature.SCANNED_WALLET)
            if (giftCard != null) add(CardFeature.GIFT_CARD)
            if (mealVoucherAccount) add(CardFeature.MEAL_VOUCHER)
            if (mexicanPayment != null) add(CardFeature.MEXICAN_PLAN)
            if (cashBackMinor != null) add(CardFeature.CASHBACK)
            if (unreferencedRefund) add(CardFeature.UNREFERENCED_REFUND)
        }

/** Why an unreachable diagnosis failed; a terminal that refused without saying why is still a refusal. */
internal fun DiagnosisResult.failure(): Fault = fault ?: Fault.TerminalRejected(null)
