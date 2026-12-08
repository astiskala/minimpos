package app.minimpos.app.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.MapColumn
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Every [SaleEntity] column for history and maintenance reads, with receipt and adjustment payloads left null. */
private const val SALE_HISTORY_COLUMNS = """
    id, sample, createdAt, currency, taxMode, netMinor, taxMinor, totalMinor, status,
    merchantReference, customerReference, shopperReference, shopperEmail, requestedWallet,
    tokenizationRequested, storedPaymentMethodId, serviceId, poiId, poiTransactionId, poiTimestamp,
    pspReference, paymentBrand, maskedPan, entryMode, authCode, message, NULL AS customerReceiptJson,
    NULL AS cashierReceiptJson, signatureRequired, refundedMinor, emailedTo, errorCondition,
    refusalReason, kind, tipOnReceipt, audioGuidance, tipMinor, surchargeMinor, terminalPaidMinor, cashBackMinor, requestedCashBackMinor, cashHandedOverAt, tenderRequestedMinor, authorisedMinor, adjustment, NULL AS
    adjustAuthorisationData, capturedMinor, captureStatus, modificationMessage, paymentMethodVariant,
    holdCancelled, paymentLink, paymentLinkId, paymentLinkUrl, paymentLinkExpiresAt, reason,
    modificationReason, context, linkLocale, linkCountry, linkRecurringModel, adjustmentKey,
    adjustmentAmountMinor, adjustmentPending, adjustmentStartedAt, processedAt, captureStartedAt,
    captureProcessedAt, poiReconciliationId, shopperRating, paidMinor, donationMinor, offlineMode,
    unconfirmedBatchCount, savedCard, chargedCardId, chargeRecurringModel, busyServiceId
"""

/** Every [RefundEntity] column for history and maintenance reads, with receipt and line payloads left null. */
private const val REFUND_HISTORY_COLUMNS = """
    id, saleId, createdAt, merchantReference, originalTransactionId, originalTimestamp,
    originalReference, currency, amountMinor, full, tenderId, surchargeMinor, tipMinor, status, serviceId, pspReference, message, NULL AS
    customerReceiptJson, NULL AS linesJson, cancellation, reason, context, processedAt,
    poiReconciliationId, checkoutRefund, cash, unreferenced, unreferencedReason, acquirerResponseCode, cancelStatus,
    cancelStartedAt, cancelReason, cancelPspReference
"""

/** Every [GiftCardOperationEntity] column for history and maintenance reads, with receipt payloads left null. */
private const val GIFT_CARD_HISTORY_COLUMNS = """
    id, groupId, stage, category, createdAt, processedAt, status, provider, providerCode, entry, cardLastFour, currency,
    amountMinor, approvedMinor, balanceMinor, merchantReference, serviceId, poiId, poiTransactionId, poiTimestamp,
    pspReference, poiReconciliationId, funds, originalId, message, errorCondition, reason, context, environment,
    NULL AS customerReceiptJson, NULL AS cashierReceiptJson
"""

/**
 * Room access to the catalogue: tax rates, categories and products.
 *
 * Suspending functions run on Room's query executor and are main-safe. The [Flow] queries emit the current list and
 * again after every change to their table. Lists use the same order everywhere: by `sortOrder`, then as noted.
 */
@Dao
interface CatalogDao {
    /** Whether any tracked catalog samples remain, without materializing merchant rows. */
    @Query("SELECT EXISTS(SELECT 1 FROM products WHERE sample = 1) OR EXISTS(SELECT 1 FROM categories WHERE sample = 1)")
    suspend fun hasSamples(): Boolean

    /** Removes only tracked sample products. */
    @Query("DELETE FROM products WHERE sample = 1")
    suspend fun deleteSampleProducts()

    /** Keeps sample categories referenced by merchant products, releasing their sample identity. */
    @Query("UPDATE categories SET sample = 0 WHERE sample = 1 AND id IN (SELECT categoryId FROM products)")
    suspend fun retainSampleCategories()

    /** Removes only unreferenced sample categories after their products were removed. */
    @Query("DELETE FROM categories WHERE sample = 1 AND id NOT IN (SELECT categoryId FROM products WHERE categoryId IS NOT NULL)")
    suspend fun deleteSampleCategories()

