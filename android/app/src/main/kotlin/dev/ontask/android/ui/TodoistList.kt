package dev.ontask.android.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ontask.android.Cloud
import dev.ontask.android.dayKey
import dev.ontask.plan.TodoistDay

private const val DONE_SHOWN = 5

/** Today in Todoist as the Mac last read it (users/{uid}/state/todoist), live; null when there's nothing for today. */
@Composable
fun rememberTodoist(): TodoistDay? {
    val uid = Cloud.uid ?: return null
    val d by remember(uid) { Cloud.doc("users/$uid/state/todoist") }.collectAsState(null)
    return TodoistDay.fromMap(d?.data, dayKey())
}

/** A tap on empty space ends text editing. */
fun Modifier.clearFocusOnTap(): Modifier = composed {
    val fm = LocalFocusManager.current
    pointerInput(Unit) { detectTapGestures { fm.clearFocus() } }
}

/** Today's top tasks and, with [done], what's been finished. Only to look at: tasks are managed in Todoist. */
@Composable
fun TodoistList(done: Boolean = false) {
    val day = rememberTodoist()
    if (day == null) { Muted("Nothing from Todoist yet today. Your Mac sends the list (OnTask → Settings → Todoist)."); return }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Muted(day.summary)
        if (day.openCount == 0) Muted("Nothing left for today.")
        day.top.forEach { TaskRow("•", it, false) }
        if (day.openCount > day.top.size) Muted("+${day.openCount - day.top.size} more")
        if (done && day.doneCount > 0) {
            Text("Done today · ${day.doneCount}", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            day.done.take(DONE_SHOWN).forEach { TaskRow("✓", it, true) }
            if (day.doneCount > DONE_SHOWN) Muted("+${day.doneCount - DONE_SHOWN} more")
        }
    }
}

@Composable
private fun TaskRow(mark: String, text: String, done: Boolean) {
    val color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(mark, color = color)
        Text(text, style = MaterialTheme.typography.bodyLarge.copy(textDecoration = if (done) TextDecoration.LineThrough else null), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
