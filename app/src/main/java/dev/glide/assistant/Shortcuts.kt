package dev.glide.assistant

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings

/**
 * Instant actions that skip the UI entirely: one intent instead of five taps.
 * Each returns what to tell the user, or null if it couldn't be done.
 */
class Shortcuts(private val ctx: Context) {

    /** Plain-language requests we can map without the model at all. */
    fun tryDirect(request: String): String? {
        val r = request.trim().trimEnd('.', '!', '?').lowercase()
        Regex("^(?:search|look up|find|play)\\s+(?:on\\s+)?youtube\\s+(?:for\\s+)?(.+)$").find(r)?.let { return youtube(it.groupValues[1]) }
        Regex("^(?:search|look up|find|play)\\s+(.+?)\\s+on youtube$").find(r)?.let { return youtube(it.groupValues[1]) }
        Regex("^(?:google|search google for|search the web for)\\s+(.+)$").find(r)?.let { return web(it.groupValues[1]) }
        Regex("^(?:turn|switch)\\s+(on|off)\\s+(?:the\\s+)?(?:flashlight|torch)$").find(r)?.let { return torch(it.groupValues[1] == "on") }
        Regex("^(?:turn|switch)\\s+(?:the\\s+)?(?:flashlight|torch)\\s+(on|off)$").find(r)?.let { return torch(it.groupValues[1] == "on") }
        Regex("^(?:navigate|directions|take me|drive)\\s+(?:to\\s+)?(.+)$").find(r)?.let { return navigate(it.groupValues[1]) }
        Regex("^set (?:a )?timer (?:for )?(\\d+)\\s*(second|sec|minute|min|hour|hr)s?$").find(r)?.let {
            val n = it.groupValues[1].toInt()
            val mult = when (it.groupValues[2].take(1)) { "s" -> 1; "m" -> 60; else -> 3600 }
            return timer(n * mult)
        }
        Regex("^(?:set (?:an )?alarm|wake me up) (?:for |at )?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m|p\\.m)?$").find(r)?.let {
            return alarm(it.groupValues[1].toInt(), it.groupValues[2].ifEmpty { "0" }.toInt(), it.groupValues[3])
        }
        if (Regex("^(?:take a (?:photo|picture|selfie)|open (?:the )?camera)$").matches(r)) return camera()
        return null
    }

    /** Commands the model can use: returns null if [verb] isn't a shortcut. */
    fun run(verb: String, rawArg: String): String? {
        // The model sometimes echoes the verb: "youtube search funny cats", "web search for x".
        val arg = rawArg.replace(Regex("^(?:search(?:\\s+for)?|for|play|find)\\s+", RegexOption.IGNORE_CASE), "").trim()
        return runClean(verb, arg)
    }

    private fun runClean(verb: String, arg: String): String? = when (verb) {
        "youtube" -> youtube(arg)
        "web", "google" -> web(arg)
        "torch", "flashlight" -> torch(!arg.lowercase().startsWith("off"))
        "navigate", "maps" -> navigate(arg)
        "timer" -> parseSeconds(arg)?.let { timer(it) } ?: "say what length of timer?"
        "alarm" -> Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(arg.lowercase())?.let {
            alarm(it.groupValues[1].toInt(), it.groupValues[2].ifEmpty { "0" }.toInt(), it.groupValues[3])
        } ?: "no time given"
        "dial", "call" -> dial(arg)
        "url" -> url(arg)
        "wifi" -> panel(Settings.Panel.ACTION_WIFI, "Wi-Fi")
        "bluetooth" -> panel(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth")
        "volume" -> panel(Settings.Panel.ACTION_VOLUME, "volume")
        "camera" -> camera()
        else -> null
    }

    fun youtube(q: String) = start(
        Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra(SearchManager.QUERY, q),
        "Searching YouTube for $q.",
    ) ?: start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))), "Searching YouTube for $q.")

    fun web(q: String) = start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q), "Searching for $q.")
        ?: start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))), "Searching for $q.")

    fun navigate(place: String) =
        start(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(place))), "Navigating to $place.")
            ?: start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))), "Showing $place on the map.")

    fun timer(seconds: Int) = start(
        Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, true),
        "Timer set for ${humanDuration(seconds)}.",
    )

    fun alarm(hour: Int, minute: Int, ampm: String): String? {
        var h = hour % 24
        if (ampm.startsWith("p") && h < 12) h += 12
        if (ampm.startsWith("a") && h == 12) h = 0
        return start(
            Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
            "Alarm set for %d:%02d.".format(h, minute),
        )
    }

    fun torch(on: Boolean): String? = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        cm.setTorchMode(id, on)
        if (on) "Flashlight on." else "Flashlight off."
    } catch (_: Exception) { null }

    fun dial(who: String): String? {
        val digits = who.filter { it.isDigit() || it == '+' }
        if (digits.length < 3) return null // names need the contacts app: let the agent use the UI
        return start(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")), "Dialling $digits.")
    }

    fun url(u: String) = start(
        Intent(Intent.ACTION_VIEW, Uri.parse(if (u.startsWith("http")) u else "https://$u")), "Opening $u.",
    )

    fun camera() = start(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "Camera open.")

    private fun panel(action: String, name: String) = start(Intent(action), "Here are the $name controls.")

    private fun start(i: Intent, reply: String): String? = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); reply
    } catch (_: ActivityNotFoundException) { null } catch (_: SecurityException) { null }

    private fun parseSeconds(s: String): Int? {
        val m = Regex("(\\d+)\\s*(s|sec|m|min|h|hour)?").find(s.lowercase()) ?: return null
        val n = m.groupValues[1].toInt()
        return when (m.groupValues[2].take(1)) { "m" -> n * 60; "h" -> n * 3600; else -> n }
    }

    private fun humanDuration(s: Int) = when {
        s % 3600 == 0 -> "${s / 3600} hour${if (s / 3600 > 1) "s" else ""}"
        s % 60 == 0 -> "${s / 60} minute${if (s / 60 > 1) "s" else ""}"
        else -> "$s seconds"
    }
}
