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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.ShoppingCart
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.neekhar.pccontrol.core.ui.PcEmptyState
import com.neekhar.pccontrol.core.ui.PcErrorBanner
import com.neekhar.pccontrol.core.ui.PcIconButton
import com.neekhar.pccontrol.core.ui.PcListCard
import com.neekhar.pccontrol.core.ui.PcListRow
import com.neekhar.pccontrol.core.ui.PcScaffold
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
        onConfirm = { id -> viewModel.confirm(id, openEditor = false) },
        onEdit = { id -> viewModel.confirm(id, openEditor = true) },
        onIgnore = viewModel::ignore,
    )
}

private sealed interface PickerTarget {
    data class Category(val expenseId: Long) : PickerTarget
    data class Wallet(val expenseId: Long) : PickerTarget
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
    onConfirm: (Long) -> Unit,
    onEdit: (Long) -> Unit,
    onIgnore: (Long) -> Unit,
) {
    val list = rememberLazyListState()
    var picker by remember { mutableStateOf<PickerTarget?>(null) }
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
                        busy = busy,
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
private fun SplitChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = PcTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(PcDimens.RadiusPill))
            .background(if (selected) colors.accentSoft else colors.surfaceRaised)
            .clickable(role = Role.RadioButton, onClick = onClick)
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

@Composable
private fun ShareSummary(shares: Map<String, Long>, names: Map<String, String>) {
    val colors = PcTheme.colors
    val text = ExpenseSplitMath.MEMBERS.joinToString("  ·  ") { m ->
        val label = if (m == ExpenseSplitMath.SELF) "You" else names[m] ?: m.replaceFirstChar { it.uppercase() }
        "$label ${rupees(shares[m] ?: 0L)}"
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PcDimens.RadiusMd))
            .background(colors.surfaceRaised)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(text, style = PcTheme.type.label.tabular().copy(fontSize = 14.sp), color = colors.text, maxLines = 2)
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
    onPickCategory: () -> Unit,
    onPickWallet: () -> Unit,
    onSplitwise: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val names = meta?.members.orEmpty().associate { it.key to it.name.substringBefore(' ').ifBlank { it.key } }
    val shares = ExpenseSplitMath.sharesFor(expense, draft.assignments, draft.simpleMembers)
    val othersOwe = shares.any { (k, v) -> k != ExpenseSplitMath.SELF && v > 0 }
    val splitwiseConfigured = meta?.splitwise?.configured == true

    PcCard(contentPadding = PaddingValues(16.dp)) {
        ExpenseHeader(expense)
        Spacer(Modifier.height(12.dp))
        expense.items.forEachIndexed { idx, item ->
            val members = draft.assignments[item.id] ?: item.members
            val rule = runCatching { ExpenseSplitMath.ruleFor(members) }.getOrDefault(ExpenseSplitMath.RULE_SHARED)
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
                    SplitChip("÷3", rule == ExpenseSplitMath.RULE_SHARED && !customOpen) {
                        onItemMode(item.id, ExpenseSplitMath.RULE_SHARED)
                    }
                    SplitChip("Me", rule == ExpenseSplitMath.RULE_SELF && !customOpen) {
                        onItemMode(item.id, ExpenseSplitMath.RULE_SELF)
                    }
                    SplitChip(
                        if (rule == ExpenseSplitMath.RULE_CUSTOM) members.joinToString("+") { names[it] ?: it } else "Custom",
                        rule == ExpenseSplitMath.RULE_CUSTOM || customOpen,
                    ) { onItemMode(item.id, ExpenseSplitMath.RULE_CUSTOM) }
                }
                if (customOpen) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ExpenseSplitMath.MEMBERS.forEach { m ->
                            SplitChip(if (m == ExpenseSplitMath.SELF) "Me" else names[m] ?: m, m in members) {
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
        ShareSummary(shares, names)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CategoryChip(expense, draft, onPickCategory, Modifier.weight(1f))
            MetaChip("Account", draft.wallet, onPickWallet, Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Post to Splitwise (${meta?.splitwise?.groupName ?: "Luxtay New"})", style = type.body, color = colors.text)
                val hint = when {
                    !splitwiseConfigured -> "Not connected on the laptop"
                    !othersOwe -> "Only you are involved"
                    else -> null
                }
                hint?.let { Text(it, style = type.caption, color = colors.textFaint) }
            }
            PcSwitch(
                checked = draft.postToSplitwise && othersOwe && splitwiseConfigured,
                onCheckedChange = onSplitwise,
                enabled = splitwiseConfigured && othersOwe && !busy,
            )
        }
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
    busy: Boolean,
    onPickCategory: () -> Unit,
    onPickWallet: () -> Unit,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    PcCard(contentPadding = PaddingValues(16.dp)) {
        ExpenseHeader(expense)
        if (!expense.merchantRaw.isNullOrBlank() && expense.merchantRaw != expense.merchant) {
            Text(expense.merchantRaw, style = type.caption, color = colors.textFaint, maxLines = 1)
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CategoryChip(expense, draft, onPickCategory, Modifier.weight(1f))
            MetaChip("Account", draft.wallet, onPickWallet, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        ActionButtons(busy = busy, primary = "Log to Cashew", onConfirm = onConfirm, onEdit = onEdit, onIgnore = onIgnore)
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
