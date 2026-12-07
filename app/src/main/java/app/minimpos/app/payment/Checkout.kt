package app.minimpos.app.payment

import app.minimpos.app.data.db.SaleEntity
import app.minimpos.app.data.db.SaleKind
import app.minimpos.app.data.repo.TenderAllocation
import app.minimpos.app.data.repo.TenderBalance
import app.minimpos.app.data.repo.acceptsTender
import app.minimpos.app.data.settings.PaymentSettings
import app.minimpos.app.data.settings.ReceiptTipping
import app.minimpos.app.data.settings.ShopperReferenceSource
import app.minimpos.app.terminal.WalletAvailability
import app.minimpos.core.access.ManagerAction
import app.minimpos.core.cart.Cart
import app.minimpos.core.cart.CartTotals
import app.minimpos.core.ids.Ids
import app.minimpos.core.money.CurrencySpec
import app.minimpos.core.payment.CardFeature
import app.minimpos.core.payment.CardFeatures
import app.minimpos.core.payment.PaymentContext
import app.minimpos.core.payment.ScanWallet
import app.minimpos.core.shopper.ShopperReferences
import app.minimpos.core.tax.TaxMode
import app.minimpos.core.voucher.MealVoucherScheme
import app.minimpos.core.voucher.VoucherSelection
import app.minimpos.terminal.checkout.StoredCard
import app.minimpos.terminal.client.CardEntryOverride
import app.minimpos.terminal.client.ShopperSessionFlow
import app.minimpos.terminal.client.TerminalTipOptions
import app.minimpos.terminal.client.TerminalTipSuggestions
import app.minimpos.terminal.client.VirtualReceipt
import app.minimpos.terminal.client.VirtualReceiptLine
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * App-localized text for the optional shopper-facing terminal session.
 *
 * @property order Header above the item list.
 * @property total Label for the total below the item list.
 * @property confirmOrder Title of the order confirmation prompt.
 * @property confirm Label accepting the order.
 * @property cancel Label declining the order.
 * @property email Prompt for an email address before payment.
 * @property rating Prompt for a 0-10 rating after approval.
 */
data class ShopperPromptTexts(
    val order: String,
    val total: String,
    val confirmOrder: String,
    val confirm: String,
    val cancel: String,
    val email: String,
    val rating: String,
)

/**
 * A payment being checked out ([SaleSession.checkout]): what the operator entered, with the payment settings that
 * decide which fields apply, and the one set of rules for what payment it becomes ([paymentStart]): the shopper
 * reference, saving the card, tipping on the receipt and whether it can be paid at all.
 *
 * @property form What the operator entered.
 * @property payment The payment settings, which decide the fields shown.
 * @property totals The cart priced with the current tax settings; its gross total is charged.
 * @property currency The currency charged.
 * @property kind A sale, or a pre-authorisation that only holds the amount.
 * @property printerAvailable Whether printing is offered, which tipping on the receipt needs.
 * @property linksAvailable Whether payment links can be created
 *   ([app.minimpos.app.terminal.TerminalSetup.paymentLinks]).
 * @property sessionRevision Revision of the coherent session snapshot; null for a checkout made without a session.
 * @property wallets Explicitly configured scanned wallets for this currency; empty when unavailable.
 * @property terminalTippingAvailable Whether the destination supports native terminal tipping (`AskGratuity`).
 * @property terminalTipOptionsAvailable Whether verified terminal software supports dynamic or pre-tax tip overrides.
 * @property shopperDisplayAvailable Whether the destination supports shopper-facing terminal display and input requests.
 * @property shopperTexts App-localized terminal prompts; required when [shopperDisplayAvailable].
 * @property emailOnTerminal Whether the terminal asks for an email when none was entered
 *   ([app.minimpos.app.data.settings.AppSettings.asksEmailOnTerminal]).
 * @property audioGuidanceMinimumSoftware Minimum supported software for the resolved model; null when unsupported or unknown.
 * @property audioGuidanceSimulated Whether the choice demonstrates the flow without physical terminal requirements.
 * @property audioGuidanceTarget Resolved terminal POIID; an audio-guided payment goes only to that terminal.
 * @property mexicanRoutingAvailable Verified Mexican store assignment on a supported destination, or explicit offline demo.
 * @property cashbackAvailable Verified purchase-linked market and explicit merchant configuration.
 * @property managerConfigured Whether cashback is public or a Manager PIN is configured to approve it.
 * @property mexicanContext Original context of the verified assignment; null before discovery.
 * @property mexicanIdentity Setup fingerprint for that assignment; null before discovery.
 */
