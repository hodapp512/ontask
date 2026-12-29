package dev.ontask

import dev.ontask.db.Db
import dev.ontask.db.Prefs
import dev.ontask.plan.Todoist
import dev.ontask.plan.TodoistDay
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TodoistTest {
    private val date = LocalDate.of(2026, 12, 29)
    private val zone = ZoneId.of("America/Chicago")
    private fun task(text: String, priority: Int, order: Int) = """{"id":"$text","content":"$text","priority":$priority,"day_order":$order}"""
    private fun event(id: String, type: String, at: String, by: String? = "7") =
        """{"object_type":"item","object_id":"$id","event_type":"$type","event_date":"2026-12-29T$at:00Z","initiator_id":${by?.let { "\"$it\"" }},"extra_data":{"content":"$id"}}"""

    /** Answers like Todoist's API; [calls] keeps the addresses asked for. */
    private class Fake(var tasks: List<String> = emptyList(), var events: List<String> = emptyList(), var code: Int = 200, val calls: MutableList<String> = mutableListOf()) {
        fun get(url: String, token: String): Pair<Int, String> {
            calls += url
            if (token != "good") return 401 to ""
            if (code != 200) return code to ""
            return 200 to when {
                "/user" in url -> """{"id":"7"}"""
                // Two pages, to follow the cursor.
                "tasks/filter" in url && "cursor=" !in url && tasks.size > 1 -> """{"results":[${tasks.first()}],"next_cursor":"n"}"""
                "tasks/filter" in url -> """{"results":[${(if (tasks.size > 1) tasks.drop(1) else tasks).joinToString()}],"next_cursor":null}"""
                else -> """{"results":[${events.joinToString()}],"next_cursor":null}"""
            }
        }
    }
    private fun todoist(f: Fake, prefs: Prefs = Prefs(Db.memory())) = Todoist(prefs, null, zone, f::get)

    @Test fun showsTheTopTasksInOrderAndCountsTheRest() {
        val f = Fake(listOf(task("p2", 3, 1), task("p1 unplaced", 4, -1), task("p1 second", 4, 9), task("p1 first", 4, 2), task("p4", 1, 0), task("p3", 2, 0)))
        val t = todoist(f)
        assertNull(t.connect("good")); t.refresh(date)
        val d = assertNotNull(t.today(date))
        assertEquals(listOf("p1 first", "p1 second", "p1 unplaced", "p2", "p3"), d.top)
        assertEquals(6, d.openCount)
        assertEquals("0 done · 6 to go", d.summary)
        // The day starts at midnight here, not in UTC.
        assertTrue(f.calls.any { "date_from=2026-12-29T06%3A00%3A00Z" in it }, f.calls.toString())
    }

    @Test fun countsRecurringTasksAndLeavesOutUncheckedAndOthers() {
        val t = todoist(Fake(events = listOf(event("Water plants", "completed", "20:00"), event("Mistake", "uncompleted", "19:00"), event("Mistake", "completed", "18:00"),
            event("Water plants", "completed", "15:00"), event("Theirs", "completed", "16:00", by = "9"), event("Mine", "completed", "17:00", by = null))))
        t.connect("good"); t.refresh(date)
        assertEquals(listOf("Water plants", "Mine", "Water plants"), t.today(date)?.done)
        assertEquals(3, t.today(date)?.doneCount)
    }

    @Test fun aBadTokenIsNotKept() {
        val t = todoist(Fake())
        assertEquals("Todoist didn't accept this token.", t.connect("bad"))
        assertFalse(t.connected.value)
    }

    @Test fun keepsTheLastListWhenTodoistFailsButNeverForAnotherDay() {
        val prefs = Prefs(Db.memory()); val f = Fake(listOf(task("A", 4, 1)))
        val t = todoist(f, prefs); t.connect("good"); t.refresh(date)
        f.code = 503; t.refresh(date)
        assertEquals(listOf("A"), t.today(date)?.top)
        assertEquals("Todoist answered with an error (503).", t.problem.value)
        assertNull(t.today(date.plusDays(1)))
        assertEquals(listOf("A"), todoist(f, prefs).today(date)?.top) // after a restart
        t.disconnect()
        assertNull(t.today(date)); assertNull(todoist(f, prefs).today(date))
    }

    @Test fun textWithoutMarkdown() {
        assertEquals("Review Review.md now", Todoist.clean("Review [Review.md](https://x.y/z) **now**"))
    }

    @Test fun thePhoneReadsOnlyTodays() {
        val d = TodoistDay("2026-12-29", listOf("A"), 4, listOf("B"), 1)
        assertEquals(d, TodoistDay.fromMap(d.toMap(), "2026-12-29"))
        assertNull(TodoistDay.fromMap(d.toMap(), "2026-12-30"))
    }
}
