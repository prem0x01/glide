package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher

/** Hosts the orb and runs requests. Lives as long as Glide is enabled in Accessibility settings. */
class GlideService : AccessibilityService(), AgentUi, Controls {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** The model runs on its own single thread. */
    private val llmThread = Executors.newSingleThreadExecutor { Thread(it, "glide-llm") }.asCoroutineDispatcher()

    private lateinit var bubble: Bubble
    private lateinit var voice: Voice
    private lateinit var agent: Agent
    private lateinit var router: Router
    private lateinit var reels: Reels
    private var hotword: Hotword? = null
    private var job: Job? = null
    private var listening = false
    @Volatile private var lastEventAt = 0L
    private var hidden = false
    private val prefs by lazy { getSharedPreferences("glide", MODE_PRIVATE) }
    /** Spoken replies only in voice mode; text by default. */
    /** Whether Jarvis is listening (mic on) or asleep (mic off, orb dozing). Remembered across restarts. */
    private var awake: Boolean
        get() = prefs.getBoolean("awake", true)
        set(v) { prefs.edit().putBoolean("awake", v).apply() }
    /** "classic" (glowing core, plain text) or "cute" (face and emoji). */
    private var themeClassic: Boolean
        get() = prefs.getString("theme", "cute") == "classic"
        set(v) { prefs.edit().putString("theme", if (v) "classic" else "cute").apply() }
    /** Master switch. Off = no mic, no orb and the model is unloaded from memory. Survives restarts. */
    private var powered: Boolean
        get() = prefs.getBoolean("powered", true)
        set(v) { prefs.edit().putBoolean("powered", v).apply() }
    private var voiceOn: Boolean
        get() = prefs.getBoolean("voice_mode", false)
        set(v) { prefs.edit().putBoolean("voice_mode", v).apply() }

    private var debugReceiver: android.content.BroadcastReceiver? = null

    override fun onServiceConnected() {
        if (::bubble.isInitialized) return // already set up; Android can reconnect the same instance
        instance?.takeIf { it !== this }?.shutdown() // a stale copy from before a re-enable
        instance = this
        voice = Voice(this)
        apps = AppIndex(this)
        val shortcuts = Shortcuts(this)
        agent = Agent(this, ScreenReader(this), apps, shortcuts, this, llmThread) { lastEventAt }
        reels = Reels(this, apps, scope)
        router = Router(this, apps, shortcuts, this)
        bubble = Bubble(
            this,
            onTap = ::onBubbleTap,
            onLongPress = { cancelJob(); tick(); bubble.showMenu(!awake, voiceOn) },
            onTyped = ::handle,
            onStop = { stopAll(); bubble.say("Stopped.", 1500) },
            onMenu = ::onMenu,
        )
        bubble.show()
        applyTheme(); tile()
        if (BuildConfig.DEBUG) registerDebugReceiver()
        if (!powered) { bubble.setHidden(true); return } // switched off in the app: stay silent, keep memory free
        if (awake) startHotword()
        bubble.setState(Bubble.State.LOADING)
        loadEverything()
    }

    /** Index apps and load the model, then greet. Used at start-up and when switching on. */
    private fun loadEverything() {
        scope.launch {
            withContext(Dispatchers.Default) { apps.refresh() }
            val ok = withContext(llmThread) { Llm.examples = emptyList(); Llm.load(this@GlideService, Agent.SYSTEM_VERBOSE) }
            bubble.setState(if (awake) Bubble.State.IDLE else Bubble.State.SLEEPING)
            when {
                !ok -> bubble.say("😵 Model didn't load: ${Llm.lastError}")
                !awake -> bubble.say("😴 Sleeping. Tap me to wake up.", 3500)
                hotword?.isRunning != true -> bubble.say("🎤 Allow the microphone in the Glide app so I can hear “Hey Jarvis”.", 6000)
                else -> bubble.say(Personality.greetings.random(), 3500)
            }
        }
    }

    private lateinit var apps: AppIndex
    val isPowered get() = powered
    val modelLoaded get() = Llm.isReady

