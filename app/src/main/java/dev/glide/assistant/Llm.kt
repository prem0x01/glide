package dev.glide.assistant

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Gemma 4 on the phone via LiteRT-LM, tuned for short commands:
 *  - The system prompt is prefilled ONCE into a base conversation; every request runs on a
 *    clone of it, so each step only pays for the new text (the screen), not the instructions.
 *  - Speculative decoding (the model ships a draft head) for faster token generation.
 *  - Streaming with an early stop at the first newline: we only ever need one command line.
 */
object Llm {
    const val MODEL_FILE = "gemma-4-E2B-it.litertlm"
    private const val TAG = "GlideLlm"

    @Volatile private var engine: Engine? = null
    @Volatile private var base: Conversation? = null
    @Volatile private var baseSystem: String? = null
    @Volatile private var current: Conversation? = null
    @Volatile var backendName: String = "-"
        private set
    @Volatile var lastError: String? = null
        private set
    /** Off: measured on a Dimensity 8300 it was sometimes faster but often 3–4 s slower. */
    var speculative = false

    /** Set while a cloud model is the brain (no local engine is loaded then). */
    @Volatile private var cloudProvider: Provider? = null
    @Volatile private var cloudSystem: String? = null
    @Volatile private var appCtx: Context? = null

    val isReady get() = engine != null || (cloudProvider != null && cloudSystem != null)

    fun modelFile(ctx: Context): File = Models.localFile(ctx, Models.provider(ctx).takeIf { !it.cloud } ?: Provider.E2B)

