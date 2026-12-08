package app.minimpos.app.history

import app.minimpos.app.data.db.RefundEntity
import app.minimpos.app.data.db.RefundRoute
import app.minimpos.app.data.db.RefundStatus
import app.minimpos.app.data.db.SaleEntity
import app.minimpos.app.data.db.SaleKind
import app.minimpos.app.data.db.SaleRoute
import app.minimpos.app.data.db.SaleStatus
import app.minimpos.app.data.db.SaleTenderEntity
import app.minimpos.app.data.db.SaleWithLines
import app.minimpos.app.data.db.TenderKind
import app.minimpos.app.data.db.route
import app.minimpos.app.data.repo.ItemReturnPlan
import app.minimpos.app.data.repo.RefundBalance
import app.minimpos.app.data.repo.RefundedLine
import app.minimpos.app.data.repo.TenderAllocation
import app.minimpos.app.data.repo.TenderAllocationJson
import app.minimpos.core.codec.RefundQrPayload
import app.minimpos.core.giftcard.GiftCardOperation
import app.minimpos.core.giftcard.GiftCardProvider
import app.minimpos.core.ids.Ids
import app.minimpos.core.payment.PaymentContext
import app.minimpos.core.refund.RefundCalculator
import app.minimpos.core.refund.RefundableLine
import app.minimpos.core.voucher.MealVoucherScheme
import app.minimpos.core.voucher.VoucherRefund
import app.minimpos.terminal.client.RefundParams
import app.minimpos.terminal.client.TerminalClient
import java.math.BigInteger
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

/** Why a payment cannot be refunded. */
enum class RefundInvalidReason {
    /** The scanned code is not a Mini mPOS refund code, or the sale no longer exists. */
    NOT_A_RECEIPT,

    /**
     * The sale was not approved, or the terminal gave no transaction ID or no time stamp (an XML date-time with a time
     * zone) for it, so a reversal could not refer to it.
     */
    NOT_REFUNDABLE,

    /** Everything has already been refunded from this terminal. */
    FULLY_REFUNDED,

    /**
     * It is a pre-authorisation that has not been captured yet, so nothing was charged; until it is captured the app
     * can only cancel it, from history ([PaymentAction.CANCEL]).
     */
    PRE_AUTHORISATION,

    /**
     * It was taken for tipping on the receipt and its tip has not been captured yet; until then it can only be
     * cancelled, from history ([PaymentAction.CANCEL]).
     */
    AWAITING_TIP,

    /**
     * The scanned code is of a saved-card charge that is not in this device's history (taken on another device, or
     * cleared). It is refunded through the Checkout API, which needs the original payment context only the charging
     * device's history has, so it is refunded there or in the Customer Area, never with a terminal reversal.
     */
    CHARGED_ELSEWHERE,

    /**
     * Only meal vouchers whose network supports no refunds (Titres-restaurant through Conecs) paid what is left, so
     * nothing can be returned through the app; staff offer store credit or another remedy instead, never cash.
     */
    VOUCHER_NOT_REFUNDABLE,
}

/** What the operator chose to refund of a [RefundablePayment]. */
sealed interface RefundChoice {
    /** Only the outstanding tenders of the stored item selection, in their original amounts. */
    data object ContinueItems : RefundChoice

    /** Everything that is left: a full reversal when nothing was refunded before, else the remaining amount. */
    data object Everything : RefundChoice

    /**
     * Items of a sale taken on this terminal; each line's share of its gross total is refunded.
     *
     * @property selection Units to refund per sale line ID; unknown lines are ignored and quantities are capped at what
     *   is left of each line.
     */
    data class Items(
        val selection: Map<Long, Int>,
    ) : RefundChoice

    /**
     * An amount typed in.
     *
     * @property minor The amount in minor units of the payment's currency.
     */
    data class Amount(
        val minor: Long,
    ) : RefundChoice
}

/** Whether a payment can be refunded. */
sealed interface Refundability {
    /**
     * It can.
     *
     * @property payment The payment, with what is left to refund.
     */
    data class Refundable(
        val payment: RefundablePayment,
    ) : Refundability

    /**
     * It cannot.
     *
     * @property reason Why.
     */
    data class NotRefundable(
        val reason: RefundInvalidReason,
    ) : Refundability
}