    /** The brain was changed in the app: free whatever was loaded and load the new choice. */
    fun applyModel() {
        if (!powered) return
        bubble.setState(Bubble.State.LOADING)
        scope.launch {
            val ok = withContext(llmThread) { Llm.unload(); Llm.load(this@GlideService, Agent.SYSTEM_VERBOSE) }
            bubble.setState(if (awake) Bubble.State.IDLE else Bubble.State.SLEEPING)
            val name = Models.provider(this@GlideService).label.substringBefore(" ·")
            bubble.say(if (ok) "🧠 Now thinking with $name" else "😵 ${Llm.lastError}", 4000)
        }
    }

    /** Full stop: cancel work, mic off, orb gone, model unloaded from memory. */
    override fun powerOff() {
        powered = false; tile()
        stopAll()
        hotword?.stop(); hotword = null
        listening = false
        voice.stopSpeaking()
        bubble.hidePanel(); bubble.setHidden(true)
        scope.launch(llmThread) { Llm.unload() }
    }

    /** Back on: orb returns, mic opens, model reloads (a few seconds). */
    fun powerOn() {
        powered = true; awake = true; hidden = false; tile()
        bubble.setHidden(inOwnScreen)
        bubble.setState(Bubble.State.LOADING)
        startHotword()
        buzz()
        loadEverything()
    }

    private fun onBubbleTap() {
        when {
            !awake -> wake()
            job?.isActive == true || reels.isRunning -> { stopAll(); bubble.say("Stopped.", 1500) }
            listening -> voice.stopListening()
            hotword?.isRunning == true -> hotword?.listenNow() // same fast offline path as "Jarvis"
            else -> listenOnce()
        }
    }

    private fun onMenu(id: String) {
        when (id) {
            "type" -> bubble.showInput()
            "sleep" -> if (awake) { sleep(); bubble.say(Personality.goToSleep.random(), 3500) } else { wake(); bubble.say(Personality.wakeUp.random(), 3000) }
            "voice" -> { voiceOn = !voiceOn; bubble.say(if (voiceOn) "🔊 Voice replies on" else "🔇 Voice replies off. I'll reply in text.", 2500) }
            "theme" -> setTheme(!themeClassic)
            "hide" -> { hide(); bubble.say("🙈 Hidden. Say “Jarvis, show yourself”, or use the Jarvis tile.", 3500) }
        }
    }

    /** Stop listening (mic off) but stay on screen as a dozing orb. */
    override fun sleep() {
        awake = false; tile()
        stopAll()
        hotword?.stop(); hotword = null
        listening = false
        bubble.setState(Bubble.State.SLEEPING)
        tick()
    }

    /** Start listening again. */
    override fun wake() {
        awake = true; tile()
        if (hidden) show()
        bubble.setState(Bubble.State.HAPPY)
        startHotword()
        scope.launch { kotlinx.coroutines.delay(900); if (awake && !listening && job?.isActive != true) bubble.setState(Bubble.State.IDLE) }
        if (hotword?.isRunning == true) bubble.say(Personality.wakeUp.random(), 3000)
        else bubble.say("🎤 Allow the microphone in the Glide app first.", 5000)
        buzz()
    }

    /** For the Quick Settings tile and the app screen. */
    fun toggleListening() {
        if (!powered) { powerOn(); return }
        if (hidden) { show(); bubble.say("👋 I'm back!", 2500); return } // first tap just brings the orb back
        if (awake) { sleep(); bubble.say(Personality.goToSleep.random(), 3500) } else wake() }
    val isAwake get() = awake
    val isHidden get() = hidden
    val isVoiceOn get() = voiceOn
    fun setVoice(on: Boolean) { voiceOn = on }

    private fun tile() = runCatching { GlideTile.update(this) }

    private fun applyTheme() { Personality.classic = themeClassic; bubble.setTheme(themeClassic) }

    override fun setTheme(classic: Boolean) {
        themeClassic = classic; applyTheme()
        bubble.setState(Bubble.State.HAPPY)
        scope.launch { kotlinx.coroutines.delay(1000); if (awake) bubble.setState(Bubble.State.IDLE) else bubble.setState(Bubble.State.SLEEPING) }
        buzz()
    }
    val isClassic get() = themeClassic

    private fun tick() {
        val v = getSystemService(android.os.Vibrator::class.java) ?: return
        v.vibrate(android.os.VibrationEffect.createOneShot(15, 90))
    }

