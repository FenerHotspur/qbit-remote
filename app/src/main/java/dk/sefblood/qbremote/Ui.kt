package dk.sefblood.qbremote

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.max

object C {
    const val BG = 0xFF0E0F12.toInt()
    const val CARD = 0xFF17191E.toInt()
    const val CARD2 = 0xFF20232A.toInt()
    const val TRACK = 0xFF2A2E37.toInt()
    const val TEXT = 0xFFECEEF2.toInt()
    const val SUB = 0xFF8A90A0.toInt()
    const val ACCENT = 0xFF4C8DFF.toInt()
    const val GREEN = 0xFF34C77B.toInt()
    const val AMBER = 0xFFF5A524.toInt()
    const val RED = 0xFFFF5A5F.toInt()
}

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.label(s: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
    text = s; textSize = sizeSp; setTextColor(color)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }
fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

object Fmt {
    fun size(b: Long): String {
        if (b < 1024) return "$b B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0; var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        val f = when { v >= 100 -> "%.0f"; v >= 10 -> "%.1f"; else -> "%.2f" }
        return String.format(Locale.US, f, v) + " " + units[i]
    }
    fun speed(b: Long) = if (b <= 0) "0 B/s" else size(b) + "/s"
    fun eta(s: Long): String = when {
        s <= 0 || s >= 8640000 -> "∞"
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        s < 86400 -> "${s / 3600}h ${(s % 3600) / 60}m"
        else -> "${s / 86400}d ${(s % 86400) / 3600}h"
    }
    fun pct(p: Double) = String.format(Locale.US, if (p >= 1.0) "%.0f%%" else "%.1f%%", p * 100)
    fun state(s: String) = when (s) {
        "downloading" -> "Downloading"
        "forcedDL" -> "Downloading (forced)"
        "metaDL", "forcedMetaDL" -> "Fetching metadata"
        "stalledDL" -> "Stalled"
        "queuedDL", "queuedUP" -> "Queued"
        "checkingDL", "checkingUP", "checkingResumeData" -> "Checking"
        "pausedDL", "stoppedDL" -> "Paused"
        "pausedUP", "stoppedUP" -> "Completed"
        "uploading", "forcedUP" -> "Seeding"
        "stalledUP" -> "Seeding (idle)"
        "moving" -> "Moving"
        "error" -> "Error"
        "missingFiles" -> "Missing files"
        else -> s
    }
    fun color(t: Torrent) = when {
        t.isError -> C.RED
        t.isComplete -> C.GREEN
        t.isPaused -> C.AMBER
        else -> C.ACCENT
    }
}

/** Thick rounded progress bar; plain Canvas draw, no animation. */
class ThickBar(ctx: Context) : View(ctx) {
    var progress = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var color = C.ACCENT
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    override fun onDraw(c: Canvas) {
        val h = height.toFloat(); val rad = h / 2
        r.set(0f, 0f, width.toFloat(), h); p.color = C.TRACK; c.drawRoundRect(r, rad, rad, p)
        if (progress > 0f) { r.right = max(h, width * progress); p.color = color; c.drawRoundRect(r, rad, rad, p) }
    }
}

class TorrentAdapter(private val ctx: Context, private val onToggle: (Torrent) -> Unit) : BaseAdapter() {
    private var items: List<Torrent> = emptyList()
    fun submit(list: List<Torrent>) { items = list; notifyDataSetChanged() }
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = items[position].hash.hashCode().toLong()
    override fun hasStableIds() = true

    private class H(val name: TextView, val bar: ThickBar, val pct: TextView, val eta: TextView, val line: TextView, val btn: TextView)

    private fun build(): View = with(ctx) {
        val outer = FrameLayout(this).apply { setPadding(0, 0, 0, dp(10)) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(C.CARD, dp(16).toFloat())
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val name = label("", 15f, C.TEXT, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        top.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btn = label("", 18f, C.TEXT).apply {
            gravity = Gravity.CENTER; isFocusable = false; background = circle(C.CARD2)
        }
        top.addView(btn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(12) })
        card.addView(top)

        val bar = ThickBar(this)
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(12) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pct = label("", 13f, C.TEXT)
        val eta = label("", 13f, C.SUB).apply { gravity = Gravity.END }
        row.addView(pct, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(eta)
        card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        val line = label("", 12.5f, C.SUB)
        card.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })

        outer.addView(card)
        outer.tag = H(name, bar, pct, eta, line, btn)
        outer
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: build()
        val h = v.tag as H
        val t = items[position]
        val col = Fmt.color(t)
        h.name.text = t.name
        h.bar.color = col
        h.bar.progress = t.progress.toFloat()
        h.pct.text = "${Fmt.pct(t.progress)}  ·  ${Fmt.size((t.size * t.progress).toLong())} / ${Fmt.size(t.size)}"
        h.eta.text = if (!t.isComplete && !t.isPaused) "ETA ${Fmt.eta(t.eta)}" else ""
        h.line.text = "↓ ${Fmt.speed(t.dlspeed)}   ↑ ${Fmt.speed(t.upspeed)}   ·   ${Fmt.state(t.state)}"
        h.line.setTextColor(if (t.isError) C.RED else C.SUB)
        h.btn.text = if (t.isPaused) "▶" else "❚❚"
        h.btn.textSize = if (t.isPaused) 18f else 13f
        h.btn.setTextColor(if (t.isPaused) C.GREEN else C.TEXT)
        h.btn.setOnClickListener { onToggle(t) }
        return v
    }
}