/**
 * A ready referenced refund: what the refund screen chose, checked and priced by [RefundablePayment.request].
 *
 * @property saleId The local sale being refunded, or null for a payment known only from its receipt QR code.
 * @property originalTransactionId POITransactionID of the payment to refund.
 * @property originalTimestamp Its POITransactionID time stamp, as the terminal expects it back.
 * @property originalReference Merchant reference of the payment, for the refund receipt; null if unknown.
 * @property currency ISO 4217 code of the payment.
 * @property amountMinor Amount to refund in minor units; positive, and the whole remaining amount for [full].
 * @property full A full reversal of the original payment (only when nothing was refunded before), sent without an
 *   amount.
 * @property merchantReference The refund's own merchant reference, such as `R-260930-145811-VQ45`.
 * @property lines The items refunded, for an item refund; empty for an amount or full refund.
 * @property cancellation Whether this full reversal cancels a pre-authorisation ([RefundablePayment.cancellation])
 *   rather than refunding a sale.
 * @property expectedContext Original locally recorded destination; null for a reviewed foreign receipt.
 * @property checkout Whether the refund goes through Adyen's Checkout API rather than a terminal (a saved-card charge).
 * @throws IllegalArgumentException if [amountMinor] is not positive.
 * @property tenderId Original local tender identity; null for legacy, Checkout or foreign payments.
 * @property surchargeMinor Surcharge included in the returned amount; null for unknown allocations.
 * @property tipMinor Tip included in the returned amount; null for unknown allocations.
 * @property reviewedRefunds Prior return identities/statuses used for review; null for foreign receipts or hold cancellations.
 * @property cash Whether this leg hands cash back for a cash tender ([originalTransactionId] is then the tender's ID).
 * @property itemPlan Durable item selection shared across a multi-leg return; null for independent requests.
 */
data class RefundStart(
    val saleId: String?,
    val originalTransactionId: String,
    val originalTimestamp: String,
    val originalReference: String?,
    val currency: String,
    val amountMinor: Long,
    val full: Boolean,
    val merchantReference: String,
    val lines: List<RefundedLine> = emptyList(),
    val cancellation: Boolean = false,
    /** Original locally recorded destination; null for an independently reviewed foreign receipt. */
    val expectedContext: PaymentContext? = null,
    /** True for a saved-card charge ([app.minimpos.app.data.db.SaleEntity.savedCard]), which has no terminal reversal. */
    val checkout: Boolean = false,
    /** Original tender identity; null for legacy single-tender, Checkout or foreign payments. */
    val tenderId: String? = null,
    /** Surcharge included in the refund amount; null for an unknown component. */
    val surchargeMinor: Long? = null,
    /** Tip included in the refund amount; null for an unknown component. */
    val tipMinor: Long? = null,
    /** Prior returns at review, rechecked atomically before storing this request; never needed to replay a refund. */
    val reviewedRefunds: Map<String, RefundStatus>? = null,
    /** Cash handed back locally for a cash tender; never sent to a terminal. */
    val cash: Boolean = false,
    val itemPlan: ItemReturnPlan? = null,
) {
    init {
        require(amountMinor > 0) { "Refund amount must be positive" }
    }

    /** How this refund is sent: cash handed back, through the Checkout API for a saved-card charge, else on the terminal. */
    val route: RefundRoute
        get() =
            when {
                cash -> RefundRoute.CASH
                checkout -> RefundRoute.CHECKOUT
                else -> RefundRoute.TERMINAL
            }

    /** The Terminal API reversal: a full one is sent without amount and currency, a partial one in minor units. */
    fun params(): RefundParams =
        RefundParams(
            originalTransactionId = originalTransactionId,
            originalTimestamp = originalTimestamp,
            merchantReference = merchantReference,
            amountMinor = if (full) null else amountMinor,
            currency = if (full) null else currency,
        )
}

