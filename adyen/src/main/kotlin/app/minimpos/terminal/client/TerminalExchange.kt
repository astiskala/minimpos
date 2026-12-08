package app.minimpos.terminal.client

import app.minimpos.terminal.transport.Delivery
import app.minimpos.terminal.transport.Fault
import app.minimpos.terminal.transport.TerminalTransport
import com.adyen.model.nexo.DocumentQualifierType
import com.adyen.model.nexo.MessageCategoryType
import com.adyen.model.nexo.MessageClassType
import com.adyen.model.nexo.MessageHeader
import com.adyen.model.nexo.MessageReference
import com.adyen.model.nexo.MessageType
import com.adyen.model.nexo.ResultType
import com.adyen.model.nexo.SaleToPOIRequest
import com.adyen.model.nexo.SaleToPOIResponse
import com.adyen.model.nexo.TransactionStatusRequest
import com.adyen.model.nexo.TransactionStatusResponse
import com.adyen.model.terminal.TerminalAPIRequest
import kotlinx.coroutines.delay
import kotlin.time.Duration

/**
 * The message plumbing of one [TerminalClient]: nexo headers addressed with [identity], the Terminal API envelope, and
 * sending a financial request whose missing answer is recovered with transaction status checks of its original message
 * category, as [recovery] says. Shared by the client and its stored-value requests so every category recovers the same
 * way. Safe to call from any thread.
 *
 * @param transport Delivers the messages.
 * @param identity The SaleID and POIID of every header.
 * @param newServiceId Makes the ServiceIDs of status checks.
 * @param recovery How missing answers are recovered.
 * @property transactionTimeout How long a financial request waits before recovery.
 * @param shortTimeout How long a status check waits.
 * @param money Converts the amounts of recovered answers.
 */
