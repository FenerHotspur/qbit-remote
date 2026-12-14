package dk.sefblood.qbremote

import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/** Search tab: queries qBittorrent's enabled search plugins and adds results with one tap. */
class SearchPage(private val a: MainActivity) {
    private enum class Sort(val label: String) { SEEDERS("Seeders"), QUALITY("Quality"), SIZE("Size") }

    private data class Row(val hit: SearchHit, val info: Release.Info, val hash: String?, val key: String)

    val view: View
    private val input: EditText
    private val status: TextView
    private val adapter = ResultAdapter()
    private val chipHd: TextView
    private val chipMovies: TextView
    private val sortChips = LinkedHashMap<Sort, TextView>()

    private var rows: List<Row> = emptyList()
    private var only1080 = a.store.flag("only1080", false)
    private var moviesOnly = a.store.flag("moviesOnly", true)
    private var sort = Sort.SEEDERS
    private var job: Job? = null
    private val adding = HashSet<String>()
    private val added = HashSet<String>()
    private val posters = Posters(a.scope) { adapter.notifyDataSetChanged() }

    init {
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        val bar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(a).apply {
            hint = "Search movies or torrents"; setHintTextColor(C.SUB); setTextColor(C.TEXT); textSize = 16f
            setSingleLine(); imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = rounded(C.CARD, a.dp(14).toFloat()); setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12))
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { search(); true } else false
            }
        }
        bar.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(a.label("⌕", 22f, C.TEXT).apply {
            gravity = Gravity.CENTER; background = circle(C.ACCENT); setOnClickListener { search() }
        }, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(10) })
        root.addView(bar)

        val chips = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        fun chip(t: String, click: () -> Unit) = a.label(t, 12.5f, C.TEXT, bold = true).apply {
            gravity = Gravity.CENTER; setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7)); setOnClickListener { click() }
        }.also { chips.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = a.dp(6) }) }
        chipHd = chip("1080p") { only1080 = !only1080; a.store.setFlag("only1080", only1080); render() }
        chipMovies = chip("Movies") { moviesOnly = !moviesOnly; a.store.setFlag("moviesOnly", moviesOnly); render() }
        for (s in Sort.values()) sortChips[s] = chip(s.label) { sort = s; render() }
        root.addView(android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(10) })

        status = a.label("Type a title and tap search. Results come from the search sources enabled in qBittorrent.", 12.5f, C.SUB)
            .apply { setPadding(a.dp(4), a.dp(8), a.dp(4), a.dp(8)) }
        root.addView(status)

        val list = ListView(a).apply {
            divider = null; dividerHeight = 0; selector = rounded(0, 0f); isVerticalScrollBarEnabled = false
            clipToPadding = false; setPadding(0, 0, 0, a.dp(12)); adapter = this@SearchPage.adapter
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        view = root
        render()
    }

    private fun hideKeyboard() {
        a.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
    }

    fun search() {
        val q = input.text.toString().trim()
        if (q.length < 2) { a.toast("Type at least 2 letters"); return }
        val c = a.client ?: run { a.toast("Not connected to qBittorrent yet"); return }
        hideKeyboard()
        job?.cancel()
        rows = emptyList(); render()
        job = a.scope.launch {
            status.text = "Searching…"
            var id: Int? = null
            try {
                val sid = withContext(Dispatchers.IO) { c.searchStart(q, if (moviesOnly) "movies" else "all") }
                id = sid
                val hits = ArrayList<SearchHit>()
                val t0 = System.currentTimeMillis()
                while (isActive) {
                    val (batch, running) = withContext(Dispatchers.IO) { c.searchResults(sid, hits.size) }
                    hits += batch
                    if (batch.isNotEmpty()) { rows = hits.map(::toRow).distinctBy { it.key }; render() }
                    val shown = visible().size
                    status.text = if (running) "Searching… $shown results" else "$shown results" +
                        (if (rows.size != shown) " (${rows.size - shown} hidden by 1080p filter)" else "")
                    if (!running || System.currentTimeMillis() - t0 > 45_000) break
                    delay(900)
                }
                if (rows.isEmpty()) status.text = "No results. Try another title, or check search sources in Settings."
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                status.text = when (e.code) {
                    409 -> "qBittorrent search is unavailable: install Python on the PC and enable search plugins (Settings tab)."
                    else -> "Search failed (HTTP ${e.code})."
                }
            } catch (e: AuthException) {
                status.text = "Not logged in — reconnecting…"
            } catch (e: IOException) {
                status.text = "Search failed: ${e.message}"
            } finally {
                id?.let { sid -> a.scope.launch(Dispatchers.IO) { c.searchStop(sid); c.searchDelete(sid) } }
            }
        }
    }

    private fun toRow(h: SearchHit): Row {
        val hash = Magnet.btih(h.url)
        return Row(h, Release.parse(h.name), hash, hash ?: h.url)
    }

    private fun visible(): List<Row> {
        val base = if (only1080) rows.filter { it.info.res == "1080p" } else rows
        return when (sort) {
            Sort.SEEDERS -> base.sortedByDescending { it.hit.seeds }
            Sort.QUALITY -> base.sortedWith(compareByDescending<Row> { it.info.rank }.thenByDescending { it.hit.seeds })
            Sort.SIZE -> base.sortedByDescending { it.hit.size }
        }
    }

    private fun style(tv: TextView, on: Boolean) {
        tv.setTextColor(if (on) C.BG else C.TEXT)
        tv.background = rounded(if (on) C.TEXT else C.CARD, a.dp(16).toFloat())
    }

    private fun render() {
        style(chipHd, only1080)
        style(chipMovies, moviesOnly)
        sortChips.forEach { (s, tv) -> style(tv, s == sort); tv.text = if (s == sort) "↓ ${s.label}" else s.label }
        adapter.submit(visible())
    }

    /** Called after each torrent-list refresh so cards show live progress. */
    fun onTorrentsUpdated() { if (rows.isNotEmpty() && view.isShown) adapter.notifyDataSetChanged() }

    private fun inQb(r: Row): Torrent? = r.hash?.let { a.torrentByHash(it) }

    private fun add(r: Row) {
        if (inQb(r) != null || r.key in added) { a.toast("Already in qBittorrent"); return }
        if (r.hit.url.isBlank()) { a.toast("This result has no download link"); return }
        val c = a.client ?: run { a.toast("Not connected"); return }
        adding += r.key; adapter.notifyDataSetChanged()
        a.scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { c.add(urls = r.hit.url, savePath = a.store.savePath) }
                if (ok) { added += r.key; a.toast("Added — downloading on your PC"); a.refreshSoon() }
                else a.toast("qBittorrent rejected it (duplicate or invalid link)")
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                a.toast("Add failed: ${e.message}")
            }
            adding -= r.key; adapter.notifyDataSetChanged()
        }
    }

    private inner class ResultAdapter : BaseAdapter() {
        private var items: List<Row> = emptyList()
        fun submit(l: List<Row>) { items = l; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        private inner class H(val poster: ImageView, val title: TextView, val meta: TextView, val line: TextView,
                              val bar: ThickBar, val prog: TextView, val btn: TextView)

        private fun build(): View {
            val outer = FrameLayout(a).apply { setPadding(0, 0, 0, a.dp(10)) }
            val card = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; background = rounded(C.CARD, a.dp(16).toFloat())
                setPadding(a.dp(12), a.dp(12), a.dp(14), a.dp(12))
            }
            val poster = ImageView(a).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; background = rounded(C.CARD2, a.dp(8).toFloat()); clipToOutline = true
            }
            card.addView(poster, LinearLayout.LayoutParams(a.dp(58), a.dp(86)).apply { marginEnd = a.dp(12) })
            val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            val title = a.label("", 15f, C.TEXT, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            val meta = a.label("", 12.5f, C.ACCENT, bold = true)
            val line = a.label("", 12.5f, C.SUB).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            col.addView(title); col.addView(meta, lp(top = 3)); col.addView(line, lp(top = 2))
            val bar = ThickBar(a)
            col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(6)).apply { topMargin = a.dp(8) })
            val bottom = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val prog = a.label("", 12f, C.SUB)
            bottom.addView(prog, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val btn = a.label("", 14f, C.TEXT, bold = true).apply {
                gravity = Gravity.CENTER; isFocusable = false; setPadding(a.dp(18), a.dp(9), a.dp(18), a.dp(9))
            }
            bottom.addView(btn)
            col.addView(bottom, lp(top = 8))
            card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            outer.addView(card)
            outer.tag = H(poster, title, meta, line, bar, prog, btn)
            return outer
        }

        private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(top) }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: build()
            val h = v.tag as H
            val r = items[position]
            val i = r.info
            h.title.text = i.title
            h.meta.text = listOfNotNull(i.year?.toString(), i.res, i.tags.joinToString(" ").ifEmpty { null }).joinToString("  ·  ").ifEmpty { "—" }
            h.meta.setTextColor(if (i.res == "1080p" || i.res == "2160p") C.ACCENT else C.SUB)
            val size = if (r.hit.size > 0) Fmt.size(r.hit.size) else "? size"
            h.line.text = "$size  ·  ▲ ${String.format(Locale.US, "%,d", r.hit.seeds)} seeders  ·  ${r.hit.engine}\n${r.hit.name}"
            posters.bind(h.poster, a.store.tmdbKey, i.title, i.year)

            val t = inQb(r)
            when {
                t != null -> {
                    h.bar.visibility = View.VISIBLE; h.bar.color = Fmt.color(t); h.bar.progress = t.progress.toFloat()
                    h.prog.text = "${Fmt.pct(t.progress)} · ${Fmt.state(t.state)}" + if (!t.isComplete && !t.isPaused) " · ↓ ${Fmt.speed(t.dlspeed)}" else ""
                    h.btn.text = "In qBittorrent ✓"; h.btn.setTextColor(C.GREEN); h.btn.background = null; h.btn.setOnClickListener(null)
                }
                r.key in adding -> {
                    h.bar.visibility = View.GONE; h.prog.text = ""
                    h.btn.text = "Adding…"; h.btn.setTextColor(C.SUB); h.btn.background = rounded(C.CARD2, a.dp(18).toFloat()); h.btn.setOnClickListener(null)
                }
                r.key in added -> {
                    h.bar.visibility = View.GONE; h.prog.text = "Starting on your PC…"
                    h.btn.text = "Added ✓"; h.btn.setTextColor(C.GREEN); h.btn.background = null; h.btn.setOnClickListener(null)
                }
                else -> {
                    h.bar.visibility = View.GONE; h.prog.text = if (r.hit.seeds == 0) "No seeders" else ""
                    h.btn.text = "Add"; h.btn.setTextColor(C.TEXT); h.btn.background = rounded(C.ACCENT, a.dp(18).toFloat())
                    h.btn.setOnClickListener { add(r) }
                }
            }
            return v
        }
    }
}