    /** Observes all tax rates by sort order, then highest rate first, then name. */
    @Query("SELECT * FROM tax_rates ORDER BY sortOrder, rateMilliPercent DESC, name")
    fun taxRates(): Flow<List<TaxRateEntity>>

    /** Returns all tax rates once, ordered as [taxRates]. */
    @Query("SELECT * FROM tax_rates ORDER BY sortOrder, rateMilliPercent DESC, name")
    suspend fun taxRatesOnce(): List<TaxRateEntity>

    /** Observes all categories by sort order, then name. */
    @Query("SELECT * FROM categories ORDER BY sortOrder, name")
    fun categories(): Flow<List<CategoryEntity>>

    /** Returns all categories once, ordered as [categories]. */
    @Query("SELECT * FROM categories ORDER BY sortOrder, name")
    suspend fun categoriesOnce(): List<CategoryEntity>

    /** Observes all products by sort order, then name ignoring case. */
    @Query("SELECT * FROM products ORDER BY sortOrder, name COLLATE NOCASE")
    fun products(): Flow<List<ProductEntity>>

    /** Returns all products once, ordered as [products]. */
    @Query("SELECT * FROM products ORDER BY sortOrder, name COLLATE NOCASE")
    suspend fun productsOnce(): List<ProductEntity>

    /** Returns the product with row ID [id], or null if there is none. */
    @Query("SELECT * FROM products WHERE id = :id")
    suspend fun product(id: Long): ProductEntity?

    /** Returns the product whose unique SKU equals [sku] exactly, or null. */
    @Query("SELECT * FROM products WHERE sku = :sku LIMIT 1")
    suspend fun productBySku(sku: String): ProductEntity?

    /** Returns the product of [kind] whose unique SKU equals [sku] exactly, or null. */
    @Query("SELECT * FROM products WHERE sku = :sku AND kind = :kind LIMIT 1")
    suspend fun productBySku(
        sku: String,
        kind: SaleKind,
    ): ProductEntity?

    /** Counts the products that use the tax rate [taxRateId]; such a rate cannot be deleted. */
    @Query("SELECT COUNT(*) FROM products WHERE taxRateId = :taxRateId")
    suspend fun productCountForTaxRate(taxRateId: Long): Int

    /** Observes usage by tax rate using the product tax-rate index; unused rates have no entry. */
    @Query("SELECT taxRateId, COUNT(*) AS uses FROM products GROUP BY taxRateId")
    fun taxRateUsage(): Flow<
        Map<
            @MapColumn(columnName = "taxRateId")
            Long,
            @MapColumn(columnName = "uses")
            Int,
        >,
    >

    /** Counts all tax rates; 0 only before the defaults are seeded. */
    @Query("SELECT COUNT(*) FROM tax_rates")
    suspend fun taxRateCount(): Int

    /** Inserts [taxRate] (its `id` must be 0) and returns the generated row ID. */
    @Insert
    suspend fun insert(taxRate: TaxRateEntity): Long

    /** Inserts [category] (its `id` must be 0) and returns the generated row ID. */
    @Insert
    suspend fun insert(category: CategoryEntity): Long

    /** Inserts [product] (its `id` must be 0) and returns the generated row ID. */
    @Insert
    suspend fun insert(product: ProductEntity): Long

    /** Overwrites the tax rate with the same `id`; does nothing if there is none. */
    @Update
    suspend fun update(taxRate: TaxRateEntity)

    /** Overwrites the category with the same `id`; does nothing if there is none. */
    @Update
    suspend fun update(category: CategoryEntity)

    /** Overwrites the product with the same `id`; does nothing if there is none. */
    @Update
    suspend fun update(product: ProductEntity)

    /**
     * Deletes the tax rate with the same `id`.
     *
     * @throws android.database.sqlite.SQLiteConstraintException if products still use it (foreign key `RESTRICT`).
     */
    @Delete
    suspend fun delete(taxRate: TaxRateEntity)

    /** Deletes the category with the same `id`; its products become uncategorised. */
    @Delete
    suspend fun delete(category: CategoryEntity)

    /** Deletes the product with the same `id`. Past sale lines keep their copy of the product's details. */
    @Delete
    suspend fun delete(product: ProductEntity)

