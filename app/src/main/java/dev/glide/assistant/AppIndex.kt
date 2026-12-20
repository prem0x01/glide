package dev.glide.assistant

import android.content.Context
import android.content.Intent

/** Launchable apps by name, so "open WhatsApp" is instant and needs no screen hunting. */
class AppIndex(private val ctx: Context) {
    data class App(val label: String, val pkg: String)

    private var apps: List<App> = emptyList()

    fun refresh() {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        apps = pm.queryIntentActivities(intent, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
    }

    fun find(name: String): App? {
        if (apps.isEmpty()) refresh()
        val q = norm(name)
        if (q.isEmpty()) return null
        return apps.firstOrNull { norm(it.label) == q }
            ?: apps.firstOrNull { norm(it.label).startsWith(q) }
            ?: apps.firstOrNull { norm(it.label).contains(q) }
            ?: apps.firstOrNull { q.contains(norm(it.label)) && norm(it.label).length >= 4 }
            ?: apps.firstOrNull { it.pkg.lowercase().contains(q.replace(" ", "")) }
    }

    /** The app a request names, longest name first ("YouTube Music" beats "YouTube"). */
    fun mentionedIn(request: String): App? {
        if (apps.isEmpty()) refresh()
        val words = " " + norm(request) + " "
        return apps
            .filter { it.pkg != ctx.packageName }
            .map { it to norm(it.label) }
            .filter { (_, l) -> l.length >= 3 && words.contains(" $l ") }
            .maxByOrNull { (_, l) -> l.length }?.first
    }

    fun launch(app: App) {
        ctx.packageManager.getLaunchIntentForPackage(app.pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ctx.startActivity(it)
        }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
}