data class Checkout(
    val form: CheckoutForm = CheckoutForm(),
    val payment: PaymentSettings = PaymentSettings(),
    val totals: CartTotals = Cart().totals(TaxMode.INCLUSIVE),
    val currency: CurrencySpec = PaymentSettings.FALLBACK_CURRENCY_SPEC,
    val kind: SaleKind = SaleKind.SALE,
    val printerAvailable: Boolean = false,
    val linksAvailable: Boolean = false,
    internal val sessionRevision: Long? = null,
    val wallets: List<ScanWallet> = emptyList(),
    val terminalTippingAvailable: Boolean = true,
    val terminalTipOptionsAvailable: Boolean = false,
    val shopperDisplayAvailable: Boolean = false,
    val shopperTexts: ShopperPromptTexts? = null,
    val emailOnTerminal: Boolean = false,
    val audioGuidanceMinimumSoftware: String? = null,
    val audioGuidanceSimulated: Boolean = false,
    val audioGuidanceTarget: String? = null,
    val mexicanRoutingAvailable: Boolean = false,
    val cashbackAvailable: Boolean = false,
    val managerConfigured: Boolean = false,
    val mexicanContext: PaymentContext? = null,
    val mexicanIdentity: String? = null,
) {
    /** Whether the amount is only held (a pre-authorisation) rather than charged. */
    val preAuthorisation: Boolean get() = kind == SaleKind.PRE_AUTHORISATION

    /** Whether the optional transaction-reference field is shown. */
    val showsTransactionReference: Boolean get() = payment.askTransactionReference

    /** Whether the email field is shown. */
    val showEmail: Boolean get() = payment.captureEmailBefore

    /** Whether the tax row is shown with the total, which only a sale that charges tax has. */
    val showsTax: Boolean get() = payment.chargeTax

    /** Whether a typed email's receipt is also sent automatically, as the email field explains. */
    val emailsAutomatically: Boolean get() = payment.captureEmailBefore && payment.autoSendEmail

    /** Whether the card is saved under the email rather than the customer reference, as the saving switch explains. */
    val savesCardByEmail: Boolean get() = payment.shopperReferenceSource == ShopperReferenceSource.EMAIL

    /** Whether the customer reference field is shown (exactly when it is the shopper reference). */
    val showCustomerReference: Boolean get() = payment.asksCustomerReference

    /** False when an email was typed that is not a valid address; blank is valid. */
    val emailValid: Boolean get() = form.email.isBlank() || ShopperReferences.isValidEmail(form.email)

    /** False when the typed merchant reference is longer than [MAX_REFERENCE_LENGTH]. */
    val referenceValid: Boolean get() = form.transactionReference.trim().length <= MAX_REFERENCE_LENGTH

    /** The entered customer reference; null when none was entered or none is asked for (the email is the shopper reference). */
    val customerReference: String? get() = form.customerReference.trim().takeIf { showCustomerReference && it.isNotEmpty() }

    /** False when the entered customer reference is not a valid Adyen shopper reference; none entered is valid. */
    val customerReferenceValid: Boolean get() = customerReference?.let(ShopperReferences::isValidReference) != false

    /**
     * The Adyen shopperReference sent with the payment, whether or not the card is saved: made as
     * [PaymentSettings.shopperReferenceSource] says, when the entered data allows one; null otherwise.
     */
    val shopperReference: String?
        get() =
            when (payment.shopperReferenceSource) {
                ShopperReferenceSource.CUSTOMER_REFERENCE -> {
                    customerReference?.takeIf(ShopperReferences::isValidReference)
                }

                ShopperReferenceSource.EMAIL -> {
                    form.email.trim().takeIf { ShopperReferences.isValidEmail(it) }?.let {
                        ShopperReferences.fromEmail(it, payment.emailReferenceMode, payment.emailReferenceSalt)
                    }
                }

                ShopperReferenceSource.NONE -> {
                    null
                }
            }

    /**
     * Whether the card can be saved: saving is offered ([PaymentSettings.offerCardSaving]) and there is a
     * [shopperReference] to save it under; the switch is hidden otherwise.
     */
    val canTokenize: Boolean get() = payment.offerCardSaving && shopperReference != null

    /**
     * Whether the card will be saved: the operator's choice, else the settings default (the pre-authorisation one for
     * [preAuthorisation]), when [canTokenize].
     */
    val tokenize: Boolean
        get() = canTokenize && (form.tokenize ?: if (preAuthorisation) payment.preAuthTokenizeDefaultOn else payment.tokenizeDefaultOn)

    /** Whether "Tip on the receipt" is offered: for a sale, while a printer is available to print the receipt. */
    val canTipOnReceipt: Boolean get() = payment.receiptTipping != ReceiptTipping.DISABLED && !preAuthorisation && printerAvailable

    /** Whether native terminal tipping (`AskGratuity`) is offered: for a sale on a destination that supports it. */
    val canTipOnTerminal: Boolean
        get() = payment.terminalTipping != ReceiptTipping.DISABLED && !preAuthorisation && terminalTippingAvailable

    /** Whether the sale prompts for a tip on the terminal: mutually exclusive with [tipOnReceipt]. */
    val askGratuity: Boolean
        get() =
            canTipOnTerminal &&
                form.tipOnReceipt != true &&
                (form.askGratuity ?: (payment.terminalTipping == ReceiptTipping.DEFAULT_ON))

    /** Whether the sale is taken for tipping on the receipt: the operator's choice, else the settings default when not [askGratuity]. */
    val tipOnReceipt: Boolean
        get() =
            canTipOnReceipt &&
                !askGratuity &&
                (form.tipOnReceipt ?: (payment.receiptTipping == ReceiptTipping.DEFAULT_ON))

    /** Whether Adyen Giving (`AskGiving`) is offered: for an immediate-charge sale on a destination that supports it. */
    val canAskGiving: Boolean
        get() = payment.askGiving != ReceiptTipping.DISABLED && !preAuthorisation && !tipOnReceipt && terminalTippingAvailable

    /** Whether the sale prompts for an Adyen Giving charity donation after purchase. */
    val askGiving: Boolean
        get() = canAskGiving && (form.askGiving ?: (payment.askGiving == ReceiptTipping.DEFAULT_ON))

    /** Whether MOTO card entry is available at checkout on this destination. */
    val canUseMoto: Boolean get() = payment.allowMoto && terminalTippingAvailable

    /** Whether Manual Key Entry (MKE) is available at checkout on this destination. */
    val canUseMke: Boolean get() = payment.allowMke && terminalTippingAvailable

    /** Effective card entry mode (`NORMAL` unless the chosen special mode is enabled and supported). */
    val effectiveCardEntry: CardEntryOverride
        get() =
            when (form.cardEntryOverride) {
                CardEntryOverride.MOTO -> if (canUseMoto) CardEntryOverride.MOTO else CardEntryOverride.NORMAL
                CardEntryOverride.MKE -> if (canUseMke) CardEntryOverride.MKE else CardEntryOverride.NORMAL
                CardEntryOverride.NORMAL -> CardEntryOverride.NORMAL
            }

    /** True when the operator selected MOTO or MKE, requiring a fraud/liability warning and Manager PIN approval. */
    val requiresSpecialEntryApproval: Boolean get() = effectiveCardEntry != CardEntryOverride.NORMAL

    /**
     * Whether checkout offers audio guidance: enabled in the payment settings, for a resolved terminal whose model
     * supports it or in the simulator. The merchant confirmed Support enablement, software and language in Settings.
     */
    val offersAudioGuidance: Boolean
        get() = payment.audioGuidance && audioGuidanceTarget != null && (audioGuidanceSimulated || audioGuidanceMinimumSoftware != null)

    /** Whether this shopper's payment is audio-guided: chosen at checkout while [offersAudioGuidance]. */
    val audioGuidance: Boolean get() = form.audioGuidance && offersAudioGuidance

    /** Whether the issuer may approve less: allowed by the settings for an immediate sale without receipt tipping or audio guidance. */
    private val allowPartial: Boolean
        get() = payment.allowPartialAuthorisation && !preAuthorisation && !tipOnReceipt && !audioGuidance

    /**
     * The card features this checkout's terminal payment carries as chosen now, which [CardFeatures] relates. Requested
     * cash counts even while its entry is invalid. Shopper display is left out: audio guidance drops it, and nothing else
     * offered here conflicts with it.
     */
    private val chosenFeatures: Set<CardFeature>
        get() =
            buildSet {
                if (preAuthorisation) add(CardFeature.PRE_AUTHORISATION)
                if (tipOnReceipt) add(CardFeature.TIP_ON_RECEIPT)
                if (askGratuity) add(CardFeature.TERMINAL_TIP)
                if (askGiving) add(CardFeature.GIVING)
                if (audioGuidance) add(CardFeature.AUDIO_GUIDANCE)
                if (allowPartial) add(CardFeature.PARTIAL_AUTHORISATION)
                if (tokenize) add(CardFeature.TOKENIZATION)
                if (requiresSpecialEntryApproval) add(CardFeature.SPECIAL_ENTRY)
                if (form.mexicanPayment != null) add(CardFeature.MEXICAN_PLAN)
                if (form.cashBackMinor != 0L) add(CardFeature.CASHBACK)
            }

    /**
     * [chosenFeatures] with every explicit choice that is not in effect now (an unavailable option the operator turned
     * on, or partial approval enabled in the settings), so a chosen routing or cash request stays blocked until a
     * conflicting choice is turned off.
     */
    private val selectedFeatures: Set<CardFeature>
        get() =
            chosenFeatures +
                buildSet {
                    if (form.tipOnReceipt == true) add(CardFeature.TIP_ON_RECEIPT)
                    if (form.askGratuity == true) add(CardFeature.TERMINAL_TIP)
                    if (form.askGiving == true) add(CardFeature.GIVING)
                    if (form.tokenize == true) add(CardFeature.TOKENIZATION)
                    if (form.cardEntryOverride != CardEntryOverride.NORMAL) add(CardFeature.SPECIAL_ENTRY)
                    if (payment.allowPartialAuthorisation) add(CardFeature.PARTIAL_AUTHORISATION)
                }

    /** Whether a chosen feature only the terminal card payment carries rules out every other tender. */
    private val terminalOnly: Boolean get() = selectedFeatures.any { it.onlyOnTerminal }

    /** Whether this checkout permits a saved-card tender, independently of lookup, approval and entered-field validation. */
    val offersSavedCard: Boolean get() = !terminalOnly && !preAuthorisation

    /** What [tender] leaves out of this sale that the shopper would be offered: its tip and donation invitation, when chosen. */
    private fun dropped(tender: Tender): Set<DroppedOption> {
        val left = chosenFeatures - tender.carries
        return buildSet {
            if (CardFeature.TIP_ON_RECEIPT in left || CardFeature.TERMINAL_TIP in left) add(DroppedOption.TIP)
            if (CardFeature.GIVING in left) add(DroppedOption.DONATION)
        }
    }

    /**
     * What must happen before this checkout is paid with [tender], the one reading of each tender's confirmations:
     * what the tender drops of what the shopper would be offered (what it does not carry, [Tender.carries], which its
     * start leaves out the same way), the special card-entry warning, and Manager approval, which every token charge
     * and MOTO/MKE payment needs.
     */
    fun ceremony(tender: Tender): TenderCeremony =
        TenderCeremony(
            dropped(tender),
            specialEntryWarning = tender == Tender.TERMINAL && requiresSpecialEntryApproval,
            managerApproval =
                when (tender) {
                    Tender.TERMINAL -> requiresSpecialEntryApproval || form.cashBackMinor > 0
                    Tender.LINK, Tender.WALLET -> false
                    Tender.TOKEN -> true
                },
        )

    /** Resolved per-payment terminal tipping options when [askGratuity] is active; null otherwise. */
    fun terminalTipOptions(): TerminalTipOptions? {
        if (!askGratuity) return null
        val preTaxAmount =
            totals.amounts.net.takeIf {
                payment.tipOnPreTax && payment.chargeTax && it in 1..<totals.amounts.gross
            }
        if (!terminalTipOptionsAvailable || (!payment.dynamicTipOverride && preTaxAmount == null)) return TerminalTipOptions()
        val suggestions =
            if (payment.dynamicTipOverride && totals.amounts.gross < payment.lowBasketThresholdMinor) {
                TerminalTipSuggestions.FixedAmounts(payment.fixedTipAmountsMinor, payment.allowCustomTip)
            } else {
                TerminalTipSuggestions.Percentages(payment.tipPercentages, payment.allowCustomTip)
            }
        return TerminalTipOptions(suggestions = suggestions, amountToTipOnMinor = preTaxAmount)
    }

    /** Resolved chained shopper display and input session for external terminals; null when disabled or unsupported. */
    fun shopperSessionFlow(merchantReference: String): ShopperSessionFlow? {
        if (!shopperDisplayAvailable) return null
        val texts = checkNotNull(shopperTexts)
        val virtualReceipt =
            if (payment.showVirtualReceipt) {
                VirtualReceipt(
                    header = texts.order,
                    lines =
                        totals.lines.map {
                            VirtualReceiptLine(it.line.quantity, it.line.name, currency.code, it.amounts.gross)
                        },
                    subtotalMinor = totals.amounts.net.takeIf { payment.chargeTax },
                    taxMinor = totals.amounts.tax.takeIf { payment.chargeTax },
                    totalMinor = totals.amounts.gross,
                    currency = currency.code,
                    totalLabel = texts.total,
                )
            } else {
                null
            }
        val confirmPrompt =
            if (payment.confirmBasketOnTerminal) {
                texts.confirmOrder to "${currency.code} ${currency.toMajor(totals.amounts.gross).toPlainString()}"
            } else {
                null
            }
        val emailPrompt = texts.email.takeIf { emailOnTerminal && form.email.isBlank() }
        val qrReceipt = merchantReference.takeIf { payment.showTerminalQrReceipt }
        val ratingPrompt = (texts.rating to (null as String?)).takeIf { payment.askShopperRating }
        if (listOf(virtualReceipt, confirmPrompt, emailPrompt, qrReceipt, ratingPrompt).all { it == null }) return null
        return ShopperSessionFlow(
            virtualReceipt = virtualReceipt,
            confirmationPrompt = confirmPrompt,
            confirmLabel = texts.confirm,
            cancelLabel = texts.cancel,
            emailPrompt = emailPrompt,
            qrReceipt = qrReceipt,
            ratingPrompt = ratingPrompt,
        )
    }

    /** Whether this shopper's audio-guided payment, if chosen, conflicts with no other choice. */
    val audioGuidanceReady: Boolean
        get() = !audioGuidance || CardFeatures.allows(CardFeature.AUDIO_GUIDANCE, chosenFeatures)

    /** Whether explicit configuration and verified store facts permit asking for Mexican card routing. */
    val offersMexicanRouting: Boolean get() = offersMexicanRouting(payment, mexicanRoutingAvailable, currency.code)

    /** Selected routing stays visible and blocks payment when setup or a conflicting choice changes. */
    val mexicanRoutingReady: Boolean get() =
        form.mexicanPayment == null || (
            offersMexicanRouting && mexicanContext != null && mexicanIdentity != null &&
                CardFeatures.allows(CardFeature.MEXICAN_PLAN, selectedFeatures)
        )

    /** Permissions for starting [tender], including the sale and its chosen collection method. */
    fun managerActions(tender: Tender): Set<ManagerAction> {
        val collection = if (preAuthorisation) ManagerAction.PRE_AUTHORISATION else ManagerAction.SALE
        return when (tender) {
            Tender.LINK -> setOf(collection, ManagerAction.LINK_CREATE)
            Tender.TOKEN -> setOf(collection, ManagerAction.SAVED_CARD_LOOKUP)
            Tender.TERMINAL -> CardFeatures.managerActions(selectedFeatures, collection)
            Tender.WALLET -> setOf(collection)
        }
    }

    /** Selected cash requires a whole immediate card sale; unavailable choices remain selected and block sending. */
    val cashbackReady: Boolean get() =
        form.cashBackMinor == 0L || (
            managerConfigured && cashbackAvailable &&
                form.cashBackMinor in 1..payment.cashback.limitMinor &&
                form.cashBackMinor <= Long.MAX_VALUE - totals.amounts.gross && CardFeatures.allows(CardFeature.CASHBACK, selectedFeatures)
        )

    /** Requested card amount in minor units, including selected cash; an invalid cash entry leaves Pay disabled. */
    val requestedCardMinor: Long get() =
        if (form.cashBackMinor in 0..(Long.MAX_VALUE - totals.amounts.gross)) {
            Math.addExact(totals.amounts.gross, form.cashBackMinor)
        } else {
            totals.amounts.gross
        }

    /** Whether "Pay" is enabled: something to charge and every entered field valid. */
    val canPay: Boolean get() =
        !totals.isEmpty && totals.amounts.gross > 0 && emailValid && referenceValid && customerReferenceValid &&
            audioGuidanceReady && mexicanRoutingReady && cashbackReady

    /**
     * The payment to start, or null unless [canPay]. A blank merchant reference is generated from [now] in [zone] with
     * the configured prefix; the [shopperReference] is always sent, and the card saved only when [tokenize] says so.
     */
    fun paymentStart(
        now: Instant,
        zone: ZoneId,
    ): PaymentStart? {
        if (!canPay) return null
        val reference = form.transactionReference.trim().ifEmpty { Ids.transactionReference(payment.referencePrefix, now, zone) }
        return PaymentStart(
            totals = totals,
            currency = currency,
            merchantReference = reference,
            customerReference = customerReference,
            shopperEmail = form.email.trim().takeIf { it.isNotEmpty() },
            tokenization = TokenizationRequest.takeIf { tokenize },
            kind = kind,
            tipOnReceipt = tipOnReceipt,
            shopperReference = shopperReference,
            sessionRevision = sessionRevision,
            terminalTip = terminalTipOptions(),
            shopperFlow = if (audioGuidance) null else shopperSessionFlow(reference),
            allowPartialAuthorisation = allowPartial,
            askGiving = askGiving,
            cardEntryOverride = effectiveCardEntry,
            mexicanPayment = form.mexicanPayment,
            walletContext = mexicanContext.takeIf { form.mexicanPayment != null || form.cashBackMinor > 0 },
            walletSetupIdentity = mexicanIdentity.takeIf { form.mexicanPayment != null || form.cashBackMinor > 0 },
            cashBackMinor = form.cashBackMinor.takeIf { it > 0 },
            cashbackConfiguration = payment.cashback.takeIf { form.cashBackMinor > 0 },
            requestedAmountMinor = requestedCardMinor,
            audioGuidance = audioGuidance,
            audioGuidancePoiId = audioGuidanceTarget.takeIf { audioGuidance },
        )
    }

    /**
     * Whether this sale can be split across tenders now: an immediate-charge sale that [canPay] and asks for nothing a
     * split cannot carry on every tender. Tipping, donations, audio guidance and MOTO/MKE entry must be turned off
     * first ([splitBlocked]), so no selected option is dropped silently.
     */
    val canSplit: Boolean get() = !preAuthorisation && canPay && !blocksSplit()

    /** Whether a chosen option prevents splitting until the operator turns it off. */
    val splitBlocked: Boolean get() = blocksSplit()

    private fun blocksSplit(): Boolean = terminalOnly || chosenFeatures.any { it in SPLIT_BLOCKERS }

    /**
     * The first tender of a split of this sale at [now] in [zone]: [amountMinor] of its total chosen as [allocation]
     * (null for an amount), or null unless [canSplit] and the allocation is acceptable. It keeps the references and any
     * card-saving consent, asks no tip or donation, and allows the issuer's partial approval when the settings do,
     * except for items, which are collected in full.
     */
    fun splitStart(
        now: Instant,
        zone: ZoneId,
        amountMinor: Long,
        allocation: TenderAllocation?,
    ): PaymentStart? {
        if (!canSplit) return null
        val payment = paymentStart(now, zone)?.carrying(SPLIT_CARRIES) ?: return null
        val start =
            payment.copy(
                requestedAmountMinor = amountMinor,
                allocation = allocation,
                allowPartialAuthorisation = payment.allowPartialAuthorisation && allocation !is TenderAllocation.Items,
            )
        return start.takeIf { SaleBook.splitBalance(it).accepts(amountMinor, allocation) }
    }

    /**
     * Whether a payment link is offered instead of the terminal: for a sale (a pre-authorisation always goes to the
     * terminal) that [canPay], while links are [linksAvailable].
     */
    val canSendLink: Boolean get() =
        !terminalOnly && !preAuthorisation && linksAvailable && canPay

    /**
     * The payment link to create, or null unless [canSendLink]: the [paymentStart] at [now] in [zone] without tipping on
     * the receipt (there is no paper to write on), working for [PaymentSettings.linkExpiryHours] but at most
     * [MAX_LINK_LIFETIME].
     */
    fun linkStart(
        now: Instant,
        zone: ZoneId,
    ): PaymentLinkStart? {
        if (!canSendLink) return null
        val start =
            paymentStart(now, zone)
                ?.carrying(Tender.LINK.carries)
                ?.copy(requestedAmountMinor = totals.amounts.gross) ?: return null
        val lifetime = minOf(Duration.ofHours(payment.linkExpiryHours.toLong()), MAX_LINK_LIFETIME)
        return PaymentLinkStart(start, now.plus(lifetime))
    }

    /**
     * The saved-card charge to start for [card] at [now] in [zone], or null unless this checkout is an immediate-charge
     * sale with a [shopperReference] that [canPay] and [card] supports [TokenizationRequest.recurringProcessingModel].
     */
    fun savedCardStart(
        card: StoredCard,
        now: Instant,
        zone: ZoneId,
        fromCheckout: Boolean = false,
    ): SavedCardStart? {
        if (!offersSavedCard) return null
        if (shopperReference == null || !card.supports(TokenizationRequest.recurringProcessingModel.value)) return null
        val start = paymentStart(now, zone)?.forSavedCard() ?: return null
        return SavedCardStart(start, card, fromCheckout = fromCheckout)
    }

    /** Whether scanned wallets are offered, independently of entered-field validation. */
    val offersScanWallet: Boolean get() =
        !terminalOnly && !preAuthorisation && wallets.isNotEmpty()

    /** Whether a configured scanned wallet can pay this checkout now. */
    val canScanWallet: Boolean get() = offersScanWallet && canPay

    /** Immediate-charge sale at [now] in [zone], retaining saving consent but never receipt tipping; null when unavailable. */
    fun walletStart(
        now: Instant,
        zone: ZoneId,
    ): PaymentStart? = paymentStart(now, zone)?.carrying(Tender.WALLET.carries).takeIf { canScanWallet }

    /** Whether [actual] has the same priced cart, currency, form and payment settings as this checkout, and still offers [wallet]. */
    internal fun matchesWalletCheckout(
        actual: Checkout,
        wallet: ScanWallet,
    ): Boolean =
        wallet in actual.wallets &&
            actual.currency == currency &&
            actual.totals == totals &&
            actual.form == form &&
            actual.payment == payment

    /** Checkout limits and continuation of stored partially paid sales. */
    companion object {
        /**
         * Whether Mexican card routing may be asked for: switched on in [payment], with [routingAvailable] verified
         * Mexican store facts (or the offline demo), in Mexican pesos ([currency] is an ISO 4217 code).
         */
        fun offersMexicanRouting(
            payment: PaymentSettings,
            routingAvailable: Boolean,
            currency: String,
        ): Boolean = payment.mexicanInstallments && routingAvailable && currency == "MXN"

        /**
         * Standalone cash-out from explicitly configured and verified [availability], in [currency], for [cashMinor]
         * minor units at [now], including its time zone. No merchandise, tax or unrelated checkout session is attached. Manager PIN
         * and unchanged configuration are checked again by the sending owners.
         */
        fun cashoutStart(
            availability: WalletAvailability,
            payment: PaymentSettings,
            currency: CurrencySpec,
            cashMinor: Long,
            now: ZonedDateTime,
        ): PaymentStart? {
            if (!Cashback.ready(payment.cashback, availability, currency.code, true) ||
                cashMinor !in 1..payment.cashback.limitMinor
            ) {
                return null
            }
            return PaymentStart(
                totals = Cart().totals(TaxMode.INCLUSIVE),
                currency = currency,
                merchantReference = Ids.transactionReference(payment.referencePrefix, now.toInstant(), now.zone),
                customerReference = null,
                shopperEmail = null,
                tokenization = null,
                requestedAmountMinor = cashMinor,
                cashBackMinor = cashMinor,
                cashbackConfiguration = payment.cashback,
                walletContext = availability.context,
                walletSetupIdentity = availability.identity,
            )
        }

        /**
         * Next card tender for a stored partially paid [sale], or null when no balance can be collected: [amountMinor] of
         * its unpaid balance chosen as [allocation] (the whole balance by default). Reuses its references and currency,
         * without repeating consent, tips or shopper-display prompts; items are collected in full, other amounts allow
         * the issuer's partial approval. The paid amount it was reviewed with makes a later change refuse it as stale.
         */
        fun remainingPayment(
            sale: SaleEntity,
            amountMinor: Long = sale.remainingMinor,
            allocation: TenderAllocation? = null,
        ): PaymentStart? {
            if (!sale.acceptsTender(amountMinor, sale.paidMinor)) return null
            return PaymentStart(
                totals = Cart().totals(TaxMode.INCLUSIVE),
                currency = CurrencySpec.of(sale.currency),
                merchantReference = sale.merchantReference,
                customerReference = sale.customerReference,
                shopperEmail = sale.shopperEmail,
                tokenization = null,
                kind = sale.kind,
                tipOnReceipt = false,
                shopperReference = sale.shopperReference,
                allowPartialAuthorisation = allocation !is TenderAllocation.Items,
                requestedAmountMinor = amountMinor,
                existingSaleId = sale.id,
                walletContext = sale.context,
                allocation = allocation,
                reviewedPaidMinor = sale.paidMinor,
            )
        }

        /**
         * What a meal-voucher tender may do now for a sale whose undivided purchase is [balance], on the store's local
         * [date]: the market ([chosen] among an offline demo's), the most it may collect and, when it cannot be used,
         * why — checked in order so the first fix is explained before payment and nothing is dropped silently. A stored
         * sale's [saleContext] must be the verified store's context the voucher is sent on.
         */
        fun mealVoucher(
            availability: MealVoucherAvailability,
            chosen: MealVoucherScheme?,
            balance: TenderBalance,
            date: LocalDate,
            saleContext: PaymentContext?,
        ): MealVoucherReading {
            val schemes = availability.schemes
            val scheme = chosen?.takeIf { it in schemes } ?: schemes.firstOrNull()
            val blocked =
                when {
                    !availability.configured -> MealVoucherBlock.NOT_CONFIGURED
                    scheme == null || availability.context == null || availability.identity == null -> MealVoucherBlock.NO_MARKET
                    scheme.selection == VoucherSelection.ACCOUNT_TYPE && !availability.accountSelection -> MealVoucherBlock.TERMINAL_SELECTS
                    !scheme.openOn(date) -> MealVoucherBlock.CLOSED_TODAY
                    saleContext != null && saleContext != availability.context -> MealVoucherBlock.CHANGED_SETUP
                    balance.unresolved -> MealVoucherBlock.UNRESOLVED
                    balance.voucherLimitMinor(scheme) == 0L -> MealVoucherBlock.NOTHING_ELIGIBLE
                    else -> null
                }
            return MealVoucherReading(scheme, schemes, scheme?.let(balance::voucherLimitMinor) ?: 0, blocked)
        }

        /**
         * [base] (a split or remaining-balance tender of [amountMinor]) paid from the [reading]'s voucher on the verified
         * store of [availability]; null unless the voucher can be used and the amount is within its limit.
         */
        fun mealVoucherStart(
            base: PaymentStart?,
            reading: MealVoucherReading,
            availability: MealVoucherAvailability,
            amountMinor: Long,
        ): PaymentStart? {
            val scheme = reading.scheme ?: return null
            val context = availability.context ?: return null
            val identity = availability.identity ?: return null
            if (base == null || reading.blocked != null || amountMinor !in 1..reading.limitMinor) return null
            if (base.requestedAmountMinor != amountMinor || base.allocation != null || base.currency.code != scheme.currency) return null
            return base.withMealVoucher(scheme, context, identity)
        }

        /** Longest merchant reference accepted, in characters (Adyen's limit for `merchantReference`). */
        const val MAX_REFERENCE_LENGTH = 80

        /**
         * The longest a payment link may work: Adyen's 70 days, less a few minutes, so a clock slightly ahead of
         * Adyen's cannot ask for more.
         */
        val MAX_LINK_LIFETIME: Duration = Duration.ofDays(70).minusMinutes(5)

        /** Chosen options a split does not carry on every tender, which the operator turns off before splitting. */
        private val SPLIT_BLOCKERS =
            setOf(CardFeature.TIP_ON_RECEIPT, CardFeature.TERMINAL_TIP, CardFeature.GIVING, CardFeature.SPECIAL_ENTRY)

        /** The card features a split's first tender keeps of its checkout: card saving and the issuer's partial approval. */
        internal val SPLIT_CARRIES: Set<CardFeature> = setOf(CardFeature.TOKENIZATION, CardFeature.PARTIAL_AUTHORISATION)

        /**
         * The card features a gift-card or meal-voucher tender keeps of the tender it pays: its allocation and partial
         * approval, which the stored value then decides again.
         */
        internal val STORED_VALUE_CARRIES: Set<CardFeature> = setOf(CardFeature.ALLOCATION, CardFeature.PARTIAL_AUTHORISATION)
    }
}