    /** Latest committed import receipt, or null before the first catalog transfer. */
    @Query("SELECT * FROM catalog_import WHERE id = 1")
    suspend fun importReceipt(): CatalogImportEntity?

    /** Records [receipt] inside the catalog import transaction, replacing only the previous recovery receipt. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun rememberImport(receipt: CatalogImportEntity)

    /** Deletes every product. */
    @Query("DELETE FROM products")
    suspend fun deleteAllProducts()

    /** Deletes every category. */
    @Query("DELETE FROM categories")
    suspend fun deleteAllCategories()

    /** Deletes every tax rate; delete the products first, as they reference the rates. */
    @Query("DELETE FROM tax_rates")
    suspend fun deleteAllTaxRates()
}

/**
 * Room access to sales and their lines.
 *
 * Suspending functions run on Room's query executor and are main-safe. Queries returning [SaleWithLines] load the sale
 * and its lines in one transaction.
 */
@Dao
interface SaleDao {
    /** Age-qualified candidates in indexed creation order; accounting still decides deletion eligibility. */
    @Query(
        """
        SELECT $SALE_HISTORY_COLUMNS FROM sales
        WHERE createdAt >= :afterAt AND createdAt < :before
        AND (createdAt > :afterAt OR id > :afterId)
        AND (processedAt IS NULL OR processedAt < :before) AND (captureStartedAt IS NULL OR captureStartedAt < :before) AND (captureProcessedAt IS NULL OR captureProcessedAt < :before)
        ORDER BY createdAt, id LIMIT :limit
        """,
    )
    suspend fun retentionBatch(
        afterAt: Long,
        afterId: String,
        before: Long,
        limit: Int,
    ): List<SaleEntity>

    /** Indexed candidate activity times, newest first, bounded by [limit]; accounting owns their meaning. */
    @Query(
        """
        SELECT id, createdAt AS at, 0 AS refund, 0 AS giftCard FROM sales
        WHERE createdAt >= :afterAt AND createdAt <= :beforeAt
        AND (createdAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT id, processedAt AS at, 0 AS refund, 0 AS giftCard FROM sales
        WHERE processedAt >= :afterAt AND processedAt <= :beforeAt
        AND (processedAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT id, captureProcessedAt AS at, 0 AS refund, 0 AS giftCard FROM sales
        WHERE captureProcessedAt >= :afterAt AND captureProcessedAt <= :beforeAt
        AND (captureProcessedAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT id, captureStartedAt AS at, 0 AS refund, 0 AS giftCard FROM sales
        WHERE captureStartedAt >= :afterAt AND captureStartedAt <= :beforeAt
        AND (captureStartedAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT id, cashHandedOverAt AS at, 0 AS refund, 0 AS giftCard FROM sales
        WHERE cashHandedOverAt >= :afterAt AND cashHandedOverAt <= :beforeAt
        AND (cashHandedOverAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT saleId AS id, createdAt AS at, 0 AS refund, 0 AS giftCard FROM sale_tenders
        WHERE createdAt >= :afterAt AND createdAt <= :beforeAt
        AND (createdAt < :beforeAt OR saleId < :beforeId)
        UNION ALL
        SELECT id, createdAt AS at, 1 AS refund, 0 AS giftCard FROM refunds
        WHERE createdAt >= :afterAt AND createdAt <= :beforeAt
        AND (createdAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT id, processedAt AS at, 1 AS refund, 0 AS giftCard FROM refunds
        WHERE processedAt >= :afterAt AND processedAt <= :beforeAt
        AND (processedAt < :beforeAt OR id < :beforeId)
        UNION ALL
        SELECT groupId AS id, createdAt AS at, 0 AS refund, 1 AS giftCard FROM gift_card_operations
        WHERE createdAt >= :afterAt AND createdAt <= :beforeAt
        AND (createdAt < :beforeAt OR groupId < :beforeId)
        UNION ALL
        SELECT groupId AS id, processedAt AS at, 0 AS refund, 1 AS giftCard FROM gift_card_operations
        WHERE processedAt >= :afterAt AND processedAt <= :beforeAt
        AND (processedAt < :beforeAt OR groupId < :beforeId)
        ORDER BY at DESC, id DESC LIMIT :limit
        """,
    )
    suspend fun historyKeys(
        beforeAt: Long,
        beforeId: String,
        afterAt: Long,
        limit: Int,
    ): List<HistoryKey>

