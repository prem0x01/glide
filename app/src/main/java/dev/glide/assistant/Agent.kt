package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Things the agent can report while it works. */
interface AgentUi {
    fun status(text: String)
    fun pointAt(x: Int, y: Int)
    fun acting(isActing: Boolean)
}

/**
 * The see → think → act loop. Each step: read the screen as a short numbered list,
 * ask Gemma for ONE short command, do it, wait for the screen to settle, repeat.
 */
class Agent(
    private val service: AccessibilityService,
    private val reader: ScreenReader,
    private val apps: AppIndex,
    private val shortcuts: Shortcuts,
    private val ui: AgentUi,
    private val llmContext: kotlin.coroutines.CoroutineContext,
    private val lastEventAt: () -> Long,
) {
    private var lastTask: String? = null
    private var lastResult: String? = null

    /** Runs a request to the end and returns what to say to the user. */
    suspend fun run(task: String): String {
        val tStart = System.currentTimeMillis()
        shortcuts.tryDirect(task)?.let { Log.i(TAG, "direct shortcut in ${System.currentTimeMillis() - tStart} ms"); return finish(task, it) }
        fastPath(task)?.let { remember(task, it); return it }

        val history = ArrayList<String>()
        autoOpen(task)?.let { history.add(it) }
        var lastAction = ""
        var repeats = 0
        val tried = HashSet<String>() // "screen fingerprint|command" pairs already done
        var warning: String? = null
        var step = 0
        while (step < MAX_STEPS) {
            step++
            coroutineContext.ensureActive()
            val t0 = System.currentTimeMillis()
            val screen = reader.read()
            val tRead = System.currentTimeMillis() - t0
            val fingerprint = screen.lineSequence().drop(1).joinToString("\n").hashCode().toString()
            val prompt = buildPrompt(task, history, screen, warning)
            ui.status(if (step == 1) "Thinking…" else "Step $step…")
            Log.d(TAG, "screen:\n$screen")
            val t1 = System.currentTimeMillis()
            val raw = withContext(llmContext) { Llm.ask(prompt) }
            val tLlm = System.currentTimeMillis() - t1
            coroutineContext.ensureActive()
            val line = firstCommandLine(raw)

            if (line == lastAction) repeats++ else { repeats = 0; lastAction = line }
            if (repeats >= 2) return finish(task, "I'm stuck repeating \"$line\". Can you help me with the next step?")

            // Going round in circles: same command on a screen we've already acted on.
            val isAction = spokenPart(line) == line
            if (isAction && !tried.add("$fingerprint|$line")) {
                if (warning != null) return finish(task, "I'm going in circles. Is what's on screen what you wanted?")
                warning = "You already did \"$line\" on this exact screen and it led nowhere. " +
                    "If the screen already shows what the user asked for, reply done. Otherwise pick a different command."
                continue
            }
            warning = null

            // Instant shortcuts finish the request in one go.
            val verb = line.substringBefore(' ').lowercase()
            if (verb in SHORTCUT_VERBS) {
                val done = shortcuts.run(verb, unquote(line.substringAfter(' ', "")))
                Log.i(TAG, "step $step → $line [read ${tRead} ms, llm ${tLlm} ms] shortcut=${done != null}")
                if (done != null) return finish(task, done)
                history.add("$line (not available here, use the screen instead)")
                continue
            }

            val t2 = System.currentTimeMillis()
            val result = execute(line)
            val tAct = System.currentTimeMillis() - t2
            if (result == null) {
                Log.i(TAG, "step $step → $line [read ${tRead} ms, llm ${tLlm} ms] total ${System.currentTimeMillis() - tStart} ms")
                return finish(task, spokenPart(line))
            }
            history.add("$line ($result)")
            if (history.size > 6) history.removeAt(0)
            val t3 = System.currentTimeMillis()
            waitForSettle()
            Log.i(TAG, "step $step → $line [read ${tRead} ms, llm ${tLlm} ms, act ${tAct} ms, settle ${System.currentTimeMillis() - t3} ms]")
        }
        return finish(task, "That took too many steps, so I stopped.")
    }

    fun buildPrompt(task: String, history: List<String>, screen: String, warning: String? = null) = buildString {
        if (lastTask != null) append("Previous request: ").append(lastTask).append(" → ").append(lastResult).append('\n')
        append("Request: ").append(task).append('\n')
        append("Done so far: ").append(if (history.isEmpty()) "nothing" else history.joinToString("; ")).append('\n')
        append("Screen:\n").append(screen)
        warning?.let { append(it).append('\n') }
        append("Next command:")
    }

    /** Debug: a real prompt for the current screen. */
    fun debugPrompt(task: String) = buildPrompt(task, emptyList(), reader.read())

    private fun finish(task: String, reply: String): String { remember(task, reply); return reply }
    private fun remember(task: String, reply: String) { lastTask = task; lastResult = reply.take(120) }

    /** A request that names an app ("search YouTube for…") starts in that app, no model call needed. */
    private suspend fun autoOpen(task: String): String? {
        if (Regex("\\byoutube\\b", RegexOption.IGNORE_CASE).containsMatchIn(task)) return null // the youtube shortcut is faster
        val app = apps.mentionedIn(task) ?: return null
        if (foregroundPkg() == app.pkg) return null
        ui.status("Opening ${app.label}…")
        launchAndWait(app)
        return "open ${app.label} (opened)"
    }

    private fun foregroundPkg() = service.rootInActiveWindow?.packageName?.toString()

    private suspend fun launchAndWait(app: AppIndex.App) {
        apps.launch(app)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 4000 && foregroundPkg() != app.pkg) delay(80)
        waitForSettle()
    }

    /** "open X" with nothing else doesn't need the model at all. */
    private fun fastPath(task: String): String? {
        val m = OPEN_RE.matchEntire(task.trim().trimEnd('.', '!')) ?: return null
        val name = m.groupValues[2]
        if (Regex("\\b(and|then|to|send|search|call)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) return null
        val app = apps.find(name) ?: return null
        apps.launch(app)
        return "Opening ${app.label}."
    }

    /** Returns a short result for the history, or null when the model is done talking. */
    private suspend fun execute(line: String): String? {
        val parts = line.split(Regex("\\s+"), limit = 2)
        val verb = parts[0].lowercase()
        val arg = parts.getOrElse(1) { "" }.trim()
        if (spokenPart(line) != line) return null // say/done: nothing to do on screen
        ui.acting(true)
        try {
            return when (verb) {
                "say", "done", "answer", "reply" -> null
                "tap", "click", "press" -> {
                    val item = item(arg) ?: return "no element $arg"
                    tap(item); "ok"
                }
                "type", "write", "enter_text" -> {
                    val m = Regex("^(\\d+)\\s+(.+)$").find(arg)
                    val (target, text) = if (m != null) item(m.groupValues[1]) to m.groupValues[2] else null to arg
                    if (unquote(text).equals("enter", true)) pressEnter() else typeText(target, unquote(text))
                }
                "enter", "submit" -> pressEnter()
                "search", "find" -> searchFor(unquote(arg))
                "scroll" -> scroll(arg.lowercase().startsWith("up"))
                "back" -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); "ok" }
                "home" -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); "ok" }
                "notifications" -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS); "ok" }
                "open", "launch" -> {
                    val app = apps.find(unquote(arg)) ?: return "no app called $arg"
                    launchAndWait(app); "opened ${app.label}"
                }
                "wait" -> { delay(1500); "waited" }
                else -> null // Not a command: treat the whole reply as speech.
            }
        } finally {
            ui.acting(false)
        }
    }

    private fun item(arg: String): UiItem? {
        val n = Regex("\\d+").find(arg)?.value?.toIntOrNull() ?: return null
        return reader.items.firstOrNull { it.id == n }
    }

    private suspend fun tap(item: UiItem) {
        val cx = item.bounds.centerX(); val cy = item.bounds.centerY()
        ui.pointAt(cx, cy)
        delay(120)
        var n: AccessibilityNodeInfo? = item.node
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            n = n.parent
        }
        gesture(cx.toFloat(), cy.toFloat(), cx.toFloat(), cy.toFloat(), 60)
    }

    private suspend fun typeText(target: UiItem?, text: String): String {
        val node = target?.node?.takeIf { it.isEditable }
            ?: service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: reader.items.firstOrNull { it.kind == "input" }?.node
            ?: return "no text box"
        if (target != null) ui.pointAt(target.bounds.centerX(), target.bounds.centerY())
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "typed" else "typing failed"
    }

    /** Find the search box (tapping a search icon first if needed), type, and submit. */
    private suspend fun searchFor(text: String): String {
        if (text.isBlank()) return "nothing to search"
        var input = reader.items.firstOrNull { it.kind == "input" }
        if (input == null) {
            val icon = reader.items.firstOrNull { it.kind == "button" && it.label.contains("search", true) }
                ?: return "no search box or search button"
            tap(icon)
            waitForSettle()
            reader.read()
            input = reader.items.firstOrNull { it.kind == "input" } ?: return "search box didn't open"
        }
        val typed = typeText(input, text)
        if (typed != "typed") return typed
        delay(150)
        return if (pressEnter() == "ok") "searched" else "typed, press enter or tap a suggestion"
    }

    private fun pressEnter(): String {
        val node = service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "no focused box"
        return if (node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) "ok" else "enter failed"
    }

    private suspend fun scroll(up: Boolean): String {
        val list = reader.items.filter { it.kind == "list" }.maxByOrNull { it.bounds.height() }
        val action = if (up) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        if (list != null && list.node.performAction(action)) return "ok"
        val dm = service.resources.displayMetrics
        val x = dm.widthPixels / 2f
        val (y1, y2) = if (up) dm.heightPixels * 0.3f to dm.heightPixels * 0.7f else dm.heightPixels * 0.7f to dm.heightPixels * 0.3f
        gesture(x, y1, x, y2, 250)
        return "ok"
    }

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        service.dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms)).build(), null, null
        )
    }

    /**
     * Wait until the screen stops changing. If nothing changes at all within 350 ms the action
     * had no visible effect, so move on. Otherwise wait for 200 ms of quiet, capped at 1.2 s
     * (video and animated screens never go quiet).
     */
    private suspend fun waitForSettle() {
        val start = System.currentTimeMillis()
        val before = lastEventAt()
        while (lastEventAt() == before) {
            if (System.currentTimeMillis() - start > 350) return
            delay(25)
        }
        while (System.currentTimeMillis() - start < 1200) {
            if (System.currentTimeMillis() - lastEventAt() > 200) return
            delay(25)
        }
    }

    companion object {
        private const val TAG = "GlideAgent"
        private val SHORTCUT_VERBS = setOf(
            "youtube", "web", "google", "torch", "flashlight", "navigate", "maps", "timer", "alarm",
            "dial", "call", "url", "wifi", "bluetooth", "volume", "camera",
        )
        const val MAX_STEPS = 15
        private val OPEN_RE = Regex("^(open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)

        val SYSTEM = """
            You are Glide, a fast voice assistant that operates an Android phone for the user.
            Each turn you get the request, what you already did, and the current screen as numbered elements.
            Reply with exactly ONE command on one line and nothing else.
            Answer: say MESSAGE (answer or question to the user) · done MESSAGE (request finished)
            Instant shortcuts, prefer them: youtube QUERY · web QUERY · navigate PLACE · timer DURATION ·
            alarm TIME · torch on|off · dial NUMBER · url ADDRESS · wifi · bluetooth · volume · camera
            Apps: open APP (never search for an app on the home screen)
            Screen: tap N · type N TEXT · search TEXT (inside the current app) · enter · scroll down|up · back · home · wait
            Rules: one command only. Never repeat a command that didn't change the screen.
            When the screen shows what was asked for, reply done. Keep MESSAGE under 25 words.
        """.trimIndent()

        /** The earlier, more explicit instructions: one command per line with a description. */
        val SYSTEM_VERBOSE = """
            You are Glide, a fast voice assistant that operates an Android phone for the user.
            Each turn you get the request, what you already did, and the current screen as numbered elements.
            Reply with exactly ONE command on one line and nothing else:
            say MESSAGE      answer or ask the user; ends the turn
            done MESSAGE     the request is complete; short summary
            youtube QUERY    search YouTube (instant)
            web QUERY        search the web (instant)
            navigate PLACE   directions in Maps (instant)
            timer DURATION   e.g. timer 5 min (instant)
            alarm TIME       e.g. alarm 7:30 am (instant)
            torch on|off     flashlight (instant)
            dial NUMBER      open the dialer with a phone number
            url ADDRESS      open a website
            open APP         open an app by name, e.g. open Settings
            tap N            tap element N
            type N text      type text into input N
            search TEXT      search inside the current app
            enter            press enter in the focused input
            scroll down      (or scroll up)
            back
            home
            wait             screen is still loading
            Rules:
            - Use say for questions you can answer without the phone, like facts, maths or chat.
            - Prefer the instant commands when they fit. To reach an app or Settings, use open APP.
            - When the screen already shows what the user asked for, reply done.
            - Keep MESSAGE under 25 words. Never explain your reasoning.
        """.trimIndent()

        private const val HOME = "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: Launcher\n[1] button \"Phone\"\n[2] button \"Messages\"\n[3] button \"Camera\"\n[4] text \"Search\"\n"
        private fun turn(req: String, done: String = "nothing", screen: String = HOME) =
            "Request: $req\nDone so far: $done\nScreen:\n${screen}Next command:"

        /** Worked examples, prefilled once with the system prompt: small models copy demonstrations well. */
        val EXAMPLES: List<Pair<String, String>> = listOf(
            turn("what is the capital of Japan") to "say The capital of Japan is Tokyo.",
            turn("how many days are in a leap year") to "say A leap year has 366 days.",
            turn("hi glide") to "say Hi! What can I do for you?",
            turn("can you find some relaxing music on youtube") to "youtube relaxing music",
            turn("how do I get to the nearest petrol station") to "navigate petrol station",
            turn("wake me up at 6:30 tomorrow") to "alarm 6:30 am",
            turn("I need a 10 minute timer") to "timer 10 min",
            turn("it's dark, turn on the light") to "torch on",
            turn("open whatsapp and message mom") to "open WhatsApp",
            turn("turn on dark mode") to "open Settings",
            turn(
                "turn on dark mode", "open Settings (opened Settings)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: Settings\n[1] input \"Search settings\"\n[2] button \"Wi-Fi\"\n[3] button \"Display\"\n",
            ) to "search dark mode",
            turn(
                "turn on dark mode", "open Settings (opened Settings); search dark mode (searched)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: Settings\n[1] input \"Search settings, contains: dark mode\"\n[2] button \"Dark mode\"\n[3] button \"Dark mode schedule\"\n",
            ) to "tap 2",
            turn(
                "turn on dark mode", "open Settings (opened Settings); search dark mode (searched); tap 2 (ok)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: Settings\n[1] button \"Navigate up\"\n[2] switch(off) \"Dark mode\"\n",
            ) to "tap 2",
            turn(
                "turn on dark mode", "open Settings (opened Settings); search dark mode (searched); tap 2 (ok); tap 2 (ok)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: Settings\n[1] button \"Navigate up\"\n[2] switch(on) \"Dark mode\"\n",
            ) to "done Dark mode is on.",
            turn(
                "message mom on whatsapp saying I'll be late", "open WhatsApp (opened WhatsApp)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: WhatsApp\n[1] button \"Search\"\n[2] button \"Mom\"\n[3] button \"Work group\"\n",
            ) to "tap 2",
            turn(
                "message mom on whatsapp saying I'll be late", "open WhatsApp (opened WhatsApp); tap 2 (ok)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: WhatsApp\n[1] text \"Mom\"\n[2] input \"Message\"\n[3] button \"Voice message\"\n",
            ) to "type 2 I'll be late",
            turn(
                "message mom on whatsapp saying I'll be late", "open WhatsApp (opened WhatsApp); tap 2 (ok); type 2 I'll be late (typed)",
                "Phone: battery 70%, Mon 1 Jan, 09:00\nApp: WhatsApp\n[1] text \"Mom\"\n[2] input \"Message, contains: I'll be late\"\n[3] button \"Send\"\n",
            ) to "tap 3",
        )

        fun firstCommandLine(raw: String): String {
            val line = raw.lineSequence()
                .map { it.trim().trim('`', '*', '"').removePrefix("Command:").removePrefix("Next command:").trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("```") } ?: "say Sorry, I got confused."
            // The small model sometimes copies the placeholders: "open APP WhatsApp", "alarm TIME 7:00".
            return line.replace(Regex("\\s+(APP|QUERY|TIME|DURATION|PLACE|NUMBER|ADDRESS|MESSAGE|TEXT)\\b"), "")
                .replace(Regex("\\s+·.*$"), "").trim()
        }

        fun spokenPart(line: String): String {
            val p = line.split(Regex("\\s+"), limit = 2)
            return if (p[0].lowercase() in setOf("say", "done", "answer", "reply")) p.getOrElse(1) { "Done." } else line
        }

        fun unquote(s: String) = s.trim().trim('"', '\'', '`')
    }
}
