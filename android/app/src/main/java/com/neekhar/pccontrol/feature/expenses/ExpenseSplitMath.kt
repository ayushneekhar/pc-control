package com.neekhar.pccontrol.feature.expenses

/**
 * 1:1 port of `server/expenses/split.py` so the live summary bar shows exactly the paise the server
 * will post to Splitwise and Cashew. Every fee, discount and cashback is spread over items in
 * proportion to their subtotal; shares are rounded with the largest-remainder method (ties go to the
 * earlier member), so they always sum to the exact net total.
 */
object ExpenseSplitMath {
    val MEMBERS: List<String> = listOf("ayush", "shivam", "vansh")
    const val SELF = "ayush"
    const val RULE_SHARED = "shared_3"
    const val RULE_SELF = "self"
    const val RULE_CUSTOM = "custom"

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

    /** Shares of `paid - credits` for an expense with the given assignments. */
    fun sharesFor(expense: PendingExpense, assignments: Map<Long, List<String>>, simpleMembers: List<String>): Map<String, Long> {
        val net = expense.totalPaise - expense.creditsPaise
        val items = if (expense.isItemized) {
            expense.items.map { it.amountPaise to (assignments[it.id] ?: it.members.ifEmpty { MEMBERS }) }
        } else {
            listOf(expense.totalPaise to simpleMembers.ifEmpty { listOf(SELF) })
        }
        return runCatching { computeShares(items, net) }.getOrElse { MEMBERS.associateWith { 0L } }
    }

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