/**
 * Whether meal-voucher tenders can be offered, from settings and verified discovery
 * ([app.minimpos.app.terminal.WalletAvailability.mealVoucherSchemes]).
 *
 * @property configured Whether the merchant confirmed voucher onboarding ([PaymentSettings.mealVouchers]).
 * @property schemes The verified store's market for the sale currency, or an offline demo's choices; empty when none.
 * @property context The verified destination/account the voucher is sent on; null before discovery.
 * @property identity Fingerprint of that checked setup; null before discovery.
 * @property simulated Whether this is an offline simulator demonstration, which establishes no eligibility.
 * @property accountSelection Whether the app selects the Brazilian voucher account
 *   ([PaymentSettings.mealVoucherAccountSelection]).
 */
data class MealVoucherAvailability(
    val configured: Boolean = false,
    val schemes: List<MealVoucherScheme> = emptyList(),
    val context: PaymentContext? = null,
    val identity: String? = null,
    val simulated: Boolean = false,
    val accountSelection: Boolean = false,
)

/** Why a meal-voucher tender cannot be used now, in the order [Checkout.mealVoucher] checks. */
enum class MealVoucherBlock {
    /** The merchant has not confirmed voucher onboarding. */
    NOT_CONFIGURED,

    /** No verified store market on a supporting destination for this currency. */
    NO_MARKET,

