@file:OptIn(ExperimentalLayoutApi::class)

package com.neekhar.pccontrol.feature.expenses

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.ShoppingCart
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import com.neekhar.pccontrol.core.theme.PcDimens
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcBottomSheet
import com.neekhar.pccontrol.core.ui.PcButton
import com.neekhar.pccontrol.core.ui.PcButtonVariant
import com.neekhar.pccontrol.core.ui.PcCard
import com.neekhar.pccontrol.core.ui.PcCompactTextField
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcScaffold
import com.neekhar.pccontrol.core.ui.PcSectionLabel
import com.neekhar.pccontrol.core.ui.PcSwitch
import com.neekhar.pccontrol.core.ui.PcTone
import com.neekhar.pccontrol.core.ui.rememberAdaptiveHorizontalPadding
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val WHEN_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", Locale.ENGLISH)

private fun formatWhen(epochSec: Long): String =
    if (epochSec <= 0) "" else WHEN_FORMAT.format(Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()))
        .replace("AM", "am").replace("PM", "pm")

private fun rupees(paise: Long) = ExpenseSplitMath.formatRupees(paise)

/** Callbacks for the Split section and the people sheet (expense id first). */
@Immutable
class SplitActions(
    val onSplitMode: (Long, SplitMode) -> Unit,
    val onSplitCount: (Long, Int) -> Unit,
    val onCustomShare: (Long, String, String) -> Unit,
    val onTogglePerson: (Long, SplitwisePerson) -> Unit,
    val onPickGroup: (Long, SplitwiseGroup, Boolean) -> Unit,
    val onResetPeople: (Long) -> Unit,
    val onLoadPeople: (Boolean) -> Unit,
)

/** "You", a flatmate's or friend's first name, or "Guest 2". */
private fun nameOf(key: String, draft: ExpenseDraft, meta: ExpensesMetaResponse?): String = when {
    key == ExpenseSplitMath.SELF -> "You"
    ExpenseSplitMath.isGuest(key) -> "Guest ${key.removePrefix(ExpenseSplitMath.GUEST_PREFIX)}"
    else -> draft.names[key]
        ?: meta?.members?.firstOrNull { it.key == key }?.name?.substringBefore(' ')?.takeIf { it.isNotBlank() }
        ?: key.replaceFirstChar { it.uppercase() }
}

