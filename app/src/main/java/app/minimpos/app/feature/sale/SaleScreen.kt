package app.minimpos.app.feature.sale

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.window.core.layout.WindowSizeClass
import app.minimpos.app.R
import app.minimpos.app.data.db.CategoryEntity
import app.minimpos.app.data.db.ProductEntity
import app.minimpos.app.data.db.SaleKind
import app.minimpos.app.data.db.TaxRateEntity
import app.minimpos.app.scan.ScanMode
import app.minimpos.app.scan.ScannerDialog
import app.minimpos.app.ui.components.ChoiceChip
import app.minimpos.app.ui.components.CompactSecondaryButton
import app.minimpos.app.ui.components.ConfirmDialog
import app.minimpos.app.ui.components.EmptyState
import app.minimpos.app.ui.components.LocalAppContainer
import app.minimpos.app.ui.components.MiniScaffold
import app.minimpos.app.ui.components.NumericKeypad
import app.minimpos.app.ui.components.PrimaryButton
import app.minimpos.app.ui.components.QuantityStepper
import app.minimpos.app.ui.components.SearchControl
import app.minimpos.app.ui.components.SearchField
import app.minimpos.app.ui.components.SearchMode
import app.minimpos.app.ui.components.SearchToggle
import app.minimpos.app.ui.components.SecondaryButton
import app.minimpos.app.ui.components.SheetTitle
import app.minimpos.app.ui.components.currentLocale
import app.minimpos.app.ui.components.rememberMoneyFormatter
import app.minimpos.app.ui.components.rememberSearchControl
import app.minimpos.app.ui.navigation.ChosenCard
import app.minimpos.app.ui.navigation.Navigator
import app.minimpos.app.ui.navigation.Route
import app.minimpos.app.ui.theme.BorderWidth
import app.minimpos.app.ui.theme.Elevation
import app.minimpos.app.ui.theme.IconSize
import app.minimpos.app.ui.theme.LocalDimens
import app.minimpos.app.ui.theme.Spacing
import app.minimpos.core.cart.AppliedTax
import app.minimpos.core.cart.CartLine
import app.minimpos.core.money.AmountEntry
import app.minimpos.core.money.MoneyFormatter
import app.minimpos.core.receipt.label
import kotlinx.coroutines.launch