    /** Brazilian vouchers are chosen on the terminal's own screen: pay by card and let the shopper choose there. */
    TERMINAL_SELECTS,

    /** The market's vouchers cannot be used today (Titres-restaurant on Sundays). */
    CLOSED_TODAY,

    /** The sale was paid on another setup than the verified store's. */
    CHANGED_SETUP,

    /** An earlier tender is unresolved; check it first. */
    UNRESOLVED,

    /** Nothing a voucher may pay is left: no eligible items, or the market's limit was reached. */
    NOTHING_ELIGIBLE,
}

/**
 * What a meal-voucher tender may do now ([Checkout.mealVoucher]).
 *
 * @property scheme The market used; null when none is available.
 * @property schemes Markets the operator may choose between (several only for an offline demo).
 * @property limitMinor Most the voucher may collect, in minor units; 0 when it cannot be used.
 * @property blocked Why it cannot be used; null when it can.
 */
data class MealVoucherReading(
    val scheme: MealVoucherScheme?,
    val schemes: List<MealVoucherScheme>,
    val limitMinor: Long,
    val blocked: MealVoucherBlock?,
)

/**
 * A way to pay a checkout: on the terminal, by payment link, with a scanned wallet code, or with a saved card (Charge token).
 *
 * @property carries The checkout's card features a payment by this tender keeps: its start leaves the others out
 *   ([PaymentStart.carrying]) and its [TenderCeremony] confirms what that drops of what the shopper would be offered.
 */
