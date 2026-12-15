package __PACKAGE__

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Read-only client for the POS backend on the cafe network (the server the POS app itself uses,
 * http://<host>:8000). The owner picks a POS user and sends its PIN through the bot once; the PIN is
 * kept encrypted on the phone ([OperatorRuntimeStore.saveSecret]) and never reaches JS or the config.
 */
class OperatorBackend(private val context: Context) {
  data class Login(val host: String, val userId: Long, val name: String, val role: String, val pin: String)
  class AuthException(message: String) : IOException(message)

  private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
  private val prefs = context.getSharedPreferences("operator_backend_v1", Context.MODE_PRIVATE)
  private val tz: TimeZone get() = TimeZone.getDefault()
  @Volatile private var token: String? = null

  fun login(): Login? = OperatorRuntimeStore.secret(context, SECRET)?.let {
    val host = it.optString("host"); val pin = it.optString("pin"); val id = it.optLong("userId")
    if (host.isBlank() || pin.isBlank() || id <= 0) null else Login(host, id, it.optString("name"), it.optString("role"), pin)
  }

  fun save(login: Login?) {
    token = null
    OperatorRuntimeStore.saveSecret(context, SECRET, login?.let {
      JSONObject().put("host", it.host).put("userId", it.userId).put("name", it.name).put("role", it.role).put("pin", it.pin)
    })
    prefs.edit().remove("auth_failed").remove("alert").putLong("saved_at", System.currentTimeMillis()).apply()
  }

  /** "192.168.1.10" -> http://192.168.1.10:8000; a host with its own port is used as is. */
  fun baseUrl(host: String): String = if (host.contains(':')) "http://$host" else "http://$host:$PORT"

  /** The owner's choice first, then the saved login's server, then every paired POS address. */
  fun candidateHosts(config: JSONObject): List<String> {
    val hosts = LinkedHashSet<String>()
    prefs.getString("manual_host", null)?.takeIf { it.isNotBlank() }?.let { hosts.add(it) }
    login()?.host?.let { hosts.add(it) }
    val targets = config.optJSONArray("targets")
    if (targets != null) for (i in 0 until targets.length()) {
      try { URI(targets.getJSONObject(i).getString("url")).host?.takeIf { it.isNotBlank() }?.let { hosts.add(it) } } catch (_: Exception) { }
    }
    return hosts.toList()
  }

  fun setManualHost(host: String?) { prefs.edit().apply { if (host == null) remove("manual_host") else putString("manual_host", host) }.apply() }

  /** The first host whose staff list answers. */
  fun findHost(config: JSONObject): String? = candidateHosts(config).firstOrNull { host -> try { users(host); true } catch (_: Exception) { false } }

  /** Public staff list (no login needed). */
  fun users(host: String): List<BackendUser> {
    val (code, body) = call(Request.Builder().url(baseUrl(host) + "/cashiers").get().build())
    if (code != 200) throw IOException("HTTP $code")
    return OperatorOrdersJson.users(body)
  }

  /** Returns the session token; throws [AuthException] when the PIN is wrong. */
  fun authenticate(host: String, userId: Long, pin: String): String {
    // The POS sends the PIN as a number (`+enteredPin`); do the same.
    val payload = JSONObject().put("user_id", userId).put("password", pin.toLong())
    val (code, body) = call(Request.Builder().url(baseUrl(host) + "/auth-login")
      .post(payload.toString().toRequestBody(JSON)).build())
    val value = body.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }
    if (code in 200..299 && value != null) return value
    if (code in setOf(400, 401, 403, 404, 422)) throw AuthException("PIN noto‘g‘ri")
    throw IOException("HTTP $code")
  }

  /** The caller's client record and latest orders; null when the backend cannot be asked now. */
  fun customer(phone: String): BackendCustomer? {
    val digits = phone.filter { it.isDigit() }.let { if (it.length == 9) "998$it" else it }
    if (digits.length < 9) return null
    val url = (baseUrl(login()?.host ?: return null) + "/clients/lookup").toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("phone", digits)?.build() ?: return null
    val (code, body) = authed(Request.Builder().url(url).get()) ?: return null
    return when (code) {
      200 -> OperatorOrdersJson.customer(body, tz)
      404 -> BackendCustomer(false, null, emptyList())
      else -> null
    }
  }

  fun order(id: Long): BackendOrder? {
    val host = login()?.host ?: return null
    val (code, body) = authed(Request.Builder().url(baseUrl(host) + "/orders/$id").get()) ?: return null
    return if (code == 200) OperatorOrdersJson.orderDetail(body, tz) else null
  }

  /** One request with the session token; logs in again once when the token expired. Null without a usable login. */
  private fun authed(builder: Request.Builder): Pair<Int, JSONObject>? {
    val saved = login() ?: return null
    if (prefs.getBoolean("auth_failed", false)) return null
    for (attempt in 0..1) {
      val current = token ?: try { authenticate(saved.host, saved.userId, saved.pin).also { token = it } } catch (failure: AuthException) {
        // The PIN was changed or the user removed: stop asking and tell the owner once.
        prefs.edit().putBoolean("auth_failed", true)
          .putString("alert", "⚠️ POS server <b>${OperatorReports.esc(saved.name)}</b> PIN kodini qabul qilmadi. Chek raqamlari va mijoz tarixi to‘xtadi. Qayta ulash: /pos_login").apply()
        return null
      }
      val (code, body) = call(builder.header("Authorization", "Bearer $current").header("Accept", "application/json").build())
      if (code == 401 && attempt == 0) { token = null; continue }
      prefs.edit().putLong("last_ok", System.currentTimeMillis()).apply()
      return code to body
    }
    return null
  }

  private fun call(request: Request): Pair<Int, JSONObject> = http.newCall(request).execute().use { response ->
    val body = try { JSONObject(response.body?.string()?.takeIf { it.isNotBlank() } ?: "{}") } catch (_: Exception) { JSONObject() }
    response.code to body
  }

  /** One-time owner alert (wrong PIN), taken by the supervisor. */
  fun takeAlert(): String? = prefs.getString("alert", null)?.also { prefs.edit().remove("alert").apply() }

  fun statusText(): String {
    val saved = login() ?: return "🔌 POS server: ulanmagan. Ulash: /pos_login"
    val state = when {
      prefs.getBoolean("auth_failed", false) -> "❌ PIN qabul qilinmadi — /pos_login"
      prefs.getLong("last_ok", 0L) > 0 -> "🟢 oxirgi javob ${OperatorSchedule.clock(prefs.getLong("last_ok", 0L), tz)}"
      else -> "🟡 hali so‘rov bo‘lmadi"
    }
    return "🔌 POS server: <code>${OperatorReports.esc(saved.host)}</code> · <b>${OperatorReports.esc(saved.name)}</b> (${OperatorOrders.roleLabel(saved.role)}) · $state"
  }

  companion object {
    const val PORT = 8000
    private const val SECRET = "pos_backend"
    private val JSON = "application/json; charset=utf-8".toMediaType()
  }
}

