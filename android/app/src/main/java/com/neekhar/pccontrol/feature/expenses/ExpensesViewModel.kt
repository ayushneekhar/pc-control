package com.neekhar.pccontrol.feature.expenses

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.LocalCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** How a simple (non-itemized) expense is split. */
enum class SplitMode { JustMe, Equal, Custom }

/** Per-expense edits the user makes before confirming. */
@Immutable
data class ExpenseDraft(
    val assignments: Map<Long, List<String>> = emptyMap(),
    val customOpen: Set<Long> = emptySet(),
    /** Everyone picked for the split, Ayush first. Itemized: the flat by default. Simple: just Ayush. */
    val participants: List<String> = listOf(ExpenseSplitMath.SELF),
    /** Display names for picked people outside the flat ("sw:101" -> "Omkar"). */
    val names: Map<String, String> = emptyMap(),
    /** Splitwise group picked in the people sheet; null = the server's default (flat group or no group). */
    val groupId: Long? = null,
    val groupName: String? = null,
    val splitMode: SplitMode = SplitMode.JustMe,
    /** N for an equal split; guests fill the places nobody was picked for. */
    val splitCount: Int = 2,
    /** Raw ₹ text per person for a custom split (Ayush's own entry only when nobody else is picked). */
    val customShares: Map<String, String> = emptyMap(),
    val category: String? = null,
    val subcategory: String? = null,
    /** False while [category] is still the server's suggestion. */
    val categoryEdited: Boolean = false,
    val wallet: String = "Bank",
    val postToSplitwise: Boolean = true,
)