    /** Always-on "Jarvis" listening (offline). Needs the microphone permission. */
    fun startHotword() {
        if (hotword?.isRunning == true) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        hotword = Hotword(
            this,
            onWake = {
                buzz()
                listening = true
                bubble.setState(Bubble.State.LISTENING)
                bubble.hidePanel()
            },
            onPartial = { if (!hidden) bubble.say("“$it”") },
            onCommand = { listening = false; handle(it) },
            onNothingHeard = { listening = false; bubble.setState(Bubble.State.IDLE); bubble.hidePanel() },
            onLevel = { bubble.setLevel(it) },
        ).also { it.useHeadsetMic = prefs.getBoolean("headset_mic", true); it.start() }
    }

    private fun buzz() {
        val v = getSystemService(android.os.Vibrator::class.java) ?: return
        v.vibrate(android.os.VibrationEffect.createOneShot(40, 180))
    }

    private fun listenOnce() {
        listening = true
        bubble.setState(Bubble.State.LISTENING)
        bubble.hidePanel()
        voice.listen(
            onLevel = { bubble.setLevel(it) },
            onPartial = { if (!hidden) bubble.say("“$it”") },
            onFinal = { listening = false; handle(it) },
            onError = { listening = false; bubble.setState(Bubble.State.IDLE); if (!hidden) bubble.say(it, 2000) },
        )
    }