/**
 * Ringing up a payment of [kind]. For a sale: product tiles with search and category filters, custom amounts, barcode
 * scanning and the cart, with checkout as the main action. For a [SaleKind.singleItem] kind (the pre-authorise screen)
 * only its products, and no cart: tapping a product, adding a custom amount or scanning a barcode goes straight to
 * checkout with it (replacing any item chosen before). With a saved [card] the sale is rung up in its own cart and its
 * checkout reviews the charge of that card instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaleScreen(
    navigator: Navigator,
    kind: SaleKind,
    modifier: Modifier = Modifier,
    card: ChosenCard? = null,
    vm: SaleViewModel = saleViewModel(kind, savedCard = card != null),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val money = rememberMoneyFormatter(state.currency)
    val checkout = card?.let(Route::SavedCardReview) ?: Route.Checkout(kind)
    // Checking the screen on top keeps a second quick tap from opening checkout twice.
    val onChosen = { if (kind.singleItem && navigator.current == Route.ringUp(kind)) navigator.push(checkout) }
    var overlay by rememberSaveable { mutableStateOf<SaleOverlay?>(null) }
    var customOffered by rememberSaveable { mutableStateOf(false) }
    val search = rememberProductSearch(state.products.size, vm::setQuery)
    val snackbar = remember { SnackbarHostState() }
    val addScannedSku = rememberSkuHandler(snackbar, vm::addBySku, onAdd = onChosen)

    // With no products of this kind to choose from, offer the keypad once per visit, not again after cancelling or
    // returning from checkout. A pre-authorisation replaces its item, so an unfinished amount must not block the offer.
    LaunchedEffect(state.loaded) {
        if (state.loaded && !customOffered) {
            customOffered = true
            if (state.products.isEmpty() && (kind.singleItem || state.cart.lines.isEmpty())) overlay = SaleOverlay.CUSTOM_ITEM
        }
    }

    MiniScaffold(
        title = stringResource(saleTitle(kind, savedCard = card != null)),
        onBack = navigator::back,
        modifier = modifier,
        snackbarHostState = snackbar,
        actions = {
            SaleBarActions(
                canScan = state.hasSkus,
                canClear = state.cart.lines.isNotEmpty() && !kind.singleItem,
                onScan = { overlay = SaleOverlay.SCANNER },
                onClear = { overlay = SaleOverlay.CLEAR_CART },
                search = search.mode.takeIf { search.onRequest },
                onSearch = search.toggle,
            )
        },
    ) { padding ->
        SaleLayout(
            state = state,
            money = money,
            search = search,
            onCategory = vm::selectCategory,
            onAdd = { if (vm.add(it)) onChosen() },
            onCustom = { overlay = SaleOverlay.CUSTOM_ITEM },
            onQuantity = vm::setQuantity,
            onRemove = vm::remove,
            onCart = { overlay = SaleOverlay.CART },
            onCheckout = { navigator.push(checkout) },
            modifier = Modifier.padding(padding),
        )
    }
    SaleOverlayContent(
        overlay = overlay,
        state = state,
        money = money,
        onQuantity = vm::setQuantity,
        onRemove = vm::remove,
        onAddCustom = { name, amount, taxRateId -> if (vm.addCustom(name, amount, taxRateId)) onChosen() },
        onSkuScan = addScannedSku,
        onClear = vm::clear,
        onCheckout = { navigator.push(checkout) },
        onClose = { overlay = null },
    )
}

/** The title of the ring-up screen of [kind], or of a [savedCard] charge's own cart. */
@StringRes
private fun saleTitle(
    kind: SaleKind,
    savedCard: Boolean,
): Int =
    when {
        savedCard -> R.string.saved_card_title
        kind == SaleKind.PRE_AUTHORISATION -> R.string.pre_auth_title
        else -> R.string.sale_title
    }

/**
 * The product search for [productCount] products: shown once there are enough products to need it, but where height is
 * short only once it is asked for, so it takes no room from the tiles.
 */
@Composable
private fun rememberProductSearch(
    productCount: Int,
    onQuery: (String) -> Unit,
): SearchControl = rememberSearchControl(productCount > SEARCH_THRESHOLD, LocalDimens.current.compact, onQuery)

/** What the sale screen shows over the products; only one at a time. */
private enum class SaleOverlay { CART, CUSTOM_ITEM, SCANNER, CLEAR_CART }

/** The open [overlay], if any. Each action that ends it also calls [onClose]. */
@Composable
private fun SaleOverlayContent(
    overlay: SaleOverlay?,
    state: SaleUiState,
    money: MoneyFormatter,
    onQuantity: (key: String, quantity: Int) -> Unit,
    onRemove: (key: String) -> Unit,
    onAddCustom: (name: String, amountMinor: Long, taxRateId: Long) -> Unit,
    onSkuScan: (String) -> Unit,
    onClear: () -> Unit,
    onCheckout: () -> Unit,
    onClose: () -> Unit,
) {
    when (overlay) {
        SaleOverlay.CART -> {
            CartSheet(state, money, onQuantity, onRemove, onCharge = {
                onClose()
                onCheckout()
            }, onDismiss = onClose)
        }

        SaleOverlay.CUSTOM_ITEM -> {
            CustomItemDialog(
                taxRates = state.taxRates,
                defaultTaxRate = state.defaultTaxRate,
                chargeTax = state.chargeTax,
                money = money,
                onAdd = { name, amount, taxId ->
                    onAddCustom(name, amount, taxId)
                    onClose()
                },
                onDismiss = onClose,
            )
        }

        SaleOverlay.SCANNER -> {
            ScannerDialog(mode = ScanMode.BARCODE, onDismiss = onClose) { code ->
                onClose()
                onSkuScan(code)
            }
        }

        SaleOverlay.CLEAR_CART -> {
            ConfirmDialog(
                title = stringResource(R.string.sale_clear_title),
                message = stringResource(R.string.sale_clear_message),
                confirmLabel = stringResource(R.string.sale_clear),
                destructive = true,
                onConfirm = {
                    onClear()
                    onClose()
                },
                onDismiss = onClose,
            )
        }

        null -> {}
    }
}

