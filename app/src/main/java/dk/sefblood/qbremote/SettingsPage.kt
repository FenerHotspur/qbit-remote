package dk.sefblood.qbremote

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings tab: connection, download folder, search sources (qBittorrent plugins), posters. */
class SettingsPage(private val a: MainActivity) {
    val view: View
    private val connText: TextView
    private val savePath: EditText
    private val pluginBox: LinearLayout
    private val pluginNote: TextView
    private val pluginUrl: EditText
    private val tmdb: EditText

    init {
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, a.dp(24)) }

        fun section(title: String): LinearLayout {
            col.addView(a.label(title.uppercase(), 12f, C.SUB, bold = true).apply { setPadding(a.dp(4), a.dp(16), 0, a.dp(8)) })
            val card = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; background = rounded(C.CARD, a.dp(16).toFloat())
                setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(14))
            }
            col.addView(card)
            return card
        }
        fun field(hint: String) = EditText(a).apply {
            this.hint = hint; setHintTextColor(C.SUB); setTextColor(C.TEXT); textSize = 14f; setSingleLine()
            background = rounded(C.CARD2, a.dp(12).toFloat()); setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
        }
        fun button(t: String, color: Int = C.TEXT, click: () -> Unit) = a.label(t, 14f, color, bold = true).apply {
            gravity = Gravity.CENTER; background = rounded(C.CARD2, a.dp(12).toFloat())
            setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11)); setOnClickListener { click() }
        }
        fun LinearLayout.add(v: View, top: Int = 8) = addView(v, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(top) })
        fun note(t: String) = a.label(t, 12f, C.SUB)

        // Connection
        val conn = section("Connection")
        connText = a.label("", 14f, C.TEXT); conn.add(connText, 0)
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Search again") { a.rescan() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("Enter address") { a.manualAddress() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(8) })
        conn.add(row, 12)
        conn.add(button("Setup help") { a.showSetupHelp(false) })
        conn.add(button("Forget this PC", C.RED) { a.confirmForget() })

        // Download folder
        val dl = section("Download folder")
        savePath = field("qBittorrent default folder")
        savePath.setText(a.store.savePath)
        dl.add(savePath, 0)
        dl.add(note("Folder on your PC where added torrents are saved, e.g. D:\\Movies. Leave empty to use qBittorrent's default."))
        dl.add(button("Save folder", C.ACCENT) { a.store.savePath = savePath.text.toString(); a.toast("Download folder saved") })

        // Search sources
        val src = section("Search sources")
        src.add(note("Search runs inside qBittorrent on your PC using its search plugins (needs Python installed on the PC). Only enable sources you are allowed to use."), 0)
        pluginNote = a.label("", 13f, C.SUB)
        src.add(pluginNote)
        pluginBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        src.add(pluginBox, 4)
        pluginUrl = field("Plugin URL (.py)")
        src.add(pluginUrl, 12)
        val prow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        prow.addView(button("Install", C.ACCENT) { installPlugin() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        prow.addView(button("Update all") { pluginAction("Updating plugins…") { updatePlugins() } },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(8) })
        src.add(prow)

        // Posters
        val pos = section("Movie posters")
        tmdb = field("TMDB API key (optional)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(a.store.tmdbKey)
        }
        pos.add(tmdb, 0)
        pos.add(note("Free key from themoviedb.org → Settings → API. Stored encrypted on this phone. Without a key, results show without posters."))
        pos.add(button("Save key", C.ACCENT) { a.store.tmdbKey = tmdb.text.toString(); a.toast("Saved") })

        view = ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(col) }
    }

    fun onShow() {
        val c = a.client
        connText.text = if (c != null) "Connected to ${c.host}\nqBittorrent ${c.appVersion}" else "Not connected"
        if (c == null) { pluginNote.text = "Connect to load search sources."; pluginBox.removeAllViews(); return }
        if (savePath.hint?.toString() == "qBittorrent default folder") a.scope.launch {
            runCatching { withContext(Dispatchers.IO) { c.defaultSavePath() } }.getOrNull()?.let { savePath.hint = "Default: $it" }
        }
        loadPlugins()
    }

    private fun loadPlugins() {
        val c = a.client ?: return
        pluginNote.text = "Loading…"
        a.scope.launch {
            try {
                val list = withContext(Dispatchers.IO) { c.plugins() }
                pluginBox.removeAllViews()
                pluginNote.text = when {
                    list.isEmpty() -> "No search plugins installed in qBittorrent. Install one below, or in qBittorrent: View → Search Engine → Search plugins."
                    else -> "${list.count { it.enabled }} of ${list.size} enabled"
                }
                for (p in list) {
                    val sw = Switch(a).apply {
                        text = "${p.fullName}  v${p.version}"; setTextColor(C.TEXT); textSize = 14f
                        isChecked = p.enabled; setPadding(0, a.dp(6), 0, a.dp(6))
                        setOnCheckedChangeListener { _, on -> pluginAction(null) { enablePlugin(p.name, on) } }
                    }
                    pluginBox.addView(sw)
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                pluginNote.text = "Couldn't load search plugins (${e.message}). Is Python installed on the PC?"
            }
        }
    }

    private fun installPlugin() {
        val u = pluginUrl.text.toString().trim()
        if (!u.startsWith("http")) { a.toast("Paste the plugin's .py URL"); return }
        pluginAction("Installing…") { installPlugin(u) }
        pluginUrl.setText("")
    }

    private fun pluginAction(msg: String?, block: QbClient.() -> Unit) {
        val c = a.client ?: run { a.toast("Not connected"); return }
        msg?.let { pluginNote.text = it }
        a.scope.launch {
            try {
                withContext(Dispatchers.IO) { c.block() }
                if (msg != null) { kotlinx.coroutines.delay(2500); loadPlugins() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                a.toast("Failed: ${e.message}"); loadPlugins()
            }
        }
    }
}
