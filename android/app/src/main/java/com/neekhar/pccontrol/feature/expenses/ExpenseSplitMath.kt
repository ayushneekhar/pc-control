package com.neekhar.pccontrol.feature.expenses

/**
 * 1:1 port of `server/expenses/split.py` so the live summary bar shows exactly the paise the server
 * will post to Splitwise and Cashew. Every fee, discount and refund is spread over items in
 * proportion to their subtotal; shares are rounded with the largest-remainder method (ties go to the
 * earlier member of the split order, Ayush first), so they always sum to the exact net total.
 *
 * A split has any participants: the flat ([MEMBERS], the default for grocery orders), any Splitwise
 * friend keyed `sw:<user id>`, or unnamed guests `guest:<n>` for a quick ÷N that only sets Ayush's
 * Cashew share (guests are never posted to Splitwise).
 */
object ExpenseSplitMath {
    val MEMBERS: List<String> = listOf("ayush", "shivam", "vansh")
    const val SELF = "ayush"
    const val RULE_SHARED = "shared_3"
    const val RULE_SELF = "self"
    const val RULE_CUSTOM = "custom"
    const val FRIEND_PREFIX = "sw:"
    const val GUEST_PREFIX = "guest:"
    const val MAX_PARTICIPANTS = 30
    private val FRIEND_RE = Regex("sw:[1-9][0-9]{0,11}")
    private val GUEST_RE = Regex("guest:[1-9][0-9]?")

    fun isMemberKey(key: String): Boolean = key in MEMBERS || FRIEND_RE.matches(key) || GUEST_RE.matches(key)

    fun isGuest(key: String): Boolean = key.startsWith(GUEST_PREFIX)

    fun friendKey(userId: Long): String = "$FRIEND_PREFIX$userId"

    fun guestKey(n: Int): String = "$GUEST_PREFIX$n"

    /** Ayush first, then everyone else in first-seen order (server `participant_order`). */
    fun participantOrder(vararg groups: Collection<String>): List<String> {
        val out = mutableListOf(SELF)
        groups.forEach { g ->
            g.forEach { raw ->
                val k = raw.trim().lowercase()
                require(isMemberKey(k)) { "unknown member" }
                if (k !in out) out.add(k)
            }
        }
        require(out.size <= MAX_PARTICIPANTS) { "too many people" }
        return out
    }

    fun normalizeMembers(members: Collection<String>, order: List<String> = MEMBERS): List<String> {
        val keys = members.map { it.trim().lowercase() }.toSet()
        require(keys.isNotEmpty()) { "an item needs at least one member" }
        require(keys.all { it in order }) { "unknown member" }
        return order.filter { it in keys }
    }

    fun ruleFor(members: Collection<String>, order: List<String> = MEMBERS): String {
        val ms = normalizeMembers(members, order)
        return when {
            ms.size == order.size -> RULE_SHARED
            ms == listOf(SELF) -> RULE_SELF
            else -> RULE_CUSTOM
        }
    }

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    private fun largestRemainder(nums: List<Long>, den: Long, total: Long): List<Long> {
        val floors = nums.map { it / den }.toMutableList()
        val rems = nums.map { it % den }
        var left = total - floors.sum()
        val order = nums.indices.sortedWith(compareBy<Int>({ -rems[it] }, { it }))
        for (i in order) {
            if (left <= 0) break
            floors[i] = floors[i] + 1
            left--
        }
        return floors
    }

    /** items: (amountPaise, members). Returns member -> paise, summing exactly to [targetTotal]. */
    fun computeShares(
        items: List<Pair<Long, Collection<String>>>,
        targetTotal: Long,
        order: List<String> = MEMBERS,
    ): Map<String, Long> {
        require(items.isNotEmpty()) { "no items to split" }
        val norm = items.map { (amount, ms) ->
            require(amount >= 0) { "item amounts must be >= 0" }
            amount to normalizeMembers(ms, order)
        }
        val sign = if (targetTotal < 0) -1L else 1L
        val t = kotlin.math.abs(targetTotal)
        val subtotal = norm.sumOf { it.first }
        val weights = if (subtotal > 0) norm.map { it.first } else norm.map { 1L }
        val wsum = weights.sum()
        var lcm = 1L
        norm.forEach { (_, ms) -> lcm = lcm * ms.size / gcd(lcm, ms.size.toLong()) }
        val den = wsum * lcm
        val nums = LongArray(order.size)
        norm.forEachIndexed { i, (_, ms) ->
            val per = weights[i] * t * (lcm / ms.size)
            ms.forEach { m -> nums[order.indexOf(m)] += per }
        }
        val shares = largestRemainder(nums.toList(), den, t)
        return order.mapIndexed { i, m -> m to sign * shares[i] }.toMap()
    }

    /** Shares of `paid - refunds` for an expense with the given assignments. */
    fun sharesFor(
        expense: PendingExpense,
        assignments: Map<Long, List<String>>,
        simpleMembers: List<String>,
        order: List<String> = MEMBERS,
    ): Map<String, Long> {
        val items = if (expense.isItemized) {
            expense.items.map { it.amountPaise to (assignments[it.id] ?: it.members.ifEmpty { order }) }
        } else {
            listOf(expense.totalPaise to simpleMembers.ifEmpty { listOf(SELF) })
        }
        return runCatching { computeShares(items, expense.splitTotalPaise, order) }
            .getOrElse { order.associateWith { 0L } }
    }

