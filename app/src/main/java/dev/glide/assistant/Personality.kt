package dev.glide.assistant

/** Small touches of character: emoji and a cheerful lead-in, so replies feel friendly instead of robotic. */
object Personality {
    /** Classic JARVIS theme: plain, terse text. Set by the service from the saved theme. */
    @Volatile var classic = false

    private val emojiRe = Regex("[\\u2600-\\u27BF\\u2B00-\\u2BFF\\u23E9-\\u23FA\\uFE0F\\u200D]|[\\uD83C-\\uD83E][\\uDC00-\\uDFFF]")

    /** Apply the theme to any text shown on screen. */
    fun skin(text: String): String =
        if (!classic) text else text.replace(emojiRe, "").replace(Regex("\\s{2,}"), " ").trim()

    private val lead = listOf("On it!", "Sure thing!", "Right away!", "You got it!", "Done!", "Easy!")

    private val emojiFor = listOf(
        "opening" to "🚀", "opened" to "🚀", "searching" to "🔎", "scrolling" to "📱", "timer" to "⏱️",
        "alarm" to "⏰", "flashlight on" to "🔦", "flashlight off" to "🌙", "navigating" to "🧭",
        "voice mode on" to "🔊", "voice mode off" to "🔇", "hidden" to "🙈", "i'm here" to "👋",
        "stopped" to "✋", "next" to "⏭️", "previous" to "⏮️", "scrolled" to "👇", "screenshot" to "📸",
        "typed" to "⌨️", "back" to "↩️", "home" to "🏠", "locked" to "🔒", "camera" to "📷",
        "using the" to "🎧", "sleeping" to "😴", "listening" to "👂",
    )

    /** Add a fitting emoji (and sometimes a lead-in) to a reply. Errors get a sheepish face instead. */
    fun decorate(text: String, fromModel: Boolean = false): String {
        if (classic || text.isBlank() || text.firstOrNull()?.code?.let { it > 0x2000 } == true) return text // classic: plain; or already has one
        val low = text.lowercase()
        if (low.startsWith("something went wrong") || low.contains("couldn't") || low.contains("isn't installed") ||
            low.contains("still loading") || low.contains("stuck") || low.contains("went wrong")
        ) return "😅 $text"
        if (fromModel) return text
        val emoji = emojiFor.firstOrNull { low.contains(it.first) }?.second ?: return text
        val opener = low.startsWith("opening") || low.startsWith("searching") || low.startsWith("scrolling") ||
            low.startsWith("timer") || low.startsWith("alarm") || low.startsWith("navigating")
        return if (opener && (System.nanoTime() / 1000) % 2 == 0L) "${lead.random()} $emoji $text" else "$emoji $text"
    }

    val greetings = listOf("Hi! Say “Hey Jarvis” 👋", "Hello! I'm listening 👂", "Ready when you are ✨", "At your service 🤖")
    val wakeUp = listOf("☀️ I'm awake! Say “Hey Jarvis”.", "👋 Back online!", "✨ Ready!")
    val goToSleep = listOf("😴 Okay, sleeping. Tap me to wake up.", "🌙 Sweet dreams. Tap me when you need me.", "💤 Napping. Tap me to wake me.")
    val didntCatch = listOf("🙉 Didn't catch that. Try again?", "🤔 Sorry, say that once more?")
}