/**
 * Adds the product with a scanned SKU, calls [onAdd] when there was one, and says in [snackbar] whether one was
 * found. The work runs in the calling screen's scope, so it finishes even though the scanner closes straight away.
 */
@Composable
private fun rememberSkuHandler(
    snackbar: SnackbarHostState,
    addBySku: suspend (String) -> String?,
    onAdd: () -> Unit,
): (String) -> Unit {
    val scope = rememberCoroutineScope()
    val notFound = stringResource(R.string.sale_sku_not_found)
    val added = stringResource(R.string.sale_sku_added)
    val locale = currentLocale()
    return { code ->
        scope.launch {
            val name = addBySku(code)
            if (name != null) onAdd()
            snackbar.showSnackbar(if (name != null) added.format(locale, name) else notFound.format(locale, code))
        }
    }
}

/**
 * Opening or closing the search with [onSearch] ([search] is null unless the field is only shown on request), scanning
 * a barcode (when products have SKUs) and clearing the cart (when it has items).
 */
@Composable
private fun RowScope.SaleBarActions(
    canScan: Boolean,
    canClear: Boolean,
    search: SearchMode?,
    onScan: () -> Unit,
    onClear: () -> Unit,
    onSearch: () -> Unit,
) {
    if (search != null) SearchToggle(search, stringResource(R.string.sale_search), onSearch)
    if (canScan) {
        IconButton(onClick = onScan, modifier = Modifier.testTag("scanSku")) {
            Icon(Icons.Default.QrCodeScanner, contentDescription = stringResource(R.string.sale_scan_barcode))
        }
    }
    if (canClear) {
        IconButton(onClick = onClear, modifier = Modifier.testTag("clearCart")) {
            Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.sale_clear))
        }
    }
}

/**
 * The product browser with, in compact and medium windows, a checkout bar that opens the cart sheet; expanded windows
 * (840 dp wide or more) show the cart beside the products instead. A pre-authorisation has neither: choosing its item
 * opens checkout.
 */
@Composable
private fun SaleLayout(
    state: SaleUiState,
    money: MoneyFormatter,
    search: SearchControl,
    onCategory: (Long?) -> Unit,
    onAdd: (ProductEntity) -> Unit,
    onCustom: () -> Unit,
    onQuantity: (key: String, quantity: Int) -> Unit,
    onRemove: (key: String) -> Unit,
    onCart: () -> Unit,
    onCheckout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val wide = currentWindowAdaptiveInfoV2().windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND)
    val cart = !state.kind.singleItem
    Box(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                ProductBrowser(
                    state = state,
                    money = money,
                    search = search,
                    onCategory = onCategory,
                    onAdd = onAdd,
                    onCustom = onCustom,
                    modifier = Modifier.weight(1f),
                )
                if (cart && !wide) {
                    CheckoutBar(
                        itemCount = state.totals.itemCount,
                        total = money.format(state.totals.amounts.gross),
                        onCart = onCart,
                        onCharge = onCheckout,
                    )
                }
            }
            if (cart && wide) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.width(CART_PANE_WIDTH).fillMaxHeight()) {
                    Column {
                        CartList(state.cart.lines, money, onQuantity, onRemove, Modifier.weight(1f))
                        CheckoutBar(state.totals.itemCount, money.format(state.totals.amounts.gross), null, onCheckout)
                    }
                }
            }
        }
    }
}

