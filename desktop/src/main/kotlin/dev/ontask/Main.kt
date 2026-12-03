package dev.ontask

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import dev.ontask.ui.AppOverlays
import dev.ontask.ui.MainScreen
import dev.ontask.ui.Nav
import dev.ontask.ui.OnTaskTray

/**
 * Errors go to errors.log in OnTask's folder (launchd keeps no output), so a failure can be traced afterwards. The file
 * is started over once it passes 2 MB (the previous one is kept as errors.old.log).
 */
private fun logErrors() = runCatching {
    val dir = java.nio.file.Path.of(System.getProperty("user.home"), "Library", "Application Support", "OnTask")
    java.nio.file.Files.createDirectories(dir)
    val f = dir.resolve("errors.log").toFile()
    if (f.length() > 2_000_000) f.renameTo(dir.resolve("errors.old.log").toFile())
    val out = java.io.PrintStream(java.io.FileOutputStream(f, true), true)
    out.println("---- OnTask started ${java.time.LocalDateTime.now()}")
    System.setErr(out)
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
        System.err.println("${java.time.LocalDateTime.now()} uncaught in ${t.name}:"); e.printStackTrace()
    }
}

/**
 * macOS puts a new menu bar icon on the far left, right beside the camera notch, and when the menu bar is full it hides
 * the leftmost icon first: OnTask's vanished on 2026-12-03. Unless a place is saved (also by ⌘-dragging the icon),
 * start it 380 points from the right edge, just left of the system icons. Must run before the icon is created.
 */
private fun keepIconRight() = runCatching {
    val key = "NSStatusItem Preferred Position Item-0"
    val read = ProcessBuilder("defaults", "read", "dev.ontask.app", key).redirectErrorStream(true).start()
    if (read.waitFor() != 0) ProcessBuilder("defaults", "write", "dev.ontask.app", key, "-float", "380").start().waitFor()
}

