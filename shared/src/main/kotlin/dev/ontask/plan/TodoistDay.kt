package dev.ontask.plan

/**
 * Today in Todoist, only to look at: the top open tasks (due today or overdue), what got done today, and how many of
 * each. Tasks are managed in Todoist. The Mac reads it and shares it with the phone (users/{uid}/state/todoist, which
 * only you can read; your partner gets only what's done).
 */
data class TodoistDay(
    val date: String,
    /** The first [TOP] open tasks, most important first. */
    val top: List<String>,
    val openCount: Int,
    /** Done today, the latest first (at most [DONE]). */
    val done: List<String>,
    val doneCount: Int,
) {
    /** "3 done · 28 to go". */
    val summary: String get() = "$doneCount done · $openCount to go"

    fun toMap(): Map<String, Any> = mapOf("date" to date, "top" to top, "openCount" to openCount, "done" to done, "doneCount" to doneCount)

    companion object {
        const val TOP = 5
        const val DONE = 20

        /** What the phone reads; null when it isn't for [date] (yesterday's list never passes for today's). */
        fun fromMap(m: Map<String, Any?>?, date: String): TodoistDay? {
            if (m == null || m["date"] != date) return null
            fun texts(k: String) = (m[k] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            fun n(k: String) = (m[k] as? Number)?.toInt() ?: 0
            return TodoistDay(date, texts("top"), n("openCount"), texts("done"), n("doneCount"))
        }
    }
}