internal class TerminalExchange(
    private val transport: TerminalTransport,
    private val identity: TerminalIdentity,
    private val newServiceId: () -> String,
    private val recovery: RecoveryPolicy,
    val transactionTimeout: Duration,
    private val shortTimeout: Duration,
    private val money: TerminalMoney,
) {
    /**
     * Sends [request] (ServiceID [serviceId], message [category]) and reads its answer with [extract]; a missing or
     * unreadable answer, or one whose header names another request or terminal, is recovered with status checks of
     * the same category, never by sending it again.
     */
    internal suspend fun execute(
        serviceId: String,
        category: MessageCategoryType,
        request: SaleToPOIRequest,
        timeout: Duration = transactionTimeout,
        extract: (SaleToPOIResponse) -> TransactionDetails?,
    ): TransactionOutcome {
        val response =
            when (val delivery = transport.send(wrap(request), timeout)) {
                is Delivery.Answered -> delivery.response
                is Delivery.Failed if !delivery.fault.mayHaveTakenEffect -> return TransactionOutcome.NotProcessed(delivery.fault)
                is Delivery.Failed -> return recover(serviceId, category, delivery.fault)
            }
        val details =
            response
                ?.saleToPOIResponse
                ?.takeIf { answers(it.messageHeader, serviceId, category) }
                ?.let(extract)
                ?: return recover(serviceId, category, Fault.UnreadableReply())
        return TransactionOutcome.Completed(details)
    }

    // Some terminals omit echoed identity fields. Any supplied must name this request and terminal, so an answer that
    // reached the wrong peer, or belongs to another request, never becomes this request's outcome.
    private fun answers(
        header: MessageHeader?,
        serviceId: String,
        category: MessageCategoryType,
    ): Boolean {
        header ?: return true
        val identities = listOf(header.saleID to identity.saleId, header.serviceID to serviceId, header.poiid to identity.poiId)
        return identities.all { (echoed, expected) -> echoed == null || echoed == expected } &&
            (header.messageCategory == null || header.messageCategory == category)
    }

    /**
     * Checks the status of the transaction whose answer went missing because of [fault]; while it stays unconfirmed the
     * outcome is unknown, for [fault] or, when the terminal kept reporting it in progress, [Fault.StillInProgress].
     */
    private suspend fun recover(
        serviceId: String,
        category: MessageCategoryType,
        fault: Fault,
    ): TransactionOutcome {
        var unanswered = 0
        var inProgress = 0
        var settled: TransactionOutcome? = null
        while (settled == null && unanswered < recovery.attempts && inProgress < recovery.maxInProgressChecks) {
            delay(recovery.intervalMillis)
            when (val check = checkStatus(serviceId, category)) {
                is StatusCheck.Settled -> settled = check.outcome

                // Moments after sending, Adyen documents a missing record as the request not having arrived.
                StatusCheck.NotFound -> settled = TransactionOutcome.NotProcessed(Fault.NoRecord)

                StatusCheck.InProgress -> inProgress++

                is StatusCheck.NoAnswer -> unanswered++
            }
        }
        return settled ?: TransactionOutcome.Unknown(if (inProgress >= recovery.maxInProgressChecks) Fault.StillInProgress else fault)
    }

    /** What one status check found. */
    internal sealed interface StatusCheck {
        data class Settled(
            val outcome: TransactionOutcome,
        ) : StatusCheck

        /** The terminal is still waiting for the shopper or the issuer. */
        data object InProgress : StatusCheck

        /**
         * The terminal has no record of the transaction (`NotFound`). Conclusive only while recovering the request just
         * sent; later, a record the terminal no longer keeps or a check reaching another terminal reads the same way.
         */
        data object NotFound : StatusCheck

        /** No usable status came back, because of [fault]. */
        data class NoAnswer(
            val fault: Fault,
        ) : StatusCheck
    }

    /** One status check of the transaction sent with [serviceId] in [category]. */
    internal suspend fun checkStatus(
        serviceId: String,
        category: MessageCategoryType,
    ): StatusCheck {
        val request = statusRequest(serviceId, category)
        val sent = transport.send(wrap(request), shortTimeout)
        val answer =
            readTerminalAnswer(sent) { reply ->
                reply.transactionStatusResponse.takeIf {
                    answers(reply.messageHeader, request.messageHeader.serviceID, MessageCategoryType.TRANSACTION_STATUS)
                }
            }
        val status =
            when (answer) {
                is TerminalAnswer.Unread -> return StatusCheck.NoAnswer(answer.fault)
                is TerminalAnswer.Read -> answer.body
            }
        if (!matchesOriginal(status, serviceId, category)) return StatusCheck.NoAnswer(Fault.UnreadableReply())
        val response = status.response
        return when {
            response?.result == ResultType.SUCCESS -> {
                val details = repeatedDetails(status, category)
                details?.let { StatusCheck.Settled(TransactionOutcome.Completed(it)) }
                    ?: StatusCheck.NoAnswer(Fault.UnreadableReply())
            }

            Decline.statusNotFound(response) -> {
                StatusCheck.NotFound
            }

            Decline.statusInProgress(response) -> {
                StatusCheck.InProgress
            }

            else -> {
                StatusCheck.NoAnswer(Fault.UnreadableReply())
            }
        }
    }

    private fun repeatedDetails(
        status: TransactionStatusResponse,
        category: MessageCategoryType,
    ): TransactionDetails? {
        val body = status.repeatedMessageResponse?.repeatedResponseMessageBody
        return when {
            category == MessageCategoryType.PAYMENT -> body?.paymentResponse?.let { TerminalClient.mapPayment(it, money::minor) }
            category == MessageCategoryType.REVERSAL -> body?.reversalResponse?.let { TerminalClient.mapReversal(it, null, money::minor) }
            else -> body?.storedValueResponse?.let { mapStoredValue(it, null, money::minor) }
        }
    }

    // Some terminals omit echoed identity fields. Any fields supplied must identify the original request.
    private fun matchesOriginal(
        status: TransactionStatusResponse,
        serviceId: String,
        category: MessageCategoryType,
    ): Boolean {
        val reference = status.messageReference
        val referenced =
            reference?.let {
                it.saleID == identity.saleId && it.serviceID == serviceId && it.messageCategory == category
            }
        if (referenced == false) return false
        val header = status.repeatedMessageResponse?.messageHeader ?: return true
        val addressed = listOf(header.saleID, header.serviceID, header.poiid) == listOf(identity.saleId, serviceId, identity.poiId)
        return addressed && header.messageCategory == category && header.messageType == MessageType.RESPONSE
    }

    private fun statusRequest(
        serviceId: String,
        category: MessageCategoryType,
    ) = message(MessageClassType.SERVICE, MessageCategoryType.TRANSACTION_STATUS, newServiceId()).apply {
        transactionStatusRequest =
            TransactionStatusRequest().apply {
                // Ask for the receipts again, so a recovered payment can be printed like any other.
                if (recovery.reprintReceipts) setReceiptReprintFlag(true)
                documentQualifier += listOf(DocumentQualifierType.CASHIER_RECEIPT, DocumentQualifierType.CUSTOMER_RECEIPT)
                messageReference =
                    MessageReference().apply {
                        messageCategory = category
                        saleID = identity.saleId
                        serviceID = serviceId
                    }
            }
    }

    /** A new message of [messageClass] and [category] with ServiceID [serviceId], addressed with [identity]. */
    internal fun message(
        messageClass: MessageClassType,
        category: MessageCategoryType,
        serviceId: String,
    ) = SaleToPOIRequest().apply {
        messageHeader =
            MessageHeader().apply {
                protocolVersion = TerminalClient.PROTOCOL_VERSION
                this.messageClass = messageClass
                messageCategory = category
                messageType = MessageType.REQUEST
                serviceID = serviceId
                saleID = identity.saleId
                poiid = identity.poiId
            }
    }

    /** [request] as the Terminal API envelope the transport sends. */
    internal fun wrap(request: SaleToPOIRequest) = TerminalAPIRequest().apply { saleToPOIRequest = request }

    /** Sends [request] once within [timeout], without recovery; for requests that change nothing on their own. */
    internal suspend fun send(
        request: SaleToPOIRequest,
        timeout: Duration,
    ): Delivery = transport.send(wrap(request), timeout)
}