/** The cart as a bottom sheet on narrow screens, with the charge button. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CartSheet(
    state: SaleUiState,
    money: MoneyFormatter,
    onQuantity: (key: String, quantity: Int) -> Unit,
    onRemove: (key: String) -> Unit,
    onCharge: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dimens = LocalDimens.current
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.padding(bottom = dimens.screenPadding)) {
            SheetTitle(stringResource(R.string.sale_cart))
            CartList(state.cart.lines, money, onQuantity, onRemove, Modifier.weight(1f, fill = false).heightIn(max = 420.dp))
            Box(Modifier.padding(horizontal = dimens.screenPadding)) {
                PrimaryButton(
                    text = stringResource(R.string.sale_charge, money.format(state.totals.amounts.gross)),
                    enabled = !state.totals.isEmpty,
                    onClick = onCharge,
                    modifier = Modifier.testTag("cartCharge"),
                )
            }
        }
    }
}

@Composable
private fun saleViewModel(
    kind: SaleKind,
    savedCard: Boolean,
): SaleViewModel {
    val container = LocalAppContainer.current
    return viewModel(key = if (savedCard) "savedCard" else kind.name) {
        val session = if (savedCard) container.savedCardSession else container.session(kind)
        SaleViewModel(container.catalog, session, container.settingsState, container::currency)
    }
}

/** Category filters, a separate custom-item action and tiles sized for two readable name lines. */
@Composable
internal fun ProductBrowser(
    state: SaleUiState,
    money: MoneyFormatter,
    search: SearchControl,
    onCategory: (Long?) -> Unit,
    onAdd: (ProductEntity) -> Unit,
    onCustom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimens = LocalDimens.current
    val gap = dimens.spacing
    // The screen's own margin, so the search, filters, custom item and grid line up with every other screen.
    val edge = dimens.screenPadding
    val tileHeight = dimens.tileHeight
    val grid = rememberLazyGridState()
    // A new filter starts at its first result, including when clearing it restores products before the old anchor.
    LaunchedEffect(state.query, state.selectedCategory) { grid.scrollToItem(0) }
    Column(modifier) {
        if (search.mode != SearchMode.HIDDEN) {
            SearchField(
                search.text,
                stringResource(R.string.sale_search),
                focus = search.mode == SearchMode.REQUESTED,
                modifier = Modifier.fillMaxWidth().padding(start = edge, end = edge, top = gap),
            )
        }
        if (state.categories.isNotEmpty()) {
            CategoryFilters(state.categories, state.selectedCategory, onCategory, edge)
        }
        SecondaryButton(
            text = stringResource(R.string.sale_custom_item),
            onClick = onCustom,
            icon = Icons.Default.Add,
            modifier = Modifier.fillMaxWidth().padding(start = edge, end = edge, top = gap).testTag("customItem"),
        )
        LazyVerticalGrid(
            columns = GridCells.Adaptive(132.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)),
            state = grid,
            contentPadding = PaddingValues(horizontal = edge, vertical = gap),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
            modifier = Modifier.fillMaxSize().testTag("productGrid"),
        ) {
            items(state.visibleProducts, key = { it.id }) { product ->
                // A pre-authorisation's item is never shown as in a cart: choosing it opens checkout.
                val inCart = if (state.kind.singleItem) 0 else state.quantityInCart(product.id)
                ProductTile(product, money.format(product.priceMinor), inCart, tileHeight) { onAdd(product) }
            }
            if (state.loaded && state.products.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        stringResource(if (state.preAuthorisation) R.string.pre_auth_no_products else R.string.sale_no_products),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.Small),
                    )
                }
            }
        }
    }
}

