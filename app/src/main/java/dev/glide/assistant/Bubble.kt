package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The floating UI: a draggable bubble, a small reply card next to it,
 * and a ring that flashes where Glide is about to tap.
 * Everything is an accessibility overlay, so no "draw over apps" permission is needed.
 */
class Bubble(
    private val service: AccessibilityService,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit,
    private val onTyped: (String) -> Unit,
    private val onStop: () -> Unit,
    private val onMenu: (String) -> Unit = {},
) {
    enum class State { IDLE, LOADING, LISTENING, THINKING, ACTING, SLEEPING, HAPPY }

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), service.resources.displayMetrics).toInt()

    private val bubbleSize = dp(72)
    private val bubble = Orb(service)
    private val bubbleParams = overlayParams(bubbleSize, bubbleSize, focusable = false).apply {
        gravity = Gravity.TOP or Gravity.START
        x = service.resources.displayMetrics.widthPixels - bubbleSize - dp(8)
        y = service.resources.displayMetrics.heightPixels / 2
    }

    private val status = TextView(service).apply {
        setTextColor(LIGHT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        maxLines = 8
    }
    private val input = EditText(service).apply {
        hint = "Type a request…"
        setHintTextColor(Color.GRAY)
        setTextColor(LIGHT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_ACTION_SEND
        setSingleLine()
        visibility = View.GONE
        setOnEditorActionListener { v, actionId, ev ->
            val send = actionId == EditorInfo.IME_ACTION_SEND ||
                (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)
            if (send) {
                val t = v.text.toString().trim()
                v.text = ""
                hideInput()
                if (t.isNotEmpty()) onTyped(t)
            }
            send
        }
    }
    private val stopBtn = TextView(service).apply {
        text = "■ Stop"
        setTextColor(Orb.CYAN)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(6), 0, 0)
        visibility = View.GONE
        setOnClickListener { onStop() }
    }
    private val chips = ArrayList<TextView>()
    private val panel = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat(); setColor(Orb.NAVY); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 170))
        }
        elevation = dp(6).toFloat()
        addView(status); addView(input); addView(stopBtn); addView(menuRow())
        visibility = View.GONE
    }
    private val panelParams = overlayParams(dp(280), WindowManager.LayoutParams.WRAP_CONTENT, focusable = false).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val ring = RingView(service)
    private val ringParams = overlayParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, focusable = false
    ).apply { flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS }

    private var hideRunnable: Runnable? = null
    var visibleOnScreen = true
        private set

    fun show() {
        wm.addView(ring, ringParams)
        wm.addView(panel, panelParams)
        wm.addView(bubble, bubbleParams)
        installTouch()
        placePanel()
    }

    fun remove() {
        for (v in listOf(bubble, panel, ring)) runCatching { wm.removeView(v) }
    }

    /** Hide while Glide takes screenshots of nothing / to not cover what it taps. */
    fun setTheme(classic: Boolean) { bubble.classic = classic }

    fun setHidden(hidden: Boolean) {
        visibleOnScreen = !hidden
        bubble.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        if (hidden) { hideMenu(); panel.visibility = View.GONE }
    }

    fun setState(s: State) {
        bubble.mode = when (s) {
            State.IDLE -> Orb.Mode.IDLE
            State.LOADING -> Orb.Mode.LOADING
            State.LISTENING -> Orb.Mode.LISTENING
            State.THINKING -> Orb.Mode.THINKING
            State.ACTING -> Orb.Mode.ACTING
            State.SLEEPING -> Orb.Mode.SLEEPING
            State.HAPPY -> Orb.Mode.HAPPY
        }
        if (s != State.LISTENING) bubble.setLevel(0f)
        stopBtn.visibility = if (s == State.THINKING || s == State.ACTING) View.VISIBLE else View.GONE
    }

    /** Microphone loudness 0..1, drives the orb's core while listening. */
    fun setLevel(v: Float) = bubble.setLevel(v)

    private fun menuRow() = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
        setPadding(0, dp(8), 0, 0)
        tag = "menu"
        for ((id, label) in listOf("type" to "⌨️ Type", "sleep" to "😴 Sleep", "voice" to "🔊 Voice", "theme" to "🎨 Theme", "hide" to "🙈 Hide")) {
            addView(TextView(service).apply {
                text = label; tag = id
                setTextColor(Orb.TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 150)); setColor(0x33062030) }
                setOnClickListener { hideMenu(); onMenu(id) }
                chips.add(this)
            }, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        }
    }

    /** Quick menu on long-press: type, sleep/wake, voice replies, hide. */
    fun showMenu(sleeping: Boolean, voiceOn: Boolean) {
        hideRunnable?.let { panel.removeCallbacks(it) }
        status.text = Personality.skin(if (sleeping) "😴 Sleeping" else "What would you like?")
        for (c in chips) c.text = Personality.skin(when (c.tag) {
            "sleep" -> if (sleeping) "☀️ Wake" else "😴 Sleep"
            "voice" -> if (voiceOn) "🔇 Mute" else "🔊 Voice"
            "type" -> "⌨️ Type"
            "theme" -> if (Personality.classic) "🥰 Cute" else "🤖 Classic"
            else -> "🙈 Hide"
        })
        panel.findViewWithTag<View>("menu")?.visibility = View.VISIBLE
        panel.visibility = View.VISIBLE
        placePanel()
        hideRunnable = Runnable { hideMenu(); if (input.visibility != View.VISIBLE) panel.visibility = View.GONE }
        panel.postDelayed(hideRunnable, 6000)
    }

    fun hideMenu() { panel.findViewWithTag<View>("menu")?.visibility = View.GONE }

    /** Show text in the card. autoHideMs = 0 keeps it up. */
    fun say(text: String, autoHideMs: Long = 0, force: Boolean = false) {
        if (!visibleOnScreen && !force) return
        hideRunnable?.let { panel.removeCallbacks(it) }
        hideMenu()
        status.text = Personality.skin(text)
        panel.visibility = View.VISIBLE
        placePanel()
        if (autoHideMs > 0) {
            hideRunnable = Runnable { if (input.visibility != View.VISIBLE) panel.visibility = View.GONE }
            panel.postDelayed(hideRunnable, autoHideMs)
        }
    }

    fun hidePanel() { panel.visibility = View.GONE }

    fun showInput() {
        status.text = "What should I do?"
        panel.visibility = View.VISIBLE
        input.visibility = View.VISIBLE
        panelParams.flags = panelParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        placePanel()
        input.requestFocus()
        input.postDelayed({
            (service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
    }

    fun hideInput() {
        input.visibility = View.GONE
        (service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
        panelParams.flags = panelParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        placePanel()
    }

    /** Flash a ring where we're about to tap, like a finger pointing. */
    fun pointAt(x: Int, y: Int) = ring.flash(x.toFloat(), y.toFloat())

    private fun placePanel() {
        val w = service.resources.displayMetrics.widthPixels
        val onRight = bubbleParams.x > w / 2
        panelParams.x = if (onRight) (bubbleParams.x - dp(280) - dp(8)).coerceAtLeast(dp(4))
        else bubbleParams.x + bubbleSize + dp(8)
        panelParams.y = (bubbleParams.y - dp(10)).coerceAtLeast(dp(24))
        if (panel.isAttachedToWindow) wm.updateViewLayout(panel, panelParams)
    }

    private fun installTouch() {
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false; var longFired = false
        val longPress = Runnable { if (!moved) { longFired = true; onLongPress() } }
        bubble.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = bubbleParams.x; startY = bubbleParams.y
                    moved = false; longFired = false
                    v.postDelayed(longPress, 450)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > dp(8) || abs(dy) > dp(8))) { moved = true; v.removeCallbacks(longPress) }
                    if (moved) {
                        bubbleParams.x = (startX + dx).toInt(); bubbleParams.y = (startY + dy).toInt()
                        wm.updateViewLayout(bubble, bubbleParams); placePanel()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    if (moved) snapToEdge()
                    else if (!longFired && e.actionMasked == MotionEvent.ACTION_UP) onTap()
                }
            }
            true
        }
    }

    private fun snapToEdge() {
        val w = service.resources.displayMetrics.widthPixels
        val target = if (bubbleParams.x + bubbleSize / 2 > w / 2) w - bubbleSize - dp(8) else dp(8)
        ValueAnimator.ofInt(bubbleParams.x, target).apply {
            duration = 180
            addUpdateListener {
                bubbleParams.x = it.animatedValue as Int
                if (bubble.isAttachedToWindow) { wm.updateViewLayout(bubble, bubbleParams); placePanel() }
            }
            start()
        }
    }

    private fun overlayParams(w: Int, h: Int, focusable: Boolean) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        (if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    private class RingView(ctx: Context) : FrameLayout(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 8f; color = Orb.CYAN
        }
        private var cx = -1f; private var cy = -1f; private var r = 0f; private var alpha = 0
        init { setWillNotDraw(false) }

        fun flash(x: Float, y: Float) {
            cx = x; cy = y
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 450
                addUpdateListener {
                    val f = it.animatedValue as Float
                    r = 24f + 70f * f; alpha = (255 * (1 - f)).toInt(); invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (cx < 0 || alpha <= 0) return
            paint.alpha = alpha
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawCircle(cx, cy, r * 0.55f, paint) // double ring, HUD style
        }
    }

    companion object {
        // JARVIS blue.
        val YELLOW = Orb.CYAN // accent (name kept for callers)
        val DARK = 0xFF050B12.toInt()
        val LIGHT = Orb.TEXT
    }
}
