package dev.ontask.cloud

import dev.ontask.Category
import dev.ontask.db.Prefs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Once per Mac, after a built-in was folded into another ([Category.merged]: Work adjacent → Work): the day reports
 * already in Firestore (every device's, every day) and the page verdicts are rewritten to the new category. The
 * server re-merges each day as its device reports change, so the partner's and web view follow.
 */
object CategoryMerge {
    private const val DONE = "cloud.merged_categories.v1"
    /** Fields holding a category id, and fields holding a category's label (timeline "c", site rows "category"). */
    private val idKeys = setOf("categoryId", "category")
    private val labelKeys = setOf("c", "category")

    /** [o] with every merged category id and label replaced; null when nothing in it changed. */
    fun rewrite(o: JsonObject): JsonObject? {
        val r = walk(o) as JsonObject
        return if (r == o) null else r
    }

    private fun walk(e: JsonElement, key: String? = null): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { (k, v) -> walk(v, k) })
        is JsonArray -> JsonArray(e.map { walk(it, key) })
        is JsonPrimitive -> if (!e.isString) e else replace(key, e.content)?.let { JsonPrimitive(it) } ?: e
        else -> e
    }

    private fun replace(key: String?, v: String): String? {
        if (key in idKeys) Category.merged[v]?.let { return it }
        if (key in labelKeys) Category.mergedLabels[v]?.let { return Category.valueOf(it).label }
        return null
    }

    /** Runs once (until it finishes without an error); returns how many documents changed. */
    fun runOnce(c: CloudClient, uid: String, prefs: Prefs): Int {
        if (prefs.bool(DONE, false)) return 0
        var changed = 0
        for (col in listOf("deviceReports", "deviceReportItems", "verdicts")) {
            for ((id, doc) in c.listAll("users/$uid/$col")) {
                val r = rewrite(doc) ?: continue
                c.update("users/$uid/$col/$id", JsonObject(r.filter { (k, v) -> doc[k] != v }))
                changed++
            }
        }
        prefs.set(DONE, true)
        return changed
    }
}