/** "All" and a chip per category; [selected] is null for all products. [edge] is the screen's side margin. */
@Composable
private fun CategoryFilters(
    categories: List<CategoryEntity>,
    selected: Long?,
    onSelect: (Long?) -> Unit,
    edge: Dp,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = edge),
        horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        modifier = Modifier.padding(top = if (LocalDimens.current.compact) Spacing.XSmall else Spacing.Small),
    ) {
        item { ChoiceChip(stringResource(R.string.sale_all), selected = selected == null, onClick = { onSelect(null) }) }
        items(categories, key = { it.id }) { category ->
            ChoiceChip(category.name, selected = selected == category.id, onClick = { onSelect(category.id) })
        }
    }
}

@Composable
private fun ProductTile(
    product: ProductEntity,
    price: String,
    quantity: Int,
    minHeight: Dp,
    onClick: () -> Unit,
) {
    val dimens = LocalDimens.current
    val gap = dimens.spacing
    val inCart = quantity > 0
    val inCartText = stringResource(R.string.sale_in_cart, quantity)
    // Products in the cart get a green outline and their count beside the price, where it never covers the name.
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = if (inCart) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = if (inCart) BorderStroke(BorderWidth, MaterialTheme.colorScheme.primary) else null,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .semantics { if (inCart) stateDescription = inCartText }
                .testTag("product_${product.id}"),
    ) {
        Column(Modifier.padding(horizontal = gap, vertical = dimens.tileVerticalPadding), verticalArrangement = Arrangement.SpaceBetween) {
            Text(
                product.name,
                style = MaterialTheme.typography.titleSmall.copy(lineHeight = 18.sp),
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = gap / 4), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    price,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (inCart) {
                    // The tile's state description says what the bare count means.
                    Badge(
                        containerColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("inCart_${product.id}").clearAndSetSemantics {},
                    ) {
                        Text(quantity.toString(), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckoutBar(
    itemCount: Int,
    total: String,
    onCart: (() -> Unit)?,
    onCharge: () -> Unit,
) {
    val dimens = LocalDimens.current
    // The same frame as the other screens' BottomActions (the scaffold has already made room for the navigation bar).
    Surface(shadowElevation = Elevation.ActionBar) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = dimens.screenPadding, vertical = dimens.spacing),
            horizontalArrangement = Arrangement.spacedBy(dimens.spacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onCart != null) {
                CompactSecondaryButton(
                    onClick = onCart,
                    enabled = itemCount > 0,
                    contentPadding = PaddingValues(horizontal = Spacing.Medium),
                    modifier = Modifier.heightIn(min = dimens.buttonHeight).testTag("cartButton"),
                ) {
                    Icon(Icons.Default.ShoppingCart, contentDescription = null, modifier = Modifier.size(IconSize.Inline))
                    Spacer(Modifier.width(6.dp))
                    Text(pluralStringResource(R.plurals.sale_items, itemCount, itemCount), style = MaterialTheme.typography.labelLarge)
                }
            }
            PrimaryButton(
                text = stringResource(R.string.sale_charge, total),
                onClick = onCharge,
                enabled = itemCount > 0,
                modifier = Modifier.weight(1f).testTag("charge"),
            )
        }
    }
}

@Composable
private fun CartList(
    lines: List<CartLine>,
    money: MoneyFormatter,
    onQuantity: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (lines.isEmpty()) {
        EmptyState(
            Icons.Default.ShoppingCart,
            stringResource(R.string.sale_cart_empty),
            stringResource(R.string.sale_cart_empty_hint),
            modifier,
        )
        return
    }
    LazyColumn(modifier.testTag("cartList")) {
        items(lines, key = { it.key }) { line ->
            Row(
                Modifier.fillMaxWidth().padding(
                    horizontal = LocalDimens.current.rowHorizontalPadding,
                    vertical = LocalDimens.current.rowPadding,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(line.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${money.format(line.unitPrice)} · ${line.tax.label()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                QuantityStepper(line.quantity, line.name, onChange = { onQuantity(line.key, it) })
                IconButton(onClick = { onRemove(line.key) }) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.action_remove_item, line.name))
                }
            }
            HorizontalDivider()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomItemDialog(
    taxRates: List<TaxRateEntity>,
    defaultTaxRate: TaxRateEntity?,
    chargeTax: Boolean,
    money: MoneyFormatter,
    onAdd: (name: String, amountMinor: Long, taxRateId: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    // What was typed survives rotation and process death; the amount as its minor units, the rate by its ID.
    var amountMinor by rememberSaveable { mutableLongStateOf(0L) }
    val entry = AmountEntry(amountMinor)
    var name by rememberSaveable { mutableStateOf("") }
    // Items without tax get a 0% rate from the same list; with tax switched off the rate is kept but not shown.
    var taxRateId by rememberSaveable { mutableStateOf(defaultTaxRate?.id) }
    val taxRate = taxRates.firstOrNull { it.id == taxRateId } ?: defaultTaxRate
    val defaultName = stringResource(R.string.sale_custom_default_name)
    val dimens = LocalDimens.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // On small screens only the keys scroll if needed; Add stays below them.
        Surface(
            shape = if (dimens.compact) RectangleShape else MaterialTheme.shapes.large,
            modifier = if (dimens.compact) Modifier.fillMaxSize() else Modifier.fillMaxWidth().padding(Spacing.Large),
        ) {
            Column(
                (
                    if (dimens.compact) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier.verticalScroll(
                            rememberScrollState(),
                        )
                    }
                ).padding(dimens.screenPadding),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing),
            ) {
                if (!dimens.compact) Text(stringResource(R.string.sale_custom_item), style = MaterialTheme.typography.titleLarge)
                Text(
                    money.format(entry.minor),
                    style = dimens.amountStyle,
                    modifier = Modifier.fillMaxWidth().testTag("customAmount"),
                    textAlign = TextAlign.Center,
                )
                CustomItemName(name, defaultName, onChange = { name = it.take(60) })
                if (chargeTax) TaxRatePicker(taxRates, taxRate, onSelect = { taxRateId = it.id })
                NumericKeypad(
                    onDigit = { amountMinor = entry.append(it).minor },
                    onDoubleZero = { amountMinor = entry.appendDoubleZero().minor },
                    onBackspace = { amountMinor = entry.backspace().minor },
                    modifier = if (dimens.compact) Modifier.weight(1f) else Modifier,
                    fill = dimens.compact,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(dimens.spacing)) {
                    SecondaryButton(stringResource(R.string.action_cancel), onDismiss, Modifier.weight(1f))
                    PrimaryButton(
                        text = stringResource(R.string.action_add),
                        enabled = entry.minor > 0 && taxRate != null,
                        onClick = { taxRate?.let { onAdd(name.trim().ifEmpty { defaultName }, entry.minor, it.id) } },
                        modifier = Modifier.weight(1f).testTag("addCustom"),
                    )
                }
            }
        }
    }
}

/** The optional description of a custom item, [defaultName] when left empty. */
@Composable
private fun CustomItemName(
    name: String,
    defaultName: String,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = name,
    onValueChange = onChange,
    label = { Text(stringResource(R.string.sale_custom_description)) },
    placeholder = { Text(defaultName) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
    modifier = Modifier.fillMaxWidth(),
)

/** A drop-down to choose one of [taxRates], showing each as its name and rate. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaxRatePicker(
    taxRates: List<TaxRateEntity>,
    selected: TaxRateEntity?,
    onSelect: (TaxRateEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }, modifier = modifier) {
        OutlinedTextField(
            value = selected?.let { AppliedTax(it.name, it.rateMilliPercent).label() }.orEmpty(),
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.tax_rate)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).testTag("taxRatePicker"),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            taxRates.forEach { rate ->
                DropdownMenuItem(
                    text = { Text(AppliedTax(rate.name, rate.rateMilliPercent).label()) },
                    onClick = {
                        onSelect(rate)
                        expanded = false
                    },
                )
            }
        }
    }
}

private const val SEARCH_THRESHOLD = 8

/** The width of the cart beside the products in an expanded window. */
private val CART_PANE_WIDTH = 340.dp