@Composable
fun ExpensesScreen(
    api: PcApiClient,
    cache: LocalCache,
    onBack: () -> Unit,
    viewModel: ExpensesViewModel = viewModel(key = "expenses_vm", factory = ExpensesViewModel.factory(api, cache)),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose { viewModel.onPause() }
    }
    LaunchedEffect(viewModel) {
        viewModel.events.collect { ev ->
            when (ev) {
                is ExpensesEvent.OpenUrl -> {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ev.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "Cashew is not installed", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    ExpensesScreenContent(
        state = state,
        onBack = onBack,
        onSync = viewModel::sync,
        onItemMode = viewModel::setItemMode,
        onToggleItemMember = viewModel::toggleItemMember,
        onCategory = viewModel::setCategory,
        onWallet = viewModel::setWallet,
        onSplitwise = viewModel::setPostToSplitwise,
        split = remember(viewModel) {
            SplitActions(
                onSplitMode = viewModel::setSplitMode,
                onSplitCount = viewModel::setSplitCount,
                onCustomShare = viewModel::setCustomShare,
                onTogglePerson = viewModel::togglePerson,
                onPickGroup = viewModel::pickGroup,
                onResetPeople = viewModel::resetPeople,
                onLoadPeople = { force -> viewModel.loadPeople(force) },
            )
        },
        onConfirm = { id -> viewModel.confirm(id, openEditor = false) },
        onEdit = { id -> viewModel.confirm(id, openEditor = true) },
        onIgnore = viewModel::ignore,
    )
}

private sealed interface PickerTarget {
    data class Category(val expenseId: Long) : PickerTarget
    data class Wallet(val expenseId: Long) : PickerTarget
    data class People(val expenseId: Long) : PickerTarget
}

@Composable
fun ExpensesScreenContent(
    state: ExpensesUiState,
    onBack: () -> Unit,
    onSync: () -> Unit,
    onItemMode: (Long, Long, String) -> Unit,
    onToggleItemMember: (Long, Long, String) -> Unit,
    onCategory: (Long, String, String?) -> Unit,
    onWallet: (Long, String) -> Unit,
    onSplitwise: (Long, Boolean) -> Unit,
    split: SplitActions,
    onConfirm: (Long) -> Unit,
    onEdit: (Long) -> Unit,
    onIgnore: (Long) -> Unit,
) {
    val list = rememberLazyListState()
    var picker by remember { mutableStateOf<PickerTarget?>(null) }
    val openPeople = { id: Long ->
        split.onLoadPeople(false)
        picker = PickerTarget.People(id)
    }
    val status = when {
        state.sync.running -> "Syncing orders…"
        state.expenses.isEmpty() -> "All logged"
        else -> "${state.expenses.size} to log"
    }
    PcScaffold(
        title = "Expenses",
        statusText = status,
        statusTone = if (state.problems.isNotEmpty()) PcTone.Warn else PcTone.Ok,
        showStatusDot = true,
        onBack = onBack,
        listState = list,
        actions = {
            PcIconButton(icon = Icons.Rounded.Autorenew, contentDescription = "Sync now", onClick = onSync)
        },
    ) { padding ->
        val side = rememberAdaptiveHorizontalPadding(maxWidth = 760.dp)
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(side, padding.calculateTopPadding(), side, 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (state.problems.isNotEmpty()) {
                item(key = "health") { HealthBanner(state.problems) }
            }
            state.error?.let { err ->
                item(key = "error") { PcErrorBanner(title = "Couldn't load expenses", message = err) }
            }
            if (!state.loading && state.expenses.isEmpty()) {
                item(key = "empty") {
                    PcEmptyState(
                        icon = Icons.Rounded.ShoppingCart,
                        title = "Nothing to log",
                        body = "New Amazon Now, Instamart, Blinkit and Zepto orders and card alerts show up here.",
                    )
                }
            }
            items(state.expenses, key = { it.id }) { e ->
                val draft = state.drafts[e.id] ?: ExpensesViewModel.draftFor(e, state.meta)
                val busy = state.busyId == e.id
                if (e.isItemized) {
                    ItemizedSplitCard(
                        expense = e,
                        draft = draft,
                        meta = state.meta,
                        busy = busy,
                        onItemMode = { itemId, mode -> onItemMode(e.id, itemId, mode) },
                        onToggleItemMember = { itemId, m -> onToggleItemMember(e.id, itemId, m) },
                        onOpenPeople = { openPeople(e.id) },
                        onPickCategory = { picker = PickerTarget.Category(e.id) },
                        onPickWallet = { picker = PickerTarget.Wallet(e.id) },
                        onSplitwise = { onSplitwise(e.id, it) },
                        onConfirm = { onConfirm(e.id) },
                        onEdit = { onEdit(e.id) },
                        onIgnore = { onIgnore(e.id) },
                    )
                } else {
                    SimpleExpenseCard(
                        expense = e,
                        draft = draft,
                        meta = state.meta,
                        busy = busy,
                        split = split,
                        onOpenPeople = { openPeople(e.id) },
                        onSplitwise = { onSplitwise(e.id, it) },
                        onPickCategory = { picker = PickerTarget.Category(e.id) },
                        onPickWallet = { picker = PickerTarget.Wallet(e.id) },
                        onConfirm = { onConfirm(e.id) },
                        onEdit = { onEdit(e.id) },
                        onIgnore = { onIgnore(e.id) },
                    )
                }
            }
        }
    }

    when (val p = picker) {
        is PickerTarget.Category -> CategoryPicker(
            categories = state.meta?.categories.orEmpty().filterNot { it.income || it.name == "Balance Correction" },
            selected = state.drafts[p.expenseId]?.let { it.category to it.subcategory },
            onPick = { cat, sub ->
                onCategory(p.expenseId, cat, sub)
                picker = null
            },
            onDismiss = { picker = null },
        )
        is PickerTarget.Wallet -> WalletPicker(
            wallets = state.meta?.wallets.orEmpty(),
            selected = state.drafts[p.expenseId]?.wallet,
            onPick = { w ->
                onWallet(p.expenseId, w)
                picker = null
            },
            onDismiss = { picker = null },
        )
        is PickerTarget.People -> {
            val e = state.expenses.firstOrNull { it.id == p.expenseId }
            val d = e?.let { state.drafts[it.id] ?: ExpensesViewModel.draftFor(it, state.meta) }
            if (e == null || d == null) {
                LaunchedEffect(p.expenseId) { picker = null }
            } else {
                PeopleSheet(
                    draft = d,
                    people = state.people,
                    loading = state.peopleLoading,
                    error = state.peopleError,
                    itemized = e.isItemized,
                    onToggle = { person -> split.onTogglePerson(e.id, person) },
                    onPickGroup = { g, isDefault -> split.onPickGroup(e.id, g, isDefault) },
                    onReset = { split.onResetPeople(e.id) },
                    onRetry = { split.onLoadPeople(true) },
                    onDismiss = { picker = null },
                )
            }
        }
        null -> Unit
    }
}

@Composable
private fun HealthBanner(problems: List<CollectorHealth>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        problems.forEach { h ->
            val title = when (h.status) {
                "auth_expired" -> "${h.label} logged out"
                "parse_error" -> "${h.label} parser broke"
                "needs_config" -> "${h.label} needs setup"
                else -> "${h.label} sync failing"
            }
            PcErrorBanner(
                title = title,
                message = h.message.ifBlank { h.lastError },
                tone = if (h.status == "needs_config" || h.status == "error") PcTone.Warn else PcTone.Bad,
            )
        }
    }
}

@Composable
private fun ExpenseHeader(expense: PendingExpense) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Row(verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(expense.merchant, style = type.cardTitle, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                formatWhen(expense.occurredAt).takeIf { it.isNotEmpty() },
                expense.cardLast4?.let { "Card $it" },
                expense.orderRef?.takeIf { expense.isItemized },
            ).joinToString(" · ")
            Text(meta, style = type.caption.tabular(), color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(rupees(expense.totalPaise), style = type.metricValue.tabular(), color = colors.text)
            if (expense.refundPaise > 0) {
                Text("Refund ${rupees(-expense.refundPaise)}", style = type.caption.tabular(), color = colors.textDim)
            }
            if (expense.cashbackPaise > 0) {
                Text(
                    "Cashback ${rupees(expense.cashbackPaise)}",
                    style = type.caption.tabular(),
                    color = colors.accent,
                )
            }
        }
    }
}

@Composable
private fun SplitChip(label: String, selected: Boolean, onClick: (() -> Unit)?) {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(PcDimens.RadiusPill))
            .background(if (selected) colors.accentSoft else colors.surfaceRaised)
            .then(if (onClick != null) Modifier.clickable(role = Role.RadioButton, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) colors.accent else colors.textDim,
            style = PcTheme.type.chip.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun MetaChip(label: String, value: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(PcDimens.RadiusMd))
            .background(colors.surfaceRaised)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(label, style = type.micro, color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            value ?: "Choose",
            style = type.label,
            color = if (value == null) colors.warn else colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CategoryChip(expense: PendingExpense, draft: ExpenseDraft, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val guessed = expense.categoryGuessed && !draft.categoryEdited
    MetaChip(
        label = if (guessed) "Category (guess)" else "Category",
        value = ExpenseQuickLog.categoryLabel(draft.category, draft.subcategory),
        onClick = onClick,
        modifier = modifier,
    )
}

/** "You ₹400 · Omkar ₹400 · 2 others ₹800": named people first, guests folded into one total. */
private fun shareLine(order: List<String>, shares: Map<String, Long>, draft: ExpenseDraft, meta: ExpensesMetaResponse?): String {
    val guests = order.filter { ExpenseSplitMath.isGuest(it) }
    val named = order.filterNot { ExpenseSplitMath.isGuest(it) }.map { "${nameOf(it, draft, meta)} ${rupees(shares[it] ?: 0L)}" }
    val others = if (guests.isEmpty()) {
        null
    } else {
        val sum = guests.sumOf { shares[it] ?: 0L }
        (if (guests.size == 1) "Others" else "${guests.size} others") + " ${rupees(sum)}"
    }
    return (named + listOfNotNull(others)).joinToString("  ·  ")
}

@Composable
private fun ShareSummary(order: List<String>, shares: Map<String, Long>, draft: ExpenseDraft, meta: ExpensesMetaResponse?) {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PcDimens.RadiusMd))
            .background(colors.surfaceRaised)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            shareLine(order, shares, draft, meta),
            style = PcTheme.type.label.tabular().copy(fontSize = 14.sp),
            color = colors.text,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "Luxtay New · You, Shivam, Vansh   Change": opens the people sheet. */
@Composable
private fun PeopleChip(label: String, people: String, onClick: () -> Unit) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PcDimens.RadiusMd))
            .background(colors.surfaceRaised)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = type.micro, color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(people, style = type.label, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text("Change ›", style = type.caption, color = colors.textDim, maxLines = 1)
    }
}