/**
 * Adds backend facts to recent calls: receipt number, total, status and payment of the call's order,
 * an order typed in without the call popup, and the caller's history. Record changes go through the
 * call ledger, so Telegram reports are edited by the usual revision mechanism. The check schedule
 * lives here, outside the records, so polling never causes edits by itself.
 */
class OperatorBackendSync(context: Context, private val backend: OperatorBackend, private val history: OperatorCallHistory) {
  private val prefs = context.getSharedPreferences("operator_backend_sync_v1", Context.MODE_PRIVATE)

  /** At most [budget] calls are looked up per run (each lookup is one or two requests). */
  fun tick(now: Long, budget: Int = 3) {
    if (backend.login() == null || now < prefs.getLong("pause_until", 0L)) return
    val schedule = try { JSONObject(prefs.getString("next", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    val calls = history.between(now - WINDOW_MS, now + 60_000L)
    val taken = calls.mapNotNull { r -> r.optString("orderId").takeIf { it.isNotBlank() && !r.isNull("orderId") } }.toMutableSet()
    var used = 0
    for (record in calls.sortedByDescending { it.optLong("startedAt") }) {
      if (used >= budget) break
      val id = record.getString("id")
      val due = schedule.optLong(id, 0L)
      if (due < 0L || now < due) continue
      val view = OperatorCallHistory.view(record)
      val digits = view.phone.filter { it.isDigit() }
      if (view.direction != "in" || digits.length < 9 || view.outcome == "blocked") { schedule.put(id, -1L); continue }
      used++
      val customer = try { backend.customer(view.phone) } catch (_: Exception) {
        // Server unreachable (phone off the cafe Wi-Fi): do not hold the call worker on timeouts.
        prefs.edit().putLong("pause_until", now + 3 * 60_000L).apply()
        break
      }
      if (customer == null) { schedule.put(id, now + 5 * 60_000L); continue }   // No usable login right now.
      val end = view.endedAt ?: (view.startedAt + view.talkSeconds * 1000L)
      var order = view.orderId?.toLongOrNull()?.let { oid -> customer.orders.firstOrNull { it.id == oid } ?: try { backend.order(oid) } catch (_: Exception) { null } }
      if (order == null && view.orderId == null && view.outcome == "answered") {
        order = OperatorOrders.matchOrder(customer.orders, view.startedAt, end, taken)?.also { taken.add(it.id.toString()) }
      }
      val stats = OperatorOrders.customerStats(customer.orders, view.startedAt, order?.id ?: view.orderId?.toLongOrNull())
      if (customer.name != null && view.customerName.isNullOrBlank()) history.enrichCustomer(view.phone, customer.name)
      history.update(id) { r ->
        r.put("customerOrders", stats.orders).put("customerMoreOrders", stats.more).put("customerSpent", stats.spent)
          .put("customerLastOrderAt", stats.lastOrderAt ?: JSONObject.NULL)
        if (order != null) {
          if (r.isNull("orderId") || r.optString("orderId").isBlank()) r.put("orderId", order.id.toString()).put("orderAt", order.createdAt ?: now)
          r.put("receipt", order.receipt).put("orderTotal", order.total).put("orderStatus", order.status).put("orderPaid", order.paid)
        }
      }
      schedule.put(id, when {
        order != null && OperatorOrders.isSettled(order) -> -1L
        order != null -> now + 10 * 60_000L                                         // Follow payment / cancellation.
        view.outcome == "answered" && now - end < 30 * 60_000L -> now + 2 * 60_000L // An order may still be typed in.
        else -> -1L
      })
    }
    // Forget calls that left the window.
    val ids = calls.map { it.getString("id") }.toSet()
    val kept = JSONObject()
    for (key in schedule.keys()) if (key in ids) kept.put(key, schedule.get(key))
    prefs.edit().putString("next", kept.toString()).apply()
  }

  companion object { const val WINDOW_MS = 6 * 3_600_000L }
}

/** JSON shapes of the POS backend responses (Android org.json; the pure logic is in [OperatorOrders]). */
object OperatorOrdersJson {
  fun users(body: JSONObject): List<BackendUser> {
    val list = body.optJSONObject("data")?.optJSONArray("cashiers") ?: return emptyList()
    return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { u ->
      val id = u.optLong("id", 0L).takeIf { it > 0 } ?: return@mapNotNull null
      val name = listOf(u.optString("first_name"), u.optString("last_name")).map { it.trim() }
        .filter { it.isNotEmpty() && it != "null" }.joinToString(" ").ifBlank { u.optString("email").trim() }
      BackendUser(id, name.ifBlank { "#$id" }.take(60), u.optString("role").uppercase(Locale.ROOT))
    }
  }

  fun order(o: JSONObject, tz: TimeZone): BackendOrder? {
    val id = o.optLong("id", 0L).takeIf { it > 0 } ?: return null
    return BackendOrder(id, o.optLong("display_id", 0L), o.optString("status").uppercase(Locale.ROOT),
      OperatorOrders.amount(o.opt("total_amount")), o.optBoolean("is_paid", false), OperatorOrders.time(o.optString("created_at"), tz))
  }

  fun orders(array: JSONArray?, tz: TimeZone): List<BackendOrder> =
    if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let { o -> order(o, tz) } }

  /** GET /orders/{id}: the order is `data` itself or `data.order`. */
  fun orderDetail(body: JSONObject, tz: TimeZone): BackendOrder? {
    val data = body.optJSONObject("data") ?: return null
    return order(data.optJSONObject("order") ?: data, tz)
  }

  /** GET /clients/lookup: `data.client` and `data.orders`. */
  fun customer(body: JSONObject, tz: TimeZone): BackendCustomer {
    val data = body.optJSONObject("data") ?: JSONObject()
    val client = data.optJSONObject("client")
    val name = client?.optString("name")?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    return BackendCustomer(client != null && client.optLong("id", 0L) > 0, name, orders(data.optJSONArray("orders"), tz))
  }
}
