package dev.ontask

import dev.ontask.block.*
import dev.ontask.ai.AiService
import dev.ontask.intervene.*
import dev.ontask.plan.*
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import java.time.ZoneId
import dev.ontask.classify.Classifier
import dev.ontask.db.Db
import dev.ontask.db.Prefs
import dev.ontask.db.Retention
import dev.ontask.db.RuleStore
import dev.ontask.db.Settings
import dev.ontask.db.SettingsStore
import dev.ontask.db.TickStore
import dev.ontask.report.Diagnostics
import dev.ontask.report.Reports
import dev.ontask.track.HelperClient
import dev.ontask.track.SystemMetrics
import dev.ontask.track.Tracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Path
import java.time.LocalDate

/** Wires the pieces together and owns the tracking loop. */
class App(val dir: Path = dataDir()) {
    val db: Db = Db.open(dir.resolve("ontask.db"))
    val prefs = Prefs(db)
    /** Loaded first: rules and stored activity are read through the current list of categories. */
    val categories = dev.ontask.classify.CategoryStore(db).also { it.load() }
    val verdicts = dev.ontask.classify.Verdicts(db)
    val ruleStore = RuleStore(db)
    val settingsStore = SettingsStore(db)
    val reports = Reports(db)
    val diagnostics = Diagnostics(db)
    val metrics = SystemMetrics()
    val helper = HelperClient(helperBinary())

    @Volatile var settings: Settings = settingsStore.load(); private set
    @Volatile private var classifier = Classifier(ruleStore.userRules())

    val events = Events(db)
    val blocklist = Blocklist(db)
    val unblocks = Unblocks(db, prefs, events)
    val focus = Focus(db, events)
    val adBlock = AdBlock(dir, prefs)
    val blocking = BlockingService(dir, prefs, blocklist, unblocks, focus, adBlock = adBlock, settings = { settings })
    /**
     * Changing work hours takes effect everywhere at once (drift prompts, blocking, check-in times and the server all
     * read the current schedule), and today's earlier activity is re-marked as in or out of work hours to match.
     */
    val workHours = WorkHoursEditor(settingsStore, events, { settings }) { settings = it; runCatching { remarkToday() } }

    private fun remarkToday() {
        val zone = ZoneId.systemDefault(); val today = LocalDate.now()
        val lunch = lunchSpan(today)
        tracker.flush()
        TickStore(db).remarkWorkTime(today.atStartOfDay(zone).toEpochSecond(), nowSec() + 1) { ts ->
            settings.schedule.isWork(ts, zone) && (lunch == null || ts !in lunch.first until lunch.second)
        }
    }

    val priorities: Priorities = Priorities(db).also { p ->
        // A change made here goes to the phone at once.
        p.onLocalChange = { d -> if (cloud.configured) scope.launch(IO) { runCatching { planSync(d) } } }
    }
    val habits = dev.ontask.plan.Habits(prefs)

    fun requestAccessibility() { scope.launch { helper.request("request_accessibility") } }

    /** The line shown on the delay screen: the user's own static message, or (if enabled) a random alternative. */
    fun unblockMessage(): String {
        val own = prefs.str("unblock.message", "Is this really what you want to be doing right now?")
        if (!prefs.bool("unblock.random", false)) return own
        val alts = prefs.str("unblock.alternatives", "").lines().filter { it.isNotBlank() }
        return if (alts.isEmpty()) own else alts.random()
    }

    val cloud by lazy { dev.ontask.cloud.CloudSync(prefs, events, reports, { settings }, habits, checkins, relabel = { name, cat -> reclassify(name, Category.valueOf(cat)) },
        relabelItem = { key, title, cat -> answerVariable(key, title, Category.valueOf(cat)) },
        lastActive = { lastActiveTs.takeIf { it > 0 } }, plan = { priorities.forDate(it) }, halves = { dayHalves(it) }, heat = { heatYear() }, settingsSync = settingsSync, hooks = listOf(::syncBreaks, ::syncPlans, ::syncCheckins)) }
    /** Last moment you were at the Mac (not Away), for the daily report's "you've wrapped up" rule. */
    @Volatile private var lastActiveTs = 0L
    @Volatile var lastOtherBundle: String? = null; private set
    private var wasAway = false
    val updates = dev.ontask.cloud.UpdateCheck()
    @Volatile var updateAvailable: dev.ontask.cloud.UpdateInfo? = null; private set
    private var lastCloud = 0L; private var lastUpdateCheck = 0L
    @Volatile private var lastPlanPull = 0L
    private var lastLadderSave = 0L

    fun checkForUpdates(): dev.ontask.cloud.UpdateInfo? {
        val repo = prefs.get("update.repo") ?: return null
        updateAvailable = updates.check(repo, dev.ontask.cloud.UpdateCheck.currentVersion()); lastUpdateCheck = nowSec()
        return updateAvailable
    }

    val ai = AiService(prefs, db, dir.toFile())
        .also { a -> Thread { a.kev.deleteOldWeights() }.apply { isDaemon = true }.start() }
    val checkins = Checkins(db)
    // Picks up a drift in progress after a restart (see Ladder.restore).
    val ladder = Ladder().also { it.restore(prefs.get("ladder.state"), System.currentTimeMillis() / 1000) }
    val alerts = AlertLimiter(2)

    private val _intervention = MutableStateFlow<Intervention?>(null)
    /** Current intervention step to show (null = none). Cleared by the user's action. */
    val intervention: StateFlow<Intervention?> = _intervention
    /** Corner nudge around a not-for-work unblock in work hours: when it starts, and when it runs out. */
    data class UnblockNudge(val ending: Boolean, val domains: List<String>, val minutes: Int, val countToday: Int)
    private val _unblockNudge = MutableStateFlow<UnblockNudge?>(null)
    val unblockNudge: StateFlow<UnblockNudge?> = _unblockNudge
    /** Open not-for-work unblocks (id → domain), to notice when they run out. */
    private val openRegular = HashMap<Long, String>()

    /** A not-for-work unblock in work hours: opens the sites, tells the partner (via the event) and nudges. */
    fun unblockRegular(domains: List<String>, minutes: Int, delayWaitedSec: Int) {
        val now = nowSec()
        val started = unblocks.startRegular(domains, minutes, now, delayWaitedSec)
        synchronized(openRegular) { started.forEach { openRegular[it.id] = it.domain } }
        blocking.tick(now)
        // No pop-up while it's open (you chose this); the "Time's up" note comes when it ends.
        unblockSettlesDrift()
    }

    /** For work: opens [site] at once for [minutes], with the reason you gave. */
    fun unblockForWork(site: String, purpose: String, minutes: Int) {
        val now = nowSec()
        blocking.unblocks.startPurpose(site, purpose, minutes, now)
        blocking.tick(now)
        unblockSettlesDrift()
    }

    /** Outside work hours: opens the sites at once, until [minutes] pass or work hours start. */
    fun unblockLeisure(domains: List<String>, minutes: Int) {
        val now = nowSec()
        unblocks.startLeisure(domains, minutes, now, settings.schedule.nextWorkStart(now))
        blocking.tick(now)
        unblockSettlesDrift()
    }

    // ---- Blocking helper -------------------------------------------------------------------------------------

    val rootHelper = dev.ontask.block.RootHelper()
    private val _helperHealth = MutableStateFlow<dev.ontask.block.HelperHealth?>(null)
    /** Null until first checked; rechecked every minute. Irrelevant in test mode (see [helperNeeded]). */
    val helperHealth: StateFlow<dev.ontask.block.HelperHealth?> = _helperHealth
    private val _helperPrompt = MutableStateFlow(false)
    /** The "install the blocking helper" window: shown once per launch while the helper is missing or broken. */
    val helperPrompt: StateFlow<Boolean> = _helperPrompt
    private var helperPrompted = false
    private var lastHelperCheck = 0L
    @Volatile private var helperBusy = false
    /** Until when the Home banner about the helper is hidden: next launch, or 4 hours after dismissing it. */
    @Volatile var helperBannerHiddenUntil = 0L; private set

    /** True when blocking can't work: the helper needs installing or fixing (never in developer test mode). */
    fun helperNeeded(): Boolean = blocking.mode == dev.ontask.block.BlockMode.LIVE && _helperHealth.value.let { it != null && it != dev.ontask.block.HelperHealth.OK }

    /** What isn't working right now, one short line each, for Diagnostics, Home and the menu bar. */
    fun problems(): List<String> = buildList {
        val reader = helper.status
        if (reader != "running" && reader != "not started") add("The activity reader isn't running")
        else if (tracker.live.value.sample?.accessibilityTrusted == false) add("OnTask can't see window titles")
        if (helperNeeded()) add("Blocking isn't on: the blocking helper ${_helperHealth.value?.problem}")
        if (ai.enabled) (ai.lastProblem ?: aiError)?.let { add("AI labeling isn't working") }
    }

    fun checkHelper() {
        if (helperBusy) return
        helperBusy = true
        scope.launch(IO) {
            try {
                var h = rootHelper.health(blocking.stagedFile)
                // Possibly just staged, or the daemon missed it: ask it to apply once more before calling it broken.
                if (h == dev.ontask.block.HelperHealth.NOT_APPLYING) { blocking.reapply(); blocking.tick(nowSec()); delay(3000); h = rootHelper.health(blocking.stagedFile) }
                _helperHealth.value = h
                if (!helperPrompted && helperNeeded() && rootHelper.available && prefs.bool("setup.done", false)) { helperPrompted = true; _helperPrompt.value = true }
            } finally { helperBusy = false }
        }
    }

    /** Runs the installer (macOS asks for the admin password). Returns an error message, or null when it worked. */
    suspend fun installHelper(): String? = kotlinx.coroutines.withContext(IO) {
        val r = rootHelper.install(blocking.stagedFile, blocking.port)
        _helperPrompt.value = false
        blocking.reapply(); blocking.tick(nowSec())
        delay(1500)
        _helperHealth.value = rootHelper.health(blocking.stagedFile)
        when {
            r.ok -> null
            "-128" in r.output || "User canceled" in r.output -> "Not installed: the password prompt was cancelled."
            else -> "Couldn't install the helper: ${r.output}"
        }
    }

