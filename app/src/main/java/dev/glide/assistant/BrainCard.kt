package dev.glide.assistant

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Settings card: choose the model Jarvis thinks with, add API keys, download the bigger on-phone model. */
class BrainCard(private val a: Activity, private val onSwitched: () -> Unit) : LinearLayout(a) {

    private val ui = Handler(Looper.getMainLooper())
    private val rows = HashMap<Provider, TextView>()
    private val detail = LinearLayout(a).apply { orientation = VERTICAL }
    private var viewing: Provider? = null
    private var progressView: TextView? = null
    private var downloadBtn: Button? = null
    private var mobileBtn: Button? = null
    private val prefs = a.getSharedPreferences("glide", Context.MODE_PRIVATE)

    private fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()
    private fun label(t: String, sp: Float, color: Int = Orb.TEXT, bold: Boolean = false) = TextView(a).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun button(t: String, filled: Boolean = true, onClick: () -> Unit) = Button(a).apply {
        text = t; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(if (filled) Orb.DARKTEXT else Orb.TEXT)
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            if (filled) setColor(Orb.CYAN) else { setColor(0x22062030); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 150)) }
        }
        setOnClickListener { onClick() }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
    }
    private fun field(hint: String, value: String, secret: Boolean) = EditText(a).apply {
        setText(value); this.hint = hint; setSingleLine(); setTextColor(Orb.TEXT); setHintTextColor(Orb.withAlpha(Orb.TEXT, 110))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0x33062030); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 90)) }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(14))
        background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0xFF0B1B28.toInt()); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, 70)) }
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) }
        addView(label("Brain: what Jarvis thinks with", 13f, Orb.CYAN, true))
        for (p in Provider.values()) {
            val row = label("", 15f).apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { show(p) }
                layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            rows[p] = row; addView(row)
        }
        addView(detail)
        tick()
    }

    private fun active() = Models.provider(a)

    /** Refresh the list (which one is in use, what's ready) and any download progress. Cheap; called every second. */
    fun tick() {
        for ((p, row) in rows) {
            val inUse = p == active()
            val state = when {
                inUse -> "✓ in use"
                Models.usable(a, p) -> "ready"
                p.cloud -> "needs key"
                else -> "needs download"
            }
            row.text = "${p.label}   ·   $state\n${p.blurb}"
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            row.setTextColor(if (inUse) Orb.DARKTEXT else Orb.TEXT)
            row.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                if (inUse) setColor(Orb.CYAN) else { setColor(0x22062030); setStroke(dp(1), Orb.withAlpha(Orb.CYAN, if (viewing == p) 220 else 90)) }
            }
        }
        updateDownload()
    }

    private fun use(p: Provider) {
        Models.setProvider(a, p)
        onSwitched()
        tick()
        show(p)
    }

    private fun show(p: Provider) {
        viewing = p; detail.removeAllViews(); progressView = null; downloadBtn = null; mobileBtn = null
        tick()
        if (p.cloud) showCloud(p) else showLocal(p)
    }

    private fun showCloud(p: Provider) {
        val name = p.label.substringBefore(" ·")
        detail.addView(label(p.keyHelp, 12f, Orb.withAlpha(Orb.TEXT, 170)).apply { setPadding(0, dp(10), 0, 0) })
        val key = field(if (Models.key(a, p) != null) "Key saved (paste a new one to replace)" else "Paste API key", "", true)
        val model = field("Model name", Models.modelName(a, p), false)
        val status = label("", 13f).apply { setPadding(0, dp(8), 0, 0) }
        detail.addView(key); detail.addView(model)
        detail.addView(label("⚠️ With $name selected, your commands and the text on your screen are sent to $name's servers. Local Gemma keeps everything on the phone.", 12f, Orb.withAlpha(Orb.TEXT, 170)).apply { setPadding(0, dp(8), 0, 0) })
        detail.addView(status)
        detail.addView(button(if (active() == p) "Test and save" else "Test, save and use") {
            val typed = key.text.toString().trim()
            val k = typed.ifEmpty { Models.key(a, p) ?: "" }
            if (k.isEmpty()) { status.text = "Paste your $name API key first."; return@button }
            val m = model.text.toString().trim().ifEmpty { p.defaultModel }
            status.text = "Testing…"
            Thread {
                val err = Cloud.test(p, k, m)
                a.runOnUiThread {
                    if (err != null) { status.text = "❌ $err" } else {
                        Models.setKey(a, p, k); Models.setModelName(a, p, m)
                        key.setText(""); status.text = "✅ Works. Now using $name."
                        use(p); status.text = "✅ Works. Now using $name."
                    }
                }
            }.start()
        })
        if (Models.key(a, p) != null) detail.addView(button("Remove saved key", filled = false) {
            Models.setKey(a, p, null)
            if (active() == p) { Models.setProvider(a, Provider.E2B); onSwitched() }
            show(p)
        })
    }

    private fun showLocal(p: Provider) {
        detail.addView(label("Runs fully on your phone. Nothing leaves it.", 12f, Orb.withAlpha(Orb.TEXT, 170)).apply { setPadding(0, dp(10), 0, 0) })
        when {
            Models.downloaded(a, p) -> if (active() != p) detail.addView(button("Use ${p.label.substringBefore(" ·")}") { use(p) })
            else -> {
                progressView = label("", 13f).apply { setPadding(0, dp(8), 0, 0) }
                detail.addView(progressView)
                val gb = String.format("%.1f", p.bytes / 1e9)
                downloadBtn = button("Download ($gb GB) on Wi-Fi") { startDownload(p, mobileData = false) }
                mobileBtn = button("Download using mobile data", filled = false) { startDownload(p, mobileData = true) }
                detail.addView(downloadBtn); detail.addView(mobileBtn)
                updateDownload()
            }
        }
    }

    private fun dm() = a.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun startDownload(p: Provider, mobileData: Boolean) {
        val dir = a.getExternalFilesDir(null)!!
        if (dir.usableSpace < p.bytes * 11 / 10) { progressView?.text = "Not enough free space (need ${p.bytes / 1_000_000_000 + 1} GB)."; return }
        prefs.getLong("dl_${p.name}", -1).takeIf { it >= 0 }?.let { runCatching { dm().remove(it) } } // drop an earlier queued/stuck request
        Models.localFile(a, p).delete() // a half-finished file would make the download manager rename the new one
        val id = dm().enqueue(
            DownloadManager.Request(Uri.parse(p.url)).setTitle("Glide: ${p.label.substringBefore(" ·")}")
                .setDestinationInExternalFilesDir(a, null, p.file)
                .setAllowedOverMetered(mobileData)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED),
        )
        prefs.edit().putLong("dl_${p.name}", id).apply()
        updateDownload()
    }

    private fun updateDownload() {
        val p = viewing ?: return
        val pv = progressView ?: return
        if (p.cloud) return
        if (Models.downloaded(a, p)) { show(p); return }
        val id = prefs.getLong("dl_${p.name}", -1)
        var text = "Not downloaded yet."
        var running = false
        if (id >= 0) dm().query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) {
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                when (status) {
                    DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING -> { running = true; text = "Downloading… ${done * 100 / p.bytes}%  (${done / 1_000_000} of ${p.bytes / 1_000_000} MB)" }
                    DownloadManager.STATUS_PAUSED -> { running = true; text = "Paused (waiting for a connection or Wi-Fi)… ${done * 100 / p.bytes}%" }
                    DownloadManager.STATUS_FAILED -> text = "Download failed. Tap to try again."
                }
            }
        }
        pv.text = text
        downloadBtn?.visibility = if (running) View.GONE else View.VISIBLE
        mobileBtn?.visibility = if (running) View.GONE else View.VISIBLE
    }
}