@Composable
private fun SplitwiseToggle(
    draft: ExpenseDraft,
    shares: Map<String, Long>,
    meta: ExpensesMetaResponse?,
    busy: Boolean,
    onSplitwise: (Boolean) -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val configured = meta?.splitwise?.configured == true
    val othersOwe = shares.any { (k, v) -> k != ExpenseSplitMath.SELF && v > 0 }
    val guestsOwe = shares.any { (k, v) -> ExpenseSplitMath.isGuest(k) && v > 0 }
    val enabled = configured && othersOwe && !guestsOwe
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Post to Splitwise", style = type.body, color = colors.text)
            val hint = when {
                !configured -> "Not connected on the laptop"
                !othersOwe -> "Only you are involved"
                guestsOwe -> "Guests aren't on Splitwise; pick friends to post"
                else -> ExpensesViewModel.splitwiseGroupLabel(draft, shares, meta)
            }
            Text(hint, style = type.caption, color = colors.textFaint, maxLines = 2)
        }
        PcSwitch(
            checked = draft.postToSplitwise && enabled,
            onCheckedChange = onSplitwise,
            enabled = enabled && !busy,
        )
    }
}

@Composable
private fun ItemizedSplitCard(
    expense: PendingExpense,
    draft: ExpenseDraft,
    meta: ExpensesMetaResponse?,
    busy: Boolean,
    onItemMode: (Long, String) -> Unit,
    onToggleItemMember: (Long, String) -> Unit,
    onOpenPeople: () -> Unit,
    onPickCategory: () -> Unit,
    onPickWallet: () -> Unit,
    onSplitwise: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val order = ExpenseSplitMath.draftOrder(expense, draft)
    val shares = ExpenseSplitMath.sharesForDraft(expense, draft)
    val isFlat = draft.groupId == null && order == ExpenseSplitMath.MEMBERS
    val groupLabel = draft.groupName ?: (if (isFlat) (meta?.splitwise?.groupName ?: "Luxtay New") else "Split with")

    PcCard(contentPadding = PaddingValues(16.dp)) {
        ExpenseHeader(expense)
        Spacer(Modifier.height(12.dp))
        PeopleChip(groupLabel, order.joinToString(", ") { nameOf(it, draft, meta) }, onOpenPeople)
        Spacer(Modifier.height(6.dp))
        expense.items.forEachIndexed { idx, item ->
            val members = draft.assignments[item.id] ?: item.members
            val rule = runCatching { ExpenseSplitMath.ruleFor(members, order) }.getOrDefault(ExpenseSplitMath.RULE_SHARED)
            val customOpen = item.id in draft.customOpen
            Column(modifier = Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.name, style = type.body, color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(
                            item.unitLabel.takeIf { it.isNotBlank() },
                            "×${item.quantity}".takeIf { item.quantity > 1 },
                        ).joinToString(" · ")
                        if (sub.isNotEmpty()) Text(sub, style = type.caption, color = colors.textFaint)
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(rupees(item.amountPaise), style = type.label.tabular(), color = colors.text)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SplitChip("÷${order.size}", rule == ExpenseSplitMath.RULE_SHARED && !customOpen) {
                        onItemMode(item.id, ExpenseSplitMath.RULE_SHARED)
                    }
                    SplitChip("Me", rule == ExpenseSplitMath.RULE_SELF && !customOpen) {
                        onItemMode(item.id, ExpenseSplitMath.RULE_SELF)
                    }
                    SplitChip(
                        if (rule == ExpenseSplitMath.RULE_CUSTOM) members.joinToString("+") { nameOf(it, draft, meta) } else "Custom",
                        rule == ExpenseSplitMath.RULE_CUSTOM || customOpen,
                    ) { onItemMode(item.id, ExpenseSplitMath.RULE_CUSTOM) }
                }
                if (customOpen) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        order.forEach { m ->
                            SplitChip(if (m == ExpenseSplitMath.SELF) "Me" else nameOf(m, draft, meta), m in members) {
                                onToggleItemMember(item.id, m)
                            }
                        }
                    }
                }
            }
            if (idx < expense.items.lastIndex) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
            }
        }
        if (expense.fees.isNotEmpty() || expense.refundPaise > 0 || expense.cashbackPaise > 0) {
            Spacer(Modifier.height(8.dp))
            expense.fees.forEach { fee -> FeeRow(fee.label, fee.amountPaise) }
            if (expense.cashbackPaise > 0) FeeRow("Cashback (not deducted)", expense.cashbackPaise)
            if (expense.refundPaise > 0) FeeRow("Refund", -expense.refundPaise)
            Text(
                "Fees, discounts and refunds are shared in proportion to item prices.",
                style = type.micro,
                color = colors.textFaint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        ShareSummary(order, shares, draft, meta)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CategoryChip(expense, draft, onPickCategory, Modifier.weight(1f))
            MetaChip("Account", draft.wallet, onPickWallet, Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        SplitwiseToggle(draft, shares, meta, busy, onSplitwise)
        Spacer(Modifier.height(10.dp))
        ActionButtons(busy = busy, primary = "Confirm & Log to Cashew", onConfirm = onConfirm, onEdit = onEdit, onIgnore = onIgnore)
    }
}

@Composable
private fun FeeRow(label: String, paise: Long) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = type.caption, color = colors.textDim, modifier = Modifier.weight(1f), maxLines = 1)
        Text(rupees(paise), style = type.caption.tabular(), color = colors.textDim)
    }
}