/**
 * A payment that can be refunded, from the local history or only from its receipt QR code, and the one set of rules
 * for refunding it: whether it can be refunded at all ([check], [find]), what is left, what a [RefundChoice] refunds,
 * the refund request itself ([request]) and the refund QR code printed on the sale's receipt ([qrCode]). It also holds
 * the rule for payments that only hold their amount ([PaymentStanding.held]: pre-authorisations and sales awaiting a
 * tip), which are not refunded until they are captured but can be cancelled ([cancellation]). Whether a stored sale
 * offers either is [PaymentAction.REFUND] or [PaymentAction.CANCEL] in its [actions].
 *
 * A payment can be refunded when it was approved and the terminal gave a transaction ID and a time stamp that a
 * reversal can send back, and something is left to refund. Its amount is the sale's as it stands (with the tip, or what
 * was captured, see [app.minimpos.app.data.db.SaleEntity.amountMinor]). Pure: callers look the sale up themselves.
 *
 * @property transactionId Its POITransactionID.
 * @property timestamp Its POITransactionID time stamp, as sent back in the reversal request.
 * @property createdAt When it was paid.
 * @property amountMinor The amount paid (with any tip, or what was captured), in minor units of [currency].
 * @property currency ISO 4217 code of the payment.
 * @property reference Its merchant reference, if known.
 * @property local The sale on this terminal, or null for a payment known only from its QR code (its items and earlier
 *   refunds are then unknown, so it cannot be refunded by item).
 * @property tender Original tender this reading returns to; null for the whole sale or a legacy single payment.
 */