    /** Entry point for every request: typed, tapped-and-spoken, or (later) after the wake word. */
    fun handle(request: String) {
        cancelJob()
        lateinit var me: Job
        me = scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            bubble.setState(Bubble.State.THINKING)
            bubble.hidePanel()
            try {
                // 1. Exact commands: instant, word-for-word.
                val routed = router.route(request)
                if (routed != null) {
                    Log.i(TAG, "routed in ${SystemClock.elapsedRealtime() - t0} ms: $routed")
                    reply(routed, fromModel = false)
                    return@launch
                }
                // 2. Everything else goes to the model, continuing after any app the router opened.
                if (!Llm.isReady) { reply("Still loading the model, try again in a moment.", fromModel = false); return@launch }
                val task = router.continuation ?: request
                val answer = agent.run(task)
                Log.i(TAG, "request done in ${SystemClock.elapsedRealtime() - t0} ms: $answer")
                reply(answer, fromModel = true)
            } catch (t: Throwable) {
                if (t is CancellationException || job !== me) return@launch // stopped or replaced
                Log.e(TAG, "request failed", t)
                reply("Something went wrong: ${t.message}", fromModel = false)
            }
        }
        job = me
    }

    /** Text by default; spoken in voice mode. While hidden, only real answers pop up, briefly. */
    private fun reply(raw: String, fromModel: Boolean) {
        val text = Personality.decorate(raw, fromModel)
        bubble.setState(if (awake) Bubble.State.HAPPY else Bubble.State.SLEEPING)
        if (awake) scope.launch { kotlinx.coroutines.delay(1100); if (!listening && job?.isActive != true) bubble.setState(Bubble.State.IDLE) }
        if (!hidden) bubble.say(text, 5000)
        else if (fromModel && !voiceOn) bubble.say(text, 3500, force = true)
        if (voiceOn) {
            hotword?.pause(true) // don't hear ourselves
            voice.speak(raw) { hotword?.pause(false) }
        }
    }

    private fun cancelJob() {
        if (job?.isActive == true) { job?.cancel(); Llm.cancel() }
        if (::voice.isInitialized) voice.stopSpeaking()
    }

    // Controls (called by the router)
    override fun hide() { hidden = true; tile(); bubble.setHidden(true); bubble.hidePanel() }
    override fun show() { hidden = false; tile(); bubble.setHidden(inOwnScreen || !powered) }
    override fun setVoiceMode(on: Boolean) { voiceOn = on }
    override fun setHeadsetMic(on: Boolean) { prefs.edit().putBoolean("headset_mic", on).apply(); hotword?.useHeadsetMic = on }
    override fun stopAll() { reels.stop(); cancelJob() }
    override fun startReels(app: Reels.Target, everySeconds: Int) = reels.start(app, everySeconds)
    override fun reelsNext(forward: Boolean) = reels.next(forward)

    // AgentUi: no step-by-step text, the orb shows that work is happening.
    override fun status(text: String) {}
    override fun pointAt(x: Int, y: Int) { if (!hidden) bubble.pointAt(x, y) }
    override fun acting(isActing: Boolean) =
        bubble.setState(if (isActing) Bubble.State.ACTING else Bubble.State.THINKING)

    /**
     * Debug builds only: `adb shell am broadcast -a dev.glide.assistant.ASK --es q "..."`.
     * Protected by DUMP, which only the shell and system hold, so other apps can't drive the phone.
     */
    private fun registerDebugReceiver() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                if (i.action == "dev.glide.assistant.CLOUDTEST") { // debug: --es p CLAUDE --es k <key> [--es m <model>]
                    val p = Provider.valueOf(i.getStringExtra("p") ?: return)
                    Thread { Log.i(TAG, "CLOUDTEST ${p.name}: " + (Cloud.test(p, i.getStringExtra("k") ?: "", i.getStringExtra("m") ?: "") ?: "OK")) }.start()
                    return
                }
                if (i.action == "dev.glide.assistant.HOTTEST") {
                    i.getStringExtra("file")?.let { path ->
                        val (pcm, sr) = readWav(java.io.File(path))
                        Thread {
                            val h = Hotword(this@GlideService, {}, {}, {}, {}, {})
                            h.selfTest(pcm, sr)
                        }.start()
                        return
                    }
                    val text = i.getStringExtra("q") ?: "Jarvis, open settings"
                    val f = java.io.File(cacheDir, "hottest.wav")
                    val tts = android.speech.tts.TextToSpeech(this@GlideService, null)
                    scope.launch {
                        kotlinx.coroutines.delay(1500)
                        tts.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            @Deprecated("old") override fun onError(id: String?) { Log.e(TAG, "tts file error") }
                            override fun onDone(id: String?) {
                                val (pcm, sr) = readWav(f)
                                // Pad with silence before and after, like real speech.
                                val padded = FloatArray(sr / 2) + pcm + FloatArray(sr)
                                Thread { hotword?.selfTest(padded, sr) ?: Hotword(this@GlideService, {}, {}, {}, {}, {}).selfTest(padded, sr); tts.shutdown() }.start()
                            }
                        })
                        tts.synthesizeToFile(text, null, f, "hottest")
                    }
                    return
                }
                i.getStringExtra("q")?.let { handle(it) }
            }
        }
        debugReceiver = r
        registerReceiver(r, android.content.IntentFilter("dev.glide.assistant.ASK").apply { addAction("dev.glide.assistant.HOTTEST"); addAction("dev.glide.assistant.CLOUDTEST") },
            android.Manifest.permission.DUMP, null, RECEIVER_EXPORTED)
    }

    /** 16-bit PCM WAV → mono floats + sample rate (debug). */
    private fun readWav(f: java.io.File): Pair<FloatArray, Int> {
        val b = f.readBytes()
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val sr = bb.getInt(24)
        var p = 12
        while (p + 8 < b.size) { // find the "data" chunk
            val id = String(b, p, 4); val len = bb.getInt(p + 4)
            if (id == "data") { p += 8; break }
            p += 8 + len
        }
        val n = (b.size - p) / 2
        return FloatArray(n) { bb.getShort(p + it * 2) / 32768f } to sr
    }

    private var inOwnScreen = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName != packageName) lastEventAt = System.currentTimeMillis()
        // While Glide's own screen is open it has its own big orb, so the floating one steps aside.
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && ::bubble.isInitialized) {
            val own = event.packageName == packageName && event.className?.toString()?.endsWith("MainActivity") == true
            val other = event.packageName != packageName && event.packageName != null &&
                event.className?.toString()?.let { it.startsWith("android.widget") || it.contains("Activity") || it.contains("Window") } == true
            if (own != inOwnScreen && (own || other)) { inOwnScreen = own; bubble.setHidden(hidden || inOwnScreen || !powered) }
        }
    }

    override fun onInterrupt() { cancelJob() }

    private fun shutdown() {
        hotword?.stop(); hotword = null
        if (::reels.isInitialized) reels.stop()
        cancelJob()
        debugReceiver?.let { runCatching { unregisterReceiver(it) } }; debugReceiver = null
        if (::bubble.isInitialized) bubble.remove()
        if (::voice.isInitialized) voice.release()
        scope.cancel()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Glide"
        @Volatile var instance: GlideService? = null
            private set
    }
}
