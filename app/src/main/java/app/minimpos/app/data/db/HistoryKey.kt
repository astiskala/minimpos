package app.minimpos.app.data.db

/**
 * Indexed candidate activity time; accounting decides whether it is an actual activity, including missing dates.
 *
 * @property id Original sale or refund ID, or a stored-value activity's group ID.
 * @property at Candidate epoch milliseconds.
 * @property refund True for a refund, false for a sale or stored-value activity.
 * @property giftCard True for a stored-value activity.
 */
data class HistoryKey(
    val id: String,
    val at: Long,
    val refund: Boolean,
    val giftCard: Boolean = false,
)

/**
 * Progress of one frozen allocation. No card receipts, sale lines or tender bodies are needed to read it.
 * @property saleId Original sale ID.
 * @property linesJson Frozen item-return plan shared by its legs.
 * @property accepted Number of distinct tenders with an accepted refund for this plan.
 * @property unresolved Whether any leg is pending or unknown.
 */
data class PlanStatus(
    val saleId: String,
    val linesJson: String,
    val accepted: Int,
    val unresolved: Boolean,
)

/**
 * Only identities required to release process and simulator state after committed refund deletion.
 * @property id Local refund ID.
 * @property serviceId Original terminal request identity, null for a refund without one.
 */
data class RemovedRefund(
    val id: String,
    val serviceId: String?,
)