    /** All split tenders belonging to a bounded history-deletion batch. */
    @Query(
        """SELECT id, saleId, sequence, requestedMinor, authorisedMinor, status, poiTransactionId, poiTimestamp,
        pspReference, paymentBrand, maskedPan, createdAt, tipMinor, surchargeMinor, cashBackMinor, serviceId, context,
        poiReconciliationId, NULL AS customerReceiptJson, NULL AS cashierReceiptJson, kind, allocationJson,
        cashReceivedMinor, changeMinor, environment, giftCard, mexicanPayment, returnedPaymentType, returnedInstallments, returnedPlanId,
        mealVoucher, fundingSource, paymentMethodVariant, requestedCashBackMinor FROM sale_tenders WHERE saleId IN (:ids)""",
    )
    suspend fun historyTenders(ids: List<String>): List<SaleTenderEntity>

    /** Original tender facts for a refund receipt; no sale relation or unrelated tenders are loaded. */
    @Query("SELECT * FROM sale_tenders WHERE saleId = :saleId AND id = :tenderId")
    suspend fun receiptTender(
        saleId: String,
        tenderId: String,
    ): SaleTenderEntity?

    /** One representative per distinct method; the covering index avoids materializing the full sales table. */
    @Query("SELECT MIN(id) FROM sales GROUP BY paymentBrand, paymentMethodVariant, requestedWallet")
    suspend fun historyMethodIds(): List<String>

    /** Token-bearing sales for one shopper, newest first, with bounded keyset paging and no receipt bodies. */
    @Query(
        """
        SELECT $SALE_HISTORY_COLUMNS FROM sales
        WHERE shopperReference = :shopper AND storedPaymentMethodId IS NOT NULL
        AND createdAt <= :beforeAt AND (createdAt < :beforeAt OR id < :beforeId)
        ORDER BY createdAt DESC, id DESC LIMIT :limit
        """,
    )
    suspend fun shopperSales(
        shopper: String,
        beforeAt: Long,
        beforeId: String,
        limit: Int,
    ): List<SaleEntity>

    /** Lightweight originals of refunds in one history batch; receipt payloads are omitted. */
    @Query(
        """
        SELECT $SALE_HISTORY_COLUMNS FROM sales
        WHERE id IN (:ids)
        """,
    )
    suspend fun historyParents(ids: List<String>): List<SaleEntity>