@Composable
private fun ActionButtons(busy: Boolean, primary: String, onConfirm: () -> Unit, onEdit: () -> Unit, onIgnore: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PcButton(label = primary, onClick = onConfirm, busy = busy, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PcButton(
                label = "Edit in Cashew",
                onClick = onEdit,
                variant = PcButtonVariant.Subtle,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
            PcButton(
                label = "Ignore",
                onClick = onIgnore,
                variant = PcButtonVariant.Subtle,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SimpleExpenseCard(
    expense: PendingExpense,
    draft: ExpenseDraft,
    meta: ExpensesMetaResponse?,
    busy: Boolean,
    split: SplitActions,
    onOpenPeople: () -> Unit,
    onSplitwise: (Boolean) -> Unit,
    onPickCategory: () -> Unit,
    onPickWallet: () -> Unit,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val shares = ExpenseSplitMath.sharesForDraft(expense, draft)
    val mine = shares[ExpenseSplitMath.SELF] ?: 0L
    PcCard(contentPadding = PaddingValues(16.dp)) {
        ExpenseHeader(expense)
        if (!expense.merchantRaw.isNullOrBlank() && expense.merchantRaw != expense.merchant) {
            Text(expense.merchantRaw, style = type.caption, color = colors.textFaint, maxLines = 1)
        }
        Spacer(Modifier.height(12.dp))
        SplitSection(expense, draft, meta, shares, split, onOpenPeople)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CategoryChip(expense, draft, onPickCategory, Modifier.weight(1f))
            MetaChip("Account", draft.wallet, onPickWallet, Modifier.weight(1f))
        }
        if (draft.splitMode != SplitMode.JustMe) {
            Spacer(Modifier.height(6.dp))
            SplitwiseToggle(draft, shares, meta, busy, onSplitwise)
        }
        Spacer(Modifier.height(12.dp))
        val primary = if (draft.splitMode != SplitMode.JustMe && mine > 0 && mine != expense.splitTotalPaise) {
            "Log my ${rupees(mine)} to Cashew"
        } else {
            "Log to Cashew"
        }
        ActionButtons(busy = busy, primary = primary, onConfirm = onConfirm, onEdit = onEdit, onIgnore = onIgnore)
    }
}

/** Just me · Split ÷N · Custom ₹, the people in it, and a live "Your share" for Cashew. */
@Composable
private fun SplitSection(
    expense: PendingExpense,
    draft: ExpenseDraft,
    meta: ExpensesMetaResponse?,
    shares: Map<String, Long>,
    split: SplitActions,
    onOpenPeople: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val id = expense.id
    val mode = draft.splitMode
    val order = ExpenseSplitMath.draftOrder(expense, draft)
    val total = expense.splitTotalPaise
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Split", style = type.caption, color = colors.textDim)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SplitChip("Just me", mode == SplitMode.JustMe) { split.onSplitMode(id, SplitMode.JustMe) }
            SplitChip(if (mode == SplitMode.Equal) "Split ÷${order.size}" else "Split ÷N", mode == SplitMode.Equal) {
                split.onSplitMode(id, SplitMode.Equal)
            }
            SplitChip("Custom ₹", mode == SplitMode.Custom) { split.onSplitMode(id, SplitMode.Custom) }
        }
        if (mode != SplitMode.JustMe) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                draft.participants.forEach { k ->
                    if (k == ExpenseSplitMath.SELF) {
                        SplitChip("You", selected = true, onClick = null)
                    } else {
                        SplitChip("${nameOf(k, draft, meta)}  ×", selected = true) {
                            split.onTogglePerson(id, SplitwisePerson(key = k, firstName = nameOf(k, draft, meta)))
                        }
                    }
                }
                SplitChip("+ Splitwise friends", selected = false, onClick = onOpenPeople)
            }
        }
        if (mode == SplitMode.Equal) {
            val n = order.size
            val min = maxOf(2, draft.participants.size)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Ways", style = type.body, color = colors.text)
                    val guests = order.count { ExpenseSplitMath.isGuest(it) }
                    if (guests > 0) {
                        Text(
                            if (guests == 1) "1 person not picked" else "$guests people not picked",
                            style = type.caption,
                            color = colors.textFaint,
                        )
                    }
                }
                SplitChip("−", selected = false, onClick = if (n > min) ({ split.onSplitCount(id, n - 1) }) else null)
                Text(
                    "÷$n",
                    style = type.label.tabular(),
                    color = colors.text,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                SplitChip("+", selected = false, onClick = if (n < ExpenseSplitMath.MAX_PARTICIPANTS) ({ split.onSplitCount(id, n + 1) }) else null)
            }
        }
        if (mode == SplitMode.Custom) {
            if (ExpenseSplitMath.customEntersOwnShare(draft)) {
                ShareField("Your share", draft.customShares[ExpenseSplitMath.SELF].orEmpty()) {
                    split.onCustomShare(id, ExpenseSplitMath.SELF, it)
                }
            } else {
                ExpenseSplitMath.customOthers(draft).forEach { k ->
                    ShareField(nameOf(k, draft, meta), draft.customShares[k].orEmpty()) { split.onCustomShare(id, k, it) }
                }
            }
            if (ExpenseSplitMath.customShares(total, draft) == null) {
                Text(
                    "Shares can't be more than ${rupees(total)}",
                    style = type.caption,
                    color = colors.warn,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PcDimens.RadiusMd))
                .background(colors.surfaceRaised)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Your share", style = type.label, color = colors.textDim)
                if (mode != SplitMode.JustMe && order.size > 1) {
                    Text(
                        shareLine(order.drop(1), shares, draft, meta),
                        style = type.caption.tabular(),
                        color = colors.textFaint,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                rupees(shares[ExpenseSplitMath.SELF] ?: 0L),
                style = type.label.tabular().copy(fontSize = 16.sp),
                color = colors.text,
            )
        }
    }
}