class RefundablePayment private constructor(
    val transactionId: String,
    val timestamp: String,
    val createdAt: Instant,
    val amountMinor: Long,
    val currency: String,
    val reference: String?,
    val local: SaleWithLines?,
    val tender: SaleTenderEntity? = null,
) {
    /** The sale's return balance; null for a payment known only from its QR code. */
    private val balance = local?.let(::RefundBalance)

    /** A split selection still awaiting one or more legs; a pending or unknown leg is checked, never repeated. */
    val unfinishedItems get() = balance?.unfinished

    /** This tender's share of [balance]; null for the whole sale. */
    private val tenderReturns = tender?.let { balance?.of(it) }

    private val matchingRefunds: List<RefundEntity> get() = tenderReturns?.returns ?: balance?.returns.orEmpty()

    /**
     * One reading per original tender that money can be returned to, in payment order: approved cards with a
     * referenceable transaction and recorded cash. Empty for a legacy single payment, a manual capture, a payment known
     * only from its QR code, and for a tender's own reading.
     */
    val legs: List<RefundablePayment> =
        if (tender != null || local == null || local.sale.manualCapture) {
            emptyList()
        } else {
            local.tenders
                .filter { it.approved }
                .sortedBy { it.sequence }
                .mapNotNull { fromTender(local, it) }
        }

    /** Already refunded from this terminal; 0 when the sale is not [local]. */
    val refundedMinor: Long get() = tenderReturns?.acceptedMinor ?: balance?.acceptedMinor ?: 0

    /** Possibly sent returns reserve their original balance until resolved. */
    val reservedMinor: Long get() = tenderReturns?.reservedMinor ?: balance?.reservedMinor ?: 0

    /** Original surcharge component; null when unreported or historical. */
    val surchargeMinor: Long? get() = tender?.surchargeMinor ?: local?.sale?.amountSurchargeMinor.takeIf { tender == null }

    /** Original tip component; null when unknown. */
    val tipMinor: Long? get() = tender?.tipMinor ?: local?.sale?.tipMinor.takeIf { tender == null }

    /** Original purchase component, excluding reported tip, fee and cashback; null if fee is unknown. */
    val purchaseMinor: Long? get() = surchargeMinor?.let { (amountMinor - it - (tipMinor ?: 0)).coerceAtLeast(0) }

    /** Whether this reading returns cash handed back locally rather than reversing a card transaction. */
    val cash: Boolean get() = tender?.kind == TenderKind.CASH

    /** What can still be refunded, never negative; for a split sale also no more than its tenders can return. */
    val remainingMinor: Long get() = remaining()

    private fun remaining(): Long {
        val own = (tenderReturns?.remainingMinor ?: (amountMinor - refundedMinor - reservedMinor)).coerceAtLeast(0)
        val total = balance?.remainingMinor?.coerceAtLeast(0) ?: return own
        val tenders = if (legs.isEmpty()) total else legs.fold(0L) { sum, leg -> Math.addExact(sum, leg.remaining()) }
        return minOf(own, total, tenders)
    }

    /** The sale's lines with what is left of each, in cart order; empty when the sale is not [local]. */
    val lines: List<RefundableLine> = balance?.lines.orEmpty()

    private val linesById = lines.associateBy { it.lineId }

    /**
     * Whether items can be chosen, which needs the [local] sale; not for a captured pre-authorisation, whose capture can
     * differ from its item.
     */
    val itemsKnown: Boolean get() = local?.sale?.kind == SaleKind.SALE && tender == null

    /** How much [choice] refunds, in minor units; items are apportioned by [RefundCalculator.amountFor]. */
    fun amountFor(choice: RefundChoice): Long =
        when (choice) {
            RefundChoice.ContinueItems -> {
                unfinishedItems
                    ?.takeUnless { it.unresolved }
                    ?.outstanding
                    ?.values
                    ?.sum() ?: 0
            }

            RefundChoice.Everything -> {
                remainingMinor
            }

            is RefundChoice.Items -> {
                RefundCalculator.amountFor(lines, choice.selection, remainingMinor)
            }

            is RefundChoice.Amount -> {
                choice.minor
            }
        }

    /** Whether [choice] refunds more than 0 and no more than what is left. */
    fun isValid(choice: RefundChoice): Boolean = amountFor(choice) in 1..remainingMinor

    /** [quantity] units of line [lineId] capped at what is left of it; null for a line the sale does not have. */
    fun cappedQuantity(
        lineId: Long,
        quantity: Int,
    ): Int? = linesById[lineId]?.let { quantity.coerceIn(0, it.remainingQuantity) }

    /**
     * The refund of [choice], or null when it is not [isValid]. Its merchant reference is generated from [now] in
     * [zone] with "R" after [referencePrefix] (just "R" without one). Choosing [RefundChoice.Everything] before anything
     * was refunded is a full reversal; refunded items carry their apportioned share of the line.
     */
    fun request(
        choice: RefundChoice,
        referencePrefix: String,
        now: Instant,
        zone: ZoneId,
    ): RefundStart? {
        if (!isValid(choice)) return null
        val prefix = referencePrefix.trim().let { if (it.isEmpty()) "R" else "$it-R" }
        val amount = amountFor(choice)
        val components = componentsFor(amount)
        return RefundStart(
            saleId = local?.sale?.id,
            originalTransactionId = transactionId,
            originalTimestamp = timestamp,
            originalReference = reference,
            currency = currency,
            amountMinor = amountFor(choice),
            full =
                choice == RefundChoice.Everything && refundedMinor == 0L && reservedMinor == 0L && local != null &&
                    (tender?.cashBackMinor ?: local.sale.cashBackMinor ?: 0) == 0L && amount == amountMinor,
            merchantReference = Ids.transactionReference(prefix, now, zone),
            lines = (choice as? RefundChoice.Items)?.let(::refundedLines).orEmpty(),
            expectedContext = if (cash) null else tender?.context ?: local?.sale?.context,
            checkout = local?.sale?.route == SaleRoute.SAVED_CARD,
            cash = cash,
            tenderId = tender?.id,
            surchargeMinor = components?.first,
            tipMinor = components?.second,
            reviewedRefunds = local?.refunds?.filter { it.status != RefundStatus.FAILED }?.associate { it.id to it.status },
        )
    }

    /**
     * The automatic proposal of what each of [legs] returns of [choice], by leg tender ID: units chosen for return go
     * first to the tenders that paid for them, and the rest is shared across every leg in proportion to what it can
     * still return, minor-unit remainders to the earliest legs. Never more than a leg can return; empty without legs.
     */
    fun proposal(choice: RefundChoice): Map<String, Long> {
        if (legs.isEmpty() || !isValid(choice)) return emptyMap()
        if (choice == RefundChoice.ContinueItems) return unfinishedItems?.outstanding.orEmpty()
        val amount = amountFor(choice)
        val balances = legs.associate { checkNotNull(it.tender).id to it.remainingMinor }
        val earmarked = (choice as? RefundChoice.Items)?.let { earmarks(it, balances, amount) }.orEmpty()
        val left = Math.subtractExact(amount, earmarked.values.sum())
        val open = balances.mapValues { (id, balance) -> balance - (earmarked[id] ?: 0) }
        val shared = proportional(left, open)
        return balances.keys.associateWith { (earmarked[it] ?: 0) + (shared[it] ?: 0) }
    }

    /** Whether [allocation] returns exactly what [choice] refunds, each leg within what it can still return. */
    fun allocationValid(
        choice: RefundChoice,
        allocation: Map<String, Long>,
    ): Boolean {
        if (legs.isEmpty() || !isValid(choice)) return false
        if (choice == RefundChoice.ContinueItems) return allocation == unfinishedItems?.outstanding
        if (unfinishedItems != null) return false
        val known = legs.associateBy { checkNotNull(it.tender).id }
        if (!known.keys.containsAll(allocation.keys)) return false
        val total = allocation.values.fold(0L) { sum, minor -> Math.addExact(sum, minor) }
        return total == amountFor(choice) && allocation.all { (id, minor) -> minor in 0..checkNotNull(known[id]).remainingMinor }
    }

    /**
     * The return of [choice] as one request per original tender with a positive amount in [allocation] (a [proposal],
     * possibly adjusted by staff), in payment order; null unless [allocationValid]. Each card leg reverses its own
     * transaction in its own original context (fully, when [choice] is everything that tender ever collected); a cash
     * leg is handed back locally. Multi-leg item returns carry one durable plan, and every leg carries the same review
     * snapshot. Without [legs] this is the single [request].
     */
    fun requests(
        choice: RefundChoice,
        allocation: Map<String, Long>,
        referencePrefix: String,
        now: Instant,
        zone: ZoneId,
    ): List<RefundStart>? {
        if (legs.isEmpty()) return request(choice, referencePrefix, now, zone)?.let(::listOf)
        if (!allocationValid(choice, allocation)) return null
        val lines = (choice as? RefundChoice.Items)?.let(::refundedLines).orEmpty()
        val reviewed = local?.refunds?.filter { it.status != RefundStatus.FAILED }?.associate { it.id to it.status }
        val chosen = legs.filter { (allocation[checkNotNull(it.tender).id] ?: 0) > 0 }
        val plan =
            when {
                choice == RefundChoice.ContinueItems -> unfinishedItems?.plan
                lines.isNotEmpty() && chosen.size > 1 -> ItemReturnPlan(Uuid.random().toString(), lines, allocation.filterValues { it > 0 })
                else -> null
            }
        return chosen.map { leg ->
            val minor = checkNotNull(allocation[checkNotNull(leg.tender).id])
            val start = checkNotNull(leg.request(RefundChoice.Amount(minor), referencePrefix, now, zone))
            start.copy(
                full = !leg.cash && choice == RefundChoice.Everything && leg.whole(minor),
                lines = if (plan == null) lines else emptyList(),
                itemPlan = plan,
                reviewedRefunds = reviewed,
            )
        }
    }

    /** Whether returning [minor] reverses everything this card leg collected, which a full reversal sends. */
    private fun whole(minor: Long): Boolean = tenderReturns?.whole(minor) == true

    /** Shares of chosen units' gross for the item tenders that paid for them, within balances and [amount]. */
    private fun earmarks(
        choice: RefundChoice.Items,
        balances: Map<String, Long>,
        amount: Long,
    ): Map<String, Long> {
        val record = local ?: return emptyMap()
        val itemTenders =
            legs.mapNotNull { leg ->
                val tender = checkNotNull(leg.tender)
                (TenderAllocationJson.decode(tender.allocationJson) as? TenderAllocation.Items)?.let {
                    Triple(tender.id, it, balance?.returnedUnits(tender).orEmpty())
                }
            }
        val earmarks = mutableMapOf<String, Long>()
        var left = amount
        record.sortedLines.forEach { line ->
            val available = linesById.getValue(line.id)
            var units = (choice.selection[line.id] ?: 0).coerceIn(0, available.remainingQuantity)
            var counted = available.refundedQuantity
            var previouslySelected =
                (
                    counted -
                        itemTenders.sumOf { (_, items, returned) ->
                            minOf(returned[line.id] ?: 0, items.lines.filter { it.position == line.position }.sumOf { it.quantity })
                        }
                ).coerceAtLeast(0)
            itemTenders.forEach { (id, items, returned) ->
                val paid = items.lines.filter { it.position == line.position }.sumOf { it.quantity }
                val unreturned = (paid - (returned[line.id] ?: 0)).coerceAtLeast(0)
                val consumed = minOf(previouslySelected, unreturned)
                previouslySelected -= consumed
                val taken = minOf(units, unreturned - consumed)
                if (taken > 0) {
                    val share = RefundCalculator.lineAmount(RefundableLine(line.id, line.quantity, counted, line.grossMinor), taken)
                    val granted = minOf(share, left, (balances[id] ?: 0) - (earmarks[id] ?: 0)).coerceAtLeast(0)
                    earmarks[id] = (earmarks[id] ?: 0) + granted
                    left -= granted
                    units -= taken
                    counted += taken
                }
            }
        }
        return earmarks
    }

    /** Return purchase first, then tip, then surcharge; unknown prior allocations keep the breakdown unknown. */
    private fun componentsFor(amount: Long): Pair<Long, Long>? {
        val fee = surchargeMinor ?: return null
        if (matchingRefunds.any { it.surchargeMinor == null || it.tipMinor == null }) return null
        val feeLeft = (fee - matchingRefunds.fold(0L) { sum, refund -> Math.addExact(sum, refund.surchargeMinor ?: 0) }).coerceAtLeast(0)
        val tipLeft =
            (
                (tipMinor ?: 0) -
                    matchingRefunds.fold(
                        0L,
                    ) { sum, refund -> Math.addExact(sum, refund.tipMinor ?: 0) }
            ).coerceAtLeast(0)
        val purchaseLeft = (amountMinor - refundedMinor - reservedMinor - feeLeft - tipLeft).coerceAtLeast(0)
        val afterPurchase = (amount - purchaseLeft).coerceAtLeast(0)
        val tip = minOf(afterPurchase, tipLeft)
        return minOf(afterPurchase - tip, feeLeft) to tip
    }

    /** Surcharge included in the selected return, or null when its allocation is unknown. */
    fun surchargeFor(choice: RefundChoice): Long? = componentsFor(amountFor(choice))?.first

    /** Tip included in the selected return, or null when its allocation is unknown. */
    fun tipFor(choice: RefundChoice): Long? = componentsFor(amountFor(choice))?.second

    /** Surcharge returned across [legs] as [allocation] shares them; null when any leg's breakdown is unknown. */
    fun surchargeFor(allocation: Map<String, Long>): Long? = legComponents(allocation) { it.first }

    /** Tip returned across [legs] as [allocation] shares them; null when any leg's breakdown is unknown. */
    fun tipFor(allocation: Map<String, Long>): Long? = legComponents(allocation) { it.second }

    private fun legComponents(
        allocation: Map<String, Long>,
        part: (Pair<Long, Long>) -> Long,
    ): Long? =
        legs.fold(0L as Long?) { sum, leg ->
            val minor = allocation[checkNotNull(leg.tender).id] ?: 0
            if (minor == 0L) sum else leg.componentsFor(minor)?.let { components -> sum?.let { Math.addExact(it, part(components)) } }
        }

    private fun refundedLines(choice: RefundChoice.Items): List<RefundedLine> =
        local?.sortedLines.orEmpty().mapNotNull { line ->
            val available = linesById.getValue(line.id)
            val quantity = (choice.selection[line.id] ?: 0).coerceIn(0, available.remainingQuantity)
            if (quantity == 0) return@mapNotNull null
            val share = RefundCalculator.lineAmount(available, quantity)
            RefundedLine(line.id, line.name, quantity, line.unitPriceMinor, share, line.taxRateMilliPercent)
        }

    /** Deciding whether payments can be refunded, and pre-authorisations cancelled. */
    companion object {
        /**
         * Whether the stored sale [record] can be refunded: a pre-authorisation or a tip-on-receipt sale only once it
         * is [PaymentStanding.captured], up to the amount captured.
         */
        fun check(record: SaleWithLines): Refundability {
            val sale = record.sale
            val uncaptured = sale.manualCapture && !sale.standing.captured
            return when {
                uncaptured && sale.kind == SaleKind.PRE_AUTHORISATION -> {
                    Refundability.NotRefundable(RefundInvalidReason.PRE_AUTHORISATION)
                }

                uncaptured -> {
                    Refundability.NotRefundable(RefundInvalidReason.AWAITING_TIP)
                }

                else -> {
                    eligible(record)?.let(::refundable) ?: Refundability.NotRefundable(
                        if (record.tenders.any { it.approved } && record.tenders.filter { it.approved }.all(::voucherOnly)) {
                            RefundInvalidReason.VOUCHER_NOT_REFUNDABLE
                        } else {
                            RefundInvalidReason.NOT_REFUNDABLE
                        },
                    )
                }
            }
        }

        /**
         * The cancellation of [record], a payment that still only holds its amount ([PaymentStanding.held]: a
         * pre-authorisation or a sale awaiting its tip), or null when it cannot be cancelled ([cancellable]). It is a
         * full reversal (no amount, so Adyen releases the whole hold, or refunds it in full if it was captured in the
         * meantime), with a merchant reference generated from [now] in [zone] with "C" after [referencePrefix].
         */
        fun cancellation(
            record: SaleWithLines,
            referencePrefix: String,
            now: Instant,
            zone: ZoneId,
        ): RefundStart? {
            val payment = eligible(record)?.takeIf { record.sale.standing.held } ?: return null
            val prefix = referencePrefix.trim().let { if (it.isEmpty()) "C" else "$it-C" }
            return RefundStart(
                saleId = record.sale.id,
                originalTransactionId = payment.transactionId,
                originalTimestamp = payment.timestamp,
                originalReference = payment.reference,
                currency = payment.currency,
                amountMinor = record.sale.heldMinor,
                full = true,
                merchantReference = Ids.transactionReference(prefix, now, zone),
                cancellation = true,
                expectedContext = record.sale.context,
            )
        }

        /**
         * Whether [record] can be cancelled: it is [PaymentStanding.held] (so not captured, and no cancellation was
         * accepted yet) and the terminal gave the transaction details a reversal refers to.
         */
        internal fun cancellable(record: SaleWithLines): Boolean = record.sale.standing.held && eligible(record) != null

        /**
         * Whether the payment to refund can be refunded: the stored sale [record] when there is one (a scanned code of a
         * sale taken on this terminal should be looked up first, so its items and earlier refunds are known), else the
         * payment described by the scanned [qr] code.
         */
        fun find(
            record: SaleWithLines?,
            qr: RefundQrPayload?,
        ): Refundability =
            when {
                record != null -> {
                    check(record)
                }

                qr != null && isCheckoutTransaction(qr.transactionId) -> {
                    Refundability.NotRefundable(RefundInvalidReason.CHARGED_ELSEWHERE)
                }

                qr != null -> {
                    refundable(
                        RefundablePayment(
                            qr.transactionId,
                            TerminalClient.formatTimestamp(qr.timestamp),
                            qr.timestamp,
                            qr.amountMinor,
                            qr.currency,
                            qr.reference,
                            null,
                        ),
                    )
                }

                else -> {
                    Refundability.NotRefundable(RefundInvalidReason.NOT_A_RECEIPT)
                }
            }

        /**
         * The refund QR code content for [record]'s receipt, or null when the sale cannot be refunded with one (nothing
         * was charged: it was not approved, or it still holds its amount, or its transaction ID cannot be carried in the
         * code). Captured pre-authorisations get one for what was captured. A saved-card charge's code carries its
         * Checkout transaction ID ([isCheckoutTransaction]), so it is refunded from this device's history through the
         * Checkout API. Printed whether or not something is left to refund.
         */
        fun qrCode(record: SaleWithLines): String? {
            val sale = record.sale
            if (!sale.standing.charged) return null
            val whole = eligible(record) ?: return null
            // A split sale's code identifies its first card; History returns the others, and cash is never in a code.
            val payment = if (whole.legs.isEmpty()) whole else whole.legs.firstOrNull { !it.cash } ?: return null
            // Eligibility already requires a time stamp with a time zone, so it is one instant.
            val instant = checkNotNull(TerminalClient.instantOf(payment.timestamp))
            return runCatching {
                RefundQrPayload(payment.transactionId, instant, payment.amountMinor, payment.currency, payment.reference).encode()
            }.getOrNull()
        }

        /**
         * Whether [transactionId] is a saved-card charge's: Checkout payments have no terminal tender, so their stored
         * POITransactionID is only the separator and the PSP reference (`.<pspReference>`).
         */
        fun isCheckoutTransaction(transactionId: String): Boolean = transactionId.startsWith(".")

        /**
         * Reads one original approved tender: a card (or a gift card whose provider takes refunds, or a meal voucher
         * whose market supports refunds to the original voucher) with a valid
         * transaction timestamp, referenced by its transaction, or recorded cash, referenced locally by its tender ID
         * and recording time; null when it cannot safely be referenced.
         */
        internal fun fromTender(
            record: SaleWithLines,
            tender: SaleTenderEntity,
        ): RefundablePayment? {
            if (record.sale.cashout || tender.status != SaleStatus.APPROVED) return null
            // Adyen documents payments only for local gift cards: their value is never returned through the app.
            if (tender.giftCard?.let { GiftCardProvider.valueOf(it) }?.supports(GiftCardOperation.REFUND) == false) return null
            // Titres-restaurant (Conecs) refunds are not supported; other vouchers return only to the original voucher.
            if (!refundableCashback(tender.requestedCashBackMinor, tender.cashBackMinor)) return null
            if (MealVoucherScheme.stored(tender.mealVoucher)?.refund == VoucherRefund.NONE) return null
            val cash = tender.kind == TenderKind.CASH
            val transaction = (if (cash) tender.id else tender.poiTransactionId) ?: return null
            val timestamp =
                if (cash) {
                    Instant.ofEpochMilli(tender.createdAt).toString()
                } else {
                    tender.poiTimestamp?.takeIf { TerminalClient.instantOf(it) != null } ?: return null
                }
            val amount = tender.authorisedMinor ?: return null
            return RefundablePayment(
                transaction,
                timestamp,
                Instant.ofEpochMilli(tender.createdAt),
                (amount - (tender.cashBackMinor ?: 0)).coerceAtLeast(0),
                record.sale.currency,
                record.sale.merchantReference,
                record,
                tender,
            )
        }

        private fun eligible(record: SaleWithLines): RefundablePayment? {
            val sale = record.sale
            if (sale.sample || sale.cashout) return null
            if (!cashbackRefundKnown(sale)) return null
            if (sale.status == SaleStatus.APPROVED && !sale.manualCapture && record.tenders.any { it.approved }) {
                val first =
                    record.tenders
                        .filter { it.approved }
                        .sortedBy { it.sequence }
                        .firstNotNullOfOrNull { fromTender(record, it) }
                return first?.let {
                    RefundablePayment(
                        it.transactionId,
                        it.timestamp,
                        Instant.ofEpochMilli(sale.createdAt),
                        sale.amountMinor - (sale.cashBackMinor ?: 0),
                        sale.currency,
                        sale.merchantReference,
                        record,
                    )
                }
            }
            val transactionId = sale.poiTransactionId
            val timestamp = sale.poiTimestamp?.takeIf { TerminalClient.instantOf(it) != null }
            if (sale.status != SaleStatus.APPROVED || transactionId == null || timestamp == null) return null
            return RefundablePayment(
                transactionId,
                timestamp,
                Instant.ofEpochMilli(sale.createdAt),
                sale.amountMinor - (sale.cashBackMinor ?: 0),
                sale.currency,
                sale.merchantReference,
                record,
            )
        }

        private fun voucherOnly(tender: SaleTenderEntity): Boolean =
            MealVoucherScheme.stored(tender.mealVoucher)?.refund == VoucherRefund.NONE

        /** Whether [tender] is a meal voucher whose value the app never returns ([VoucherRefund.NONE]). */
        fun keepsVoucherValue(tender: SaleTenderEntity): Boolean = tender.approved && voucherOnly(tender)

        private fun refundable(payment: RefundablePayment): Refundability =
            if (payment.remainingMinor > 0) {
                Refundability.Refundable(payment)
            } else {
                Refundability.NotRefundable(RefundInvalidReason.FULLY_REFUNDED)
            }
    }
}