    /**
     * Whether any sale or refund exists, re-emitted after every write to either table, so history readers refresh once
     * per transaction without loading transaction bodies.
     */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sales) OR EXISTS(SELECT 1 FROM refunds) OR EXISTS(SELECT 1 FROM gift_card_operations)",
    )
    fun historyChanges(): Flow<Boolean>

    /** Lightweight records after [afterId] in primary-key order, at most [limit]; receipt payloads are omitted. */
    @Query(
        """
        SELECT $SALE_HISTORY_COLUMNS FROM sales
        WHERE id > :afterId ORDER BY id LIMIT :limit
        """,
    )
    suspend fun historyBatch(
        afterId: String,
        limit: Int,
    ): List<SaleEntity>

    /** Deletes the eligible [ids] selected transactionally by history housekeeping, returning the deleted count. */
    @Query("DELETE FROM sales WHERE id IN (:ids)")
    suspend fun deleteHistory(ids: List<String>): Int

    /** Observes a confirmed purge still awaiting its settings write. */
    @Query("SELECT * FROM history_switch WHERE id = 1")
    fun historySwitch(): Flow<HistorySwitchEntity?>

    /** Stores the confirmed non-secret switch target in the same transaction as history deletion. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun rememberHistorySwitch(switch: HistorySwitchEntity)

    /** Clears the journal only after destination settings were saved. */
    @Query("DELETE FROM history_switch")
    suspend fun finishHistorySwitch()

    /** Inserts a new sale. */
    @Insert
    suspend fun insert(sale: SaleEntity)

    /** Inserts the lines of a sale; the sale must already exist. */
    @Insert
    suspend fun insertLines(lines: List<SaleLineEntity>)

    /** Inserts or replaces a recorded payment tender for an existing sale. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTender(tender: SaleTenderEntity)

    /** Overwrites the sale with the same `id`; its lines are not touched. */
    @Update
    suspend fun update(sale: SaleEntity)

    /** Overwrites the given lines, matched by `id`. */
    @Update
    suspend fun updateLines(lines: List<SaleLineEntity>)

    /** Returns the sale with ID [id] and its lines, or null if there is none. */
    @Transaction
    @Query("SELECT * FROM sales WHERE id = :id")
    suspend fun sale(id: String): SaleWithLines?

    /** Observes the sale with ID [id] and its lines; emits null while there is none. */
    @Transaction
    @Query("SELECT * FROM sales WHERE id = :id")
    fun observeSale(id: String): Flow<SaleWithLines?>

    /** Returns the sale with the terminal's POITransactionID [transactionId] and its lines, or null. */
    @Transaction
    @Query(
        """SELECT * FROM sales WHERE poiTransactionId = :transactionId
            OR id IN (SELECT saleId FROM sale_tenders WHERE poiTransactionId = :transactionId) LIMIT 1""",
    )
    suspend fun saleByTransactionId(transactionId: String): SaleWithLines?

    /** Whether any tracked sample history remains, without loading sales or receipts. */
    @Query("SELECT EXISTS(SELECT 1 FROM sales WHERE sample = 1)")
    suspend fun hasSamples(): Boolean

    /** Only tracked sample headers, omitting receipt payloads, for atomic sample removal. */
    @Query(
        """
        SELECT $SALE_HISTORY_COLUMNS FROM sales
        WHERE sample = 1
        """,
    )
    suspend fun sampleSales(): List<SaleEntity>

    /** One sale header without loading its lines or tenders. */
    @Query("SELECT * FROM sales WHERE id = :id")
    suspend fun header(id: String): SaleEntity?

    /** Identity-only check for an approved duplicate; settlement never loads full sale relations. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM sale_tenders WHERE saleId = :saleId AND status = 'APPROVED'
            AND (serviceId = :serviceId OR poiTransactionId = :transactionId))""",
    )
    suspend fun tenderRecorded(
        saleId: String,
        serviceId: String?,
        transactionId: String?,
    ): Boolean

    /** The unsettled tender row of the attempt sent with [serviceId], if one was opened before sending. */
    @Query("SELECT * FROM sale_tenders WHERE saleId = :saleId AND serviceId = :serviceId AND status != 'APPROVED' LIMIT 1")
    suspend fun openTender(
        saleId: String,
        serviceId: String,
    ): SaleTenderEntity?

    /** Marks tenders still being sent at the last stop as possibly sent; their sales recover through status checks. */
    @Query("UPDATE sale_tenders SET status = 'UNKNOWN' WHERE status = 'PENDING'")
    suspend fun interruptPendingTenders(): Int

    /** Number of retained tenders, read inside the settlement transaction before appending one. */
    @Query("SELECT COUNT(*) FROM sale_tenders WHERE saleId = :saleId")
    suspend fun tenderCount(saleId: String): Int

    /** Returns the sales still marked [SaleStatus.PENDING], in no particular order. */
    @Query("SELECT * FROM sales WHERE status = 'PENDING'")
    suspend fun pendingSales(): List<SaleEntity>

    /** Returns the sales whose capture is still marked [CaptureStatus.PENDING], in no particular order. */
    @Query("SELECT * FROM sales WHERE captureStatus = 'PENDING'")
    suspend fun pendingCaptures(): List<SaleEntity>

    /** Deletes every sale and, by cascade, every sale line. */
    @Query("DELETE FROM sales")
    suspend fun deleteAllSales()
}

/**
 * Room access to refunds.
 *
 * Suspending functions run on Room's query executor and are main-safe.
 */
@Dao
interface RefundDao {
    /** Age-qualified candidates in indexed creation order; accounting still decides deletion eligibility. */
    @Query(
        """
        SELECT $REFUND_HISTORY_COLUMNS FROM refunds
        WHERE createdAt >= :afterAt AND createdAt < :before
        AND (createdAt > :afterAt OR id > :afterId)
        AND (processedAt IS NULL OR processedAt < :before)
        ORDER BY createdAt, id LIMIT :limit
        """,
    )
    suspend fun retentionBatch(
        afterAt: Long,
        afterId: String,
        before: Long,
        limit: Int,
    ): List<RefundEntity>

