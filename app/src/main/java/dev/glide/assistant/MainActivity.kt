package dev.glide.assistant

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/** Home screen of the app: a big friendly orb to wake/sleep Jarvis, a few switches, and setup help. */
class MainActivity : Activity() {

    private lateinit var orb: Orb
    private lateinit var headline: TextView
    private lateinit var sub: TextView
    private lateinit var setup: LinearLayout
    private lateinit var voiceSwitch: Switch
    private lateinit var headsetSwitch: Switch
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("glide", MODE_PRIVATE) }
    private val refresher = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(14))
        background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0xFF0B1B28.toInt()); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 70)) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) }
    }
    private fun text(t: String, sp: Float, color: Int = Orb.TEXT, bold: Boolean = false) = TextView(this).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun pill(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Orb.DARKTEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(Orb.CYAN) }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        orb = Orb(this).apply {
            mode = Orb.Mode.IDLE
            layoutParams = LinearLayout.LayoutParams(dp(190), dp(190)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(10) }
            setOnClickListener { onOrbTap() }
        }
        headline = text("", 22f, Orb.CYAN, true).apply { gravity = Gravity.CENTER }
        sub = text("", 14f, Orb.withAlpha(Orb.TEXT, 190)).apply { gravity = Gravity.CENTER }

        setup = card()
        powerBtn = pill("") { togglePower() }
        voiceSwitch = Switch(this).apply {
            text = "🔊  Spoken replies"; setTextColor(Orb.TEXT)
            setOnCheckedChangeListener { _, on -> GlideService.instance?.setVoice(on) ?: prefs.edit().putBoolean("voice_mode", on).apply() }
        }
        headsetSwitch = Switch(this).apply {
            text = "🎧  Use headset mic when connected"; setTextColor(Orb.TEXT)
            setOnCheckedChangeListener { _, on -> GlideService.instance?.setHeadsetMic(on) ?: prefs.edit().putBoolean("headset_mic", on).apply() }
        }
        classicBtn = themeChoice("🤖  Classic") { chooseTheme(true) }
        cuteBtn = themeChoice("🥰  Cute") { chooseTheme(false) }
        val themeCard = card().apply {
            addView(text("Theme", 13f, Orb.CYAN, true))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
                addView(classicBtn, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
                addView(cuteBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
            })
            addView(text("Classic: a glowing HUD core and plain text.  Cute: a little face, emoji and friendly replies.", 12f, Orb.withAlpha(Orb.TEXT, 170)).apply { setPadding(0, dp(8), 0, 0) })
        }
        brain = BrainCard(this) { GlideService.instance?.applyModel() }
        val options = card().apply {
            addView(text("Settings", 13f, Orb.CYAN, true))
            addView(voiceSwitch, LinearLayout.LayoutParams(-1, dp(48)))
            addView(headsetSwitch, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val tryCard = card().apply {
            addView(text("Try saying", 13f, Orb.CYAN, true))
            for (line in listOf(
                "“Hey Jarvis, open YouTube and search lofi”", "“Jarvis, open Instagram and scroll reels”",
                "“Jarvis, set a timer for 10 minutes”", "“Jarvis, go to sleep” 😴  ·  “hide yourself” 🙈",
                "“Jarvis, activate voice mode” 🔊",
            )) addView(text(line, 14f).apply { setPadding(0, dp(6), 0, 0) })
        }
        val tips = card().apply {
            addView(text("Wake or sleep Jarvis anytime", 13f, Orb.CYAN, true))
            addView(text("• Tap the big orb here, or the orb floating on your screen\n• Say “Jarvis, go to sleep” (mic goes off)\n• Pull down Quick Settings and tap the Jarvis tile\n• Hold the floating orb for a quick menu", 14f).apply { setPadding(0, dp(6), 0, 0) })
            addView(pill("Add Jarvis tile to Quick Settings") { addTile() })
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Orb.DARK)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(34), dp(20), dp(30))
                addView(text("Glide", 30f, Orb.CYAN, true).apply { gravity = Gravity.CENTER })
                addView(orb); addView(headline); addView(sub); addView(powerBtn)
                addView(setup); addView(brain); addView(themeCard); addView(options); addView(tryCard); addView(tips)
            })
        })
    }

    private lateinit var powerBtn: Button
    private lateinit var brain: BrainCard

    private fun togglePower() {
        val svc = GlideService.instance
        if (svc == null) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return }
        if (svc.isPowered) svc.powerOff() else svc.powerOn()
        refresh()
    }

    private lateinit var classicBtn: Button
    private lateinit var cuteBtn: Button

    private fun themeChoice(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setOnClickListener { onClick() }
    }

    private fun styleThemeButtons(classic: Boolean) {
        for ((b, selected) in listOf(classicBtn to classic, cuteBtn to !classic)) {
            b.setTextColor(if (selected) Orb.DARKTEXT else Orb.TEXT)
            b.background = GradientDrawable().apply {
                cornerRadius = dp(23).toFloat()
                if (selected) setColor(Orb.CYAN) else { setColor(0x22062030); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 150)) }
            }
        }
    }

    private fun chooseTheme(classic: Boolean) {
        prefs.edit().putString("theme", if (classic) "classic" else "cute").apply()
        GlideService.instance?.setTheme(classic)
        orb.classic = classic; Personality.classic = classic
        refresh()
    }

    private fun onOrbTap() {
        val svc = GlideService.instance
        if (svc == null) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return }
        svc.toggleListening() // when switched off, this turns everything back on
        refresh()
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, GlideTile::class.java), "Jarvis", Icon.createWithResource(this, R.drawable.ic_tile), mainExecutor,
            ) { }
        } else {
            sub.text = "Swipe down twice, tap the ✏️ edit icon, and drag “Jarvis” into your tiles."
        }
    }

    override fun onResume() {
        super.onResume()
        GlideService.instance?.let { if (it.isHidden) it.show() } // opening the app always brings a hidden orb back
        ui.post(refresher)
    }
    override fun onPause() { ui.removeCallbacks(refresher); super.onPause() }

    private fun refresh() {
        val svc = GlideService.instance
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val modelOk = Models.usable(this, Models.provider(this))
        brain.tick()
        val classic = prefs.getString("theme", "cute") == "classic"
        orb.classic = classic; Personality.classic = classic
        styleThemeButtons(classic)

        powerBtn.visibility = if (svc == null) View.GONE else View.VISIBLE
        if (svc != null) {
            powerBtn.text = if (svc.isPowered) "⏻  Turn off completely" else "⏻  Turn on"
            powerBtn.background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                if (svc.isPowered) { setColor(0x22062030); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 150)) } else setColor(Orb.CYAN)
            }
            powerBtn.setTextColor(if (svc.isPowered) Orb.TEXT else Orb.DARKTEXT)
        }
        when {
            svc != null && !svc.isPowered -> { orb.mode = Orb.Mode.SLEEPING; headline.text = Personality.skin("Off ⏻"); sub.text = "Mic and model are off and memory is free. Tap to turn on." }
            svc == null -> { orb.mode = Orb.Mode.SLEEPING; headline.text = Personality.skin("Not running"); sub.text = "Turn Glide on in Accessibility, then I can listen." }
            !svc.isAwake -> { orb.mode = Orb.Mode.SLEEPING; headline.text = Personality.skin("Sleeping 😴"); sub.text = "Tap the orb to wake me up." }
            !micOk -> { orb.mode = Orb.Mode.IDLE; headline.text = Personality.skin("I can't hear you 🙉"); sub.text = "Allow the microphone below." }
            else -> { orb.mode = Orb.Mode.IDLE; headline.text = Personality.skin("Listening 👂"); sub.text = "Say “Hey Jarvis”, or tap the orb to sleep." }
        }

        voiceSwitch.setOnCheckedChangeListener(null); headsetSwitch.setOnCheckedChangeListener(null)
        voiceSwitch.isChecked = svc?.isVoiceOn ?: prefs.getBoolean("voice_mode", false)
        headsetSwitch.isChecked = prefs.getBoolean("headset_mic", true)
        voiceSwitch.setOnCheckedChangeListener { _, on -> GlideService.instance?.setVoice(on) ?: prefs.edit().putBoolean("voice_mode", on).apply() }
        headsetSwitch.setOnCheckedChangeListener { _, on -> GlideService.instance?.setHeadsetMic(on) ?: prefs.edit().putBoolean("headset_mic", on).apply() }

        // Setup checklist: only shown while something is missing.
        setup.removeAllViews()
        val todo = !micOk || svc == null || !modelOk
        setup.visibility = if (todo) View.VISIBLE else View.GONE
        if (todo) {
            setup.addView(text("Let's get you set up ✨", 13f, Orb.CYAN, true))
            if (!micOk) setup.addView(pill("1. Allow microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })
            if (svc == null) setup.addView(pill("2. Turn on Glide in Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            if (!modelOk) setup.addView(text("No brain ready yet. Pick one in the Brain card below: download a Gemma model, or add an API key.", 13f).apply { setPadding(0, dp(8), 0, 0) })
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        GlideService.instance?.let { if (it.isAwake) it.startHotword() } // mic just got allowed: start listening now
        refresh()
    }
}