@Immutable
data class ExpensesUiState(
    val expenses: List<PendingExpense> = emptyList(),
    val health: List<CollectorHealth> = emptyList(),
    val sync: ExpenseSyncState = ExpenseSyncState(),
    val meta: ExpensesMetaResponse? = null,
    val drafts: Map<Long, ExpenseDraft> = emptyMap(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
    val busyId: Long? = null,
    val message: String? = null,
    val lastLoadedAt: Long = 0L,
    val people: SplitwisePeopleResponse? = null,
    val peopleLoading: Boolean = false,
    val peopleError: String? = null,
) {
    val problems: List<CollectorHealth> get() = health.filter { it.actionable }
}

sealed interface ExpensesEvent {
    data class OpenUrl(val url: String) : ExpensesEvent
}

class ExpensesViewModel(
    private val api: PcApiClient,
    private val cache: LocalCache,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ExpensesUiState())
    val uiState: StateFlow<ExpensesUiState> = _uiState.asStateFlow()
    private val _events = Channel<ExpensesEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()
    private var pollJob: Job? = null
    private var peopleJob: Job? = null

    private var refreshJob: Job? = null
    private var resumed = false
    private val hydration = viewModelScope.launch {
        val cached = withContext(Dispatchers.IO) { initialState() }
        _uiState.update { cached.copy(refreshing = it.refreshing) }
    }

    private fun initialState(): ExpensesUiState {
        val cached = cache.get<PendingExpensesResponse>(CACHE_PENDING)
        val meta = cache.get<ExpensesMetaResponse>(CACHE_META)
        return ExpensesUiState(
            expenses = cached?.expenses.orEmpty(),
            health = cached?.health.orEmpty(),
            meta = meta,
            people = cache.get<SplitwisePeopleResponse>(CACHE_PEOPLE),
            drafts = cached?.expenses.orEmpty().associate { it.id to draftFor(it, meta) },
            loading = cached == null,
        )
    }

    fun onResume() {
        resumed = true
        refresh()
        startPolling()
    }

    fun onPause() {
        resumed = false
        pollJob?.cancel()
        pollJob = null
    }

    private fun startPolling() {
        if (!resumed) return
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(if (_uiState.value.sync.running) 3_000L else 30_000L)
                if (refreshJob?.isActive != true) loadPending(silent = true)
            }
        }
    }

    fun refresh(pull: Boolean = false) {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            if (pull) _uiState.update { it.copy(refreshing = true) }
            try {
                hydration.join()
                if (_uiState.value.meta == null || pull) loadMeta()
                loadPending(silent = false)
            } finally {
                _uiState.update { it.copy(refreshing = false) }
            }
        }
    }

    private suspend fun loadMeta() {
        when (val res = api.getJson<ExpensesMetaResponse>("/pc/api/expenses/meta", timeoutMs = 20_000L)) {
            is ApiResult.Success -> {
                cache.putAsync(CACHE_META, res.data)
                _uiState.update { st ->
                    st.copy(
                        meta = res.data,
                        drafts = st.expenses.associate { e -> e.id to refreshDraft(st.drafts[e.id], e, res.data) },
                    )
                }
            }
            is ApiResult.Error -> _uiState.update { it.copy(error = it.error ?: res.message) }
        }
    }

    private suspend fun loadPending(silent: Boolean) {
        when (val res = api.getJson<PendingExpensesResponse>("/pc/api/expenses/pending", timeoutMs = 20_000L)) {
            is ApiResult.Success -> {
                cache.putAsync(CACHE_PENDING, res.data)
                _uiState.update { st ->
                    st.copy(
                        expenses = res.data.expenses,
                        health = res.data.health,
                        sync = res.data.sync,
                        drafts = res.data.expenses.associate { e -> e.id to refreshDraft(st.drafts[e.id], e, st.meta) },
                        loading = false,
                        error = null,
                        lastLoadedAt = System.currentTimeMillis(),
                    )
                }
            }
            is ApiResult.Error -> if (!silent) {
                _uiState.update { it.copy(loading = false, error = res.message) }
            }
        }
    }

    /** Splitwise friends and groups for the people sheet (cached; [force] re-reads Splitwise). */
    fun loadPeople(force: Boolean = false) {
        if (peopleJob?.isActive == true) return
        if (!force && _uiState.value.people != null && _uiState.value.peopleError == null) return
        peopleJob = viewModelScope.launch {
            hydration.join()
            _uiState.update { it.copy(peopleLoading = true, peopleError = null) }
            val path = "/pc/api/expenses/splitwise/people" + if (force) "?refresh=1" else ""
            when (val res = api.getJson<SplitwisePeopleResponse>(path, timeoutMs = 90_000L)) {
                is ApiResult.Success -> {
                    cache.putAsync(CACHE_PEOPLE, res.data)
                    _uiState.update { it.copy(people = res.data, peopleLoading = false, peopleError = null) }
                }
                is ApiResult.Error -> _uiState.update { it.copy(peopleLoading = false, peopleError = errorMessage(res)) }
            }
        }
    }

    fun sync() {
        viewModelScope.launch {
            val res = api.postJson<ExpenseSyncRequest, ExpenseActionResponse>(
                "/pc/api/expenses/sync",
                ExpenseSyncRequest(),
                timeoutMs = 15_000L,
            )
            when (res) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(sync = it.sync.copy(running = true), message = "Syncing orders…") }
                    startPolling()
                }
                is ApiResult.Error -> _uiState.update { it.copy(message = "Sync failed: ${res.message}") }
            }
        }
    }

    fun consumeMessage() = _uiState.update { it.copy(message = null) }

    private fun editDraft(id: Long, block: (ExpenseDraft) -> ExpenseDraft) {
        _uiState.update { st ->
            val e = st.expenses.firstOrNull { it.id == id } ?: return@update st
            val cur = st.drafts[id] ?: draftFor(e, st.meta)
            st.copy(drafts = st.drafts + (id to block(cur)))
        }
    }

    /** One-tap item chips: "shared" (÷N, everyone in the split), "self" (Me) or "custom" (member toggles). */
    fun setItemMode(expenseId: Long, itemId: Long, mode: String) = editDraft(expenseId) { d ->
        when (mode) {
            ExpenseSplitMath.RULE_SHARED -> d.copy(
                assignments = d.assignments + (itemId to d.participants),
                customOpen = d.customOpen - itemId,
            )
            ExpenseSplitMath.RULE_SELF -> d.copy(
                assignments = d.assignments + (itemId to listOf(ExpenseSplitMath.SELF)),
                customOpen = d.customOpen - itemId,
            )
            else -> d.copy(customOpen = d.customOpen + itemId)
        }
    }

    fun toggleItemMember(expenseId: Long, itemId: Long, member: String) = editDraft(expenseId) { d ->
        val cur = d.assignments[itemId].orEmpty()
        val next = if (member in cur) cur - member else cur + member
        if (next.isEmpty() || member !in d.participants) {
            d
        } else {
            d.copy(assignments = d.assignments + (itemId to ExpenseSplitMath.normalizeMembers(next, d.participants)))
        }
    }

    fun setSplitMode(expenseId: Long, mode: SplitMode) = editDraft(expenseId) { d ->
        d.copy(splitMode = mode, splitCount = maxOf(d.splitCount, d.participants.size, 2))
    }

    fun setSplitCount(expenseId: Long, count: Int) = editDraft(expenseId) { d ->
        d.copy(splitCount = count.coerceIn(maxOf(2, d.participants.size), ExpenseSplitMath.MAX_PARTICIPANTS))
    }

    fun setCustomShare(expenseId: Long, key: String, text: String) = editDraft(expenseId) { d ->
        d.copy(customShares = d.customShares + (key to text.filter { it.isDigit() || it == '.' || it == ',' }.take(12)))
    }

    /** Add or remove one person from the people sheet. A friend outside the picked group drops the group. */
    fun togglePerson(expenseId: Long, person: SplitwisePerson) = editDraft(expenseId) { d ->
        if (person.key == ExpenseSplitMath.SELF || !ExpenseSplitMath.isMemberKey(person.key)) return@editDraft d
        val adding = person.key !in d.participants
        val next = if (adding) d.participants + person.key else d.participants - person.key
        val group = _uiState.value.people?.let { p -> (p.groups + p.defaultGroup).firstOrNull { it.id == d.groupId } }
        val keepGroup = !adding || group == null || group.members.any { it.key == person.key }
        withParticipants(d, next, d.names + (person.key to person.shortName)).let {
            if (keepGroup) it else it.copy(groupId = null, groupName = null)
        }
    }

    /** Split with a whole Splitwise group (the flat, a trip...). Posting goes into that group. */
    fun pickGroup(expenseId: Long, group: SplitwiseGroup, isDefault: Boolean) = editDraft(expenseId) { d ->
        val keys = group.members.map { it.key }.filter { ExpenseSplitMath.isMemberKey(it) }
        val names = d.names + group.members.associate { it.key to it.shortName }
        withParticipants(d, keys, names).copy(
            groupId = if (isDefault) null else group.id,
            groupName = if (isDefault) null else group.name,
        )
    }

    /** Back to the flat (itemized) or just Ayush (simple). */
    fun resetPeople(expenseId: Long) = editDraft(expenseId) { d ->
        val e = _uiState.value.expenses.firstOrNull { it.id == expenseId }
        val base = if (e?.isItemized == true) ExpenseSplitMath.MEMBERS else listOf(ExpenseSplitMath.SELF)
        withParticipants(d, base, d.names).copy(groupId = null, groupName = null)
    }

    fun setCategory(expenseId: Long, category: String, subcategory: String?) =
        editDraft(expenseId) { it.copy(category = category, subcategory = subcategory, categoryEdited = true) }

    fun setWallet(expenseId: Long, wallet: String) = editDraft(expenseId) { it.copy(wallet = wallet) }

    fun setPostToSplitwise(expenseId: Long, value: Boolean) = editDraft(expenseId) { it.copy(postToSplitwise = value) }

    /** Confirms on the server, then hands the Cashew App Link to the system ([openEditor] -> addTransactionRoute). */
    fun confirm(expenseId: Long, openEditor: Boolean = false) {
        val st = _uiState.value
        val e = st.expenses.firstOrNull { it.id == expenseId } ?: return
        val d = st.drafts[expenseId] ?: draftFor(e, st.meta)
        if (!e.isItemized && d.splitMode == SplitMode.Custom &&
            ExpenseSplitMath.customShares(e.splitTotalPaise, d) == null
        ) {
            _uiState.update { it.copy(message = "Shares must add up to ${ExpenseSplitMath.formatRupees(e.splitTotalPaise)}") }
            return
        }
        val req = requestFor(e, d, st.meta)
        viewModelScope.launch {
            _uiState.update { it.copy(busyId = expenseId) }
            val res = api.postJson<ConfirmExpenseRequest, ConfirmExpenseResponse>(
                "/pc/api/expenses/$expenseId/confirm",
                req,
                timeoutMs = 45_000L,
            )
            when (res) {
                is ApiResult.Success -> {
                    val url = if (openEditor) res.data.cashewEditUrl else res.data.cashewUrl
                    _uiState.update { s ->
                        s.copy(
                            busyId = null,
                            expenses = s.expenses.filterNot { it.id == expenseId },
                            drafts = s.drafts - expenseId,
                            message = when {
                                res.data.splitwise.posted -> "Posted to Splitwise · opening Cashew"
                                url == null -> "Logged (nothing for you to pay)"
                                else -> "Opening Cashew"
                            },
                        )
                    }
                    if (url != null) _events.send(ExpensesEvent.OpenUrl(url))
                }
                is ApiResult.Error -> _uiState.update {
                    it.copy(busyId = null, message = errorMessage(res))
                }
            }
        }
    }

    fun ignore(expenseId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyId = expenseId) }
            when (val res = api.postJson<ExpenseActionResponse>("/pc/api/expenses/$expenseId/ignore", "{}")) {
                is ApiResult.Success -> _uiState.update { s ->
                    s.copy(busyId = null, expenses = s.expenses.filterNot { it.id == expenseId }, drafts = s.drafts - expenseId)
                }
                is ApiResult.Error -> _uiState.update { it.copy(busyId = null, message = errorMessage(res)) }
            }
        }
    }

    private fun errorMessage(err: ApiResult.Error): String {
        val body = err.rawBody ?: return err.message
        return runCatching {
            val obj = Json.parseToJsonElement(body).jsonObject
            obj["message"]?.jsonPrimitive?.content ?: obj["error"]?.jsonPrimitive?.content
        }.getOrNull() ?: err.message
    }

    companion object {
        private const val CACHE_PENDING = "expenses:pending:v1"
        private const val CACHE_META = "expenses:meta:v1"
        private const val CACHE_PEOPLE = "expenses:people:v1"

        /**
         * New participants for a draft. Items split between everyone stay split between everyone; other item
         * assignments keep whoever is still in the split (an item left with nobody falls back to Ayush).
         */
        fun withParticipants(d: ExpenseDraft, keys: List<String>, names: Map<String, String>): ExpenseDraft {
            val next = runCatching { ExpenseSplitMath.participantOrder(keys) }.getOrElse { return d }
            val assignments = d.assignments.mapValues { (_, ms) ->
                when {
                    ms.toSet() == d.participants.toSet() -> next
                    else -> next.filter { it in ms }.ifEmpty { listOf(ExpenseSplitMath.SELF) }
                }
            }
            return d.copy(
                participants = next,
                names = names,
                assignments = assignments,
                splitCount = maxOf(d.splitCount, next.size, 2),
                splitMode = if (d.splitMode == SplitMode.JustMe && next.size > 1) SplitMode.Equal else d.splitMode,
                customShares = d.customShares.filterKeys { it in next },
            )
        }

        /** Who's owed what for the Splitwise post: the picked group, else the flat's when only flatmates owe. */
        fun splitwiseGroupLabel(d: ExpenseDraft, shares: Map<String, Long>, meta: ExpensesMetaResponse?): String {
            d.groupName?.let { return it }
            val owing = shares.filter { (k, v) -> k != ExpenseSplitMath.SELF && v > 0 }.keys
            return if (owing.all { it in ExpenseSplitMath.MEMBERS }) {
                meta?.splitwise?.groupName ?: "Luxtay New"
            } else {
                "friends, no group"
            }
        }

        /** The confirm body for this draft (server `_confirm`). */
        fun requestFor(e: PendingExpense, d: ExpenseDraft, meta: ExpensesMetaResponse?): ConfirmExpenseRequest {
            val shares = ExpenseSplitMath.sharesForDraft(e, d)
            val order = ExpenseSplitMath.draftOrder(e, d)
            val othersOwe = shares.any { (k, v) -> k != ExpenseSplitMath.SELF && v > 0 }
            val guestsOwe = shares.any { (k, v) -> ExpenseSplitMath.isGuest(k) && v > 0 }
            val post = d.postToSplitwise && othersOwe && !guestsOwe && (meta?.splitwise?.configured == true)
            val names = d.names.filterKeys { it in order && it !in ExpenseSplitMath.MEMBERS }.ifEmpty { null }
            return when {
                e.isItemized -> ConfirmExpenseRequest(
                    items = e.items.map { ConfirmItemAssignment(it.id, d.assignments[it.id] ?: it.members) },
                    participants = order,
                    category = d.category, // null: the server guesses
                    subcategory = d.subcategory,
                    wallet = d.wallet,
                    postToSplitwise = post,
                    groupId = d.groupId,
                    names = names,
                )
                d.splitMode == SplitMode.JustMe -> ConfirmExpenseRequest(
                    members = listOf(ExpenseSplitMath.SELF),
                    category = d.category,
                    subcategory = d.subcategory,
                    wallet = d.wallet,
                    postToSplitwise = false,
                )
                else -> ConfirmExpenseRequest(
                    members = if (d.splitMode == SplitMode.Equal) order else emptyList(),
                    participants = order,
                    shares = if (d.splitMode == SplitMode.Custom) shares else null,
                    category = d.category,
                    subcategory = d.subcategory,
                    wallet = d.wallet,
                    postToSplitwise = post,
                    groupId = d.groupId,
                    names = names,
                )
            }
        }

        fun draftFor(e: PendingExpense, meta: ExpensesMetaResponse?): ExpenseDraft = ExpenseDraft(
            assignments = e.items.associate { it.id to it.members.ifEmpty { ExpenseSplitMath.MEMBERS } },
            participants = if (e.isItemized) {
                runCatching {
                    ExpenseSplitMath.participantOrder(ExpenseSplitMath.MEMBERS, e.items.flatMap { it.members })
                }.getOrElse { ExpenseSplitMath.MEMBERS }
            } else {
                listOf(ExpenseSplitMath.SELF)
            },
            category = e.category,
            subcategory = e.subcategory,
            wallet = e.wallet,
            postToSplitwise = meta?.splitwise?.configured ?: false,
        )

        /** Keeps the user's edits, but lets an untouched category follow the server's latest suggestion. */
        fun refreshDraft(draft: ExpenseDraft?, e: PendingExpense, meta: ExpensesMetaResponse?): ExpenseDraft = when {
            draft == null -> draftFor(e, meta)
            draft.categoryEdited || e.category == null -> draft
            else -> draft.copy(category = e.category, subcategory = e.subcategory)
        }

        fun factory(api: PcApiClient, cache: LocalCache): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ExpensesViewModel(api, cache) as T
            }
    }
}