@Composable
private fun ShareField(label: String, value: String, onValueChange: (String) -> Unit) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = type.body,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        PcCompactTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = "₹0",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.width(128.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryPicker(
    categories: List<ExpenseCategory>,
    selected: Pair<String?, String?>?,
    onPick: (String, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    PcBottomSheet(onDismissRequest = onDismiss, title = "Category") {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            PcListCard {
                categories.forEach { c ->
                    PcListRow(
                        title = c.name,
                        selected = selected != null && selected.first == c.name && selected.second == null,
                        onClick = { onPick(c.name, null) },
                        showDivider = true,
                    )
                    c.subcategories.forEach { sub ->
                        PcListRow(
                            title = sub,
                            subtitle = "in ${c.name}",
                            selected = selected != null && selected.first == c.name && selected.second == sub,
                            onClick = { onPick(c.name, sub) },
                            showDivider = true,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WalletPicker(wallets: List<String>, selected: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    PcBottomSheet(onDismissRequest = onDismiss, title = "Account") {
        PcListCard {
            wallets.forEachIndexed { i, w ->
                PcListRow(
                    title = w,
                    selected = w == selected,
                    onClick = { onPick(w) },
                    showDivider = i < wallets.lastIndex,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeopleSheet(
    draft: ExpenseDraft,
    people: SplitwisePeopleResponse?,
    loading: Boolean,
    error: String?,
    itemized: Boolean,
    onToggle: (SplitwisePerson) -> Unit,
    onPickGroup: (SplitwiseGroup, Boolean) -> Unit,
    onReset: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    var query by remember { mutableStateOf("") }
    PcBottomSheet(onDismissRequest = onDismiss, title = "Split with") {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (people == null) {
                if (error != null && !loading) {
                    PcErrorBanner(title = "Couldn't load Splitwise", message = error)
                    PcButton(label = "Try again", onClick = onRetry, variant = PcButtonVariant.Subtle, modifier = Modifier.fillMaxWidth())
                } else {
                    Text("Loading Splitwise friends…", style = type.caption, color = colors.textDim)
                }
            } else {
                PcCompactTextField(value = query, onValueChange = { query = it }, placeholder = "Search friends")
                val q = query.trim().lowercase()
                if (q.isEmpty()) {
                    PcSectionLabel("Groups")
                    val groups = listOf(people.defaultGroup to true) + people.groups.map { it to false }
                    PcListCard {
                        groups.forEachIndexed { i, (g, isDefault) ->
                            val keys = g.members.map { it.key }.toSet() + ExpenseSplitMath.SELF
                            val sameGroup = if (isDefault) draft.groupId == null else draft.groupId == g.id
                            PcListRow(
                                title = g.name,
                                subtitle = g.members.filter { it.key != ExpenseSplitMath.SELF }
                                    .joinToString(", ") { it.shortName }
                                    .ifBlank { "Just you" },
                                selected = sameGroup && keys == draft.participants.toSet(),
                                onClick = { onPickGroup(g, isDefault) },
                                showChevron = false,
                                showDivider = i < groups.lastIndex,
                            )
                        }
                    }
                }
                PcSectionLabel("Friends")
                val friends = people.friends.filter { q.isEmpty() || it.name.lowercase().contains(q) }
                PcListCard {
                    if (friends.isEmpty()) {
                        PcListRow(title = if (q.isEmpty()) "No Splitwise friends" else "No friends match", showDivider = false)
                    }
                    friends.forEachIndexed { i, f ->
                        val picked = f.key in draft.participants
                        PcListRow(
                            title = f.name,
                            selected = picked,
                            trailingContent = {
                                if (picked) Text("✓", style = type.label, color = colors.accent)
                            },
                            showChevron = false,
                            onClick = { onToggle(f) },
                            showDivider = i < friends.lastIndex,
                        )
                    }
                }
                if (loading) Text("Refreshing…", style = type.caption, color = colors.textFaint)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PcButton(
                        label = if (itemized) "Back to ${people.defaultGroup.name.ifBlank { "the flat" }}" else "Just me",
                        onClick = onReset,
                        variant = PcButtonVariant.Subtle,
                        modifier = Modifier.weight(1f),
                    )
                    PcButton(label = "Done", onClick = onDismiss, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