    fun helperPromptLater() { _helperPrompt.value = false }
    fun hideHelperBanner() { helperBannerHiddenUntil = nowSec() + 4 * 3600 }

    /**
     * Removes OnTask from this Mac: the helper and OnTask's lines in /etc/hosts (one admin prompt), the login item,
     * optionally the data folder, then moves the app to the Trash and quits. Returns an error message if the admin
     * step failed or was cancelled (nothing else is touched then).
     */
    fun uninstallOnTask(deleteData: Boolean): String? {
        val r = rootHelper.uninstall(target = "/etc/hosts")
        if (!r.ok) return if ("-128" in r.output || "User canceled" in r.output) "Cancelled: nothing was removed." else "Couldn't remove the blocking helper: ${r.output}"
        dev.ontask.block.LoginItem().set(atLogin = false, keepAlive = false)
        shutdown()
        if (deleteData) runCatching { dir.toFile().deleteRecursively() }
        dev.ontask.block.RootHelper.appBundle()?.let { b -> runCatching { java.awt.Desktop.getDesktop().moveToTrash(java.io.File(b)) } }
        kotlin.system.exitProcess(0)
    }

    fun unblockNudgeOk() { _unblockNudge.value = null }
    fun unblockNudgeStruggling() { _unblockNudge.value = null; _intervention.value = ladder.struggling()?.let { decorate(it, nowSec()) } }

    private fun checkRegularEnded(now: Long) {
        val active = unblocks.active(now).filter { it.kind == dev.ontask.block.UnblockKind.REGULAR }
        val ended = synchronized(openRegular) {
            active.forEach { openRegular.putIfAbsent(it.id, it.domain) } // also covers unblocks from before a restart
            val ids = active.map { it.id }.toSet()
            openRegular.filterKeys { it !in ids }.also { e -> e.keys.forEach { openRegular.remove(it) } }
        }
        if (ended.isNotEmpty()) _unblockNudge.value = UnblockNudge(ending = true, ended.values.distinct(), 0, unblocks.todayCount(now))
    }

    /** "I can't tell whether this is work" for a page or video on a Varies site that nothing could decide. */
    data class VariableAsk(val item: String, val title: String?, val label: String?, val sourceKey: String?)
    private val _variableAsk = MutableStateFlow<VariableAsk?>(null)
    val variableAsk: StateFlow<VariableAsk?> = _variableAsk
    /** Asked about this run (at most once each); still undecided after AI (shown as Unsure until you answer). */
    private val variableAsked = HashSet<String>()
    private val variableUnsure = HashMap<String, VariableAsk>()
    private val variableJudging = HashSet<String>()
    private val pageLookup = dev.ontask.classify.PageLookup()
    private var lastAskTs = 0L

    /** "Which category is this?" for a site or app no rule covers and AI couldn't place. [name] is what the rule will match. */
    data class UnknownAsk(val name: String)
    private val _unknownAsk = MutableStateFlow<UnknownAsk?>(null)
    val unknownAsk: StateFlow<UnknownAsk?> = _unknownAsk
    /** Where you've been on something unclassified since, and when "Not now" lets each be asked about again. */
    private var unknownSince: Pair<String, Long>? = null
    private val unknownNotNow = HashMap<String, Long>()

    private val _duePrompt = MutableStateFlow<Prompt?>(null)
    val duePrompt: StateFlow<Prompt?> = _duePrompt
    private val _batteryPrompt = MutableStateFlow(false)
    val batteryPrompt: StateFlow<Boolean> = _batteryPrompt

