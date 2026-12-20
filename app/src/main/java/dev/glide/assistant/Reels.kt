package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object Gestures {
    /** up = true moves to the next item (finger goes up). */
    fun swipe(service: AccessibilityService, up: Boolean) {
        val dm = service.resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val (y1, y2) = if (up) dm.heightPixels * 0.72f to dm.heightPixels * 0.22f else dm.heightPixels * 0.28f to dm.heightPixels * 0.78f
        val p = Path().apply { moveTo(x, y1); lineTo(x, y2) }
        service.dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 180)).build(), null, null
        )
    }
}

/**
 * Hands-free Reels / Shorts: opens the feed, moves to the next one every N seconds, and skips
 * ads as soon as they appear. No model involved, so it never gets confused by what's playing.
 * Stops on "stop", or when you leave the app yourself.
 */
class Reels(private val service: AccessibilityService, private val apps: AppIndex, private val scope: CoroutineScope) {

    enum class Target(val label: String, val pkg: String) {
        INSTAGRAM_REELS("Instagram reels", "com.instagram.android"),
        YOUTUBE_SHORTS("YouTube Shorts", "com.google.android.youtube"),
    }

    private var job: Job? = null
    @Volatile private var lastSwipeAt = 0L
    val isRunning get() = job?.isActive == true

    fun start(target: Target, everySeconds: Int) {
        stop()
        job = scope.launch {
            open(target)
            lastSwipeAt = System.currentTimeMillis()
            var awaySince = 0L
            var adSince = 0L
            var lastFeedCheck = System.currentTimeMillis()
            while (isActive) {
                delay(400)
                // Every few seconds, make sure we're still on the Reels/Shorts tab (not the home feed).
                if (System.currentTimeMillis() - lastFeedCheck > 3000) {
                    lastFeedCheck = System.currentTimeMillis()
                    if (service.rootInActiveWindow?.packageName?.toString() == target.pkg && !isReelsShowing()) ensureFeed(target)
                }
                val fg = service.rootInActiveWindow?.packageName?.toString()
                if (fg != target.pkg) {
                    // Left the app (or a dialog is up): give it a moment, then stop.
                    if (awaySince == 0L) awaySince = System.currentTimeMillis()
                    if (System.currentTimeMillis() - awaySince > 4000) { Log.i(TAG, "left ${target.pkg}, stopping"); break }
                    continue
                }
                awaySince = 0L
                val now = System.currentTimeMillis()
                if (isAd()) {
                    if (adSince == 0L) adSince = now
                    if (now - adSince > 900) { Log.i(TAG, "skipping ad"); swipeNow(true); adSince = 0L }
                    continue
                }
                adSince = 0L
                if (now - lastSwipeAt >= everySeconds * 1000L) swipeNow(true)
            }
        }
    }

    /** Manual next/previous while running; resets the timer. */
    fun next(forward: Boolean): Boolean {
        if (!isRunning) return false
        swipeNow(forward); return true
    }

    fun stop() { job?.cancel(); job = null }

    private fun swipeNow(forward: Boolean) {
        Gestures.swipe(service, forward)
        lastSwipeAt = System.currentTimeMillis()
    }

    private suspend fun open(target: Target) {
        when (target) {
            Target.INSTAGRAM_REELS -> {
                if (!openUri("https://www.instagram.com/reels/", target.pkg)) apps.find("Instagram")?.let { apps.launch(it) }
                waitFor(target.pkg)
                delay(1200)
                ensureFeed(target)
            }
            Target.YOUTUBE_SHORTS -> {
                if (!openUri("https://www.youtube.com/shorts", target.pkg)) apps.find("YouTube")?.let { apps.launch(it) }
                waitFor(target.pkg)
                delay(1200)
                ensureFeed(target)
            }
        }
        delay(800)
    }

    private val tabLabel get() = mapOf(Target.INSTAGRAM_REELS to "Reels", Target.YOUTUBE_SHORTS to "Shorts")

    /** Make sure the Reels/Shorts tab is the one showing; tap it if not. */
    private suspend fun ensureFeed(target: Target) {
        repeat(3) { attempt ->
            val showing = isReelsShowing()
            Log.i(TAG, "ensureFeed attempt $attempt: showing=$showing")
            if (showing) return
            val clicked = clickByLabel(listOf(tabLabel.getValue(target)))
            Log.i(TAG, "clicked ${tabLabel.getValue(target)} tab: $clicked")
            delay(900)
        }
    }

    private fun openUri(url: String, pkg: String) = try {
        service.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    private suspend fun waitFor(pkg: String) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 5000 && service.rootInActiveWindow?.packageName?.toString() != pkg) delay(80)
    }

    /** True when the bottom Reels/Shorts tab (the clickable one) is the selected tab. */
    private fun isReelsShowing(): Boolean {
        val tab = findNode { n ->
            val d = (n.contentDescription ?: n.text)?.toString() ?: return@findNode false
            (d.equals("Reels", true) || d.equals("Shorts", true)) && n.isClickable
        } ?: return true // no tab bar visible: we're already in a full-screen reel
        return tab.isSelected
    }

    private fun clickByLabel(labels: List<String>): Boolean {
        val n = findNode { node ->
            val d = (node.contentDescription ?: node.text)?.toString() ?: return@findNode false
            labels.any { d.equals(it, true) }
        } ?: return false
        var c: AccessibilityNodeInfo? = n
        while (c != null) { if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; c = c.parent }
        return false
    }

    /** Ad markers Instagram and YouTube put on sponsored items. */
    private fun isAd(): Boolean {
        val hit = findNode { n ->
            if (!n.isVisibleToUser) return@findNode false
            val t = (n.text ?: n.contentDescription)?.toString()?.trim() ?: return@findNode false
            AD_MARKERS.any { t.equals(it, ignoreCase = true) } || t.startsWith("Sponsored", true) || t.startsWith("Ad ·") || t.startsWith("Ad •")
        } ?: return false
        Log.i(TAG, "ad marker: '${hit.text ?: hit.contentDescription}'")
        return true
    }

    private fun findNode(pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < 2000) {
            val (n, depth) = stack.removeLast()
            visited++
            if (pred(n)) return n
            if (depth < 40) for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it to depth + 1) }
        }
        return null
    }

    companion object {
        private const val TAG = "GlideReels"
        private val AD_MARKERS = listOf("Sponsored", "Ad", "Paid partnership", "Promoted", "Shop now", "Install now", "Learn more")
    }
}