/**
 * [amount] shared across [weights] (non-negative, by key) in proportion to each weight, rounded down, with the
 * minor-unit remainders given one each to the earliest keys that can take more; never more than a key's weight.
 */
internal fun proportional(
    amount: Long,
    weights: Map<String, Long>,
): Map<String, Long> {
    val total = weights.values.fold(0L) { sum, weight -> Math.addExact(sum, weight.coerceAtLeast(0)) }
    if (amount <= 0 || total == 0L) return emptyMap()
    val target = minOf(amount, total)
    val shares =
        weights
            .mapValues { (_, weight) ->
                BigInteger
                    .valueOf(target)
                    .multiply(BigInteger.valueOf(weight.coerceAtLeast(0)))
                    .divide(BigInteger.valueOf(total))
                    .toLong()
            }.toMutableMap()
    var left = target - shares.values.sum()
    for (key in weights.keys) {
        if (left == 0L) break
        if (shares.getValue(key) < weights.getValue(key)) {
            shares[key] = shares.getValue(key) + 1
            left--
        }
    }
    return shares
}

// An absent or inconsistent reported cash component cannot establish a merchandise refund balance.
private fun refundableCashback(
    requested: Long?,
    approved: Long?,
): Boolean = requested == null || (approved != null && approved in 0..requested)

// A cash request also needs the actual card charge before a referenced merchandise return is safe.
private fun cashbackRefundKnown(sale: SaleEntity): Boolean =
    refundableCashback(sale.requestedCashBackMinor, sale.cashBackMinor) &&
        (sale.requestedCashBackMinor == null || sale.terminalPaidMinor != null)