enum class Tender(
    val carries: Set<CardFeature>,
) {
    /** Card on the terminal, possibly with MOTO or MKE entry. */
    TERMINAL(CardFeature.entries.toSet()),

    /** A payment link the shopper pays on Adyen's page; it can save the card. */
    LINK(setOf(CardFeature.TOKENIZATION)),

    /** A shopper-presented wallet code scanned at checkout; it can save the card. */
    WALLET(setOf(CardFeature.TOKENIZATION)),

    /** A card saved for the shopper reference, charged through Checkout with the shopper not present. */
    TOKEN(emptySet()),
}

/** What a tender leaves out of a sale that the shopper would otherwise be offered, see [Checkout.ceremony]. */
enum class DroppedOption {
    /** Tipping on the receipt or on the terminal. */
    TIP,

    /** The Adyen Giving charity donation invitation. */
    DONATION,
}

/**
 * What must happen, in order, before a checkout is paid with one tender ([Checkout.ceremony]).
 *
 * @property drops What the tender leaves out, which the operator confirms first; empty when nothing is lost.
 * @property specialEntryWarning Whether the MOTO/MKE fraud and liability warning is confirmed next.
 * @property managerApproval Whether Manager approval is asked for last, which the operation checks again before sending.
 */
data class TenderCeremony(
    val drops: Set<DroppedOption>,
    val specialEntryWarning: Boolean,
    val managerApproval: Boolean,
)
