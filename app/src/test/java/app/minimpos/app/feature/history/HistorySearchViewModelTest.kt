package app.minimpos.app.feature.history

import app.minimpos.app.TestEnvironment
import app.minimpos.app.closeViewModels
import app.minimpos.app.data.db.CaptureStatus
import app.minimpos.app.data.db.Failure
import app.minimpos.app.data.db.RefundEntity
import app.minimpos.app.data.db.RefundStatus
import app.minimpos.app.data.db.SaleEntity
import app.minimpos.app.data.db.SaleStatus
import app.minimpos.app.data.db.SetupProblem
import app.minimpos.app.data.repo.HistoryItem
import app.minimpos.app.data.security.ManagerApproval
import app.minimpos.app.data.security.SessionLock
import app.minimpos.app.data.settings.TerminalMode
import app.minimpos.app.feature.ActionOutcome
import app.minimpos.app.history.HistoryAccounting
import app.minimpos.app.history.HistoryActivityKind
import app.minimpos.app.payment.TerminalReconciliation
import app.minimpos.app.protectedApproval
import app.minimpos.app.terminal.TerminalSetup
import app.minimpos.core.payment.PaymentContext
import app.minimpos.core.payment.Wallet
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HistorySearchViewModelTest {
    private val env = TestEnvironment()
    private val db = env.container.database
    private val dispatcher = UnconfinedTestDispatcher()
    private val viewModels = mutableListOf<HistoryViewModel>()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        closeViewModels(viewModels)
        env.close()
        Dispatchers.resetMain()
    }

    private fun sale(
        id: String,
        totalMinor: Long,
        brand: String,
        variant: String,
        customer: String? = null,
    ) = SaleEntity(
        id = id,
        createdAt = 1_000L,
        currency = "AUD",
        taxMode = "INCLUSIVE",
        netMinor = totalMinor,
        taxMinor = 0,
        totalMinor = totalMinor,
        status = SaleStatus.APPROVED,
        merchantReference = "REF-$id",
        customerReference = customer,
        paymentBrand = brand,
        paymentMethodVariant = variant,
        maskedPan = "411111 **** 1111",
    )

    private suspend fun HistoryViewModel.ids(predicate: (HistoryUiState) -> Boolean = { true }) =
        state.first { it.loaded && predicate(it) }.days.flatMap { day -> day.items.map { it.id } }

    private fun historyViewModel() = HistoryViewModel(env.container.history).also(viewModels::add)

    @Test
    fun `row updates invalidate history and cached methods even when row counts stay unchanged`() =
        runTest(dispatcher) {
            val initial = sale("a", 100, "visa", "visa")
            db.saleDao().insert(initial)
            val vm = historyViewModel()
            vm.state.first { it.loaded }
            db.saleDao().update(initial.copy(paymentBrand = "mc", paymentMethodVariant = "mc", totalMinor = 200))
            val updated = vm.state.first { it.methods.map { method -> method.label } == listOf("Mastercard") }
            assertThat(
                updated.days
                    .single()
                    .totals.salesMinor,
            ).containsEntry("AUD", 200L)
        }

    @Test
    fun `pages whole processing days and searches beyond the current page`() =
        runTest(dispatcher) {
            val day = Instant.parse("2026-10-01T12:00:00Z").toEpochMilli()
            repeat(10) { offset ->
                db.saleDao().insert(
                    sale("day-$offset", 100, "visa", "visa", customer = "customer-$offset")
                        .copy(createdAt = day + offset * 86_400_000L),
                )
            }
            // A very busy date spans bounded row pages, but every page retains that whole day's totals.
            repeat(260) { index ->
                db.saleDao().insert(sale("same-day-$index", 100, "visa", "visa").copy(createdAt = day + 9 * 86_400_000L))
            }
            val vm = historyViewModel()
            val first = vm.state.first { it.loaded }
            assertThat(first.days).hasSize(1)
            assertThat(first.days.single().items).hasSize(100)
            assertThat(
                first.days
                    .single()
                    .totals.saleCount,
            ).isEqualTo(261)
            assertThat(first.hasOlder).isTrue()
            val seen =
                first.days
                    .flatMap { it.items }
                    .map { it.id }
                    .toMutableList()
            var page = first
            while (page.hasOlder) {
                val lastId =
                    page.days
                        .last()
                        .items
                        .last()
                        .id
                vm.older()
                page =
                    vm.state.first {
                        it.hasNewer && it.days
                            .last()
                            .items
                            .last()
                            .id != lastId
                    }
                assertThat(page.days.sumOf { it.items.size }).isAtMost(100)
                page.days.forEach { result ->
                    assertThat(result.totals.saleCount).isEqualTo(if (result.date == first.days.single().date) 261 else 1)
                }
                seen += page.days.flatMap { it.items }.map { it.id }
            }
            assertThat(seen).hasSize(270)
            assertThat(seen.distinct()).hasSize(270)
            vm.newer()
            assertThat(vm.state.first { it.hasOlder }.hasNewer).isTrue()
            vm.setQuery("customer-0")
            assertThat(vm.ids { it.query == "customer-0" }).containsExactly("day-0")
        }

    @Test
    fun `searches and filters by payment method, and shows everything again`() =
        runTest(dispatcher) {
            db.saleDao().insert(sale("a", 3400, "visa", "visa_applepay", customer = "CUST-1042"))
            db.saleDao().insert(sale("b", 1150, "mc", "mc"))
            db.saleDao().insert(sale("c", 2950, "visa", "visa"))
            db.refundDao().insert(
                RefundEntity(
                    id = "r",
                    saleId = "a",
                    createdAt = 2_000,
                    merchantReference = "R-REF-a",
                    originalTransactionId = "T.P",
                    originalTimestamp = "2026-10-01T00:00:00Z",
                    originalReference = "REF-a",
                    currency = "AUD",
                    amountMinor = 1100,
                    full = false,
                    status = RefundStatus.REQUESTED,
                ),
            )
            val vm = historyViewModel()
            val all = vm.state.first { it.loaded && it.days.isNotEmpty() }
            assertThat(all.hasHistory).isTrue()
            assertThat(all.narrowed).isFalse()
            assertThat(all.methods.map { it.label }).containsExactly("Mastercard", "Visa", "Apple Pay").inOrder()

            vm.setQuery("cust-1042")
            assertThat(vm.ids { it.query == "cust-1042" }).containsExactly("r", "a")

            vm.setQuery("11.50")
            assertThat(vm.ids { it.query == "11.50" }).containsExactly("b")

            vm.setQuery("")
            vm.setMethod(PaymentMethodFilter.Brand("visa"))
            assertThat(vm.ids { it.method != null && it.query.isEmpty() }).containsExactly("r", "a", "c")
            vm.setMethod(PaymentMethodFilter.InWallet(Wallet.APPLE_PAY))
            assertThat(vm.ids { it.method is PaymentMethodFilter.InWallet }).containsExactly("r", "a")
            vm.setFilter(HistoryFilter.SALES)
            val sales = vm.state.first { it.filter == HistoryFilter.SALES }
            assertThat(sales.days.flatMap { it.items }.map { it.id }).containsExactly("a")
            assertThat(
                sales.days
                    .single()
                    .totals.salesMinor,
            ).containsExactly("AUD", 3400L)

            vm.setQuery("nothing like it")
            val none = vm.state.first { it.query == "nothing like it" }
            assertThat(none.days).isEmpty()
            assertThat(none.narrowed).isTrue()

            vm.showAll()
            val again = vm.state.first { it.query.isEmpty() && it.method == null && it.filter == HistoryFilter.ALL }
            assertThat(again.days.flatMap { it.items }).hasSize(4)
        }

    @Test
    fun `cash handovers page on their recording day and agree with the daily report`() =
        runTest(dispatcher) {
            val monday = Instant.parse("2026-10-05T12:00:00Z").toEpochMilli()
            val tuesday = monday + 86_400_000
            val approved =
                sale("same", 1000, "visa", "visa").copy(
                    createdAt = monday,
                    processedAt = monday,
                    requestedCashBackMinor = 500,
                    cashBackMinor = 500,
                    terminalPaidMinor = 1500,
                    cashHandedOverAt = monday + 1,
                )
            val records =
                listOf(approved, approved.copy(id = "next", cashHandedOverAt = tuesday)) +
                    List(99) { sale("newer-$it", 100, "visa", "visa").copy(createdAt = tuesday + 1) }
            records.forEach { db.saleDao().insert(it) }
            val vm = HistoryViewModel(env.container.history, zone = { ZoneOffset.UTC }).also(viewModels::add)
            val first = vm.state.first { it.loaded }
            val latest = first.days.single()
            assertThat(latest.items.last().id).isEqualTo("next")
            assertThat(first.hasOlder).isTrue()
            vm.older()
            val earlier =
                vm.state
                    .first { it.hasNewer }
                    .days
                    .single()
            assertThat(earlier.items.map { it.id }).containsExactly("same", "next").inOrder()
            for (day in listOf(latest, earlier)) {
                val report = HistoryAccounting.report(records.map { HistoryItem.Sale(it) }, day.date, ZoneOffset.UTC, tuesday)
                assertThat(day.totals.currencies).isEqualTo(report.sections.single().totals)
                assertThat(
                    day.totals.currencies
                        .getValue("AUD")
                        .cashHandedOverMinor,
                ).isEqualTo(500)
            }
        }

    @Test
    fun `capture-only processing day links to original sale without moving original hold`() =
        runTest(dispatcher) {
            val monday = Instant.parse("2026-10-05T12:00:00Z").toEpochMilli()
            val tuesday = monday + 86_400_000
            db.saleDao().insert(
                sale("tip", 2000, "visa", "visa").copy(
                    createdAt = monday,
                    processedAt = monday,
                    tipOnReceipt = true,
                    tipMinor = 400,
                    capturedMinor = 2400,
                    captureStatus = CaptureStatus.REQUESTED,
                    captureProcessedAt = tuesday,
                ),
            )
            val vm = HistoryViewModel(env.container.history, zone = { ZoneOffset.UTC }).also(viewModels::add)
            val days = vm.state.first { it.loaded }.days
            assertThat(days.map { it.date.toString() }).containsExactly("2026-10-06", "2026-10-05").inOrder()
            assertThat(days.first().captures).containsExactly("tip")
            assertThat(
                days
                    .first()
                    .items
                    .single()
                    .id,
            ).isEqualTo("tip")
            assertThat(days.first().totals.salesMinor).containsExactly("AUD", 2400L)
            assertThat(days.last().totals.salesMinor).isEmpty()
            assertThat(days.last().totals.preAuthsMinor).containsExactly("AUD", 2000L)
        }

    @Test
    fun `issues filter agrees with accounting across sale refund and capture outcomes`() =
        runTest(dispatcher) {
            val sales =
                SaleStatus.entries.map { sale("sale-$it", 1000, "visa", "visa").copy(status = it) } +
                    CaptureStatus.entries.map {
                        sale("capture-$it", 1000, "visa", "visa").copy(tipOnReceipt = true, captureStatus = it, capturedMinor = 1000)
                    } +
                    listOf(
                        sale(
                            "adjustment",
                            1000,
                            "visa",
                            "visa",
                        ).copy(adjustmentPending = true, adjustmentKey = "adjust", adjustmentAmountMinor = 1100),
                        sale("two-issues", 1000, "visa", "visa").copy(
                            tipOnReceipt = true,
                            captureStatus = CaptureStatus.UNKNOWN,
                            adjustmentPending = true,
                            adjustmentKey = "adjust-both",
                            adjustmentAmountMinor = 1100,
                        ),
                    )
            val refunds =
                RefundStatus.entries.map {
                    RefundEntity(
                        id = "refund-$it",
                        saleId = null,
                        createdAt = 1000,
                        merchantReference = "R-$it",
                        originalTransactionId = "T",
                        originalTimestamp = "2026-10-01T00:00:00Z",
                        originalReference = null,
                        currency = "AUD",
                        amountMinor = 100,
                        full = false,
                        status = it,
                    )
                }
            sales.forEach { db.saleDao().insert(it) }
            refunds.forEach { db.refundDao().insert(it) }
            val items = sales.map { HistoryItem.Sale(it) } + refunds.map { HistoryItem.Refund(it) }
            val expected =
                HistoryAccounting
                    .activities(items)
                    .filter { it.kind == HistoryActivityKind.ISSUE }
                    .map { it.item.id }
                    .distinct()
            val vm = historyViewModel()
            vm.setFilter(HistoryFilter.ISSUES)
            assertThat(vm.ids { it.filter == HistoryFilter.ISSUES }.distinct()).containsExactlyElementsIn(expected)
        }

    /** The history list view model, with reconciliation wired to the container like Home's screen does. */
    private fun reconciliationViewModel(approval: ManagerApproval = ManagerApproval.NOT_REQUIRED): HistoryViewModel =
        HistoryViewModel(
            history = env.container.history,
            zone = { ZoneOffset.UTC },
            receipts = env.container.receipts,
            reconciliation =
                TerminalReconciliation(
                    env.container.history,
                    env.container.operations,
                    env.container.gateway,
                    env.container.terminalStatus.state,
                    approval,
                ),
        ).also(viewModels::add)

    @Test
    fun `an empty history is not a search without matches`() =
        runTest(dispatcher) {
            val vm = historyViewModel()
            val state = vm.state.first { it.loaded }
            assertThat(state.hasHistory).isFalse()
            assertThat(state.methods).isEmpty()
        }

    @Test
    fun `reconciles terminal totals, enforces manager approval on period close, and dismisses report`() =
        runTest(dispatcher) {
            env.useSimulator()
            val day = LocalDate.parse("2026-10-05")
            val dayMillis = Instant.parse("2026-10-05T12:00:00Z").toEpochMilli()
            val simContext = PaymentContext("SIMULATOR", TerminalSetup.SIMULATOR_POI_ID, "SIMULATOR", "", "SIMULATOR")
            db.saleDao().insert(
                sale("unknown-sale", 1500, "visa", "visa").copy(
                    createdAt = dayMillis,
                    processedAt = dayMillis,
                    status = SaleStatus.UNKNOWN,
                    context = simContext,
                ),
            )
            db.refundDao().insert(
                RefundEntity(
                    id = "unknown-refund",
                    saleId = null,
                    createdAt = dayMillis,
                    merchantReference = "R-UNK",
                    originalTransactionId = "T.P",
                    originalTimestamp = "2026-10-05T10:00:00Z",
                    originalReference = null,
                    currency = "AUD",
                    amountMinor = 500,
                    full = false,
                    status = RefundStatus.UNKNOWN,
                    context = simContext,
                ),
            )
            val manager = SessionLock { 0L }
            val vm = reconciliationViewModel(protectedApproval(manager))

            val initial = vm.state.first { it.loaded && it.canPrint }
            assertThat(initial.reconciliation).isNull()

            vm.reconcileTerminal(date = day, closePeriod = false)
            val checked = vm.state.first { it.reconciliation != null }
            assertThat(checked.reconcile.done).isTrue()
            assertThat(checked.reconciliation?.closedPeriod).isFalse()

            vm.reconcileTerminal(date = day, closePeriod = true)
            val denied = vm.state.first { it.reconcile.isError }
            assertThat(denied.reconcile.outcome).isEqualTo(
                ActionOutcome.Failed(Failure.NotSetUp(SetupProblem.MANAGER_APPROVAL)),
            )

            manager.unlock()
            vm.reconcileTerminal(date = day, closePeriod = true)
            val closed = vm.state.first { it.reconciliation != null }
            assertThat(closed.reconciliation?.closedPeriod).isTrue()
        }

    @Test
    fun `prints day report and surfaces terminal setup problem on reconciliation`() =
        runTest(dispatcher) {
            env.useSimulator()
            val day = LocalDate.parse("2026-10-05")
            val vm = reconciliationViewModel()
            // Printing is offered once the simulator's printer is known; asking earlier prints nothing.
            vm.state.first { it.loaded && it.canPrint }
            vm.printDay(day)
            assertThat(
                vm.state
                    .first { it.print.outcome == ActionOutcome.Printed }
                    .print.outcome,
            ).isEqualTo(ActionOutcome.Printed)

            env.updateSettings { it.copy(terminal = it.terminal.copy(mode = TerminalMode.CLOUD, environment = null)) }
            vm.reconcileTerminal(date = day, closePeriod = false)
            val notSetUp = vm.state.first { it.reconcile.isError }
            assertThat(notSetUp.reconcile.outcome).isEqualTo(
                ActionOutcome.Failed(Failure.NotSetUp(SetupProblem.ENVIRONMENT)),
            )
        }
}