    /** Original sales still referenced by any retained refund among [saleIds]. */
    @Query("SELECT DISTINCT saleId FROM refunds WHERE saleId IN (:saleIds)")
    suspend fun referencedSales(saleIds: List<String>): List<String>

    /** Sales in this maintenance batch whose split item return legs must be retired together. */
    @Query("SELECT DISTINCT saleId FROM refunds WHERE saleId IN (:saleIds) AND linesJson LIKE '{%'")
    suspend fun itemPlanSales(saleIds: List<String>): List<String>

    /** One summary per non-failed item plan, in bounded pages ordered by the frozen plan JSON and sale ID. */
    @Query(
        """SELECT saleId, linesJson, COUNT(DISTINCT CASE WHEN status = 'REQUESTED' THEN tenderId END) AS accepted,
        MAX(status IN ('PENDING','UNKNOWN')) AS unresolved FROM refunds
        WHERE saleId IN (:ids) AND linesJson LIKE '{%' AND status != 'FAILED' AND cancellation = 0
        AND (saleId > :afterSale OR (saleId = :afterSale AND linesJson > :afterPlan))
        GROUP BY saleId, linesJson ORDER BY saleId, linesJson LIMIT :limit""",
    )
    suspend fun planStatuses(
        ids: List<String>,
        afterSale: String,
        afterPlan: String,
        limit: Int,
    ): List<PlanStatus>

    /** Whether a sale has a newer or unresolved refund preventing retirement of the whole group. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM refunds WHERE saleId = :saleId AND
        (createdAt >= :before OR processedAt >= :before OR status IN ('PENDING','UNKNOWN') OR cancelStatus IN ('SENDING','UNKNOWN')))""",
    )
    suspend fun retainsRefund(
        saleId: String,
        before: Long,
    ): Boolean

    /** Receipt-free deletion batch for one already checked group, in primary-key order. */
    @Query("SELECT id, serviceId FROM refunds WHERE saleId = :saleId AND id > :after ORDER BY id LIMIT :limit")
    suspend fun groupRefunds(
        saleId: String,
        after: String,
        limit: Int,
    ): List<RemovedRefund>

    /** Lightweight refunds with these [ids]; receipt payloads are omitted. */
    @Query(
        """
        SELECT $REFUND_HISTORY_COLUMNS FROM refunds WHERE id IN (:ids)
        """,
    )
    suspend fun historyRecords(ids: List<String>): List<RefundEntity>

    /** Lightweight records after [afterId] in primary-key order, at most [limit]; receipt payloads are omitted. */
    @Query(
        """
        SELECT $REFUND_HISTORY_COLUMNS FROM refunds WHERE id > :afterId ORDER BY id LIMIT :limit
        """,
    )
    suspend fun historyBatch(
        afterId: String,
        limit: Int,
    ): List<RefundEntity>

    /** Deletes the eligible [ids] selected transactionally by history housekeeping, returning the deleted count. */
    @Query("DELETE FROM refunds WHERE id IN (:ids)")
    suspend fun deleteHistory(ids: List<String>): Int

    /** Inserts a new refund. */
    @Insert
    suspend fun insert(refund: RefundEntity)

    /** Overwrites the refund with the same `id`. */
    @Update
    suspend fun update(refund: RefundEntity)

    /** Returns the refund with ID [id], or null if there is none. */
    @Query("SELECT * FROM refunds WHERE id = :id")
    suspend fun refund(id: String): RefundEntity?

    /** Observes the refund with ID [id]; emits null while there is none. */
    @Query("SELECT * FROM refunds WHERE id = :id")
    fun observeRefund(id: String): Flow<RefundEntity?>

    /** Observes the refunds of the local sale [saleId], newest first. */
    @Query("SELECT * FROM refunds WHERE saleId = :saleId ORDER BY createdAt DESC")
    fun refundsForSale(saleId: String): Flow<List<RefundEntity>>

    /** Returns the refunds still marked [RefundStatus.PENDING], in no particular order. */
    @Query("SELECT * FROM refunds WHERE status = 'PENDING'")
    suspend fun pendingRefunds(): List<RefundEntity>

