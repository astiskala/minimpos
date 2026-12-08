package app.minimpos.app.data.repo

import app.minimpos.app.data.db.RefundEntity
import app.minimpos.app.data.settings.StorageJson
import kotlinx.serialization.Serializable

/**
 * The same frozen item selection and allocation on every leg of a multi-tender item return. Stored as an object in
 * refunds.linesJson; ordinary and historical item returns use the original array of receipt lines.
 *
 * @property id Identifies this reviewed selection across interruptions.
 * @property lines Units to apply once, after every leg is accepted.
 * @property allocation Positive minor units due back to each original tender ID.
 */
@Serializable
data class ItemReturnPlan(
    val id: String,
    val lines: List<RefundedLine>,
    val allocation: Map<String, Long>,
) {
    /** Encodes the plan for a refund leg. */
    fun encode(): String = StorageJson.encodeToString(this)

    /** Decoding stored plans. */
    companion object {
        /** The plan in [json], or null for a historical line array, amount-only refund or unreadable record. */
        fun decode(json: String?): ItemReturnPlan? =
            json?.takeIf { it.startsWith('{') }?.let { runCatching { StorageJson.decodeFromString<ItemReturnPlan>(it) }.getOrNull() }
    }
}

/** Durable progress of [plan] from its non-failed [refunds]. No status check or continuation resends a recorded leg. */
class ItemReturnProgress internal constructor(
    val plan: ItemReturnPlan,
    refunds: List<RefundEntity>,
) {
    /** Amounts of legs not yet accepted or reserved, in minor units keyed by original tender ID. */
    val outstanding: Map<String, Long> = plan.allocation - refunds.mapNotNull { it.tenderId }.toSet()

    /** An earlier leg still needs a definitive answer before another can start. */
    val unresolved: Boolean = refunds.any { it.status.unresolved }

    /** Every intended leg has been accepted. */
    val complete: Boolean = outstanding.isEmpty() && !unresolved
}