fun main() {
    logErrors()
    // Black-and-alpha tray icon is drawn as a template image, so it adapts to light and dark menu bars.
    System.setProperty("apple.awt.enableTemplateImages", "true")
    System.setProperty("apple.awt.application.name", "OnTask")
    // Menu bar only, like the packaged app's LSUIElement: no Dock icon, also under `./gradlew run`.
    System.setProperty("apple.awt.UIElement", "true")
    keepIconRight()
    val app = App()
    val login = dev.ontask.block.LoginItem()
    val packaged = login.appExecutable() != null
    // First run of the installed app: start at login and reopen after quitting, both on by default.
    if (packaged && app.prefs.get("startup.at_login") == null) { app.prefs.set("startup.at_login", true); app.prefs.set("startup.reopen", true) }
    val atLogin = app.prefs.bool("startup.at_login", false); val reopen = app.prefs.bool("startup.reopen", false)
    if (packaged) login.set(atLogin, keepAlive = reopen)
    // Opened by hand while the agent exists: let launchd run OnTask instead, so it can bring it back later.
    if (packaged && login.enabled && !login.managed) {
        app.prefs.set("startup.show_window", true)
        login.handOff()
        kotlin.system.exitProcess(0)
    }
    // One copy at a time (launchd may start one while another is still closing).
    val lock = runCatching { java.nio.channels.FileChannel.open(app.dir.resolve("instance.lock"), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).tryLock() }.getOrNull()
    if (lock == null) kotlin.system.exitProcess(0)
    // Started by launchd at login or after a quit: stay in the menu bar unless the user just opened it.
    val showWindow = !login.managed || app.prefs.bool("startup.show_window", false)
    app.prefs.set("startup.show_window", null)
    app.start()
    // Crash loop guard: a stop counts unless the interface stayed up 10 minutes since.
    val guard = CrashGuard(app.dir.resolve("crashes.txt"))
    val errorsLog = app.dir.resolve("errors.log")
    /** The interface stopped: the exit code that relaunches OnTask, or 0 (and an alert) when it keeps stopping. */
    fun stoppedExitCode(): Int {
        if (!login.managed) return 1
        if (!guard.record(System.currentTimeMillis() / 1000)) return dev.ontask.block.LoginItem.QUIT_REOPEN
        System.err.println("${java.time.LocalDateTime.now()} stopped 3 times in 10 minutes; not restarting")
        CrashGuard.tellUser(errorsLog)
        return 0
    }
    Thread { Thread.sleep(600_000); guard.clear() }.apply { isDaemon = true; name = "crash-guard" }.start()
    // However OnTask is quit (menu bar, Cmd-Q, Dock), a non-zero exit code makes launchd bring it back when "reopen" is on.
    fun exitCode() = if (login.managed && app.prefs.bool("startup.reopen", false)) dev.ontask.block.LoginItem.QUIT_REOPEN else 0
    runCatching {
        java.awt.Desktop.getDesktop().setQuitHandler { _, response ->
            app.shutdown(); response.cancelQuit(); kotlin.system.exitProcess(exitCode())
        }
    }
    // exitProcessOnExit = false: the menu bar's Quit ends here too, so it reaches exitProcess(exitCode()) below
    // (Compose's default exits with 0 first, and launchd only brings OnTask back after a non-zero exit).
    // An error that escapes the interface used to end it while tracking kept running: no pop-ups, no menu bar icon,
    // and launchd never restarted OnTask because it hadn't exited. Now it's logged and OnTask exits so it's restarted.
    // Watchdog: if the interface ever ends without OnTask exiting, exit so launchd starts a fresh copy.
    val mainThread = Thread.currentThread()
    Thread {
        while (true) {
            Thread.sleep(30_000)
            if (!mainThread.isAlive) {
                System.err.println("${java.time.LocalDateTime.now()} the interface ended but OnTask was still running; restarting")
                Runtime.getRuntime().halt(stoppedExitCode())
            }
        }
    }.apply { isDaemon = true; name = "ui-watchdog" }.start()
    try { application(exitProcessOnExit = false) {
        var visible by remember { mutableStateOf(showWindow) }
        // Sized from the screen (about 80% × 85% of the usable area) and centered; kept while OnTask runs so a resize sticks.
        val windowState = remember {
            val screen = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull()
            val w = ((screen?.width ?: 1440) * 0.8).coerceIn(960.0, 1600.0)
            val h = ((screen?.height ?: 900) * 0.85).coerceIn(680.0, 1100.0)
            androidx.compose.ui.window.WindowState(
                size = androidx.compose.ui.unit.DpSize(w.dp, h.dp),
                position = androidx.compose.ui.window.WindowPosition.Aligned(androidx.compose.ui.Alignment.Center),
            )
        }
        OnTaskTray(app) { dest -> dev.ontask.ui.KeepMainBack.allowMain(); Nav.open(dest); visible = true }
        // Opening OnTask again (Finder, Dock, Spotlight) while it runs in the menu bar shows the window.
        LaunchedEffect(Unit) {
            runCatching { java.awt.Desktop.getDesktop().addAppEventListener(java.awt.desktop.AppReopenedListener { dev.ontask.ui.KeepMainBack.allowMain(); Nav.open(null); visible = true }) }
            dev.ontask.ui.KeepMainBack.lastOtherApp = { app.lastOtherBundle }
            dev.ontask.ui.KeepMainBack.install()
        }
        AppOverlays(app)
        // The window is only composed while visible, so a hidden app holds no UI resources.
        if (visible) {
            Window(onCloseRequest = { visible = false }, state = windowState, title = "OnTask", icon = androidx.compose.ui.res.painterResource("icon.png")) {
                val raises by Nav.raises.collectAsState()
                // Without a Dock icon macOS doesn't activate OnTask by itself, so bring it forward explicitly.
                LaunchedEffect(Unit) { dev.ontask.ui.Pinch.install(window.rootPane) }
                DisposableEffect(Unit) { dev.ontask.ui.KeepMainBack.main = window; onDispose { if (dev.ontask.ui.KeepMainBack.main === window) dev.ontask.ui.KeepMainBack.main = null } }
                LaunchedEffect(raises) {
                    runCatching { java.awt.Desktop.getDesktop().requestForeground(true) }
                    window.toFront(); window.requestFocus()
                }
                MainScreen(app)
            }
        }
    } } catch (t: Throwable) {
        System.err.println("${java.time.LocalDateTime.now()} the interface stopped:"); t.printStackTrace()
        runCatching { app.shutdown() }
        kotlin.system.exitProcess(stoppedExitCode())
    }
    app.shutdown()
    kotlin.system.exitProcess(exitCode())
}
