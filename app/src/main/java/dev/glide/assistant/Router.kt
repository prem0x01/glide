package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

/** Things only the service can do (UI, modes). */
interface Controls {
    fun hide()
    fun show()
    fun setVoiceMode(on: Boolean)
    fun stopAll()
    fun setHeadsetMic(on: Boolean)
    fun sleep()
    fun wake()
    fun setTheme(classic: Boolean)
    fun powerOff()
    fun startReels(app: Reels.Target, everySeconds: Int)
    fun reelsNext(forward: Boolean): Boolean
}

/**
 * Exact, instant handling for the things people actually say. Arguments (search text, site names)
 * are taken word for word from the request, so nothing gets paraphrased by the model.
 * Returns the reply, or null when the request needs the model.
 */
class Router(
    private val service: AccessibilityService,
    private val apps: AppIndex,
    private val shortcuts: Shortcuts,
    private val controls: Controls,
) {
    private val browsers = linkedMapOf(
        "brave" to "com.brave.browser",
        "chrome" to "com.android.chrome",
        "firefox" to "org.mozilla.firefox",
        "edge" to "com.microsoft.emmx",
        "opera" to "com.opera.browser",
        "samsung internet" to "com.sec.android.app.sbrowser",
    )
    private val browserRe = browsers.keys.joinToString("|")

    /** Remaining request after an "open X and …" was handled, for the agent to continue. */
    var continuation: String? = null
        private set

    suspend fun route(raw: String): String? {
        continuation = null
        val r = normalize(raw)
        if (r.isEmpty()) return "I'm listening."

        // Modes and control.
        if (Regex("^(hide|hide yourself|go hide|disappear|minimi[sz]e( yourself)?)$").matches(r)) { controls.hide(); return "Hidden. I'm still listening." }
        if (Regex("^(show|show yourself|come back|appear|unhide|where are you)$").matches(r)) { controls.show(); return "I'm here." }
        if (Regex("^(activate|enable|turn on|start|switch on)\\s+voice( mode)?$|^voice mode( on)?$|^talk to me$").matches(r)) { controls.setVoiceMode(true); return "Voice mode on." }
        if (Regex("^(deactivate|disable|turn off|stop|switch off)\\s+voice( mode)?$|^voice mode off$|^text mode$|^(be )?quiet$|^mute( yourself)?$").matches(r)) { controls.setVoiceMode(false); return "Voice mode off. I'll reply in text." }
        Regex("^(?:use|switch to|set|change to|go to|enable|activate)?\\s*(?:the\\s+)?(classic|jarvis|old|original|hud|iron man|plain|cute|face|friendly|fun|emoji)(?:\\s+(?:theme|look|style|mode|skin|version))?$").find(r)?.let { m ->
            val classic = m.groupValues[1] in setOf("classic", "jarvis", "old", "original", "hud", "iron man", "plain")
            if (r.contains("theme") || r.contains("look") || r.contains("style") || r.contains("skin") || r.contains("version") || m.groupValues[1] in setOf("classic", "cute")) {
                controls.setTheme(classic); return if (classic) "Classic JARVIS theme." else "🥰 Cute theme!"
            }
        }
        if (Regex("^(power off|power down|shut down|shutdown|turn off completely|turn yourself off|switch off|quit|exit|turn off jarvis|jarvis off)$").matches(r)) { controls.powerOff(); return "Powering off. Open the Glide app to turn me back on." }
        if (Regex("^(go to sleep|sleep|good night|goodnight|nap|take a nap|stop listening|turn off listening|mute mic|mute the mic|rest)$").matches(r)) { controls.sleep(); return Personality.goToSleep.random() }
        if (Regex("^(wake up|start listening|turn on listening|i'm back|im back|resume)$").matches(r)) { controls.wake(); return Personality.wakeUp.random() }
        if (Regex("^(use|switch to|listen (on|with|through)) (the )?(phone|built.?in|internal) (mic|microphone)$").matches(r)) { controls.setHeadsetMic(false); return "Using the phone's microphone." }
        if (Regex("^(use|switch to|listen (on|with|through)) (the )?(headset|headphone|headphones|earbuds|bluetooth|earphone|earphones)( mic| microphone)?$").matches(r)) { controls.setHeadsetMic(true); return "Using the headset microphone when one is connected." }
        if (Regex("^(stop|cancel|pause|enough|stop scrolling|that's enough|halt)$").matches(r)) { controls.stopAll(); return "Stopped." }

        // Reels / Shorts autoplay-scroll.
        Regex("^(?:open\\s+(instagram|youtube)\\s+(?:and\\s+)?)?(?:scroll|watch|play|show|start)\\s+(?:me\\s+)?(?:some\\s+)?(?:(instagram|youtube)\\s+)?(reels?|shorts?)(?:\\s+(?:on|in)\\s+(instagram|youtube))?(?:\\s+for me)?(?:\\s+every\\s+(\\d+)\\s*(?:seconds?|secs?|s))?$")
            .find(r)?.let { m ->
                val appWord = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[4] }
                val target = when {
                    appWord == "youtube" || m.groupValues[3].startsWith("short") -> Reels.Target.YOUTUBE_SHORTS
                    else -> Reels.Target.INSTAGRAM_REELS
                }
                val every = m.groupValues[5].toIntOrNull()?.coerceIn(2, 120) ?: 12
                controls.startReels(target, every)
                return "Scrolling ${target.label} every $every seconds, skipping ads. Say stop to end."
            }
        if (Regex("^(next|skip|next one|skip (this|it|ad)|next (reel|video|short))$").matches(r)) {
            if (controls.reelsNext(true)) return "Next."
            swipe(up = true); return "Next."
        }
        if (Regex("^(previous|go back one|last one|previous (reel|video|short))$").matches(r)) {
            if (controls.reelsNext(false)) return "Previous."
            swipe(up = false); return "Previous."
        }

        // Browsers: "open brave and search X", "search X on brave", "open github.com in brave", "go to x dot com".
        Regex("^(?:open\\s+)?($browserRe)(?:\\s+browser)?\\s+(?:and\\s+)?(?:search(?:\\s+for)?|look up|google|find)\\s+(.+)$").find(r)?.let {
            return browserSearch(it.groupValues[1], original(raw, it.groupValues[2]))
        }
        Regex("^(?:search(?:\\s+for)?|look up|google|find)\\s+(.+?)\\s+(?:on|in|using|with)\\s+($browserRe)(?:\\s+browser)?$").find(r)?.let {
            return browserSearch(it.groupValues[2], original(raw, it.groupValues[1]))
        }
        Regex("^(?:open\\s+)?($browserRe)(?:\\s+browser)?\\s+(?:and\\s+)?(?:open|go to|visit|load)\\s+(.+)$").find(r)?.let {
            return openSite(it.groupValues[2], it.groupValues[1])
        }
        Regex("^(?:open|go to|visit|load)\\s+(?:the\\s+)?(?:website\\s+)?(.+?)(?:\\s+website)?(?:\\s+(?:on|in|using)\\s+($browserRe))?$").find(r)?.let {
            val site = it.groupValues[1]
            if (looksLikeSite(site) || r.contains("website")) return openSite(site, it.groupValues[2].ifEmpty { null })
        }

        // Direct gestures.
        when {
            Regex("^(scroll|swipe)( down)?( a bit| more)?$").matches(r) -> { swipe(up = true); return "Scrolled." }
            Regex("^(scroll|swipe) up( a bit| more)?$").matches(r) -> { swipe(up = false); return "Scrolled up." }
            Regex("^(go )?back$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); return "Back." }
            Regex("^(go )?home( screen)?$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); return "Home." }
            Regex("^(show |open )?(recent apps|recents)$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); return "Recent apps." }
            Regex("^(open |show |pull down )?(the )?notifications?$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS); return "Notifications." }
            Regex("^(take a )?screenshot$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT); return "Screenshot taken." }
            Regex("^lock( the)?( phone| screen)?$").matches(r) -> { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN); return "Locked." }
        }
        Regex("^(?:type|write)\\s+(.+)$").find(r)?.let { return typeIntoFocused(original(raw, it.groupValues[1])) }

        // One-shot shortcuts (timer, alarm, torch, YouTube search, maps…).
        shortcuts.tryDirect(r)?.let { return it }

        // "open X" alone, or "open X and <more>": open the app now, hand the rest on.
        Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?(?:\\s+(?:and|then|and then)\\s+(.+))?$").find(r)?.let { m ->
            val app = apps.find(m.groupValues[1]) ?: return null
            launchAndWait(app)
            val rest = m.groupValues[2]
            if (rest.isBlank()) return "Opened ${app.label}."
            // Try the rest with the router first (e.g. "open instagram and scroll reels" is caught above,
            // "open brave and search x" too); otherwise the agent continues in the opened app.
            route(rest)?.let { return it }
            continuation = original(raw, rest)
            return null
        }
        return null
    }

    // ---- actions ----

    private fun browserSearch(browser: String, query: String): String {
        val pkg = browsers[browser]
        val url = if (pkg == "com.brave.browser") "https://search.brave.com/search?q=" + Uri.encode(query)
        else "https://www.google.com/search?q=" + Uri.encode(query)
        return if (startView(url, pkg)) "Searching ${cap(browser)} for \"$query\"." else "${cap(browser)} isn't installed."
    }

    private fun openSite(spoken: String, browser: String?): String {
        val host = spoken.trim()
            .replace(Regex("\\s+dot\\s+"), ".")
            .replace(Regex("\\s+"), "")
            .removePrefix("https://").removePrefix("http://")
        val url = "https://" + if (host.contains('.')) host else "$host.com"
        val pkg = browser?.let { browsers[it] }
        return if (startView(url, pkg)) "Opening ${url.removePrefix("https://")}${browser?.let { " in ${cap(it)}" } ?: ""}."
        else "Couldn't open $url."
    }

    private fun startView(url: String, pkg: String?): Boolean = try {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) i.setPackage(pkg)
        service.startActivity(i); true
    } catch (_: ActivityNotFoundException) { false }

    private fun typeIntoFocused(text: String): String {
        val node = service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "Tap a text box first, then tell me what to type."
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Typed." else "Couldn't type there."
    }

    fun swipe(up: Boolean) = Gestures.swipe(service, up)

    private suspend fun launchAndWait(app: AppIndex.App) {
        apps.launch(app)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 4000 &&
            service.rootInActiveWindow?.packageName?.toString() != app.pkg) delay(60)
        delay(500)
    }

    // ---- text helpers ----

    /** Lowercase, drop the wake word, politeness and filler. */
    private fun normalize(s: String): String = s.lowercase()
        .replace(Regex("[,.!?]"), " ")
        .replace(Regex("^\\s*(hey\\s+|ok\\s+|okay\\s+)?jarvis\\b"), "")
        .replace(Regex("^\\s*(please|can you|could you|would you|will you|i want you to|i want to|let's|lets)\\b\\s*"), "")
        .replace(Regex("^\\s*(please)\\s+"), "")
        .replace(Regex("\\s+(please|for me please|thanks|thank you)\\s*$"), "")
        .replace(Regex("\\s+"), " ").trim()

    /** The user's original wording (case kept) for an argument found in the normalized text. */
    private fun original(raw: String, lowered: String): String {
        val i = raw.lowercase().indexOf(lowered)
        return (if (i >= 0) raw.substring(i, i + lowered.length) else lowered).trim()
    }

    private fun looksLikeSite(s: String) =
        Regex("^[a-z0-9-]+(\\s*(\\.|dot)\\s*[a-z0-9-]+)+$").matches(s.trim())

    private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }
}