    /** Deletes every refund. */
    @Query("DELETE FROM refunds")
    suspend fun deleteAllRefunds()
}

/**
 * Room access to stored-value stages ([GiftCardOperationEntity]), read and written by `GiftCardRepository` and history
 * housekeeping. Suspending functions are main-safe; [Flow] queries re-emit after every change to the table.
 */
@Dao
interface GiftCardDao {
    /** Stores a new stage. */
    @Insert
    suspend fun insert(stage: GiftCardOperationEntity)

    /** Replaces a stored stage. */
    @Update
    suspend fun update(stage: GiftCardOperationEntity)

    /** The stage [id], or null. */
    @Query("SELECT * FROM gift_card_operations WHERE id = :id")
    suspend fun stage(id: String): GiftCardOperationEntity?

    /** Every stage of activity [groupId], oldest first, in the order stored within one millisecond. */
    @Query("SELECT * FROM gift_card_operations WHERE groupId = :groupId ORDER BY createdAt, rowid")
    suspend fun group(groupId: String): List<GiftCardOperationEntity>

    /** Observes every stage of activity [groupId], oldest first. */
    @Query("SELECT * FROM gift_card_operations WHERE groupId = :groupId ORDER BY createdAt, rowid")
    fun observeGroup(groupId: String): Flow<List<GiftCardOperationEntity>>

    /**
     * Observes the stages of activities begun since [since] (epoch milliseconds) or with a stage still unresolved,
     * newest activity first, without receipt payloads, at most [limit] stages.
     */
    @Query(
        """
        SELECT $GIFT_CARD_HISTORY_COLUMNS FROM gift_card_operations WHERE groupId IN (
            SELECT groupId FROM gift_card_operations WHERE createdAt >= :since OR status IN ('PENDING', 'UNKNOWN', 'AWAITING')
        ) ORDER BY createdAt DESC, rowid DESC LIMIT :limit
        """,
    )
    fun observeRecent(
        since: Long,
        limit: Int,
    ): Flow<List<GiftCardOperationEntity>>

    /** [observeRecent] once. */
    @Query(
        """
        SELECT $GIFT_CARD_HISTORY_COLUMNS FROM gift_card_operations WHERE groupId IN (
            SELECT groupId FROM gift_card_operations WHERE createdAt >= :since OR status IN ('PENDING', 'UNKNOWN', 'AWAITING')
        ) ORDER BY createdAt DESC, rowid DESC LIMIT :limit
        """,
    )
    suspend fun recentStages(
        since: Long,
        limit: Int,
    ): List<GiftCardOperationEntity>

    /** Stages stored before sending that never settled. */
    @Query("SELECT * FROM gift_card_operations WHERE status = 'PENDING'")
    suspend fun pending(): List<GiftCardOperationEntity>

    /** Lightweight stages of activities [groupIds], oldest first. */
    @Query("SELECT $GIFT_CARD_HISTORY_COLUMNS FROM gift_card_operations WHERE groupId IN (:groupIds) ORDER BY createdAt, rowid")
    suspend fun historyGroups(groupIds: List<String>): List<GiftCardOperationEntity>

    /** Activity IDs after [afterGroupId] in order, at most [limit]. */
    @Query("SELECT DISTINCT groupId FROM gift_card_operations WHERE groupId > :afterGroupId ORDER BY groupId LIMIT :limit")
    suspend fun groupIds(
        afterGroupId: String,
        limit: Int,
    ): List<String>

    /** Activities after [afterGroupId] whose newest stage is older than [before], at most [limit], in order. */
    @Query(
        """
        SELECT groupId FROM gift_card_operations WHERE groupId > :afterGroupId GROUP BY groupId
        HAVING MAX(createdAt) < :before ORDER BY groupId LIMIT :limit
        """,
    )
    suspend fun retentionGroups(
        afterGroupId: String,
        before: Long,
        limit: Int,
    ): List<String>

    /** Deletes every stage of activities [groupIds], returning the deleted stage count. */
    @Query("DELETE FROM gift_card_operations WHERE groupId IN (:groupIds)")
    suspend fun deleteGroups(groupIds: List<String>): Int

    /** Deletes every stage, only for a confirmed history environment switch. */
    @Query("DELETE FROM gift_card_operations")
    suspend fun deleteAll()
}
