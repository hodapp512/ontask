package dev.ontask.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ontask.App
import dev.ontask.plan.Todoist
import dev.ontask.plan.TodoistDay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ROW_DP = 26
private const val DONE_SHOWN = 5

/** A click on empty space ends text editing. */
fun Modifier.clearFocusOnTap(): Modifier = composed {
    val fm = LocalFocusManager.current
    pointerInput(Unit) { detectTapGestures { fm.clearFocus() } }
}

/** Today in Todoist, or null while there's nothing to show; redraws when it changes. */
@Composable
fun todoistToday(app: App): TodoistDay? {
    val d by app.todoist.day.collectAsState()
    val connected by app.todoist.connected.collectAsState()
    return remember(d, connected) { app.todoist.today() }
}

/**
 * The top tasks due today and, with [done], what's been finished today. Only to look at: tasks are checked off and
 * changed in Todoist.
 */
@Composable
fun TodoistList(app: App, done: Boolean = false) {
    val day = todoistToday(app)
    val connected by app.todoist.connected.collectAsState()
    val problem by app.todoist.problem.collectAsState()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        if (!connected) {
            Text("Connect Todoist in Settings to see today's tasks here.", style = MaterialTheme.typography.bodyMedium, color = muted)
            return@Column
        }
        problem?.let { Text(it + if (day != null) " Showing the last list." else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (day == null) { if (problem == null) Text("Reading Todoist…", style = MaterialTheme.typography.bodyMedium, color = muted); return@Column }
        if (day.openCount == 0) Text("Nothing left for today.", style = MaterialTheme.typography.bodyMedium, color = muted)
        day.top.forEach { TaskRow("•", it, false) }
        if (day.openCount > day.top.size) More(day.openCount - day.top.size)
        if (done && day.doneCount > 0) {
            Text("Done today · ${day.doneCount}", Modifier.padding(top = 8.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = muted)
            day.done.take(DONE_SHOWN).forEach { TaskRow("✓", it, true) }
            if (day.doneCount > DONE_SHOWN) More(day.doneCount - DONE_SHOWN)
        }
    }
}

@Composable
private fun TaskRow(mark: String, text: String, done: Boolean) {
    val color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().height(ROW_DP.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(mark, style = MaterialTheme.typography.bodyMedium, color = color)
        Text(text, style = MaterialTheme.typography.bodyMedium.copy(textDecoration = if (done) TextDecoration.LineThrough else null), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun More(n: Int) = Text("+$n more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** How much taller the tasks make a small nudge window (label, rows, "+n more", padding). */
fun todoistHeight(app: App): Int = app.todoist.today()?.let { 60 + ROW_DP * it.top.size.coerceAtLeast(1) } ?: 0

/** Opens Todoist's Today: the app, or the website if it isn't installed. */
fun openTodoist() {
    Thread {
        runCatching {
            if (ProcessBuilder("open", "todoist://today").start().waitFor() != 0) ProcessBuilder("open", "https://app.todoist.com/app/today").start()
        }
    }.apply { isDaemon = true }.start()
}

/** Settings: connect with a personal API token, which stays in the Keychain. */
@Composable
fun TodoistSettings(app: App) {
    val connected by app.todoist.connected.collectAsState()
    val problem by app.todoist.problem.collectAsState()
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SectionCard("Todoist", "Shows today's top tasks and what you've finished. OnTask only reads them; your partner sees what you finished, never what's still open.") {
        SettingRow("Account", if (connected) "Connected." else "Paste your API token from Todoist (Settings → Integrations → Developer). It's stored in your Mac's Keychain.") {
            if (connected) OutlinedButton({ app.todoist.disconnect(); app.todoistChanged() }) { Text("Disconnect") }
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(token, { token = it; error = null }, singleLine = true, placeholder = { Text("Paste token") }, visualTransformation = PasswordVisualTransformation())
                OutlinedButton({
                    busy = true
                    scope.launch {
                        error = withContext(Dispatchers.IO) { app.todoist.connect(token.trim()) }
                        busy = false
                        if (error == null) { token = ""; app.todoistChanged() }
                    }
                }, enabled = token.isNotBlank() && !busy) { Text(if (busy) "Checking…" else "Connect") }
            }
        }
        if (!connected) TextButton({ runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(Todoist.TOKEN_PAGE)) } }) { Text("Get your token") }
        (error ?: problem)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
