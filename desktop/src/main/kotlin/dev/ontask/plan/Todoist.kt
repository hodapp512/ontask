package dev.ontask.plan

import dev.ontask.ai.Keychain
import dev.ontask.db.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/**
 * Reads today's tasks from Todoist (API v1) with your personal API token, kept in the Keychain. Read-only: nothing here
 * ever changes a task. The last good answer stays up when Todoist can't be reached.
 */
class Todoist(
    private val prefs: Prefs,
    /** Null (tests, previews): the token is only kept in memory. */
    private val keychain: Keychain?,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val fetch: (String, String) -> Pair<Int, String> = ::httpGet,
) {
    class Rejected : Exception("Todoist didn't accept this token.")

    @Volatile private var token: String? = null
    @Volatile private var loaded = false
    private val _day = MutableStateFlow(restore())
    /** Today, as last read; may be an earlier day's right after midnight, so use [today]. */
    val day: StateFlow<TodoistDay?> = _day
    private val _problem = MutableStateFlow<String?>(null)
    /** Why the last read failed, or null. */
    val problem: StateFlow<String?> = _problem
    private val _connected = MutableStateFlow(prefs.get(USER) != null)
    val connected: StateFlow<Boolean> = _connected

    fun today(date: LocalDate = LocalDate.now(zone)): TodoistDay? = _day.value?.takeIf { connected.value && it.date == date.toString() }

    /** Sample data for previews and tests. */
    internal fun show(d: TodoistDay) { _connected.value = true; _day.value = d }

    /** Checks the token with Todoist, then keeps it. Returns what went wrong, or null. */
    fun connect(newToken: String): String? = try {
        val user = get("user", newToken) as? JsonObject
        val id = user?.str("id") ?: error("Todoist's answer had no user in it.")
        if (keychain != null && !keychain.set(ACCOUNT, newToken)) "Couldn't save the token in your Keychain."
        else {
            token = newToken; loaded = true
            prefs.set(USER, id); _connected.value = true
            refresh(); null
        }
    } catch (e: Exception) { explain(e) }

    fun disconnect() {
        keychain?.delete(ACCOUNT)
        token = null; loaded = true
        prefs.set(USER, null); prefs.set(LAST, null)
        _connected.value = false; _day.value = null; _problem.value = null
    }

    /** Reads today again. Blocks; call off the UI thread. */
    @Synchronized fun refresh(date: LocalDate = LocalDate.now(zone)) {
        if (!connected.value) return
        if (!loaded) { token = keychain?.get(ACCOUNT); loaded = true }
        val t = token ?: run { _problem.value = "Your Todoist token isn't in the Keychain any more. Connect again."; return }
        try {
            val open = pages("tasks/filter?limit=200&query=" + enc("(today | overdue) & !assigned to: others"), t)
            val since = date.atStartOfDay(zone).toInstant()
            // The activity log, not the completed-tasks list: that one leaves out recurring tasks.
            val events = pages("activities?limit=100&date_from=" + enc(since.toString()) + "&object_event_types=" + enc("""["item:completed","item:uncompleted"]"""), t)
            val top = sorted(open).map { clean(it.str("content").orEmpty()) }
            val done = doneToday(events, prefs.get(USER))
            // Disconnected while this was on its way: leave it cleared.
            if (!connected.value) return
            val d = TodoistDay(date.toString(), top.take(TodoistDay.TOP), top.size, done.take(TodoistDay.DONE), done.size)
            if (d != _day.value) { _day.value = d; prefs.set(LAST, encode(d).toString()) }
            _problem.value = null
        } catch (e: Exception) { _problem.value = explain(e) }
    }

    private fun pages(path: String, t: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>(); var cursor: String? = null
        for (i in 0 until 10) {
            val r = get(path + (cursor?.let { "&cursor=" + enc(it) } ?: ""), t) as? JsonObject ?: break
            (r["results"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(out::add) }
            cursor = r.str("next_cursor") ?: break
        }
        return out
    }

    private fun get(path: String, t: String): Any? {
        val (code, body) = fetch(API + path, t)
        if (code == 401 || code == 403) throw Rejected()
        if (code != 200) error("Todoist answered with an error ($code).")
        return Json.parseToJsonElement(body)
    }

    private fun explain(e: Exception) = when (e) {
        is Rejected, is IllegalStateException -> e.message ?: "Todoist couldn't be read."
        else -> "Couldn't reach Todoist."
    }

    private fun restore(): TodoistDay? = runCatching {
        val o = Json.parseToJsonElement(prefs.get(LAST) ?: return null) as JsonObject
        fun texts(k: String) = (o[k] as JsonArray).map { (it as JsonPrimitive).content }
        TodoistDay(o.str("date")!!, texts("top"), o.str("openCount")!!.toInt(), texts("done"), o.str("doneCount")!!.toInt())
    }.getOrNull()

    companion object {
        private const val API = "https://api.todoist.com/api/v1/"
        private const val ACCOUNT = "todoist-token"
        private const val USER = "todoist.user"
        private const val LAST = "todoist.last"
        const val TOKEN_PAGE = "https://app.todoist.com/app/settings/integrations/developer"

        private val http by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build() }
        private fun httpGet(url: String, token: String): Pair<Int, String> {
            val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer $token").GET().build(), HttpResponse.BodyHandlers.ofString())
            return r.statusCode() to r.body()
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

        /** Most important first (the API's priority 4 is p1), then your order in Todoist's Today; unplaced ones last. */
        internal fun sorted(tasks: List<JsonObject>): List<JsonObject> = tasks.sortedWith(
            compareByDescending<JsonObject> { it.str("priority")?.toIntOrNull() ?: 1 }
                .thenBy { it.str("day_order")?.toIntOrNull()?.takeIf { n -> n >= 0 } ?: Int.MAX_VALUE },
        )

        /** What you ([me]) completed, latest first; one unchecked again doesn't count. A recurring task counts each time. */
        internal fun doneToday(events: List<JsonObject>, me: String?): List<String> {
            val done = mutableListOf<Pair<String?, String>>()
            events.filter { val by = it.str("initiator_id"); by == null || me == null || by == me }
                .sortedBy { java.time.Instant.parse(it.str("event_date")!!) }
                .forEach { e ->
                    val id = e.str("object_id")
                    if (e.str("event_type") == "completed") done += id to clean((e["extra_data"] as? JsonObject)?.str("content").orEmpty())
                    else done.indexOfLast { it.first == id }.takeIf { it >= 0 }?.let(done::removeAt)
                }
            return done.map { it.second }.reversed()
        }

        /** A task's text without Markdown: a link shows its label. */
        internal fun clean(s: String): String = s
            .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
            .replace(Regex("""(\*\*|__|`)(.+?)\1"""), "$2")
            .trim()

        fun encode(d: TodoistDay): JsonObject = buildJsonObject {
            put("date", JsonPrimitive(d.date))
            put("top", JsonArray(d.top.map(::JsonPrimitive))); put("openCount", JsonPrimitive(d.openCount))
            put("done", JsonArray(d.done.map(::JsonPrimitive))); put("doneCount", JsonPrimitive(d.doneCount))
        }
    }
}
