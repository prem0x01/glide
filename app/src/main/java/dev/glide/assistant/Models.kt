package dev.glide.assistant

import android.content.Context
import java.io.File

/** Where Jarvis' thinking happens: a Gemma model on the phone, or a cloud API with the user's own key. */
enum class Provider(
    val label: String, val blurb: String, val cloud: Boolean,
    val file: String? = null, val bytes: Long = 0, val url: String? = null,
    val defaultModel: String = "", val keyHelp: String = "",
) {
    E2B("Gemma E2B · on phone", "Fast, private, works offline", false, "gemma-4-E2B-it.litertlm", 2_481_831_936L,
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"),
    E4B("Gemma E4B · on phone", "Smarter but slower and warmer · 3.5 GB", false, "gemma-4-E4B-it.litertlm", 3_486_040_064L,
        "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"),
    GEMINI("Gemini · API key", "Google's models, free tier available", true, defaultModel = "gemini-2.5-flash",
        keyHelp = "Free key: aistudio.google.com/apikey (the Gemini app itself has no API)"),
    CLAUDE("Claude · API key", "Anthropic's models, very good at following instructions", true, defaultModel = "claude-haiku-5-5",
        keyHelp = "Key: console.anthropic.com → API keys"),
    OPENAI("OpenAI · API key", "GPT models", true, defaultModel = "gpt-4o-mini",
        keyHelp = "Key: platform.openai.com → API keys"),
}

object Models {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("glide", Context.MODE_PRIVATE)

    fun provider(ctx: Context): Provider =
        runCatching { Provider.valueOf(prefs(ctx).getString("provider", "E2B")!!) }.getOrDefault(Provider.E2B)

    fun setProvider(ctx: Context, p: Provider) { prefs(ctx).edit().putString("provider", p.name).apply() }

    fun key(ctx: Context, p: Provider): String? = Secrets.get(ctx, "key_${p.name}")?.takeIf { it.isNotBlank() }
    fun setKey(ctx: Context, p: Provider, key: String?) = Secrets.put(ctx, "key_${p.name}", key?.trim().orEmpty())

    fun modelName(ctx: Context, p: Provider): String =
        prefs(ctx).getString("model_${p.name}", null)?.takeIf { it.isNotBlank() } ?: p.defaultModel
    fun setModelName(ctx: Context, p: Provider, name: String) { prefs(ctx).edit().putString("model_${p.name}", name.trim()).apply() }

    fun localFile(ctx: Context, p: Provider): File = File(ctx.getExternalFilesDir(null), p.file ?: Provider.E2B.file!!)
    /** A local model counts as present only when the whole file is there (a half download has the wrong size). */
    fun downloaded(ctx: Context, p: Provider) = !p.cloud && localFile(ctx, p).let { it.exists() && it.length() == p.bytes }

    /** Can the chosen provider answer right now? */
    fun usable(ctx: Context, p: Provider) = if (p.cloud) key(ctx, p) != null else downloaded(ctx, p)
}
