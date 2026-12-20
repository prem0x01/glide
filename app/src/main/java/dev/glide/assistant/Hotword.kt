package dev.glide.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlin.math.sqrt

/**
 * Always-on "Jarvis": one microphone stream, two tiny offline models (sherpa-onnx).
 *  - WAITING: a keyword spotter listens for "Jarvis" (also "hey/ok Jarvis").
 *  - COMMAND: the audio right after "Jarvis" goes straight into streaming speech-to-text,
 *    so "Jarvis open YouTube" works in one breath; it ends ~0.6 s after you stop talking.
 * Callbacks arrive on the main thread.
 */
class Hotword(
    private val ctx: Context,
    private val onWake: () -> Unit,
    private val onPartial: (String) -> Unit,
    private val onCommand: (String) -> Unit,
    private val onNothingHeard: () -> Unit,
    private val onLevel: (Float) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var forceCommand = false
    @Volatile private var routeChanged = false
    /** Use a connected headset's microphone (wired, USB or Bluetooth) instead of the phone's. */
    @Volatile var useHeadsetMic = true
        set(v) { field = v; routeChanged = true }
    private var thread: Thread? = null
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { routeChanged = true }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { routeChanged = true }
    }

    /** Best headset microphone available right now, or null for the phone's own mic. */
    private fun headsetInput(): AudioDeviceInfo? {
        if (!useHeadsetMic) return null
        val inputs = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        // Wired and LE Audio headsets keep full audio quality; Bluetooth SCO is the fallback.
        val order = buildList {
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET); add(AudioDeviceInfo.TYPE_USB_HEADSET)
            if (android.os.Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        }
        for (t in order) inputs.firstOrNull { it.type == t }?.let { return it }
        return null
    }

    /** Opens the mic on the right device. Bluetooth needs the "communication device" route turned on. */
    @SuppressLint("MissingPermission")
    private fun openRecorder(chunk: Int): AudioRecord? {
        val dev = headsetInput()
        val bluetooth = dev != null && (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            if (bluetooth) {
                val comm = audio.availableCommunicationDevices.firstOrNull { it.type == dev!!.type && it.address == dev.address }
                    ?: audio.availableCommunicationDevices.firstOrNull { it.type == dev!!.type }
                val ok = comm?.let { audio.setCommunicationDevice(it) } ?: false
                Log.i(TAG, "bluetooth headset mic: setCommunicationDevice=${ok} (${comm?.productName})")
            } else audio.clearCommunicationDevice()
        }
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (bluetooth) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val rec = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, chunk * 2 * 4))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        if (dev != null) rec.setPreferredDevice(dev)
        rec.startRecording()
        Log.i(TAG, "mic: ${dev?.let { "headset ${it.productName} (type ${it.type})" } ?: "phone"}, routed to ${rec.routedDevice?.let { "${it.productName} type ${it.type}" }}")
        return rec
    }

    val isRunning get() = running

    fun start(): Boolean {
        if (running) return true
        running = true
        thread = Thread({ loop() }, "glide-hotword").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    fun stop() { running = false; thread?.join(1500); thread = null }

    /** Stop hearing ourselves while Glide speaks. */
    fun pause(p: Boolean) { paused = p }

    /** Skip the wake word: take a command right now (orb tap). */
    fun listenNow() { forceCommand = true }

    sealed interface Event {
        data object Wake : Event
        data class Partial(val text: String) : Event
        data class Command(val text: String) : Event
        data object NothingHeard : Event
    }

    /**
     * The wake-word → command state machine, fed 100 ms frames. Shared by the live mic loop and
     * the self-test so both behave identically.
     */
    inner class Pipeline : AutoCloseable {
        private val kws = KeywordSpotter(ctx.assets, kwsConfig())
        private val asr = OnlineRecognizer(ctx.assets, asrConfig())
        /** Accurate whole-utterance transcription once you stop talking (Moonshine base). */
        private val moon = OfflineRecognizer(ctx.assets, moonConfig())
        private val cmdFrames = ArrayList<FloatArray>()
        private var kwsStream = kws.createStream("")
        private var kwsFed = 0L // samples fed to kwsStream since it was created/reset
        private val ring = ArrayDeque<FloatArray>() // recent audio, to replay what followed "Jarvis"
        private var ringSamples = 0
        private var primed: OnlineStream? = null
        private var cmd: OnlineStream? = null
        private var cmdAudio = 0L
        private var lastText = ""

        init { prime() }

        val inCommand get() = cmd != null

        /**
         * This streaming model ignores roughly the first second of a stream, so keep one stream
         * ready, already fed a second of silence, for the moment the wake word is heard.
         */
        private fun prime() {
            if (primed != null) return
            val s = asr.createStream("")
            s.acceptWaveform(FloatArray(SAMPLE_RATE), SAMPLE_RATE)
            while (asr.isReady(s)) asr.decode(s)
            primed = s
        }

        private fun beginCommand(replay: List<FloatArray>) {
            val s = primed ?: asr.createStream("").also { it.acceptWaveform(FloatArray(SAMPLE_RATE), SAMPLE_RATE) }
            primed = null
            for (f in replay) s.acceptWaveform(f, SAMPLE_RATE)
            while (asr.isReady(s)) asr.decode(s)
            cmd = s; cmdAudio = replay.sumOf { it.size }.toLong(); lastText = ""
            cmdFrames.clear(); cmdFrames.addAll(replay)
        }

        fun startCommandNow() { if (cmd == null) beginCommand(emptyList()) }

        fun feed(frame: FloatArray): Event? {
            val s = cmd
            if (s == null) {
                ring.addLast(frame); ringSamples += frame.size
                while (ringSamples > SAMPLE_RATE * 5 / 2) ringSamples -= ring.removeFirst().size
                kwsStream.acceptWaveform(frame, SAMPLE_RATE); kwsFed += frame.size
                while (kws.isReady(kwsStream)) kws.decode(kwsStream)
                val res = kws.getResult(kwsStream)
                if (res.keyword.isEmpty()) return null
                // Timestamps restart at each reset, so they can't be mapped onto the ring; use the word's
                // own length instead: replay the wake word plus a margin (detection fires ~0.3 s late).
                val startSec = res.timestamps.firstOrNull()
                val endSec = res.timestamps.lastOrNull()
                val wordSec = if (startSec != null && endSec != null) (endSec - startSec).coerceIn(0.2f, 1.2f) else 0.6f
                val replaySamples = ((wordSec + 1.0f) * SAMPLE_RATE).toLong().coerceAtMost(ringSamples.toLong())
                // Drop everything in the ring older than the replay window.
                var skip = (ringSamples - replaySamples).coerceAtLeast(0L)
                val replay = ArrayList<FloatArray>()
                for (f in ring) {
                    if (skip >= f.size) { skip -= f.size; continue }
                    replay.add(if (skip > 0) f.copyOfRange(skip.toInt(), f.size) else f); skip = 0
                }
                Log.i(TAG, "wake word '${res.keyword}' at ${startSec}-${endSec}s, replaying ${replay.sumOf { it.size } * 1000 / SAMPLE_RATE} ms")
                kws.reset(kwsStream); kwsFed = 0; ring.clear(); ringSamples = 0
                beginCommand(replay)
                return Event.Wake
            }
            s.acceptWaveform(frame, SAMPLE_RATE); cmdAudio += frame.size
            cmdFrames.add(frame)
            while (asr.isReady(s)) asr.decode(s)
            val raw = asr.getResult(s).text
            val text = clean(raw)
            var ev: Event? = null
            if (text != lastText && text.isNotEmpty()) { lastText = text; ev = Event.Partial(text) }
            // A pause right after "Jarvis" is normal: don't end until something beyond the wake word was said.
            val saidSomething = text.isNotEmpty()
            if ((asr.isEndpoint(s) && (saidSomething || cmdAudio > SAMPLE_RATE * 4L)) || cmdAudio > SAMPLE_RATE * 12L) return finishCommand()
            return ev
        }

        /** Flush the current command (end of test audio, or a forced stop). */
        fun finishCommand(): Event {
            val s = cmd ?: return Event.NothingHeard
            s.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE); s.inputFinished()
            while (asr.isReady(s)) asr.decode(s)
            val streamed = asr.getResult(s).text
            // The streaming model only decides when you've finished; Moonshine writes down what you said.
            val t0 = SystemClock.elapsedRealtime()
            val audio = FloatArray(cmdFrames.sumOf { it.size }).also { a -> var o = 0; for (f in cmdFrames) { f.copyInto(a, o); o += f.size } }
            cmdFrames.clear()
            if (BuildConfig.DEBUG) runCatching { dumpWav(java.io.File(ctx.cacheDir, "last_cmd.wav"), audio) }
            val accurate = runCatching {
                val os = moon.createStream()
                os.acceptWaveform(audio, SAMPLE_RATE); moon.decode(os)
                moon.getResult(os).text.also { os.release() }
            }.getOrDefault("")
            Log.i(TAG, "heard: '$accurate' (moonshine ${SystemClock.elapsedRealtime() - t0} ms for ${audio.size * 1000 / SAMPLE_RATE} ms audio; streaming had '$streamed')")
            val final = clean(accurate).ifEmpty { clean(streamed) }.ifEmpty { lastText }
            s.release(); cmd = null
            kwsStream.release(); kwsStream = kws.createStream(""); kwsFed = 0
            prime()
            return if (final.isBlank()) Event.NothingHeard else Event.Command(final)
        }

        override fun close() {
            cmd?.release(); primed?.release(); kwsStream.release(); kws.release(); asr.release(); moon.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val t0 = SystemClock.elapsedRealtime()
        val pipe = try { Pipeline() } catch (t: Throwable) {
            Log.e(TAG, "models failed to load", t); running = false; return
        }
        Log.i(TAG, "models loaded in ${SystemClock.elapsedRealtime() - t0} ms")

        val chunk = SAMPLE_RATE / 10 // 100 ms
        audio.registerAudioDeviceCallback(deviceCallback, main)
        var rec = openRecorder(chunk)
        if (rec == null) {
            Log.e(TAG, "AudioRecord failed to initialize"); running = false; pipe.close()
            audio.unregisterAudioDeviceCallback(deviceCallback); return
        }
        routeChanged = false
        Log.i(TAG, "listening for Jarvis")

        val pcm = ShortArray(chunk)
        var commandStartedAt = 0L
        var lastAudioAt = SystemClock.elapsedRealtime()   // last time we got real (non-zero) sound data
        var lastReadAt = SystemClock.elapsedRealtime()
        var peak = 0; var lastMeterAt = 0L    // last time read() returned anything
        try {
            while (running) {
                if (routeChanged && !pipe.inCommand) {
                    // Headset plugged in/out or connected: reopen the mic on the right device (after a moment to settle).
                    routeChanged = false
                    Thread.sleep(400)
                    rec?.stop(); rec?.release()
                    rec = openRecorder(chunk)
                    if (rec == null) { Log.e(TAG, "could not reopen mic"); Thread.sleep(1000); routeChanged = true; continue }
                }
                val r = rec ?: continue
                val n = r.read(pcm, 0, chunk)
                val now = SystemClock.elapsedRealtime()
                if (n <= 0) {
                    // Recorder died (route changed, mic taken by another app): reopen after a second.
                    if (now - lastReadAt > 1000 && !pipe.inCommand) {
                        Log.w(TAG, "mic returned no data for 1 s (code $n), reopening")
                        rec?.stop(); rec?.release(); rec = openRecorder(chunk); lastReadAt = now; lastAudioAt = now
                        if (rec == null) Thread.sleep(1000)
                    } else Thread.sleep(20)
                    continue
                }
                lastReadAt = now
                if (BuildConfig.DEBUG) { // loudness meter, 1 line every 2 s
                    var pk = 0; for (i in 0 until n) pk = maxOf(pk, kotlin.math.abs(pcm[i].toInt()))
                    peak = maxOf(peak, pk)
                    if (now - lastMeterAt > 2000) { Log.i(TAG, "mic level peak=$peak/32768"); peak = 0; lastMeterAt = now }
                }
                if (paused) continue
                val frame = FloatArray(n)
                var sum = 0.0
                for (i in 0 until n) { val f = pcm[i] / 32768f; frame[i] = f; sum += f * f }
                val rms = sqrt(sum / n).toFloat()
                // Exact digital silence for a long time means the system muted us (route glitch): reopen.
                if (sum > 0.0) lastAudioAt = now
                else if (now - lastAudioAt > 6000 && !pipe.inCommand) {
                    Log.w(TAG, "mic gave only zeros for 6 s, reopening")
                    rec?.stop(); rec?.release(); rec = openRecorder(chunk); lastAudioAt = now; continue
                }

                if (forceCommand) {
                    forceCommand = false
                    if (!pipe.inCommand) { pipe.startCommandNow(); commandStartedAt = SystemClock.elapsedRealtime(); main.post(onWake) }
                }
                if (pipe.inCommand) main.post { onLevel((rms * 12f).coerceIn(0f, 1f)) }

                when (val ev = pipe.feed(frame)) {
                    Event.Wake -> { commandStartedAt = SystemClock.elapsedRealtime(); main.post(onWake) }
                    is Event.Partial -> main.post { onPartial(ev.text) }
                    is Event.Command -> {
                        Log.i(TAG, "command: '${ev.text}' (${SystemClock.elapsedRealtime() - commandStartedAt} ms after wake)")
                        main.post { onCommand(ev.text) }
                    }
                    Event.NothingHeard -> main.post(onNothingHeard)
                    null -> {}
                }
            }
        } finally {
            rec?.stop(); rec?.release(); pipe.close()
            runCatching { audio.unregisterAudioDeviceCallback(deviceCallback) }
            if (android.os.Build.VERSION.SDK_INT >= 31) runCatching { audio.clearCommunicationDevice() }
            Log.i(TAG, "stopped")
        }
    }

    private fun dumpWav(f: java.io.File, x: FloatArray) {
        val bb = java.nio.ByteBuffer.allocate(44 + x.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + x.size * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(x.size * 2)
        for (v in x) bb.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        f.writeBytes(bb.array())
    }

    /** Debug: run a recording through the exact live pipeline and log what happens. */
    fun selfTest(samples: FloatArray, sampleRate: Int) {
        val x = if (sampleRate == SAMPLE_RATE) samples else resample(samples, sampleRate)
        val t0 = SystemClock.elapsedRealtime()
        Pipeline().use { p ->
            var i = 0; val chunk = SAMPLE_RATE / 10
            var woke = false
            while (i < x.size) {
                when (val ev = p.feed(x.copyOfRange(i, minOf(i + chunk, x.size)))) {
                    Event.Wake -> { woke = true; Log.i(TAG, "SELFTEST wake at ${i * 1000L / SAMPLE_RATE} ms") }
                    is Event.Command -> Log.i(TAG, "SELFTEST command '${ev.text}'")
                    Event.NothingHeard -> Log.i(TAG, "SELFTEST nothing heard")
                    else -> {}
                }
                i += chunk
            }
            if (p.inCommand) (p.finishCommand() as? Event.Command)?.let { Log.i(TAG, "SELFTEST command '${it.text}' (at end)") }
            if (!woke) Log.i(TAG, "SELFTEST no wake word")
        }
        Log.i(TAG, "SELFTEST done in ${SystemClock.elapsedRealtime() - t0} ms")
    }

    private fun resample(x: FloatArray, from: Int): FloatArray {
        val n = (x.size.toLong() * SAMPLE_RATE / from).toInt()
        return FloatArray(n) { i ->
            val pos = i.toDouble() * from / SAMPLE_RATE
            val j = pos.toInt(); val f = (pos - j).toFloat()
            if (j + 1 < x.size) x[j] * (1 - f) + x[j + 1] * f else x[x.size - 1]
        }
    }

    /** The model outputs UPPERCASE without punctuation; drop a wake word it may also have caught. */
    private fun clean(t: String): String {
        val words = t.lowercase().replace(Regex("[^a-z0-9'\\s.:-]"), " ").replace(Regex("[.]+(\\s|$)"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        // Drop the tail of the wake word: "hey"/"ok", anything that sounds like Jarvis, or a leftover
        // fragment of it ("s", "is" from "Jarvis") — only at the very start.
        var cut = 0
        while (cut < words.size && cut < 3) {
            val w = words[cut]
            val fragment = cut == 0 && w.length <= 2 && w !in setOf("i", "a", "go", "hi", "ok", "no", "up", "on", "to", "do", "me", "my")
            if (w in setOf("hey", "ok", "okay") || soundsLikeJarvis(w) || fragment) cut++ else break
        }
        return words.drop(cut).joinToString(" ")
            .replace("you tube", "youtube").replace("insta gram", "instagram").replace("what's app", "whatsapp")
            .replace("whats app", "whatsapp").replace("g mail", "gmail").replace("face book", "facebook")
    }

    private fun soundsLikeJarvis(w: String): Boolean {
        if (w.length < 4) return false
        if (Regex("^(j|ch|g|sh|d)[aeiou]?r?v[aeiou]?[sz]?e?s?$").matches(w)) return true
        return w in setOf("jarvis", "jarvas", "javis", "jervis", "jarvi", "jarviss", "service", "travis", "jarbus", "jobs")
    }

    private fun kwsConfig() = KeywordSpotterConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
        modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig("kws/encoder.onnx", "kws/decoder.onnx", "kws/joiner.onnx"),
            tokens = "kws/tokens.txt", numThreads = 1, provider = "cpu", modelType = "zipformer2",
        ),
        maxActivePaths = 4,
        keywordsFile = "kws/keywords.txt",
        keywordsScore = 2.0f,
        keywordsThreshold = 0.08f,
        numTrailingBlanks = 1,
    )

    private fun moonConfig() = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
        modelConfig = OfflineModelConfig(
            moonshine = OfflineMoonshineModelConfig(encoder = "moon/encoder_model.ort", mergedDecoder = "moon/decoder_model_merged.ort"),
            tokens = "moon/tokens.txt", numThreads = 4, provider = "cpu",
        ),
    )

    private fun asrConfig() = OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
        modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig("asr/encoder.onnx", "asr/decoder.onnx", "asr/joiner.onnx"),
            tokens = "asr/tokens.txt", numThreads = 2, provider = "cpu", modelType = "zipformer",
        ),
        endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 4.0f, 0f),   // said nothing after "Jarvis" (incl. 1 s priming): give up
            rule2 = EndpointRule(true, 0.8f, 0f),    // finished speaking: 0.8 s of silence (the model emits words a little late)
            rule3 = EndpointRule(false, 0f, 14f),    // hard cap
        ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
    )

    companion object {
        private const val TAG = "GlideHotword"
        const val SAMPLE_RATE = 16000
    }
}
