package __PACKAGE__

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** A POS staff member from the public picker list (GET /cashiers). */
data class BackendUser(val id: Long, val name: String, val role: String)

/** A POS order as the backend reports it; [receipt] is the number printed on the receipt (display_id). */
data class BackendOrder(val id: Long, val receipt: Long, val status: String, val total: Long, val paid: Boolean, val createdAt: Long?)

/** What the backend knows about a caller: saved client name and their latest (up to 20) orders. */
data class BackendCustomer(val found: Boolean, val name: String?, val orders: List<BackendOrder>)

/** A caller's history before the call: orders, the latest one and their value (cancelled orders excluded). */
data class CustomerStats(val orders: Int, val more: Boolean, val lastOrderAt: Long?, val spent: Long)

/**
 * Pure parsing and Uzbek texts for data read from the POS backend. The POS app itself is not changed:
 * the phone reads the same backend the POS uses (staff list, login, client lookup, order details).
 */
object OperatorOrders {
  /** The client lookup returns at most this many orders. */
  const val LOOKUP_LIMIT = 20

  fun roleLabel(role: String): String = when (role.uppercase(Locale.ROOT)) {
    "CASHIER" -> "kassir"; "MANAGER" -> "menejer"; "ADMIN" -> "admin"; else -> role.lowercase(Locale.ROOT)
  }

  /** "125000.00", 125000 or "125000" -> 125000 (so'm). */
  fun amount(raw: Any?): Long {
    val value = when (raw) { is Number -> raw.toDouble(); is String -> raw.trim().toDoubleOrNull() ?: 0.0; else -> 0.0 }
    return Math.round(value).coerceAtLeast(0L)
  }

  private val FRACTION = Regex("""\.\d+""")

  /** ISO-8601 with an offset, or a local "yyyy-MM-dd HH:mm:ss"; null when unknown. */
  fun time(raw: String?, tz: TimeZone): Long? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
    val clean = text.replace(FRACTION, "").replace(Regex("""Z$"""), "+00:00").replaceFirst(' ', 'T')
    // An offset pattern first: the local patterns would also accept the start of an offset string.
    for ((pattern, zone) in listOf("yyyy-MM-dd'T'HH:mm:ssXXX" to null, "yyyy-MM-dd'T'HH:mm:ss" to tz, "yyyy-MM-dd'T'HH:mm" to tz)) {
      try {
        return SimpleDateFormat(pattern, Locale.ROOT).apply { isLenient = false; zone?.let { timeZone = it } }.parse(clean)?.time
      } catch (_: Exception) { }
    }
    return null
  }

  /** 125000 -> "125 000 so‘m"; 1_400_000 -> "1,4 mln so‘m". */
  fun money(sum: Long): String {
    if (sum >= 1_000_000L) {
      val text = String.format(Locale.ROOT, "%.1f", sum / 1_000_000.0).removeSuffix(".0").replace('.', ',')
      return "$text mln so‘m"
    }
    return String.format(Locale.ROOT, "%,d", sum).replace(',', ' ') + " so‘m"
  }

  fun isCancelled(status: String?) = status.equals("CANCELLED", ignoreCase = true) || status.equals("CANCELED", ignoreCase = true)

  /** No more status changes expected: cancelled, or paid and no longer being prepared. */
  fun isSettled(order: BackendOrder): Boolean = isCancelled(order.status) || (order.paid && order.status !in setOf("OPEN", "PREPARING"))

  /** The caller's orders before this call (the call's own order excluded). */
  fun customerStats(orders: List<BackendOrder>, callStart: Long, callOrderId: Long?): CustomerStats {
    val earlier = orders.filter { it.id != callOrderId && !isCancelled(it.status) && (it.createdAt == null || it.createdAt < callStart) }
    return CustomerStats(earlier.size, orders.size >= LOOKUP_LIMIT, earlier.mapNotNull { it.createdAt }.maxOrNull(), earlier.sumOf { it.total })
  }

  /**
   * An order typed in without the call popup: the first non-cancelled order created from 2 minutes
   * before the call started until 30 minutes after it ended, not already linked to another call.
   */
  fun matchOrder(orders: List<BackendOrder>, start: Long, end: Long, taken: Set<String>): BackendOrder? =
    orders.filter { !isCancelled(it.status) && it.id.toString() !in taken }
      .filter { it.createdAt != null && it.createdAt >= start - 120_000L && it.createdAt <= end + 30 * 60_000L }
      .minByOrNull { it.createdAt!! }

  private fun ago(from: Long, to: Long): String {
    val days = ((to - from).coerceAtLeast(0L) / 86_400_000L).toInt()
    return when {
      days == 0 -> "bugun"
      days == 1 -> "kecha"
      days < 60 -> "$days kun oldin"
      else -> "${days / 30} oy oldin"
    }
  }

  /** "🔁 Doimiy mijoz: 12 ta buyurtma · oxirgi 3 kun oldin · jami 1,4 mln so‘m", "🆕 Yangi mijoz", or null when unknown. */
  fun customerLine(call: OperatorCallView): String? {
    val count = call.customerOrders ?: return null
    if (count == 0) return "🆕 Yangi mijoz"
    val parts = mutableListOf("🔁 Doimiy mijoz: $count${if (call.customerMoreOrders) "+" else ""} ta buyurtma")
    call.customerLastOrderAt?.let { parts.add("oxirgi ${ago(it, call.startedAt)}") }
    if (call.customerSpent > 0) parts.add("jami ${money(call.customerSpent)}")
    return parts.joinToString(" · ")
  }

  /** "🧾 Chek №127 · 125 000 so‘m · ✅ to‘langan", or the bare order ID before the backend answered. */
  fun orderLine(call: OperatorCallView): String? {
    val receipt = call.receipt?.takeIf { it > 0 } ?: return call.orderId?.let { "Buyurtma: #${OperatorReports.esc(it.take(40))}" }
    val parts = mutableListOf("🧾 Chek №$receipt")
    call.orderTotal?.takeIf { it > 0 }?.let { parts.add(money(it)) }
    when {
      isCancelled(call.orderStatus) -> parts.add("❌ bekor qilindi")
      call.orderPaid == true -> parts.add("✅ to‘langan")
    }
    return parts.joinToString(" · ")
  }

  /** Short form for recording captions: "🧾 №127 · 125 000 so‘m" (or "🧾 #38092"). */
  fun shortOrder(call: OperatorCallView): String? {
    val receipt = call.receipt?.takeIf { it > 0 } ?: return call.orderId?.let { "🧾 #${OperatorReports.esc(it.take(40))}" }
    val total = call.orderTotal?.takeIf { it > 0 }?.let { " · ${money(it)}" } ?: ""
    return "🧾 №$receipt$total" + if (isCancelled(call.orderStatus)) " ❌" else ""
  }
}