    private val aiCache = object : LinkedHashMap<String, dev.ontask.ai.AiResult?>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, dev.ontask.ai.AiResult?>) = size > 200
    }
    @Volatile private var aiBusy = false
    @Volatile private var adBlockBusy = false

    /** Re-downloads the ad-blocking list now (menu bar and settings). */
    private fun refreshAdBlock() { if (!adBlockBusy) { adBlockBusy = true; scope.launch(IO) { try { adBlock.refresh(nowSec()) } finally { adBlockBusy = false } } } }
    private var lastAi = 0L; private var lastBattery = 0L; private var lastRhythm = 0L
    private var batteryAsked = false
    private val snoozeUntil = HashMap<Prompt, Long>()

    /** Focus since your last break, and any break or lunch running (see [Breaks]). Guarded by itself. */
    val breaks = dev.ontask.intervene.Breaks()
    val tracker = Tracker(TickStore(db), { classifier }, { settings }, notWork = { synchronized(breaks) { breaks.active?.kind == dev.ontask.intervene.Breaks.Kind.LUNCH } })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun start() {
        // Once (2026-12-09): Work adjacent was folded into Work; its history moves over (see CategoryStore.mergeRetired).
        runCatching { if (categories.mergeRetired() > 0) { reloadRules(); tracker.invalidate() } }.onFailure { System.err.println("category merge: $it"); it.printStackTrace() }
        runCatching { migrateCategories() }
        // Focus sessions were removed (2026-11-03): one still running from before ends now.
        runCatching { focus.stop(nowSec()) }
        runCatching { migrateSiteRules() }
        runCatching { migrateSearchRules() }.onFailure { System.err.println("search rules migration: $it"); it.printStackTrace() }
        pruneShots(nowSec())
        Retention.rollup(db, nowSec(), settings.retentionDays)
        if (!prefs.bool("blocklist.seeded", false)) { blocklist.seedDefault(nowSec()); prefs.set("blocklist.seeded", true) }
        tracker.seedTotals(LocalDate.now(), reports.totals(LocalDate.now()))
        // Ad/malware list: refreshed at startup (unless OnTask just restarted) and then every 24 hours in onTick.
        if (adBlock.enabled && nowSec() - adBlock.lastRefresh >= 3600) refreshAdBlock()
        scope.launch {
            var lastFlush = nowSec(); var lastRollup = nowSec()
            while (true) {
                val t0 = System.nanoTime()
                helper.sample()?.let { tracker.onSample(it, nowSec(), (System.nanoTime() - t0) / 1_000_000) }
                val now = nowSec()
                blocking.tick(now)
                onTick(now)
                if (now - lastFlush >= FLUSH_EVERY_SEC) { tracker.flush(); lastFlush = now }
                if (now - lastRollup >= 3600) { Retention.rollup(db, now, settings.retentionDays); lastRollup = now }
                delay(settings.tickSec * 1000L)
            }
        }
        Runtime.getRuntime().addShutdownHook(Thread { shutdown() })
    }

    /**
     * A browser tab on a blocked site goes to OnTask's "blocked" page. The hosts file stops new connections, but a tab
     * that was open when an unblock ran out keeps its live connection (Chrome reuses it without looking the name up
     * again), so without this the site keeps working.
     */
    private fun leaveBlockedTab(now: Long, s: Sample?) {
        val domain = dev.ontask.classify.domainOf(s?.url) ?: return
        val bid = s?.bundleId ?: return
        if (now - lastLeaveTs < 3) return
        val hit = blocking.currentlyBlocked(now).firstOrNull { b -> domain == b || domain.endsWith(".$b") } ?: return
        lastLeaveTs = now
        val page = blockedPage()
        scope.launch(IO) {
            helper.request("leave_tab", 5000, mapOf("bundleId" to bid, "url" to page.toUri().toString() + "?site=" + java.net.URLEncoder.encode(hit, "UTF-8")))
            events.emit("blocked_tab_left", nowSec(), "domain" to hit)
        }
    }
    @Volatile private var lastLeaveTs = 0L

    /** The local page a blocked tab is sent to (written once to the app's folder). */
    private fun blockedPage(): Path = dir.resolve("blocked.html").also { f ->
        if (!java.nio.file.Files.exists(f) || java.nio.file.Files.size(f) != BLOCKED_HTML.length.toLong()) java.nio.file.Files.writeString(f, BLOCKED_HTML)
    }

    /** Everything that happens once per tick beyond tracking: interventions, AI, battery, daily rhythm. */
    private fun onTick(now: Long) {
        val live = tracker.live.value
        if (!live.away) leaveBlockedTab(now, live.sample)
        if (!live.away) lastActiveTs = now
        // The app you were in before any OnTask pop-up, to give the front back to when it closes.
        live.sample?.bundleId?.takeIf { it.isNotBlank() && it != "dev.ontask.app" }?.let { lastOtherBundle = it }
        // Stepping away: sync now, so the server sees the final numbers and when you stopped.
        if (live.away && !wasAway && cloud.configured) { lastCloud = now; scope.launch(IO) { cloud.syncOnce(now, force = true) } }
        wasAway = live.away
        // A site you unblocked (any kind: with the wait, for work, or outside work hours) isn't drifting while that
        // unblock lasts: you chose it, so no "Are you on task?" about it.
        val wasted = !live.away && live.classification?.level == Level.WASTED && !siteUnblocked(now)
        if (wasted) driftSite()?.let { lastWastedSite = it }
        val (due, earned, onBreak) = synchronized(breaks) {
            breaks.forgetBefore(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond())
            Triple(breaks.tick(now, settings.tickSec.toLong(), if (live.away) null else live.classification?.level), breaks.earnedSec(), breaks.onBreak())
        }
        val lunchNow = synchronized(breaks) { breaks.active?.kind == dev.ontask.intervene.Breaks.Kind.LUNCH }
        if (wasLunch && !lunchNow) lunchSpan()?.let { prefs.set("lunch.span", "${LocalDate.now()}|${it.first}|$now") }
        wasLunch = lunchNow
        if (due != null) {
            if (due != dev.ontask.intervene.Breaks.Due.LUNCH_CHECK) ladder.breakOver(now)
            if (prefs.bool("ladder.enabled", true)) _breakCard.value = breakCard(due, now)
        }
        // With a break earned, the first prompt is "Is this a break?" after a minute; otherwise "drifting" after two.
        ladder.cfg = ladder.cfg.copy(step1WastedSec = if (earned > 0) 60 else prefs.int("ladder.step1_sec", 120))
        val strict = blocking.strictNow(now)
        if (now - lastPartnerCheck >= 60) { lastPartnerCheck = now; hasPartner = cloud.linkInfo()?.partners?.isNotEmpty() == true }
        ladder.partnerAuto = strict && hasPartner
        // OnTask's own window in front (a prompt you're reading): the drift pauses, it doesn't end.
        val held = !live.away && live.sample?.bundleId == "dev.ontask.app"
        val iv = ladder.tick(now, wasted, (strict || beforeWorkStarted(now)) && !onBreak, unblocks.unblocksInLast(now, ladder.cfg.unblockWindowSec.toLong()), held)
            ?.let { decorate(it, now) }
        // Saved every 10 s, so a restart (an update, a quit) picks the drift up where it was.
        if (now - lastLadderSave >= 10) { lastLadderSave = now; prefs.set("ladder.state", ladder.snapshot(now)) }
        if (iv?.send != null) { autoSend(iv, now); _intervention.value = null; closedIv = null }
        else if (iv != null && prefs.bool("ladder.enabled", true)) { _intervention.value = iv; closedIv = null; if (iv.step.n >= 2) _breakCard.value = null }
        // The countdown's window goes once its 10 seconds are up (sent, or watching you stay on task).
        if (_intervention.value?.countdown != null && !ladder.countingDown) _intervention.value = null
        // Nothing escalating (and not in the check after "Back to work", whose reminders stay up until you switch).
        if (ladder.step == Step.NONE && !ladder.checking) { _intervention.value = null; closedIv = null }
        // A prompt closed with its window's close button comes back until it's answered.
        closedIv?.let { (c, at) -> if (now >= at && _intervention.value == null) { closedIv = null; if (ladder.step == c.step) _intervention.value = decorate(c, now) } }
        closedCard?.let { (c, at) -> if (now >= at && _breakCard.value == null) { closedCard = null; _breakCard.value = c } }

        if (ai.enabled && !ai.metadataOnly && !live.away && now - lastAi >= prefs.int("ai.interval_sec", 30) && tracker.needsAi() && !aiBusy) { lastAi = now; scope.launch(IO) { aiCycle(live.sample) } }
        variableCheck(now, live)
        unknownCheck(now, live)
        // Catch-up for pages never judged when seen (AI off or not running then): every 3 hours.
        if (ai.enabled && !ai.metadataOnly && now - lastBackfill >= 3 * 3600 && !backfillBusy) { lastBackfill = now; prefs.set("ai.backfill_ts", now.toString()); backfillBusy = true; scope.launch(IO) { try { judgeEarlier(now) } finally { backfillBusy = false } } }
        checkRegularEnded(now)
        if (ai.kev.running) ai.kev.stopIfIdle()
        if (cloud.configured && now - lastCloud >= 60) { lastCloud = now; scope.launch(IO) { cloud.syncOnce(now) } }
        // Today's plan, every 10 s while you're here: a task checked off on the phone shows here within seconds.
        if (cloud.configured && !live.away && now - lastPlanPull >= 10) { lastPlanPull = now; scope.launch(IO) { runCatching { planSync(LocalDate.now()) } } }
        if (prefs.get("update.repo") != null && now - lastUpdateCheck >= 7 * 86400) { lastUpdateCheck = now; scope.launch(IO) { checkForUpdates() } }
        if (ai.enabled && now - lastBattery >= 60) { lastBattery = now; scope.launch(IO) { batteryCheck() } }
        if (adBlock.refreshDue(now) && !adBlockBusy) { adBlockBusy = true; scope.launch(IO) { try { adBlock.refresh(now) } finally { adBlockBusy = false } } }
        if (now - lastBedtimeCheck >= 30) { lastBedtimeCheck = now; runCatching { bedtimeCheck(now, live) } }
        if (now - lastHelperCheck >= 60) { lastHelperCheck = now; checkHelper() }
        if (now - lastRhythm >= 30) { lastRhythm = now; runCatching { rhythmCheck(now, live.away) } }
    }

    /**
     * A page or video on a Varies site (e.g. YouTube) shows as Unsure until it's decided, in this order: a remembered
     * verdict; a rule learned from your answers for its source (subreddit, group, channel…); AI on its title, address
     * and looked-up facts; AI again with the text on screen; and finally a question to you. Feeds never get here:
     * they count as time-wasting from the start.
     */
    private fun variableCheck(now: Long, live: dev.ontask.track.Live) {
        val seg = tracker.currentSegment() ?: return
        if (live.away || !seg.category.variable || seg.itemCategory != null) return
        val item = dev.ontask.classify.itemKey(seg.app, seg.title, seg.url)
        verdicts.get(item)?.let { tracker.applyVerdict(it); return }
        synchronized(variableUnsure) { variableUnsure[item] }?.let { takeShot(itemShotKey(item)); maybeAsk(it, now); return }
        synchronized(variableJudging) { if (!variableJudging.add(item)) return }
        val sample = live.sample ?: dev.ontask.Sample(app = seg.app, title = seg.title, url = seg.url)
        scope.launch(IO) {
            try {
                val (cat, key) = judgePage(item, seg.title, sample, now, readScreen = true)
                if (cat != null) tracker.applyVerdict(cat)
                else { val ask = VariableAsk(item, seg.title, seg.item, key); synchronized(variableUnsure) { variableUnsure[item] = ask }; maybeAsk(ask, nowSec()) }
            } finally { synchronized(variableJudging) { variableJudging.remove(item) } }
        }
    }

    /** Runs the pipeline for one page; saves and returns its category, or null (with its source) when still unsure. */
    private fun judgePage(item: String, title: String?, sample: dev.ontask.Sample, now: Long, readScreen: Boolean): Pair<Category?, String?> {
        val facts = runCatching { pageLookup.lookup(sample.url) }.getOrDefault(emptyMap())
        val key = dev.ontask.classify.Pages.sourceKey(sample.url, facts["Channel"])
        verdicts.ruleFor(key)?.let { verdicts.set(item, title, it, Source.RULE, key, now); return it to key }
        // Each page or video is judged by the AI once: an answer, sure or not, is never asked for again.
        if (!ai.enabled || verdicts.tried(item)) return null to key
        val plan = priorities.today(now)
        val first = ai.judgeItem(sample, plan, facts)
        var answered = ai.lastAnswered()
        first?.takeIf { it.probability >= ai.threshold }?.let { verdicts.markTried(item, it.category.name, now); verdicts.set(item, title, it.category, Source.AI_PAGE, key, now); return it.category to key }
        if (readScreen && !ai.metadataOnly) {
            val text = runBlocking { helper.request("ocr", 15000, mapOf("skipIfUnchanged" to false)) }?.get("text")?.jsonPrimitive?.contentOrNull
            if (!text.isNullOrBlank()) {
                val second = ai.judgeItem(sample, plan, facts, text)
                answered = answered || ai.lastAnswered()
                second?.takeIf { it.probability >= ai.threshold }?.let { verdicts.markTried(item, it.category.name, now); verdicts.set(item, title, it.category, Source.AI_PAGE, key, now); return it.category to key }
            }
        }
        // Unsure: remembered, so it's not judged again (you're asked instead). A failed call (AI not running) is retried.
        if (answered) verdicts.markTried(item, null, now)
        return null to key
    }

    /** Until when the "I can't tell" question is paused (0 = not paused). */
    val askPausedUntil: Long get() = prefs.long("ask.paused_until", 0L).takeIf { it > nowSec() } ?: 0L
    fun pauseAsking(minutes: Int) { prefs.set("ask.paused_until", nowSec() + minutes * 60L); _variableAsk.value = null; _unknownAsk.value = null }
    fun resumeAsking() { prefs.set("ask.paused_until", 0L) }

    /** Asks about the page you're on: at most once per page, at most every 2 minutes, and not while paused. */
    private fun maybeAsk(ask: VariableAsk, now: Long) {
        if (_variableAsk.value != null || askPausedUntil > 0 || now - lastAskTs < 120) return
        synchronized(variableAsked) { if (!variableAsked.add(ask.item)) return }
        lastAskTs = now
        _variableAsk.value = ask
    }

    /**
     * Unclassified means OnTask can't tell whether you're on task, so after 15 seconds on a site or app no rule covers
     * (and once AI has had its try) it asks you which category it is. The answer becomes a rule and fixes its past
     * activity. "Not now" asks again in 15 minutes; Pause asking holds this question too.
     */
    private fun unknownCheck(now: Long, live: dev.ontask.track.Live) {
        val seg = tracker.currentSegment()
        val name = seg?.takeIf { !live.away && tracker.needsAi() }?.let { s ->
            s.domain?.let { d -> dev.ontask.classify.siteDomain(d) } ?: dev.ontask.classify.browserWindowSubject(s.app, s.title, s.url) ?: s.app
        }
        if (name == null) { unknownSince = null; return }
        if (unknownSince?.first != name) unknownSince = name to now
        val aiPending = ai.enabled && !ai.metadataOnly && lastAi < unknownSince!!.second
        if (now - unknownSince!!.second >= 15 && !aiPending) takeShot(siteShotKey(name))
        if (now - unknownSince!!.second < 15 || aiPending || aiBusy || _unknownAsk.value != null || _variableAsk.value != null || askPausedUntil > 0) return
        if (now < (unknownNotNow[name] ?: 0)) return
        _unknownAsk.value = UnknownAsk(name)
    }

    /** The window's close button: asked again in a minute if you're still on it. */
    fun unknownClosed(name: String) { _unknownAsk.value = null; unknownNotNow[name] = nowSec() + 60 }

    /** Your answer to "Which category is this?": files the site or app under [cat], or (null, "Not now") asks again later. */
    fun answerUnknown(name: String, cat: Category?) {
        _unknownAsk.value = null
        if (cat == null) { unknownNotNow[name] = nowSec() + 15 * 60; return }
        reclassify(name, cat)
    }

    /** The "I can't tell" window's close button: asked again in a minute if you're still on that page. */
    fun variableClosed(item: String) {
        if (_variableAsk.value?.item == item) _variableAsk.value = null
        synchronized(variableAsked) { variableAsked.remove(item) }
        lastAskTs = nowSec() - 60
    }

    /** When the catch-up last ran (kept across restarts, so restarting OnTask doesn't start it early). */
    private var lastBackfill = prefs.long("ai.backfill_ts", 0)
    @Volatile private var backfillBusy = false
    /** Items the catch-up already tried this run (AI failed), so it moves on to others; answered ones are in ai_tried. */
    private val backfillTried = HashSet<String>()

    /** Catches up on pages and videos from the last week that were never decided, a few at a time, without asking. */
    private fun judgeEarlier(now: Long) {
        val todo = verdicts.unjudged(now - 7 * 86400, 200).filter { it.first !in backfillTried }.take(5)
        for ((item, sample) in todo) {
            if (synchronized(variableJudging) { item in variableJudging }) continue
            backfillTried += item
            judgePage(item, sample.title, sample, now, readScreen = false)
        }
    }

    /** Your answer (the question window or a row's dropdown): [cat] decides the page; null ("Not now") leaves it Unsure. */
    fun answerVariable(item: String, title: String?, cat: Category?, sourceKey: String? = null) {
        if (_variableAsk.value?.item == item) _variableAsk.value = null
        if (cat == null) return
        deleteShot(itemShotKey(item))
        val key = sourceKey ?: synchronized(variableUnsure) { variableUnsure[item]?.sourceKey }
        verdicts.set(item, title, cat, Source.USER_LABEL, key, nowSec())
        ai.accuracy.answered(item, cat, nowSec())
        synchronized(variableUnsure) { variableUnsure.remove(item) }
        val seg = tracker.currentSegment()
        if (seg != null && dev.ontask.classify.itemKey(seg.app, seg.title, seg.url) == item) tracker.applyVerdict(cat)
    }

    private suspend fun aiCycle(sample: dev.ontask.Sample?) {
        if (sample == null) return
        aiBusy = true
        try {
            val key = listOf(sample.app, sample.bundleId, dev.ontask.classify.domainOf(sample.url), sample.title?.take(40)).joinToString("|")
            val cached = synchronized(aiCache) { if (aiCache.containsKey(key)) aiCache[key] else null }
            if (cached != null) { tracker.applyAi(cached); return }
            // Judged before (in any run): reuse that answer; unsure then means unsure now (you're asked instead).
            verdicts.triedAnswer("app:$key")?.let { (_, cat) ->
                cat?.let { Category.find(it) }?.let { c -> dev.ontask.ai.AiResult(c, 1.0, Source.METADATA).also { r -> synchronized(aiCache) { aiCache[key] = r }; tracker.applyAi(r) } }
                return
            }
            val text = if (ai.metadataOnly) null else helper.request("ocr", 15000, mapOf("skipIfUnchanged" to false))?.get("text")?.jsonPrimitive?.contentOrNull
            val res = ai.classify(sample, text, priorities.today(nowSec()))?.takeIf { it.probability >= ai.threshold }
            if (ai.lastAnswered()) verdicts.markTried("app:$key", res?.category?.name, nowSec())
            if (res != null) { synchronized(aiCache) { aiCache[key] = res }; tracker.applyAi(res) }
        } catch (e: Exception) {
            aiError = e.message
        } finally { aiBusy = false }
    }
    @Volatile var aiError: String? = null; private set

    private suspend fun batteryCheck() {
        val r = helper.request("battery") ?: return
        val onBattery = r["onBattery"]?.jsonPrimitive?.booleanOrNull ?: false
        val pct = r["percent"]?.jsonPrimitive?.intOrNull ?: 100
        if (!onBattery) { batteryAsked = false; if (ai.metadataOnly && prefs.bool("ai.metadata_only_auto", false)) { ai.metadataOnly = false; prefs.set("ai.metadata_only_auto", false) } }
        else if (pct <= 20 && !batteryAsked && !ai.metadataOnly) { batteryAsked = true; _batteryPrompt.value = true }
    }

    fun answerBattery(metadataOnly: Boolean) { if (metadataOnly) { ai.metadataOnly = true; prefs.set("ai.metadata_only_auto", true) }; _batteryPrompt.value = false }

    private fun rhythmCheck(now: Long, away: Boolean) {
        val zone = ZoneId.systemDefault(); val date = java.time.Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
        val (first, last) = reports.presence(date)
        firstPresence = date to first
        // Started with "Start my day" (tasks added on Home before that don't count yet).
        val planned = checkins.done(date, "planning")
        dayStarted = if (planned) date else null
        val state = DayState(date, first, !away, planned, checkins.done(date, "midday"), checkins.done(date, "evening"), last, checkins.get(date, "planning")?.ts)
        val due = Rhythm(zone, prefs.bool("rhythm.midday", true), prefs.bool("rhythm.evening_at_end", true), prefs.int("rhythm.evening_lead_min", 30)).due(settings.schedule, state, now)
        // What's due whether or not you're at the Mac, so the phone can offer it when you're on the phone instead.
        rhythmDue = Rhythm(zone, prefs.bool("rhythm.midday", true), prefs.bool("rhythm.evening_at_end", true), prefs.int("rhythm.evening_lead_min", 30))
            .due(settings.schedule, state.copy(presentNow = true), now)?.takeIf { it in listOf(Prompt.PLANNING, Prompt.PLANNING_SHORT, Prompt.MIDDAY, Prompt.EVENING) }
        when (due) {
            null -> {}
            Prompt.NO_COMPUTER -> markOnce("no_computer:$date") { checkins.save(Checkin(date, "evening", now, null, null, null, null, "No computer today", false)); events.emit("no_computer_day", now, "date" to date.toString()) }
            Prompt.EVENING_PHONE -> markOnce("evening_phone:$date") { events.emit("evening_checkin_phone", now, "date" to date.toString()) }
            else -> if (_duePrompt.value == null && now >= (snoozeUntil[due] ?: 0)) _duePrompt.value = due
        }
    }

    @Volatile private var rhythmDue: Prompt? = null

    /**
     * Check-ins on whichever device you're using: this Mac publishes the one that's due (users/{uid}/state/rhythm);
     * one done on the phone (phoneCheckins/{date}, its own document so nothing here overwrites it) is saved here as if
     * done here, and its prompt closes.
     */
    /** Today's and the previous plan day's tasks, with every regular sync (see [planSync]). */
    private fun syncPlans(c: dev.ontask.cloud.CloudClient, uid: String) {
        val today = LocalDate.now()
        planSync(today, c, uid)
        priorities.previous(today)?.first?.let { planSync(it, c, uid) }
    }

    /**
     * One day's plan with users/{uid}/plans/{date}: the newer list wins. A change made here is sent at once
     * ([Priorities.onLocalChange]); one made on the phone is taken in.
     */
    @Synchronized private fun planSync(date: LocalDate, c0: dev.ontask.cloud.CloudClient? = null, uid0: String? = null) {
        val c = c0 ?: cloud.client()?.takeIf { it.signedIn } ?: return
        val uid = uid0 ?: c.ensureUid()
        val remote = c.get("users/$uid/plans/$date")
        val remoteMs = (remote?.get("updatedAt") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L
        val (localMs, pushed) = priorities.meta(date) ?: (0L to true)
        if (remote != null && remoteMs > localMs) {
            val items = (remote["items"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { e ->
                val o = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                fun str(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content
                str("text")?.takeIf { it.isNotBlank() }?.let { dev.ontask.plan.PlanItem(str("id") ?: dev.ontask.plan.Plan.newId(), it, str("done") == "true") }
            } ?: emptyList()
            priorities.setItems(date, items, remoteMs = remoteMs)
        } else if (!pushed || (remote == null && priorities.items(date).isNotEmpty())) {
            val ms = if (localMs > 0) localMs else System.currentTimeMillis()
            c.write("users/$uid/plans", date.toString(), kotlinx.serialization.json.buildJsonObject {
                put("date", kotlinx.serialization.json.JsonPrimitive(date.toString()))
                put("items", kotlinx.serialization.json.JsonArray(priorities.items(date).map { i ->
                    kotlinx.serialization.json.buildJsonObject {
                        put("id", kotlinx.serialization.json.JsonPrimitive(i.id)); put("text", kotlinx.serialization.json.JsonPrimitive(i.text)); put("done", kotlinx.serialization.json.JsonPrimitive(i.done))
                    }
                }))
                put("updatedAt", kotlinx.serialization.json.JsonPrimitive(ms)); put("by", kotlinx.serialization.json.JsonPrimitive("mac"))
            })
            priorities.markPushed(date, localMs)
        }
    }

    private fun syncCheckins(c: dev.ontask.cloud.CloudClient, uid: String) {
        val today = LocalDate.now(); val now = nowSec()
        val fromPhone = c.get("users/$uid/phoneCheckins/$today")
        fun str(o: kotlinx.serialization.json.JsonObject?, k: String) = (o?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
        fromPhone?.let { f ->
            (f["planning"] as? kotlinx.serialization.json.JsonObject)?.let { o ->
                if (!checkins.done(today, "planning")) { str(o, "plan")?.takeIf { priorities.items(today).isEmpty() }?.let { priorities.set(today, listOf(it)) }; checkins.save(Checkin(today, "planning", now, null, null, null, null, null, false)); finishPromptIf(Prompt.PLANNING, Prompt.PLANNING_SHORT) }
            }
            (f["midday"] as? kotlinx.serialization.json.JsonObject)?.let { o ->
                if (!checkins.done(today, "midday")) { checkins.save(Checkin(today, "midday", now, null, str(o, "done"), str(o, "should"), str(o, "chips"), null, false)); str(o, "plan")?.takeIf { priorities.items(today).isEmpty() }?.let { priorities.set(today, listOf(it)) }; finishPromptIf(Prompt.MIDDAY) }
            }
            (f["evening"] as? kotlinx.serialization.json.JsonObject)?.let { o ->
                if (checkins.get(today, "evening")?.sent != true) { checkins.save(Checkin(today, "evening", now, str(o, "rating")?.toIntOrNull(), str(o, "helped"), str(o, "hurt"), str(o, "change"), str(o, "note"), true)); finishPromptIf(Prompt.EVENING) }
            }
        }
        val due = rhythmDue?.name ?: ""
        val hash = "$today:$due"
        if (prefs.get("rhythm.pushed") != hash) {
            c.write("users/$uid/state", "rhythm", kotlinx.serialization.json.buildJsonObject {
                put("date", kotlinx.serialization.json.JsonPrimitive(today.toString())); put("due", kotlinx.serialization.json.JsonPrimitive(due)); put("updatedAt", kotlinx.serialization.json.JsonPrimitive(System.currentTimeMillis()))
            })
            prefs.set("rhythm.pushed", hash)
        }
    }

    // ---- Your patterns ---------------------------------------------------------------------------------------

    /** Every merged day's timeline (both devices), by date; refreshed at most every 2 minutes. */
    @Volatile private var patternCache: Pair<Long, Map<LocalDate, List<dev.ontask.report.Patterns.Seg>>>? = null

    fun patternDays(): Map<LocalDate, List<dev.ontask.report.Patterns.Seg>> {
        patternCache?.let { (at, m) -> if (System.currentTimeMillis() - at < 120_000) return m }
        val c = cloud.client()?.takeIf { it.signedIn } ?: return patternCache?.second ?: emptyMap()
        val m = runCatching {
            val uid = c.ensureUid()
            c.listFields("users/$uid", "reports", listOf("timeline")).mapNotNull { (id, f) ->
                val d = runCatching { LocalDate.parse(id) }.getOrNull() ?: return@mapNotNull null
                val segs = (f["timeline"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { e ->
                    val o = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                    fun n(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
                    val k = (o["k"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.firstOrNull() ?: return@mapNotNull null
                    dev.ontask.report.Patterns.Seg(n("a") ?: return@mapNotNull null, n("b") ?: return@mapNotNull null, k)
                } ?: emptyList()
                d to segs
            }.toMap()
        }.getOrElse { return patternCache?.second ?: emptyMap() }
        patternCache = System.currentTimeMillis() to m
        return m
    }

    /** The day was started from Home: the morning plan's window closes. */
    fun finishPlanning() = finishPromptIf(Prompt.PLANNING, Prompt.PLANNING_SHORT)
    private fun finishPromptIf(vararg p: Prompt) { if (_duePrompt.value in p) _duePrompt.value = null }

    /** Each daily prompt can be put off twice a day ("Later", or closing its window); then it stays up. */
    private val snoozes = HashMap<Pair<Prompt, LocalDate>, Int>()
    fun snoozesLeft(p: Prompt): Int = 2 - (snoozes[p to LocalDate.now()] ?: 0)

    // ---- Midday check-in --------------------------------------------------------------------------------------

    /** Today's lunch (start, end), if you took one; the end is a guess (45 min) while it's running. */
    fun lunchSpan(date: LocalDate = LocalDate.now()): Pair<Long, Long>? = prefs.str("lunch.span", "").split('|').takeIf { it.size == 3 && it[0] == date.toString() }
        ?.let { it[1].toLong() to it[2].toLong() }

    /** The morning in numbers: until lunch, or until now. Breaks are left out of the "last hour". */
    fun morningNow(): dev.ontask.report.Morning {
        val now = nowSec()
        return dev.ontask.report.morning(reports.daily(LocalDate.now()), lunchSpan()?.first ?: now, synchronized(breaks) { breaks.intervals(now) })
    }

    /** "Morning 64% focused · Afternoon 48%": split at lunch, or at noon without one. */
    fun dayHalves(date: LocalDate): Pair<Int?, Int?> {
        val noon = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val l = lunchSpan(date)
        return dev.ontask.report.halves(reports.daily(date), l?.first ?: noon, l?.second ?: noon)
    }

    /**
     * Settings kept in Firestore and synced both ways: work hours and today's changes, bedtime, the daily-report email,
     * check-in timing; categories; rules; learned source rules; verdicts. A change from another device is applied
     * here as if made on this Mac (rules relabel past activity; work hours re-mark today).
     */
    private val settingsSync by lazy {
        val schedule = object : dev.ontask.cloud.SyncedSet {
            override val name = "schedule"
            private val js = kotlinx.serialization.json.Json
            override fun local(): Map<String, kotlinx.serialization.json.JsonElement> = buildMap {
                put("workWeek", js.encodeToJsonElement(dev.ontask.classify.WorkWeek.serializer(), settings.schedule.week))
                settings.schedule.exceptions.forEach { (d, r) -> put("exception:$d", js.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(dev.ontask.classify.TimeRange.serializer()), r)) }
                put("bedtimeMin", kotlinx.serialization.json.JsonPrimitive(if (prefs.bool("bedtime.enabled", true)) prefs.int("bedtime.min", dev.ontask.plan.Bedtime.DEFAULT_MIN) else -1))
                put("reportEmail", kotlinx.serialization.json.JsonPrimitive(prefs.bool("cloud.report_email", true)))
                put("eveningLeadMin", kotlinx.serialization.json.JsonPrimitive(prefs.int("rhythm.evening_lead_min", 30)))
                put("midday", kotlinx.serialization.json.JsonPrimitive(prefs.bool("rhythm.midday", true)))
            }
            override fun apply(changes: Map<String, kotlinx.serialization.json.JsonElement?>) {
                changes.forEach { (k, v) ->
                    when {
                        k == "workWeek" && v != null -> updateSettings(settings.copy(schedule = settings.schedule.copy(week = js.decodeFromJsonElement(dev.ontask.classify.WorkWeek.serializer(), v))))
                        k.startsWith("exception:") -> {
                            val d = LocalDate.parse(k.removePrefix("exception:"))
                            val r = v?.let { js.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(dev.ontask.classify.TimeRange.serializer()), it) }
                            settingsStore.saveException(d, r)
                            settings = settings.copy(schedule = settings.schedule.copy(exceptions = if (r == null) settings.schedule.exceptions - d else settings.schedule.exceptions + (d to r)))
                        }
                        k == "bedtimeMin" && v != null -> { val m = v.toString().toInt(); prefs.set("bedtime.enabled", m >= 0); if (m >= 0) prefs.set("bedtime.min", m) }
                        k == "reportEmail" && v != null -> prefs.set("cloud.report_email", v.toString() == "true")
                        k == "eveningLeadMin" && v != null -> prefs.set("rhythm.evening_lead_min", v.toString().toInt())
                        k == "midday" && v != null -> prefs.set("rhythm.midday", v.toString() == "true")
                    }
                }
                runCatching { remarkToday() }
            }
        }
        dev.ontask.cloud.SettingsSync(
            prefs,
            listOf(
                schedule,
                dev.ontask.cloud.TableSets.categories(db) { categories.load(); tracker.invalidate() },
                dev.ontask.cloud.TableSets.rules(db) { changed ->
                    changed.forEach { (kind, pattern, cat) -> cat?.let { Category.find(it) }?.let { ruleStore.relabelHistory(dev.ontask.classify.RuleKind.valueOf(kind), pattern, it) } }
                    reloadRules(); tracker.invalidate()
                },
                dev.ontask.cloud.TableSets.sourceRules(db),
            ),
            dev.ontask.cloud.VerdictSync(db, prefs) { item, title, cat, source, key, ts ->
                Category.find(cat)?.let { verdicts.set(item, title, it, runCatching { Source.valueOf(source) }.getOrDefault(Source.USER_LABEL), key, ts) }
            },
        ) { prefs.get("cloud.device_id") ?: "mac" }
    }

    /**
     * One break count for all devices: this Mac publishes focus since the last break and any running break or lunch
     * (users/{uid}/state/breaks); a break or lunch the phone started is taken over here.
     */
    private fun syncBreaks(c: dev.ontask.cloud.CloudClient, uid: String) {
        val me = prefs.get("cloud.device_id") ?: "mac"
        val remote = c.get("users/$uid/state/breaks")
        val by = remote?.get("by")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        val at = (remote?.get("updatedAt") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0
        if (remote != null && by != me && at > prefs.long("breaks.remote_seen", 0)) {
            prefs.set("breaks.remote_seen", at.toString())
            (remote["active"] as? kotlinx.serialization.json.JsonObject)?.let { a ->
                fun n(k: String) = (a[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0
                val kind = runCatching { dev.ontask.intervene.Breaks.Kind.valueOf((a["kind"] as kotlinx.serialization.json.JsonPrimitive).content) }.getOrNull()
                if (kind != null && n("until") > nowSec()) synchronized(breaks) { breaks.adopt(kind, n("start"), n("until"), (remote["lunchDay"] as? kotlinx.serialization.json.JsonPrimitive)?.content) }
                ladder.reset(); _intervention.value = null
            }
        }
        val payload = synchronized(breaks) {
            kotlinx.serialization.json.buildJsonObject {
                put("focusedSec", kotlinx.serialization.json.JsonPrimitive(breaks.focusedSec))
                breaks.active?.let { a -> put("active", kotlinx.serialization.json.buildJsonObject { put("kind", kotlinx.serialization.json.JsonPrimitive(a.kind.name)); put("start", kotlinx.serialization.json.JsonPrimitive(a.start)); put("until", kotlinx.serialization.json.JsonPrimitive(a.until)) }) }
                breaks.lunchDay?.let { put("lunchDay", kotlinx.serialization.json.JsonPrimitive(it)) }
                put("breaksHourSec", kotlinx.serialization.json.JsonPrimitive(breaks.breakSec(nowSec(), nowSec() - 3600)))
                put("breaksTodaySec", kotlinx.serialization.json.JsonPrimitive(breaks.breakSec(nowSec(), LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond())))
            }
        }
        // Focus changes every tick: publish when the break state changes, or the earned break would (each minute).
        val hash = (payload.filterKeys { it != "focusedSec" }.toString() + (synchronized(breaks) { breaks.focusedSec } / 60)).hashCode().toString()
        if (prefs.get("breaks.pushed") == hash) return
        c.write("users/$uid/state", "breaks", kotlinx.serialization.json.JsonObject(payload + mapOf("by" to kotlinx.serialization.json.JsonPrimitive(me), "updatedAt" to kotlinx.serialization.json.JsonPrimitive(System.currentTimeMillis()))))
        prefs.set("breaks.pushed", hash)
    }

    /** The heat map's 52 weeks and the current streak (days off don't break it). */
    fun heatYear(today: LocalDate = LocalDate.now()): Pair<Map<LocalDate, dev.ontask.report.DayStat>, Int> {
        val days = reports.days(dev.ontask.report.Heat.firstDay(today), today)
        return days to dev.ontask.report.Heat.streak(days, today, { d -> settings.schedule.rangesFor(d).isNotEmpty() })
    }

    /** "Low energy" → a 10-minute break away from the screen; drift prompts stay quiet meanwhile. */
    fun startRestBreak() { synchronized(breaks) { breaks.startBreakFor(nowSec(), 600) }; events.emit("break_start", nowSec(), "minutes" to 10); ladder.reset() }

    private fun markOnce(key: String, block: () -> Unit) { if (!prefs.bool("once.$key", false)) { block(); prefs.set("once.$key", true) } }

    /** The user dealt with (or snoozed) the daily prompt. Snoozed prompts come back on the Mac after [snoozeMin]. */
    fun finishPrompt(p: Prompt, snoozeMin: Int? = null) {
        if (snoozeMin != null && snoozesLeft(p) <= 0) return // snoozed twice: it stays until answered
        _duePrompt.value = null
        // Done with the midday or evening check-in: then "Help sort these", if anything is waiting.
        if (snoozeMin == null && (p == Prompt.MIDDAY || p == Prompt.EVENING)) scope.launch(IO) { runCatching { sortItems() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { _sortItems.value = it } }
        if (snoozeMin != null) {
            snoozeUntil[p] = nowSec() + snoozeMin * 60L
            snoozes.merge(p to LocalDate.now(), 1, Int::plus)
            // Logged only: you're at the Mac and it comes back here, so nothing goes to the phone.
            events.emit("checkin_snoozed", nowSec(), "kind" to p.name.lowercase(), "minutes" to snoozeMin)
        }
    }

    // ---- Help sort these ------------------------------------------------------------------------------------

    /**
     * One row of "Help sort these": a site or app with no category, or a page or video still Unsure, with its time
     * (today and yesterday, so what you skipped last evening is still there) and its screenshot when this Mac has one.
     */
    data class SortItem(val name: String, val ref: dev.ontask.report.ItemRef, val seconds: Long, val phone: Boolean, val category: Category, val shot: Path?)

    private val _sortItems = MutableStateFlow<List<SortItem>?>(null)
    /** Set after the midday or evening check-in when something is waiting: the "Help sort these" window. */
    val sortWindow: StateFlow<List<SortItem>?> = _sortItems
    fun sortClosed() { _sortItems.value = null }

    /** Unclassified sites and apps and Unsure pages (Mac and phone), 30 s or more, the 10 with the most time. */
    fun sortItems(now: Long = nowSec()): List<SortItem> {
        tracker.flush()
        val today = LocalDate.now()
        data class Acc(var name: String, val ref: dev.ontask.report.ItemRef, var sec: Long, var phone: Boolean, val cat: Category)
        val acc = LinkedHashMap<String, Acc>()
        for (date in listOf(today.minusDays(1), today)) {
            val r = dev.ontask.report.withDevices(reports.daily(date), if (cloud.signedIn) runCatching { cloud.otherDevices(date) }.getOrDefault(emptyList()) else emptyList(), ::phoneRule)
            for (run in r.timeline) {
                if (run.level == Level.AWAY) continue
                val cat = run.category ?: Category.UNKNOWN
                for ((name, sec) in run.activity) {
                    val ref = run.refs[name] ?: dev.ontask.report.ItemRef(name)
                    val unsure = cat.variable && ref.itemKey != null && verdicts.get(ref.itemKey) == null
                    if (cat != Category.UNKNOWN && !unsure) continue
                    val key = ref.itemKey?.let { itemShotKey(it) } ?: siteShotKey(ref.subject)
                    val a = acc.getOrPut(key) { Acc(name, ref, 0, run.phone, cat) }
                    a.sec += sec; if (!run.phone) a.phone = false
                }
            }
        }
        return acc.entries.filter { it.value.sec >= 30 }.sortedByDescending { it.value.sec }.take(10).map { (key, a) ->
            SortItem(a.name, a.ref, a.sec, a.phone, a.cat, shotFile(key).takeIf { java.nio.file.Files.exists(it) })
        }
    }

    /**
     * Screenshots for "Help sort these": one of the front window per unsorted site, app, page or video, taken when it's
     * been Unclassified or Unsure for 15 seconds. They stay on this Mac (never uploaded) until it's sorted, 7 days at most.
     */
    private val shotsDir: Path = dir.resolve("shots")
    private fun siteShotKey(name: String) = "site:" + if ('.' in name && ' ' !in name) dev.ontask.classify.siteDomain(name) else name
    private fun itemShotKey(item: String) = "item:$item"
    private fun shotFile(key: String): Path = shotsDir.resolve(java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".jpg")
    private val shooting = HashSet<String>()

    private fun takeShot(key: String) {
        val f = shotFile(key)
        if (java.nio.file.Files.exists(f) || !synchronized(shooting) { shooting.add(key) }) return
        scope.launch(IO) {
            try {
                val b64 = helper.request("window_shot", 10000, mapOf("maxDim" to 1000))?.get("jpeg")?.jsonPrimitive?.contentOrNull ?: return@launch
                java.nio.file.Files.createDirectories(shotsDir)
                java.nio.file.Files.write(f, java.util.Base64.getDecoder().decode(b64))
            } catch (_: Exception) {} finally { synchronized(shooting) { shooting.remove(key) } }
        }
    }

    private fun deleteShot(key: String) { runCatching { java.nio.file.Files.deleteIfExists(shotFile(key)) } }

    /** Screenshots older than 7 days go, sorted or not. */
    private fun pruneShots(now: Long) = runCatching {
        java.nio.file.Files.list(shotsDir).use { s -> s.filter { java.nio.file.Files.getLastModifiedTime(it).toMillis() / 1000 < now - 7 * 86400 }.forEach { java.nio.file.Files.deleteIfExists(it) } }
    }

    // ---- intervention actions ----------------------------------------------------------------------------

    fun interventionWork() {
        val s = tracker.live.value.sample; val c = tracker.live.value.classification
        val seg = tracker.currentSegment()
        // On a Varies site (YouTube…) it's this page or video that's work, not the whole site.
        if (seg != null && seg.category.variable) answerVariable(dev.ontask.classify.itemKey(seg.app, seg.title, seg.url), seg.title, Category.CORE_WORK)
        // OnTask's own window in front (the prompt you just clicked) is never what gets filed as work.
        else if (s != null && c != null && s.bundleId != "dev.ontask.app" && s.app != "OnTask") {
            val domain = dev.ontask.classify.domainOf(s.url)
            val (kind, pattern) = if (domain != null) dev.ontask.classify.RuleKind.DOMAIN to domain else dev.ontask.classify.RuleKind.APP to (s.app ?: "")
            if (pattern.isNotBlank()) { ruleStore.label(kind, pattern, Category.CORE_WORK, c.category, nowSec()); reloadRules() }
        }
        ladder.workConfirmed(); _intervention.value = null; closedIv = null
    }
    fun interventionBack() { ladder.backToWork(nowSec()); _intervention.value = null; closedIv = null }

    /** Fills in what the prompts say about breaks: earned, focused since the last one, Lunch, totals. */
    private fun decorate(iv: Intervention, now: Long): Intervention = synchronized(breaks) {
        val t = java.time.Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault())
        iv.copy(
            partnerAllowed = blocking.strictNow(now), site = lastWastedSite,
            breakSec = if (iv.step == Step.PROMPT) breaks.earnedSec() else 0, focusedSec = breaks.focusedSec, toEarnSec = breaks.toEarnSec(),
            stillLunch = breaks.lunchJustEnded(now),
            lunch = breaks.lunchJustEnded(now) || breaks.lunchOffered(t.toLocalDate().toString(), t.hour * 60 + t.minute),
            breaksHourSec = breaks.breakSec(now, now - 3600), breaksTodaySec = breaks.breakSec(now, t.toLocalDate().atStartOfDay(t.zone).toEpochSecond()),
        )
    }

    /**
     * "Back to work" from any prompt or break card: ends a running break or lunch and starts the ladder's check (5
     * minutes to switch, a reminder every 30 seconds while still on time-wasting, then a 10-minute watch).
     */
    fun backToWork() {
        synchronized(breaks) { breaks.end(nowSec()) }
        _breakCard.value = null; closedCard = null
        interventionBack()
    }

    /** "Yes, 5-min break": the earned length, with no drift prompts until it's over. */
    fun interventionBreak() { synchronized(breaks) { breaks.startBreak(nowSec()) }; events.emit("break_start", nowSec()); ladder.reset(); _intervention.value = null; closedIv = null }

    /** Lunch: up to 45 minutes, once a day between 11:00 and 2:00. */
    fun interventionLunch() {
        val now = nowSec()
        // Lunch that just ran out goes on for 15 more minutes; otherwise lunch starts.
        val more = synchronized(breaks) { breaks.lunchJustEnded(now).also { if (it) breaks.moreLunch(now) else breaks.startLunch(now, LocalDate.now().toString()) } }
        if (more) { events.emit("lunch_more", now); ladder.reset(); _intervention.value = null; closedIv = null; _breakCard.value = null; return }
        prefs.set("lunch.span", "${LocalDate.now()}|$now|${now + 45 * 60}")
        events.emit("lunch_start", now); ladder.reset(); _intervention.value = null; closedIv = null
    }

    /** The prompt's own close button: ignored. It doesn't come back; the next step comes after a minute more of drifting. */
    fun interventionClosed() { ladder.dismissed(nowSec()); _intervention.value = null; closedIv = null }
    private var closedIv: Pair<Intervention, Long>? = null
    private var wasLunch = false

    /** "That's 5 minutes. Back to work?", "Is lunch over?" and "Lunch is over". */
    data class BreakCard(val due: dev.ontask.intervene.Breaks.Due, val minutes: Long, val breaksHourSec: Long, val breaksTodaySec: Long, val canExtend: Boolean)
    private val _breakCard = MutableStateFlow<BreakCard?>(null)
    val breakCard: StateFlow<BreakCard?> = _breakCard
    private var closedCard: Pair<BreakCard, Long>? = null

    private fun breakCard(due: dev.ontask.intervene.Breaks.Due, now: Long): BreakCard = synchronized(breaks) {
        val last = breaks.lastTaken()
        BreakCard(
            due, if (due == dev.ontask.intervene.Breaks.Due.BREAK_OVER) ((last?.let { it.second - it.first } ?: 0) + 30) / 60 else (now - (breaks.active?.start ?: now)) / 60,
            breaks.breakSec(now, now - 3600), breaks.breakSec(now, LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()),
            canExtend = due == dev.ontask.intervene.Breaks.Due.LUNCH_CHECK || due == dev.ontask.intervene.Breaks.Due.LUNCH_OVER || due == dev.ontask.intervene.Breaks.Due.BREAK_OVER && breaks.canExtend(now),
        )
    }

    /** "5 more minutes" (once per break) or "15 more minutes" of lunch. */
    fun breakMore() { synchronized(breaks) { val now = nowSec(); if (breaks.lunchJustEnded(now)) breaks.moreLunch(now) else breaks.extend(now) }; ladder.reset(); _breakCard.value = null; closedCard = null }
    fun breakCardDone() { if (_breakCard.value?.due == dev.ontask.intervene.Breaks.Due.LUNCH_CHECK) synchronized(breaks) { breaks.end(nowSec()) }; ladder.breakOver(nowSec()); _breakCard.value = null; closedCard = null }
    fun breakCardClosed() { _breakCard.value?.let { closedCard = it to nowSec() + 30 }; _breakCard.value = null }

    /** The last site you were drifting on, named by the prompts' block button even after you've switched away. */
    @Volatile private var lastWastedSite: String? = null

    /** The site you're drifting on, for the prompts' "Block YouTube for 15 minutes" (whole site, e.g. youtube.com). */
    /** Whether the site in front is one you unblocked and that unblock is still on. */
    private fun siteUnblocked(now: Long): Boolean {
        val site = driftSite() ?: return false
        return runCatching { unblocks.active(now).any { dev.ontask.classify.siteDomain(it.domain) == site } }.getOrDefault(false)
    }

    /** Unblocking a site settles the drift: any open "Are you on task?" closes and the ladder starts over. */
    private fun unblockSettlesDrift() { ladder.reset(); _intervention.value = null }

    fun driftSite(): String? = dev.ontask.classify.domainOf(tracker.live.value.sample?.url)?.let { dev.ontask.classify.siteDomain(it) }

    /** "Block <site> for 15 minutes": blocks it now and counts as "Back to work". Your partner isn't told. */
    fun interventionBlock(domain: String, minutes: Int = 15) {
        val now = nowSec()
        blocking.blockFor(domain, minutes, now)
        events.emit("block_for_a_while", now, "domain" to domain, "minutes" to minutes)
        scope.launch(IO) { blocking.tick(nowSec()) }
        interventionBack()
    }
    fun interventionStruggling() { _intervention.value = ladder.struggling()?.let { decorate(it, nowSec()) } }

    /** Today's first moment at the computer (refreshed every 30 s by the rhythm check). */
    @Volatile private var firstPresence: Pair<LocalDate, Long?>? = null

    /** The day whose morning plan is done (refreshed every 30 s by the rhythm check). */
    @Volatile private var dayStarted: LocalDate? = null

    /**
     * On a work day, once you've started your day (the morning plan is done) and until work hours start, drifting gets
     * the same prompts as during work hours (but no partner messages, and unblocking stays relaxed). Before you start,
     * the morning is yours.
     */
    private fun beforeWorkStarted(now: Long): Boolean {
        val zone = ZoneId.systemDefault()
        val t = java.time.Instant.ofEpochSecond(now).atZone(zone)
        val (date, first) = firstPresence ?: return false
        if (date != t.toLocalDate() || first == null || first > now || dayStarted != date) return false
        val start = settings.schedule.rangesFor(date).minOfOrNull { it.startMin } ?: return false
        return t.hour * 60 + t.minute < start
    }

    // ---- Bedtime -----------------------------------------------------------------------------------------------

    /** A bedtime reminder on screen: the [level]th tonight, [minutesPast] bedtime; from the third on it can't be closed at once. */
    data class BedtimeNudge(val level: Int, val minutesPast: Int, val lockSec: Int, val bedtime: String)
    private val _bedtime = MutableStateFlow<BedtimeNudge?>(null)
    val bedtimeNudge: StateFlow<BedtimeNudge?> = _bedtime
    private var lastBedtimeCheck = 0L

    val bedtimeEnabled get() = prefs.bool("bedtime.enabled", true)
    val bedtimeMin get() = prefs.int("bedtime.min", dev.ontask.plan.Bedtime.DEFAULT_MIN)

    private fun bedState(): dev.ontask.plan.Bedtime.NightState? = prefs.get("bedtime.state")?.split("|")?.takeIf { it.size == 4 }?.let {
        runCatching { dev.ontask.plan.Bedtime.NightState(LocalDate.parse(it[0]), it[1].toInt(), it[2].toLong(), it[3].toLong()) }.getOrNull()
    }
    private fun saveBedState(s: dev.ontask.plan.Bedtime.NightState) = prefs.set("bedtime.state", "${s.night}|${s.count}|${s.lastTs}|${s.snoozeUntil}")

    /** At bedtime, and every 15 minutes after while you're still at the computer and not working. */
    private var bedAwaySince = 0L

    private fun bedtimeCheck(now: Long, live: dev.ontask.track.Live) {
        // A reminder nobody answered doesn't wait until morning: it closes once you've been away 10 minutes (you went
        // to bed) or when the night ends at 5 AM.
        if (_bedtime.value != null) {
            bedAwaySince = if (live.away) bedAwaySince.takeIf { it > 0 } ?: now else 0L
            if (!bedtimeEnabled || dev.ontask.plan.Bedtime(bedtimeMin).nightOf(now) == null || (bedAwaySince > 0 && now - bedAwaySince >= 600)) { _bedtime.value = null; bedAwaySince = 0L }
            return
        }
        if (!bedtimeEnabled) return
        val b = dev.ontask.plan.Bedtime(bedtimeMin)
        val st = bedState()
        val n = b.due(now, active = !live.away, state = st) ?: return
        val prev = st?.takeIf { it.night == n.night } ?: dev.ontask.plan.Bedtime.NightState(n.night)
        saveBedState(prev.copy(count = n.level, lastTs = now))
        events.emit("bedtime_nudge", now, "level" to n.level, "minutes_past" to n.minutesPast)
        val label = java.time.LocalTime.of(bedtimeMin / 60, bedtimeMin % 60).format(java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT))
        _bedtime.value = BedtimeNudge(n.level, n.minutesPast, n.lockSec, label)
    }

    /** "Going to bed": closes the reminder. If you keep going anyway, the next one still comes. */
    fun bedtimeGoingToBed() {
        _bedtime.value = null
    }

    /** "10 more minutes" / "I'm working": no reminders until then. */
    fun bedtimeSnooze(minutes: Int) {
        val now = nowSec()
        bedState()?.let { saveBedState(it.copy(snoozeUntil = now + minutes * 60L)) }
        _bedtime.value = null
    }

    /**
     * Sends the partner message through the daily rate limit; extras are queued into the next check-in. [auto]: OnTask
     * sent it by itself (step 3 ignored); otherwise it's yours from step 3, and nothing more goes for this drift.
     */
    fun sendPartnerAlert(text: String, auto: dev.ontask.intervene.AutoReason? = null, site: String? = null): Boolean {
        if (auto == null) ladder.partnerAnswered()
        val day = java.time.LocalDate.now().toString()
        val ok = alerts.offer(day, text)
        if (ok) events.emit("binge_alert", nowSec(), "message" to text, "auto" to auto?.name?.lowercase(), "site" to site)
        else prefs.set("alerts.queued", (prefs.str("alerts.queued", "") + "\n" + text).trim())
        return ok
    }

    private var hasPartner = false
    private var lastPartnerCheck = 0L

    /** What the countdown says will go to your partner, word for word. */
    fun autoText(iv: Intervention): String {
        val first = prefs.get("cloud.account_name")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.ifBlank { null } ?: "Your friend"
        return dev.ontask.intervene.autoMessage(iv.countdown ?: iv.send ?: dev.ontask.intervene.AutoReason.IGNORED, first, iv.site ?: "time-wasting sites", maxOf(1, iv.driftSec / 60))
    }

    private fun autoSend(iv: Intervention, now: Long) {
        val d = decorate(iv, now)
        sendPartnerAlert(autoText(d), auto = iv.send, site = d.site)
    }

    /** The countdown's X or "I'm back to work": only the window goes; what you do next decides (see [Ladder]). */
    fun countdownClosed() { if (_intervention.value?.countdown != null) _intervention.value = null }

    /** A site, app, page or video from this drift, for "I'm actually on task" to file as work ([item]: its key). */
    data class DriftItem(val name: String, val seconds: Long, val domain: String?, val app: String?, val item: String?, val title: String?, val category: Category)

    /** What you were on in the drift that brought the countdown (time-wasting, the last hour at most), longest first. */
    fun driftItems(iv: Intervention, now: Long = nowSec()): List<DriftItem> = runCatching {
        db.use { c ->
            c.prepareStatement(
                "SELECT app, domain, item, max(title), category, sum(seconds) s, max(url) FROM ticks WHERE end_ts >= ? AND level = 'WASTED' " +
                    "GROUP BY CASE WHEN domain IS NULL THEN app ELSE domain END, item ORDER BY s DESC LIMIT 8",
            ).use { ps ->
                ps.setLong(1, now - minOf(3600L, iv.driftSec + 900))
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val app = rs.getString(1); val domain = rs.getString(2); val label = rs.getString(3); val title = rs.getString(4)
                            val cat = Category.find(rs.getString(5)) ?: Category.UNKNOWN
                            // A page or video on a Varies site ("YouTube: feed") is decided by its key.
                            val key = if (label != null && cat.variable) dev.ontask.classify.itemKey(app, title, rs.getString(7)) else null
                            add(DriftItem(label ?: domain ?: app ?: "?", rs.getLong(6), domain, app, key, title, cat))
                        }
                    }
                }
            }
        }
    }.getOrDefault(emptyList())

    /**
     * "I'm actually on task" on the countdown: nothing is sent, and what you picked is filed as work (a page or video
     * by itself when [wholeSite] is false), like "It's actually work".
     */
    fun countdownOnTask(d: DriftItem, wholeSite: Boolean) {
        if (d.item != null && !wholeSite) answerVariable(d.item, d.title, Category.CORE_WORK)
        else (d.domain ?: d.app)?.let { reclassify(it, Category.CORE_WORK, d.category) }
        ladder.workConfirmed(); _intervention.value = null; closedIv = null
    }

    fun reloadRules() { val r = ruleStore.userRules(); userRules = r; classifier = Classifier(r) }
    @Volatile private var userRules: List<dev.ontask.classify.Rule> = runCatching { ruleStore.userRules() }.getOrDefault(emptyList())

    /**
     * The category your rules give a phone app or site (its package first, then its name, or its site), so a change made
     * here shows on the phone's stretches at once. Null: no rule of yours covers it.
     */
    fun phoneRule(ref: dev.ontask.report.ItemRef): Category? {
        if (ref.itemKey != null) return null
        val rules = userRules
        fun find(kind: dev.ontask.classify.RuleKind, p: String?) = p?.let { x -> rules.firstOrNull { it.kind == kind && it.pattern.equals(x, true) } }
        val site = if ('.' in ref.subject && ' ' !in ref.subject) dev.ontask.classify.siteDomain(ref.subject) else null
        return (find(dev.ontask.classify.RuleKind.APP, ref.pkg) ?: find(dev.ontask.classify.RuleKind.APP, ref.subject) ?: find(dev.ontask.classify.RuleKind.DOMAIN, site))?.category
    }

    /**
     * A phone app filed from the Mac: the rule is saved under its package ([pkg]), which is how the phone knows it, and
     * an older rule for it by name ([label]) goes, so the two can't disagree. The phone re-sorts its days when the rule
     * reaches it.
     */
    fun reclassifyPhoneApp(pkg: String, label: String, to: Category, from: Category) {
        val now = nowSec()
        ruleStore.label(dev.ontask.classify.RuleKind.APP, pkg, to, from, now)
        ruleStore.userRules().filter { it.kind == dev.ontask.classify.RuleKind.APP && it.pattern.equals(label, true) && !it.pattern.equals(pkg, true) }.forEach { ruleStore.delete(it.id) }
        ai.accuracy.answered(pkg, to, now)
        reloadRules(); tracker.invalidate()
    }

    /**
     * Files [name] (an app, or a website if it has a dot and no spaces) under [to]: saves a rule for the future and
     * relabels its past activity. Used by the dropdowns here and by corrections sent from the phone.
     */
    fun reclassify(name: String, to: Category, from: Category = Category.UNKNOWN) {
        if (!to.variable) deleteShot(siteShotKey(name))
        // "Google Chrome – Gmail" (a browser window with no address) is a rule for that app's windows with that title;
        // a site is one with a dot or one seen as an address ("newtab"); anything else is an app.
        val window = dev.ontask.classify.browserWindowPattern(name)
        val kind = when {
            window != null -> dev.ontask.classify.RuleKind.TITLE
            '.' in name && ' ' !in name || seenAsSite(name) -> dev.ontask.classify.RuleKind.DOMAIN
            else -> dev.ontask.classify.RuleKind.APP
        }
        // A site rule covers the whole site: moving "en.m.wikipedia.org" means all of wikipedia.org.
        val pattern = window ?: if (kind == dev.ontask.classify.RuleKind.DOMAIN) dev.ontask.classify.siteDomain(name) else name
        ruleStore.label(kind, pattern, to, from, nowSec())
        ai.accuracy.answered(pattern, to, nowSec())
        ruleStore.relabelHistory(kind, pattern, to)
        reloadRules(); tracker.invalidate()
    }

    private fun seenAsSite(name: String): Boolean = ' ' !in name && runCatching {
        db.use { c -> c.prepareStatement("SELECT 1 FROM ticks WHERE domain=? LIMIT 1").use { ps -> ps.setString(1, name); ps.executeQuery().use { it.next() } } }
    }.getOrDefault(false)

    /** Deletes a category and re-sorts what was in it with the remaining rules (anything unmatched → Unclassified). */
    /**
     * Once after upgrading to the four default categories: old default names you kept are renamed, and anything still
     * filed under a retired built-in (Learning, Communication, Social, News, Shopping) is sorted again like a delete.
     */
    /**
     * Once (2026-11-03): search results are judged search by search now, so a rule you gave a search engine's own site
     * (Brave Search was Entertainment) becomes Varies, and its past time is relabeled.
     */
    private fun migrateSearchRules() {
        if (prefs.bool("search.varies", false)) return
        val engines = setOf("search.brave.com", "brave.com", "bing.com", "duckduckgo.com", "search.yahoo.com")
        ruleStore.userRules().filter { it.kind == dev.ontask.classify.RuleKind.DOMAIN && it.pattern in engines && !it.category.variable }
            .forEach { reclassify(it.pattern, Category.VARIABLE, it.category) }
        prefs.set("search.varies", true)
    }

    private fun migrateCategories() {
        if (prefs.bool("categories.v2", false)) return
        categories.renameOldDefaults()
        categories.retiredInUse().forEach { deleteCategory(Category(it, it.lowercase().replaceFirstChar { c -> c.uppercase() }, Level.MIXED)) }
        prefs.set("categories.v2", true)
    }

    /** Once: site rules saved for a language or mobile address ("en.m.wikipedia.org") are widened to the whole site. */
    private fun migrateSiteRules() {
        if (prefs.bool("rules.site_wide", false)) return
        ruleStore.userRules().filter { it.kind == dev.ontask.classify.RuleKind.DOMAIN && dev.ontask.classify.siteDomain(it.pattern) != it.pattern }.forEach { r ->
            ruleStore.delete(r.id)
            if (r.category != Category.UNKNOWN) reclassify(r.pattern, r.category)
        }
        prefs.set("rules.site_wide", true)
    }

    fun deleteCategory(c: Category) {
        categories.delete(c) { app, bundle, title, url ->
            val cls = Classifier(ruleStore.userRules().filter { it.category != c })
            cls.classify(Sample(app = app, bundleId = bundle, title = title, url = url)).category
        }
        reloadRules(); tracker.invalidate()
    }

    fun updateSettings(s: Settings) { settingsStore.save(s); settings = s }

    fun shutdown() {
        runCatching { tracker.flush() }
        helper.close()
    }

    companion object {
        const val FLUSH_EVERY_SEC = 30
        fun nowSec() = System.currentTimeMillis() / 1000

        fun dataDir(): Path = System.getProperty("ontask.data")?.let { Path.of(it) }
            ?: Path.of(System.getProperty("user.home"), "Library", "Application Support", "OnTask")

        fun helperBinary(): File {
            System.getProperty("ontask.helper")?.let { return File(it) }
            System.getProperty("compose.application.resources.dir")?.let { File(it, "helper/ontask-helper").takeIf { f -> f.exists() }?.let { f -> return f } }
            return File("../helper/.build/release/ontask-helper")
        }
    }
}

/** Shown in a tab that was on a blocked site. */
private const val BLOCKED_HTML = """<!doctype html><meta charset="utf-8"><title>Blocked · OnTask</title>
<style>body{font:17px -apple-system,system-ui,sans-serif;background:#f6f8f6;color:#191c1a;display:grid;place-items:center;height:100vh;margin:0}
main{max-width:460px;text-align:center}h1{font-size:26px;margin:0 0 8px}p{color:#404943}
@media (prefers-color-scheme:dark){body{background:#121513;color:#e1e3df}p{color:#bfc9c1}}</style>
<main><h1 id="h">This site is blocked</h1><p>Time's up. Back to what you planned?<br>To use it again, unblock it from OnTask in the menu bar.</p></main>
<script>var s=new URLSearchParams(location.search).get("site");if(s)document.getElementById("h").textContent=s+" is blocked";</script>"""