    // ------------------------------------------------------------ simple expenses (bank/card alerts)

    /** Everyone in an equal ÷N split: the picked people, topped up with guests to [ExpenseDraft.splitCount]. */
    fun equalMembers(draft: ExpenseDraft): List<String> {
        val people = runCatching { participantOrder(draft.participants) }.getOrElse { listOf(SELF) }
        val n = maxOf(draft.splitCount, people.size, 2).coerceAtMost(MAX_PARTICIPANTS)
        return people + (1..(n - people.size)).map { guestKey(it) }
    }

    /** People with a ₹ field in a custom split: everyone picked but Ayush, or one guest standing for "others". */
    fun customOthers(draft: ExpenseDraft): List<String> {
        val people = runCatching { participantOrder(draft.participants) }.getOrElse { listOf(SELF) }
        return people.drop(1).ifEmpty { listOf(guestKey(1)) }
    }

    /** True when nobody but Ayush is picked: the one field is "your share" and the rest goes to a guest. */
    fun customEntersOwnShare(draft: ExpenseDraft): Boolean =
        runCatching { participantOrder(draft.participants) }.getOrElse { listOf(SELF) }.size == 1

    /**
     * Custom ₹ shares (server `split_custom`), or null while the entries don't add up. With friends picked,
     * Ayush owes whatever they don't; with nobody picked, Ayush types his own share.
     */
    fun customShares(total: Long, draft: ExpenseDraft): Map<String, Long>? {
        if (total <= 0) return null
        val others = customOthers(draft)
        if (customEntersOwnShare(draft)) {
            val mine = parseRupees(draft.customShares[SELF].orEmpty()) ?: return null
            if (mine > total) return null
            return linkedMapOf(SELF to mine, others[0] to total - mine)
        }
        val theirs = others.associateWith { k -> parseRupees(draft.customShares[k].orEmpty()) ?: 0L }
        val mine = total - theirs.values.sum()
        if (mine < 0) return null
        return linkedMapOf(SELF to mine).apply { putAll(theirs) }
    }

    /** Who owes what for this expense with the draft's split (zeros while a custom split doesn't add up). */
    fun sharesForDraft(expense: PendingExpense, draft: ExpenseDraft): Map<String, Long> {
        val order = draftOrder(expense, draft)
        if (expense.isItemized) return sharesFor(expense, draft.assignments, emptyList(), order)
        val total = expense.splitTotalPaise
        return when (draft.splitMode) {
            SplitMode.JustMe -> linkedMapOf(SELF to total)
            SplitMode.Equal -> runCatching { computeShares(listOf(total to order), total, order) }
                .getOrElse { order.associateWith { 0L } }
            SplitMode.Custom -> customShares(total, draft) ?: order.associateWith { 0L }
        }
    }

    /** The split order the server will use for this draft. */
    fun draftOrder(expense: PendingExpense, draft: ExpenseDraft): List<String> = when {
        expense.isItemized -> runCatching { participantOrder(draft.participants) }.getOrElse { MEMBERS }
        draft.splitMode == SplitMode.JustMe -> listOf(SELF)
        draft.splitMode == SplitMode.Equal -> equalMembers(draft)
        else -> listOf(SELF) + customOthers(draft)
    }

    /** "400" / "1,200.5" / "₹99.99" -> paise; null for anything else (more than 2 decimals, negative, empty). */
    fun parseRupees(text: String): Long? {
        val s = text.trim().removePrefix("₹").replace(",", "").trim()
        if (!Regex("[0-9]{1,9}(\\.[0-9]{0,2})?").matches(s)) return null
        val parts = s.split('.')
        val rupees = parts[0].toLong()
        val frac = parts.getOrNull(1).orEmpty().padEnd(2, '0')
        return rupees * 100 + (if (frac.isEmpty()) 0L else frac.toLong())
    }

    /** 40000 -> "400", 40050 -> "400.50" (an editable value for a ₹ field). */
    fun rupeesInput(paise: Long): String =
        if (paise % 100 == 0L) (paise / 100).toString() else "${paise / 100}.${(paise % 100).toString().padStart(2, '0')}"

    /** 12345 -> "₹123.45", 94500 -> "₹945", 12345678 -> "₹1,23,456.78" (matches server fmt_display). */
    fun formatRupees(paise: Long): String {
        val sign = if (paise < 0) "-" else ""
        val p = kotlin.math.abs(paise)
        val rupees = (p / 100).toString()
        val rem = p % 100
        val grouped = if (rupees.length <= 3) {
            rupees
        } else {
            val tail = rupees.takeLast(3)
            var head = rupees.dropLast(3)
            val groups = ArrayList<String>()
            while (head.length > 2) {
                groups.add(0, head.takeLast(2))
                head = head.dropLast(2)
            }
            if (head.isNotEmpty()) groups.add(0, head)
            (groups + tail).joinToString(",")
        }
        return "$sign₹$grouped" + if (rem != 0L) "." + rem.toString().padStart(2, '0') else ""
    }
}