    /** Blocking; call off the main thread. Tries the GPU first, then the CPU. */
    @Synchronized
    fun load(ctx: Context, system: String): Boolean {
        val chosen = Models.provider(ctx)
        appCtx = ctx.applicationContext
        if (chosen.cloud) {
            // Cloud brain: nothing to load into memory, just remember what to send.
            runCatching { engine?.close() }; engine = null; base = null
            cloudSystem = system; cloudProvider = chosen
            lastError = if (Models.key(ctx, chosen) == null) "No ${chosen.label.substringBefore(" ·")} API key saved" else null
            return lastError == null
        }
        cloudProvider = null
        if (engine != null) return true
        val f = modelFile(ctx)
        if (!Models.downloaded(ctx, chosen) && !f.exists()) {
            lastError = "Model not found at ${f.absolutePath}"
            return false
        }
        for ((name, backend) in listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())) {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val e = Engine(EngineConfig(modelPath = f.absolutePath, backend = backend, cacheDir = ctx.cacheDir.path))
                e.initialize()
                engine = e
                backendName = name
                Log.i(TAG, "loaded on $name in ${SystemClock.elapsedRealtime() - t0} ms")
                prepare(system)
                // Warm-up so the first real request doesn't pay for kernel setup.
                runCatching { ask("Request: say hi\nNext command:") }
                lastError = null
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "$name backend failed", t)
                lastError = "$name: ${t.message}"
                runCatching { engine?.close() }
                engine = null
            }
        }
        return false
    }

    /** Frees the model and its memory (about 2.5 GB). Call off the main thread; [load] brings it back. */
    @Synchronized
    fun unload() {
        runCatching { current?.close() }; current = null
        runCatching { base?.close() }; base = null
        runCatching { engine?.close() }; engine = null
        backendName = "-"
        cloudProvider = null
        Log.i(TAG, "model unloaded")
    }

    /** Example exchanges prefilled after the system prompt. */
    var examples: List<Pair<String, String>> = emptyList()

    private fun config(system: String, prefill: Boolean, spec: Boolean) = ConversationConfig(
        systemInstruction = Contents.of(system),
        initialMessages = examples.flatMap { (u, m) -> listOf(Message.user(u), Message.model(m)) },
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
        prefillPrefaceOnInit = prefill,
        maxOutputToken = 64,
        thinkingConfig = ThinkingConfig(false, 0),
        speculativeDecodingConfig = SpeculativeDecodingConfig(if (spec) SpeculativeDecodingMode.ON else SpeculativeDecodingMode.OFF),
    )

    /** (Re)build the base conversation with the system prompt already prefilled. */
    @Synchronized
    fun prepare(system: String) {
        val e = engine ?: return
        if (base != null && baseSystem == system) return
        runCatching { base?.close() }
        val t0 = SystemClock.elapsedRealtime()
        base = try {
            e.createConversation(config(system, prefill = true, spec = speculative))
        } catch (t: Throwable) {
            Log.w(TAG, "speculative decoding unavailable, falling back", t)
            speculative = false
            e.createConversation(config(system, prefill = true, spec = false))
        }
        baseSystem = system
        Log.i(TAG, "system prompt prefilled in ${SystemClock.elapsedRealtime() - t0} ms (spec=$speculative)")
    }

    /**
     * One command for one prompt, on a clone of the prefilled base. Blocking.
     * Stops generating at the first complete line unless [fullReply] is set.
     */
    fun ask(prompt: String, fullReply: Boolean = false): String {
        cloudProvider?.let { p ->
            val t = SystemClock.elapsedRealtime()
            return Cloud.ask(appCtx!!, p, cloudSystem!!, prompt, fullReply).also {
                Log.i(TAG, "cloud ask ${p.name} in ${SystemClock.elapsedRealtime() - t} ms")
            }
        }
        val b = base ?: error("model not loaded")
        val t0 = SystemClock.elapsedRealtime()
        val c = b.clone()
        val tClone = SystemClock.elapsedRealtime() - t0
        current = c
        val sb = StringBuilder()
        var firstTokenAt = 0L
        try {
            runBlocking {
                c.sendMessageStream(prompt)
                    .takeWhile { m ->
                        if (m.finishReason != null) return@takeWhile false
                        if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                        sb.append(m.toString())
                        // One command line is all we need; stop as soon as it is complete.
                        fullReply || sb.trimStart().indexOf('\n') < 0
                    }
                    .collect {}
            }
        } catch (t: Throwable) {
            if (sb.isEmpty()) throw t // a real failure, not our early stop
        } finally {
            runCatching { c.cancelProcess() }
            runCatching { c.close() }
            current = null
        }
        val reply = sb.toString().trim()
        val total = SystemClock.elapsedRealtime() - t0
        Log.i(
            TAG, "ask: ${prompt.length} chars, clone ${tClone} ms, first token ${if (firstTokenAt > 0) firstTokenAt - t0 else -1} ms, " +
                "total $total ms → '${reply.take(80)}'"
        )
        return reply
    }

    fun cancel() {
        Cloud.cancel()
        runCatching { current?.cancelProcess() }
    }

    /** Debug: score preface variants (system prompt × examples) on correctness and speed. */
    @Synchronized
    fun benchPrompts(variants: List<Triple<String, String, List<Pair<String, String>>>>, cases: List<Pair<String, Regex>>) {
        val keepSys = baseSystem ?: return
        val keepEx = examples
        for ((name, sys, ex) in variants) {
            runCatching { base?.close() }; base = null; baseSystem = null
            examples = ex
            val t0 = SystemClock.elapsedRealtime()
            prepare(sys)
            val tPrep = SystemClock.elapsedRealtime() - t0
            ask(cases.first().first) // warm
            var ok = 0; var ms = 0L
            for ((prompt, want) in cases) {
                val t = SystemClock.elapsedRealtime()
                val out = ask(prompt)
                ms += SystemClock.elapsedRealtime() - t
                val good = want.containsMatchIn(out)
                if (good) ok++
                Log.i(TAG, "PB [$name] ${if (good) "OK " else "BAD"} '${out.take(45)}'  want /${want.pattern}/")
            }
            Log.i(TAG, "PB [$name] score $ok/${cases.size}, avg ${ms / cases.size} ms, preface ${tPrep} ms")
        }
        runCatching { base?.close() }; base = null; baseSystem = null
        examples = keepEx
        prepare(keepSys)
        Log.i(TAG, "PB finished")
    }
}
